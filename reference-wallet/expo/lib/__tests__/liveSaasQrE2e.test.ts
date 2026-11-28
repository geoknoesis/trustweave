/**
 * Live end-to-end QR scan test exercising the EXACT Expo Reference Wallet code
 * against a live TrustWeave SaaS deployment (or local server).
 *
 * Skipped during normal offline `npm test` runs; enable by setting:
 *   TRUSTWEAVE_LIVE_E2E_URL=https://d1ed4xpcyzesiv.cloudfront.net
 *
 * Covers the complete holder + issuer + verifier loop:
 *   1. Register/login temporary operator -> create Trust Space
 *   2. Mint Vault-backed `did:key` & `did:web` issuing identities
 *   3. Stage credential offers & fetch the exact `openid-credential-offer://` and `/claim/<code>` QRs
 *   4. Feed each QR into `classifyIncomingPayload` -> `claimIncomingCredentialOffer` -> `storeFromClaim`
 *   5. Create an OpenID4VP verification request -> scan `openid4vp://` QR -> `createPresentation` ->
 *      `submitPresentationToVerifier` -> assert SaaS server marks the session `VERIFIED`
 *   6. Clean up the temporary Trust Space
 */
const mockSecureStoreMap = new Map<string, string>()
const mockAsyncStoreMap = new Map<string, string>()

jest.mock('expo-crypto', () => ({
  randomUUID: jest.fn(() => require('node:crypto').randomUUID()),
  getRandomBytes: jest.fn((size: number) => new Uint8Array(require('node:crypto').randomBytes(size))),
}))

jest.mock('expo-secure-store', () => ({
  getItemAsync: jest.fn(async (k: string) => mockSecureStoreMap.get(k) ?? null),
  setItemAsync: jest.fn(async (k: string, v: string) => {
    mockSecureStoreMap.set(k, v)
  }),
  deleteItemAsync: jest.fn(async (k: string) => {
    mockSecureStoreMap.delete(k)
  }),
}))

jest.mock('@react-native-async-storage/async-storage', () => ({
  __esModule: true,
  default: {
    getItem: jest.fn(async (k: string) => mockAsyncStoreMap.get(k) ?? null),
    setItem: jest.fn(async (k: string, v: string) => {
      mockAsyncStoreMap.set(k, v)
    }),
    removeItem: jest.fn(async (k: string) => {
      mockAsyncStoreMap.delete(k)
    }),
  },
}))

import * as http from 'node:http'
import * as https from 'node:https'

import { claimIncomingCredentialOffer } from '../credentialOfferIngress'
import { fetchPresentationRequestFromQr, submitPresentationToVerifier } from '../presentationClient'
import { classifyIncomingPayload } from '../qrRouter'
import {
  bootstrap,
  createPresentation,
  resetWallet,
  signOid4VciProofJwt,
  storeFromClaim,
  UntrustedIssuerError,
} from '../wallet'

const LIVE_BASE_URL = (process.env.TRUSTWEAVE_LIVE_E2E_URL ?? '').replace(/\/+$/, '')
const describeLive = LIVE_BASE_URL ? describe : describe.skip

/**
 * `jest-expo` replaces `global.fetch` with a `jest.fn()` stub. Install a real
 * `node:http` / `node:https` fetch adapter so the wallet's own OpenID4VCI and
 * OpenID4VP clients perform genuine network calls against the target server.
 */
