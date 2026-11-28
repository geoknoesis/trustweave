/**
 * End-to-end interop tests verifying TrustWeave SaaS compatibility:
 *  1. Hosted `/claim/<offerCode>` URL routing & resolution (including expired / alreadyClaimed errors)
 *  2. Standard OpenID4VCI 1.0 pre-authorized code flow (`/oauth/token` + Ed25519 `openid4vci-proof+jwt` + `/credential`)
 *     matching `HolderProofVerifier.kt` (`typ`, `kid`, NO `jwk`, `aud`, `nonce`) and VC-LD / SD-JWT parsing
 *  3. OpenID4VP `direct_post` request fetching, normalization, form-encoded submission, and VC-LD VP signing
 */
const mockSecureStoreMap = new Map<string, string>()
const mockAsyncStoreMap = new Map<string, string>()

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

import {
  didKeyToPublicKey,
  generateEd25519KeyPair,
  parseJwsHeader,
  publicKeyToDidKey,
  signJws,
  verifyJws,
} from '../crypto'
import {
  claimIncomingCredentialOffer,
  parseHostedClaimUrl,
  parseIncomingCredentialQr,
} from '../credentialOfferIngress'
import { fetchPresentationRequestFromQr, submitPresentationToVerifier } from '../presentationClient'
import { classifyIncomingPayload } from '../qrRouter'
import { createObjectDisclosure } from '../sdjwt'
import {
  bootstrap,
  createPresentation,
  resetWallet,
  signOid4VciProofJwt,
  storeFromClaim,
  UntrustedIssuerError,
} from '../wallet'

const SAAS_HOST = 'https://d1ed4xpcyzesiv.cloudfront.net'
const ISSUER_BASE = `${SAAS_HOST}/i/1`

function jsonResponse(body: unknown, status = 200): Response {
  return {
    ok: status >= 200 && status < 300,
    status,
    json: async () => body,
  } as unknown as Response
}

function buildOfferUri(issuer = ISSUER_BASE, code = 'offer-123', configIds = ['UniversityDegree']): string {
  const offer = JSON.stringify({
    credential_issuer: issuer,
    credential_configuration_ids: configIds,
    grants: {
      'urn:ietf:params:oauth:grant-type:pre-authorized_code': {
        'pre-authorized_code': code,
      },
    },
  })
  return `openid-credential-offer://?credential_offer=${encodeURIComponent(offer)}`
}

describe('TrustWeave SaaS hosted /claim/<offerCode> routing', () => {
  it('classifies hosted /claim/<offerCode> URLs as credential offers, not unknown', () => {
    const routed = classifyIncomingPayload(`${SAAS_HOST}/claim/offer-123`)
    expect(routed.kind).toBe('offer')
    if (routed.kind === 'offer') {
      expect(routed.offer).toEqual({
        protocol: 'hosted-claim',
        baseUrl: SAAS_HOST,
        offerCode: 'offer-123',
      })
    }

    const withTrailingSlash = parseHostedClaimUrl(`${SAAS_HOST}/claim/code_ABC-99/`)
    expect(withTrailingSlash).toEqual({
      baseUrl: SAAS_HOST,
      offerCode: 'code_ABC-99',
    })

    // Reject empty or multi-segment paths
    expect(parseHostedClaimUrl(`${SAAS_HOST}/claim/`)).toBeNull()
    expect(parseHostedClaimUrl(`${SAAS_HOST}/claim/a/b`)).toBeNull()
  })
})