function nodeFetch(input: string | URL | Request, init: RequestInit = {}): Promise<Response> {
  const urlString = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url
  const parsedUrl = new URL(urlString)
  const transport = parsedUrl.protocol === 'https:' ? https : http

  const headers: Record<string, string> = {}
  if (init.headers) {
    if (Array.isArray(init.headers)) {
      for (const [k, v] of init.headers) headers[k] = v
    } else if (typeof (init.headers as Headers).forEach === 'function') {
      ;(init.headers as Headers).forEach((v, k) => {
        headers[k] = v
      })
    } else {
      Object.assign(headers, init.headers as Record<string, string>)
    }
  }

  const bodyString =
    init.body === undefined || init.body === null
      ? undefined
      : typeof init.body === 'string'
        ? init.body
        : String(init.body)

  if (bodyString !== undefined && !Object.keys(headers).some((k) => k.toLowerCase() === 'content-length')) {
    headers['content-length'] = String(Buffer.byteLength(bodyString, 'utf8'))
  }

  return new Promise((resolve, reject) => {
    const req = transport.request(
      parsedUrl,
      {
        method: init.method ?? 'GET',
        headers,
      },
      (res) => {
        const chunks: Buffer[] = []
        res.on('data', (chunk: Buffer) => chunks.push(chunk))
        res.on('end', () => {
          const textBody = Buffer.concat(chunks).toString('utf8')
          const status = res.statusCode ?? 0
          const responseHeaders = new Map<string, string>()
          for (const [k, v] of Object.entries(res.headers)) {
            if (typeof v === 'string') responseHeaders.set(k.toLowerCase(), v)
            else if (Array.isArray(v)) responseHeaders.set(k.toLowerCase(), v.join(', '))
          }
          resolve({
            ok: status >= 200 && status < 300,
            status,
            statusText: res.statusMessage ?? '',
            headers: {
              get: (name: string) => responseHeaders.get(name.toLowerCase()) ?? null,
            },
            text: async () => textBody,
            json: async () => JSON.parse(textBody),
          } as unknown as Response)
        })
      },
    )
    req.on('error', reject)
    if (bodyString !== undefined) req.write(bodyString)
    req.end()
  })
}

async function apiJson<T>(
  path: string,
  options: { method?: string; token?: string; body?: unknown } = {},
): Promise<T> {
  const headers: Record<string, string> = {
    accept: 'application/json',
  }
  if (options.token) headers.authorization = `Bearer ${options.token}`
  if (options.body !== undefined) headers['content-type'] = 'application/json'

  const res = await fetch(`${LIVE_BASE_URL}${path}`, {
    method: options.method ?? 'GET',
    headers,
    body: options.body !== undefined ? JSON.stringify(options.body) : undefined,
  })
  const text = await res.text()
  let parsed: unknown = null
  try {
    parsed = text ? JSON.parse(text) : null
  } catch {
    parsed = text
  }
  if (!res.ok) {
    throw new Error(`${options.method ?? 'GET'} ${path} failed (${res.status}): ${JSON.stringify(parsed)}`)
  }
  return parsed as T
}

describeLive(`Live TrustWeave SaaS Wallet QR End-to-End (${LIVE_BASE_URL})`, () => {
  jest.setTimeout(60_000)

  let accessToken = ''
  let trustSpaceId: number | null = null
  let holderDid = ''

  beforeAll(async () => {
    global.fetch = nodeFetch as unknown as typeof fetch
    mockSecureStoreMap.clear()
    mockAsyncStoreMap.clear()
    await resetWallet()
    const walletState = await bootstrap()
    holderDid = walletState.holder.did

    const suffix = `${Date.now()}-${Math.floor(Math.random() * 10_000)}`
    const email = `wallet-e2e-${suffix}@example.com`
    const password = `TwE2e!${suffix}Aa9`

    const reg = await apiJson<{ accessToken?: string }>('/api/auth/register', {
      method: 'POST',
      body: {
        firstName: 'Wallet',
        lastName: 'E2E',
        email,
        password,
      },
    })

    if (reg.accessToken) {
      accessToken = reg.accessToken
    } else {
      const login = await apiJson<{ accessToken: string }>('/api/auth/login', {
        method: 'POST',
        body: { email, password },
      })
      accessToken = login.accessToken
    }
    expect(accessToken).toBeTruthy()

    const space = await apiJson<{ id: number }>('/api/trust-spaces', {
      method: 'POST',
      token: accessToken,
      body: {
        name: `Wallet E2E ${suffix}`,
        description: 'Automated end-to-end QR scan verification space',
        environment: 'DEVELOPMENT',
      },
    })
    trustSpaceId = space.id
  })

  afterAll(async () => {
    if (trustSpaceId !== null && accessToken) {
      await apiJson(`/api/trust-spaces/${trustSpaceId}`, {
        method: 'DELETE',
        token: accessToken,
      }).catch(() => undefined)
    }
  })

  async function stageOfferAndScan(params: {
    issuerDid: string
    credentialType: string
    claims: Record<string, unknown>
    scanMode: 'oid4vci-qr' | 'hosted-claim-qr'
    expectAlreadyTrusted?: boolean
  }) {
    const bulk = await apiJson<{
      staged: number
      results: Array<{ success: boolean; offerCode?: string; error?: string }>
    }>(`/api/trust-spaces/${trustSpaceId}/credential-offers/bulk`, {
      method: 'POST',
      token: accessToken,
      body: {
        offers: [
          {
            issuerDid: params.issuerDid,
            credentialType: params.credentialType,
            claims: params.claims,
            recipientKey: `E2E-${Date.now()}`,
          },
        ],
      },
    })
    expect(bulk.staged).toBe(1)
    const offerCode = bulk.results[0]?.offerCode
    expect(offerCode).toBeTruthy()

    const publicClaim = await apiJson<{ found: boolean; offerUri?: string; alreadyClaimed?: boolean }>(
      `/api/public/claim/${encodeURIComponent(offerCode!)}`,
    )
    expect(publicClaim.found).toBe(true)
    expect(publicClaim.offerUri).toMatch(/^openid-credential-offer:\/\//)

    const qrPayload =
      params.scanMode === 'oid4vci-qr'
        ? publicClaim.offerUri!
        : `${LIVE_BASE_URL}/claim/${encodeURIComponent(offerCode!)}`

    // 1. Exact phone QR classification
    const routed = classifyIncomingPayload(qrPayload)
    expect(routed.kind).toBe('offer')
    if (routed.kind !== 'offer') throw new Error('Expected offer route')

    // 2. Exact phone OpenID4VCI redemption (/oauth/token + Ed25519 proof + /credential)
    const claimed = await claimIncomingCredentialOffer(
      routed.offer,
      holderDid,
      LIVE_BASE_URL,
      signOid4VciProofJwt,
    )
    expect(claimed.issuer).toBe(params.issuerDid)
    expect(claimed.credential).toBeTruthy()

    // 3. Exact phone wallet import (first fails closed with UntrustedIssuerError, then succeeds on Trust)
    let storeResult
    if (params.expectAlreadyTrusted) {
      storeResult = await storeFromClaim(claimed)
    } else {
      await expect(storeFromClaim(claimed)).rejects.toBeInstanceOf(UntrustedIssuerError)
      storeResult = await storeFromClaim(claimed, { confirmedIssuer: claimed.issuer })
    }
    const stored = storeResult.credential
    expect(stored.issuerDid).toBe(params.issuerDid)
    expect(stored.subjectDid).toBe(holderDid)
    return stored
  }

  it('scans openid-credential-offer:// and /claim/<code> QRs for a did:key issuer and verifies via OpenID4VP QR', async () => {
    // 1. Mint a real Vault-backed did:key issuing identity
    const generated = await apiJson<{ did: string }>('/api/dids/generate?method=key', {
      method: 'POST',
      token: accessToken,
    })
    expect(generated.did).toMatch(/^did:key:z/)

    await apiJson(`/api/trust-spaces/${trustSpaceId}/issuing-identities`, {
      method: 'POST',
      token: accessToken,
      body: {
        did: generated.did,
        name: 'E2E Key Issuer',
        didMethod: 'key',
        credentialTypes: ['EmploymentCredential'],
      },
    })

    // 2. Scan standard openid-credential-offer:// QR (the default Wallet app QR in the SaaS console)
    const storedFromOid4Vci = await stageOfferAndScan({
      issuerDid: generated.did,
      credentialType: 'EmploymentCredential',
      claims: {
        employeeName: 'Alex Rivera',
        role: 'Staff Engineer',
        employeeId: 'EMP-1111',
      },
      scanMode: 'oid4vci-qr',
    })
    expect(storedFromOid4Vci.credential).toContain('EMP-1111')
    expect(storedFromOid4Vci.credential).toContain('Alex Rivera')

    // 3. Scan hosted Web claim page QR (`https://<host>/claim/<offerCode>`)
    const storedFromHostedClaim = await stageOfferAndScan({
      issuerDid: generated.did,
      credentialType: 'EmploymentCredential',
      claims: {
        employeeName: 'Jordan Lee',
        role: 'Security Lead',
        employeeId: 'EMP-2222',
      },
      scanMode: 'hosted-claim-qr',
      expectAlreadyTrusted: true,
    })
    expect(storedFromHostedClaim.credential).toContain('EMP-2222')
    expect(storedFromHostedClaim.credential).toContain('Jordan Lee')

    // 4. Create an OpenID4VP verification request and scan the openid4vp:// QR with the wallet
    const verifySession = await apiJson<{ id: string; requestUri: string; status: string }>(
      `/api/trust-spaces/${trustSpaceId}/verification-requests`,
      {
        method: 'POST',
        token: accessToken,
        body: {
          credentialTypes: ['EmploymentCredential'],
          purpose: 'E2E Wallet Presentation Verification',
        },
      },
    )
    expect(verifySession.requestUri).toMatch(/^openid4vp:\/\//)

    const routedVp = classifyIncomingPayload(verifySession.requestUri)
    expect(routedVp.kind).toBe('presentation')
    if (routedVp.kind !== 'presentation') throw new Error('Expected presentation route')

    const requestParams = await fetchPresentationRequestFromQr(routedVp.request, LIVE_BASE_URL)
    expect(requestParams.nonce).toBeTruthy()
    expect(requestParams.audience).toBeTruthy()

    const vpToken = await createPresentation(
      [storedFromOid4Vci.id],
      requestParams.audience,
      requestParams.nonce,
    )
    let submitError: unknown = null
    let submitResult: { valid: boolean } | null = null
    try {
      submitResult = await submitPresentationToVerifier(
        routedVp.request,
        vpToken,
        storedFromOid4Vci.format,
        requestParams.nonce,
        LIVE_BASE_URL,
        requestParams,
      )
    } catch (err) {
      submitError = err
    }

    const finalSession = await apiJson<{ status: string; holderDid?: string; result?: unknown }>(
      `/api/trust-spaces/${trustSpaceId}/verification-requests/${verifySession.id}`,
      { token: accessToken },
    )
    if (submitError || !submitResult?.valid || finalSession.status !== 'VERIFIED') {
      throw new Error(
        `OpenID4VP verification failed: submitError=${String(submitError)}; session=${JSON.stringify(finalSession)}`,
      )
    }
    expect(finalSession.status).toBe('VERIFIED')
    expect(finalSession.holderDid).toBe(holderDid)
  })

  it('scans openid-credential-offer:// QR for a did:web issuer and claims cleanly', async () => {
    const slug = `e2e-web-${Date.now()}`
    const generated = await apiJson<{ did: string }>(
      `/api/dids/web?trustSpaceId=${trustSpaceId}&name=${encodeURIComponent(slug)}`,
      {
        method: 'POST',
        token: accessToken,
      },
    )
    expect(generated.did).toMatch(/^did:web:/)

    // Verify public did.json resolves over CloudFront
    const didDoc = await apiJson<{ id: string }>(`/did/${encodeURIComponent(slug)}/did.json`)
    expect(didDoc.id).toBe(generated.did)

    await apiJson(`/api/trust-spaces/${trustSpaceId}/issuing-identities`, {
      method: 'POST',
      token: accessToken,
      body: {
        did: generated.did,
        name: 'E2E Web Issuer',
        didMethod: 'web',
        credentialTypes: ['EmploymentCredential'],
      },
    })

    const stored = await stageOfferAndScan({
      issuerDid: generated.did,
      credentialType: 'EmploymentCredential',
      claims: {
        employeeName: 'Sam Taylor',
        role: 'Platform Architect',
        employeeId: 'EMP-3333',
      },
      scanMode: 'oid4vci-qr',
    })
    expect(stored.issuerDid).toBe(generated.did)
    expect(stored.credential).toContain('EMP-3333')
  })
})