describe('OpenID4VCI 1.0 pre-authorized code redemption', () => {
  const originalFetch = global.fetch

  beforeEach(async () => {
    mockSecureStoreMap.clear()
    mockAsyncStoreMap.clear()
    await resetWallet()
  })

  afterEach(() => {
    global.fetch = originalFetch
  })

  it('redeems a hosted /claim/<offerCode> URL via /api/public/claim, /oauth/token, signed proof JWT, and /credential (VC-LD)', async () => {
    const wallet = await bootstrap()
    const holderDid = wallet.holder.did
    const issuerKp = generateEd25519KeyPair()
    const issuerDid = publicKeyToDidKey(issuerKp.publicKey)

    const offerUri = buildOfferUri(ISSUER_BASE, 'offer-123', ['UniversityDegree'])
    const issuedVcLd = {
      '@context': ['https://www.w3.org/ns/credentials/v2'],
      id: 'urn:uuid:cred-1',
      type: ['VerifiableCredential', 'UniversityDegree'],
      issuer: { id: issuerDid, name: 'State University' },
      credentialSubject: {
        id: holderDid,
        name: 'Alice Johnson',
        degree: 'B.S. Computer Science',
      },
    }

    let capturedTokenBody = ''
    let capturedTokenContentType = ''
    let capturedCredentialAuth = ''
    const capturedCredentialBodies: Array<Record<string, unknown>> = []

    global.fetch = jest.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input)
      if (url === `${SAAS_HOST}/api/public/claim/offer-123`) {
        return jsonResponse({
          found: true,
          alreadyClaimed: false,
          issuerName: 'State University',
          credentialTypeName: 'University Degree',
          offerUri,
        })
      }
      if (url === `${SAAS_HOST}/.well-known/openid-credential-issuer/i/1`) {
        return jsonResponse({
          credential_issuer: ISSUER_BASE,
          credential_endpoint: `${SAAS_HOST}/credential`,
        })
      }
      if (url === `${SAAS_HOST}/.well-known/oauth-authorization-server/i/1`) {
        return jsonResponse({
          issuer: ISSUER_BASE,
          token_endpoint: `${SAAS_HOST}/oauth/token`,
        })
      }
      if (url === `${SAAS_HOST}/oauth/token`) {
        const headers = (init?.headers ?? {}) as Record<string, string>
        capturedTokenContentType = headers['content-type'] ?? headers['Content-Type'] ?? ''
        capturedTokenBody = String(init?.body ?? '')
        return jsonResponse({
          access_token: 'access-tok-xyz',
          token_type: 'bearer',
          expires_in: 300,
          c_nonce: 'server-nonce-42',
          c_nonce_expires_in: 300,
        })
      }
      if (url === `${SAAS_HOST}/credential`) {
        const headers = (init?.headers ?? {}) as Record<string, string>
        capturedCredentialAuth = headers['authorization'] ?? headers['Authorization'] ?? ''
        capturedCredentialBodies.push(JSON.parse(String(init?.body ?? '{}')) as Record<string, unknown>)
        return jsonResponse({ credential: issuedVcLd })
      }
      throw new Error(`Unexpected fetch URL: ${url}`)
    }) as typeof fetch

    const parsed = parseIncomingCredentialQr(`${SAAS_HOST}/claim/offer-123`)
    expect(parsed?.protocol).toBe('hosted-claim')

    const claim = await claimIncomingCredentialOffer(parsed!, holderDid, undefined, signOid4VciProofJwt)

    // Verify token exchange request
    expect(capturedTokenContentType).toBe('application/x-www-form-urlencoded')
    const tokenParams = new URLSearchParams(capturedTokenBody)
    expect(tokenParams.get('grant_type')).toBe('urn:ietf:params:oauth:grant-type:pre-authorized_code')
    expect(tokenParams.get('pre-authorized_code')).toBe('offer-123')

    // Verify credential request + HolderProofVerifier.kt JWT proof requirements
    expect(capturedCredentialAuth).toBe('Bearer access-tok-xyz')
    const capturedCredentialBody = capturedCredentialBodies[0]
    expect(capturedCredentialBody?.credential_configuration_id).toBe('UniversityDegree')
    const proof = capturedCredentialBody?.proof as { proof_type: string; jwt: string }
    expect(proof.proof_type).toBe('jwt')

    const header = parseJwsHeader(proof.jwt)
    expect(header).toEqual({
      alg: 'EdDSA',
      typ: 'openid4vci-proof+jwt',
      kid: `${holderDid}#${holderDid.slice('did:key:'.length)}`,
    })
    expect(header?.jwk).toBeUndefined()

    const verifiedProofPayload = verifyJws(proof.jwt, didKeyToPublicKey(holderDid))
    expect(verifiedProofPayload.iss).toBe(holderDid)
    expect(verifiedProofPayload.aud).toBe(ISSUER_BASE)
    expect(verifiedProofPayload.nonce).toBe('server-nonce-42')
    expect(typeof verifiedProofPayload.iat).toBe('number')

    // Verify parsed VC-LD claim response
    expect(claim.format).toBe('vc-ld')
    expect(claim.issuer).toBe(issuerDid)
    expect(claim.subjectDid).toBe(holderDid)
    expect(claim.type).toEqual(['VerifiableCredential', 'UniversityDegree'])
    expect(claim.preview).toEqual({ title: 'University Degree', subtitle: 'Alice Johnson' })
    expect(JSON.parse(claim.credential)).toEqual(issuedVcLd)

    // Verify wallet.storeFromClaim fails closed on unknown issuer, then stores after confirmation
    await expect(storeFromClaim(claim, { configuredIssuers: [] })).rejects.toThrow(UntrustedIssuerError)
    const stored = await storeFromClaim(claim, { configuredIssuers: [], confirmedIssuer: issuerDid })
    expect(stored.credential.format).toBe('vc-ld')
    expect(stored.credential.issuerDid).toBe(issuerDid)
    expect(stored.credential.subjectDid).toBe(holderDid)
  })

  it('surfaces friendly errors for expired and already-claimed hosted invitations', async () => {
    const wallet = await bootstrap()
    const parsed = parseIncomingCredentialQr(`${SAAS_HOST}/claim/expired-code`)!

    global.fetch = jest.fn(async () => jsonResponse({ found: false })) as typeof fetch
    await expect(
      claimIncomingCredentialOffer(parsed, wallet.holder.did, undefined, signOid4VciProofJwt),
    ).rejects.toThrow('This credential invitation is no longer valid or has expired.')

    global.fetch = jest.fn(async () =>
      jsonResponse({ found: true, alreadyClaimed: true, offerUri: buildOfferUri() }),
    ) as typeof fetch
    await expect(
      claimIncomingCredentialOffer(parsed, wallet.holder.did, undefined, signOid4VciProofJwt),
    ).rejects.toThrow('This credential invitation has already been claimed.')
  })

  it('falls back gracefully when well-known discovery fails and parses SD-JWT VC responses', async () => {
    const wallet = await bootstrap()
    const holderDid = wallet.holder.did
    const issuerKp = generateEd25519KeyPair()
    const issuerDid = publicKeyToDidKey(issuerKp.publicKey)

    const disclosure = createObjectDisclosure('fullName', 'Bob Builder')
    const now = Math.floor(Date.now() / 1000)
    const sdJwt =
      signJws(
        {
          iss: issuerDid,
          sub: holderDid,
          iat: now - 5,
          exp: now + 3600,
          vct: 'EmployeeBadge',
          cnf: { kid: holderDid },
          _sd_alg: 'sha-256',
          _sd: [disclosure.hash],
        },
        issuerKp.privateKey,
        `${issuerDid}#${issuerDid.slice('did:key:'.length)}`,
        'vc+sd-jwt',
      ) + `~${disclosure.disclosure}~`

    global.fetch = jest.fn(async (input: RequestInfo | URL) => {
      const url = String(input)
      if (url.includes('/.well-known/')) {
        return jsonResponse({ error: 'not found' }, 404)
      }
      if (url === `${SAAS_HOST}/oauth/token`) {
        return jsonResponse({ access_token: 'tok-sd', c_nonce: 'nonce-sd' })
      }
      if (url === `${SAAS_HOST}/credential`) {
        return jsonResponse({ credential: sdJwt })
      }
      throw new Error(`Unexpected URL: ${url}`)
    }) as typeof fetch

    const offerUri = buildOfferUri(ISSUER_BASE, 'sd-code', ['EmployeeBadge'])
    const parsed = parseIncomingCredentialQr(offerUri)!
    const claim = await claimIncomingCredentialOffer(parsed, holderDid, undefined, signOid4VciProofJwt)

    expect(claim.format).toBe('vc+sd-jwt')
    expect(claim.issuer).toBe(issuerDid)
    expect(claim.subjectDid).toBe(holderDid)
    expect(claim.selectivelyDisclosable).toEqual(['fullName'])
    expect(claim.preview?.subtitle).toBe('Bob Builder')
  })
})

describe('OpenID4VP direct_post flow', () => {
  const originalFetch = global.fetch

  beforeEach(async () => {
    mockSecureStoreMap.clear()
    mockAsyncStoreMap.clear()
    await resetWallet()
  })

  afterEach(() => {
    global.fetch = originalFetch
  })

  it('fetches OpenID4VP request object, creates signed VC-LD VP, and submits form-encoded direct_post', async () => {
    const wallet = await bootstrap()
    const holderDid = wallet.holder.did
    const issuerKp = generateEd25519KeyPair()
    const issuerDid = publicKeyToDidKey(issuerKp.publicKey)

    const vcLd = {
      '@context': ['https://www.w3.org/ns/credentials/v2'],
      id: 'urn:uuid:cred-vp-1',
      type: ['VerifiableCredential', 'UniversityDegree'],
      issuer: issuerDid,
      credentialSubject: { id: holderDid, degree: 'B.S. Computer Science' },
    }
    const stored = await storeFromClaim(
      {
        format: 'vc-ld',
        credential: JSON.stringify(vcLd),
        issuer: issuerDid,
        subjectDid: holderDid,
        type: ['VerifiableCredential', 'UniversityDegree'],
      },
      { configuredIssuers: [], confirmedIssuer: issuerDid },
    )

    const qrRaw =
      `openid4vp://?client_id=${encodeURIComponent(`${SAAS_HOST}/v/1`)}` +
      `&request_uri=${encodeURIComponent(`${SAAS_HOST}/oid4vp/request/sess-1`)}`
    const routed = classifyIncomingPayload(qrRaw)
    expect(routed.kind).toBe('presentation')
    if (routed.kind !== 'presentation') return

    let capturedSubmitContentType = ''
    let capturedSubmitBody = ''

    global.fetch = jest.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input)
      if (url === `${SAAS_HOST}/oid4vp/request/sess-1`) {
        return jsonResponse({
          client_id: `${SAAS_HOST}/v/1`,
          response_type: 'vp_token',
          response_mode: 'direct_post',
          response_uri: `${SAAS_HOST}/oid4vp/response/sess-1`,
          nonce: 'vp-nonce-777',
          state: 'sess-1',
          presentation_definition: {
            id: 'sess-1',
            input_descriptors: [
              {
                id: 'UniversityDegree',
                name: 'UniversityDegree',
                purpose: 'Verify your degree',
                constraints: {
                  fields: [
                    {
                      path: ['$.type[*]', '$.vc.type[*]'],
                      filter: { type: 'string', const: 'UniversityDegree' },
                    },
                  ],
                },
              },
            ],
          },
        })
      }
      if (url === `${SAAS_HOST}/oid4vp/response/sess-1`) {
        const headers = (init?.headers ?? {}) as Record<string, string>
        capturedSubmitContentType = headers['content-type'] ?? headers['Content-Type'] ?? ''
        capturedSubmitBody = String(init?.body ?? '')
        return jsonResponse({ status: 'accepted' })
      }
      throw new Error(`Unexpected URL: ${url}`)
    }) as typeof fetch

    const reqParams = await fetchPresentationRequestFromQr(routed.request)
    expect(reqParams.audience).toBe(`${SAAS_HOST}/v/1`)
    expect(reqParams.nonce).toBe('vp-nonce-777')
    expect(reqParams.state).toBe('sess-1')
    expect(reqParams.responseMode).toBe('direct_post')
    expect(reqParams.responseUri).toBe(`${SAAS_HOST}/oid4vp/response/sess-1`)
    expect(reqParams.presentationDefinitionId).toBe('sess-1')
    expect(reqParams.acceptedTypes).toEqual(['UniversityDegree'])

    const vpToken = await createPresentation([stored.credential.id], reqParams.audience, reqParams.nonce)
    const parsedVp = JSON.parse(vpToken) as {
      holder: string
      verifiableCredential: unknown[]
      proof: { type: string; verificationMethod: string; jws: string }
    }
    expect(parsedVp.holder).toBe(holderDid)
    expect(parsedVp.proof.type).toBe('TrustWeaveSignedVp')
    const verifiedVpClaims = verifyJws(parsedVp.proof.jws, didKeyToPublicKey(holderDid))
    expect(verifiedVpClaims.challenge).toBe('vp-nonce-777')
    expect(verifiedVpClaims.domain).toBe(`${SAAS_HOST}/v/1`)

    const verification = await submitPresentationToVerifier(
      routed.request,
      vpToken,
      'vc-ld',
      reqParams.nonce,
      undefined,
      reqParams,
    )
    expect(verification.valid).toBe(true)
    expect(capturedSubmitContentType).toBe('application/x-www-form-urlencoded')

    const form = new URLSearchParams(capturedSubmitBody)
    expect(form.get('vp_token')).toBe(vpToken)
    expect(form.get('state')).toBe('sess-1')
    const submission = JSON.parse(form.get('presentation_submission') ?? '{}') as {
      definition_id: string
      descriptor_map: Array<{ id: string; format: string; path: string }>
    }
    expect(submission.definition_id).toBe('sess-1')
    expect(submission.descriptor_map).toEqual([
      { id: 'UniversityDegree', format: 'ldp_vc', path: '$.verifiableCredential[0]' },
    ])
  })
})
