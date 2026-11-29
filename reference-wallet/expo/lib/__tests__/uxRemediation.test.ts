/**
 * Targeted unit tests for Expo Mobile Reference Wallet UX remediation (P0 / P1 / P2):
 *  - Centralized plain-English error mapper (`lib/userFriendlyErrors.ts`)
 *  - OpenID4VCI by-reference `credential_offer_uri` parsing & redemption + raw VC-LD/VC-JWT QR recognition
 *  - `did:web` readable domain fingerprint & `loadBackendIssuers` blank/timeout fail-closed behavior
 *  - `networkErrorHint` dev LAN IP redaction outside developer mode & `shouldFetchBackendIssuers` origin gating
 *  - `vc-ld` claim preview formatting (`Yes`/`No`, ISO dates), PascalCase title humanization,
 *    expanded subtitle extraction keys, issued/expiry dates, and issuerName/issuerOrigin propagation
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

import { generateEd25519KeyPair, publicKeyToDidKey, signJws } from '../crypto'
import {
  extractClaimsForDisplay,
  extractSubjectSubtitle,
  formatClaimValue,
  humanizeCredentialTitle,
} from '../credentialClaims'
import {
  credentialAccent,
  credentialSummary,
  extractCredentialIssuedEpoch,
} from '../credentialDisplay'
import {
  claimIncomingCredentialOffer,
  parseIncomingCredentialQr,
} from '../credentialOfferIngress'
import { shouldFetchBackendIssuers } from '../demoBackend'
import { loadBackendIssuers, shortDidFingerprint } from '../issuerTrust'
import { parseOid4VciOfferReference } from '../oid4vciOffer'
import { explainPublicVerificationUrlMisscan } from '../publicVerificationUrl'
import { classifyIncomingPayload } from '../qrRouter'
import { networkErrorHint } from '../resolveIssuerUrl'
import type { StoredCredential } from '../storage'
import { mapUserFriendlyError } from '../userFriendlyErrors'

function jsonResponse(body: unknown, status = 200): Response {
  return {
    ok: status >= 200 && status < 300,
    status,
    json: async () => body,
  } as unknown as Response
}

describe('userFriendlyErrors', () => {
  it('maps HTTP status codes into calm guidance while preserving technicalDetail', () => {
    expect(mapUserFriendlyError('Issuer HTTP 401').title).toBe('Authorization required')
    expect(mapUserFriendlyError('Verifier request HTTP 403').title).toBe('Authorization required')
    expect(mapUserFriendlyError('Issuer HTTP 404').title).toBe('Link not found')
    expect(mapUserFriendlyError('Issuer HTTP 410').title).toBe('Invitation no longer available')
    const serverErr = mapUserFriendlyError(new Error('Credential issuance failed (HTTP 503)'))
    expect(serverErr.title).toBe('Service temporarily unavailable')
    expect(serverErr.technicalDetail).toBe('Credential issuance failed (HTTP 503)')
  })

  it('maps OpenID4VCI / OAuth error codes into plain English', () => {
    expect(mapUserFriendlyError('invalid_grant: code already redeemed').title).toBe(
      'Invitation already used or expired',
    )
    expect(mapUserFriendlyError('invalid_proof').title).toBe('Could not verify wallet proof')
    expect(mapUserFriendlyError('invalid_credential_request').title).toBe('Credential request rejected')
    expect(mapUserFriendlyError('unsupported_credential_type').title).toBe('Unsupported credential type')
  })

  it('maps network timeouts and crypto/binding errors cleanly', () => {
    expect(mapUserFriendlyError(new Error('Network request failed')).title).toBe('Connection problem')
    expect(mapUserFriendlyError(new Error('AbortError: request timed out')).title).toBe('Connection problem')
    expect(mapUserFriendlyError(new Error('Invalid JWS signature')).title).toBe('Security check failed')
    expect(
      mapUserFriendlyError(new Error('This credential was issued to a different wallet identity.')).title,
    ).toBe('Issued to a different wallet')
  })
})

describe('issuerTrust did:web fingerprint & backend timeout / leak guards', () => {
  it('formats did:web using its readable domain instead of popping only the last slug', () => {
    expect(shortDidFingerprint('did:web:d1ed4xpcyzesiv.cloudfront.net:i:1')).toBe(
      'd1ed4xpcyzesiv.cloudfront.net',
    )
    expect(shortDidFingerprint('did:web:issuer.example.com%3A8443:orgs:acme')).toBe(
      'issuer.example.com:8443',
    )
    expect(shortDidFingerprint('did:key:z6MkpTHR8VNsBxYAAWHut2Geadd9jSwuBV8xRoAnwWsdvktH')).toBe(
      'z6MkpT…vktH',
    )
  })

  it('returns [] immediately on blank baseUrl and aborts slow backend requests', async () => {
    const fetchSpy = jest.fn()
    expect(await loadBackendIssuers('', fetchSpy as unknown as typeof fetch)).toEqual([])
    expect(fetchSpy).not.toHaveBeenCalled()

    const slowFetch = jest.fn(
      (_url: RequestInfo | URL, init?: RequestInit) =>
        new Promise<Response>((_resolve, reject) => {
          init?.signal?.addEventListener('abort', () => reject(new Error('AbortError')))
        }),
    )
    const result = await loadBackendIssuers(
      'http://192.168.1.252:3000',
      slowFetch as unknown as typeof fetch,
      30,
    )
    expect(result).toEqual([])
    expect(slowFetch).toHaveBeenCalledTimes(1)
  })

  it('skips backend issuer fetch for external SaaS origins and hides LAN IP outside developer mode', () => {
    expect(shouldFetchBackendIssuers('https://d1ed4xpcyzesiv.cloudfront.net/i/1', '')).toBe(false)
    expect(
      shouldFetchBackendIssuers(
        'https://d1ed4xpcyzesiv.cloudfront.net/i/1',
        'http://192.168.1.252:3000',
      ),
    ).toBe(false)
    expect(
      shouldFetchBackendIssuers('http://localhost:3000/offer', 'http://192.168.1.252:3000'),
    ).toBe(true)

    const userHint = networkErrorHint(
      'https://d1ed4xpcyzesiv.cloudfront.net/i/1',
      'http://192.168.1.252:3000',
      false,
    )
    expect(userHint).not.toContain('192.168.1.252')
    expect(userHint).toContain('d1ed4xpcyzesiv.cloudfront.net')

    const devHint = networkErrorHint(
      'http://localhost:3000',
      'http://192.168.1.252:3000',
      true,
    )
    expect(devHint).toContain('192.168.1.252')
  })
})

describe('credential_offer_uri & raw VC-LD / VC-JWT QR coverage', () => {
  const originalFetch = global.fetch

  afterEach(() => {
    global.fetch = originalFetch
  })

  it('parses and redeems by-reference OpenID4VCI credential_offer_uri offers with metadata issuerName & issuerOrigin', async () => {
    const uri =
      'openid-credential-offer://?credential_offer_uri=' +
      encodeURIComponent('https://issuer.example.com/offers/abc-123')

    expect(parseOid4VciOfferReference(uri)).toEqual({
      offerUri: 'https://issuer.example.com/offers/abc-123',
    })

    const routed = classifyIncomingPayload(uri)
    expect(routed.kind).toBe('offer')
    if (routed.kind !== 'offer') return
    expect(routed.offer).toEqual({
      protocol: 'oid4vci-offer-uri',
      offerUri: 'https://issuer.example.com/offers/abc-123',
    })

    const holderKp = generateEd25519KeyPair()
    const holderDid = publicKeyToDidKey(holderKp.publicKey)
    const issuerDid = 'did:web:issuer.example.com:i:1'

    global.fetch = jest.fn(async (input: RequestInfo | URL) => {
      const url = String(input)
      if (url === 'https://issuer.example.com/offers/abc-123') {
        return jsonResponse({
          credential_issuer: 'https://issuer.example.com/i/1',
          credential_configuration_ids: ['EmploymentCredential'],
          grants: {
            'urn:ietf:params:oauth:grant-type:pre-authorized_code': {
              'pre-authorized_code': 'code-ref-99',
            },
          },
        })
      }
      if (url === 'https://issuer.example.com/.well-known/openid-credential-issuer/i/1') {
        return jsonResponse({
          credential_issuer: 'https://issuer.example.com/i/1',
          credential_endpoint: 'https://issuer.example.com/credential',
          display: [{ name: 'Acme Corp HR' }],
        })
      }
      if (url === 'https://issuer.example.com/.well-known/oauth-authorization-server/i/1') {
        return jsonResponse({
          token_endpoint: 'https://issuer.example.com/oauth/token',
        })
      }
      if (url === 'https://issuer.example.com/oauth/token') {
        return jsonResponse({ access_token: 'tok-1', c_nonce: 'nonce-1' })
      }
      if (url === 'https://issuer.example.com/credential') {
        return jsonResponse({
          credential: {
            '@context': ['https://www.w3.org/ns/credentials/v2'],
            type: ['VerifiableCredential', 'EmploymentCredential'],
            issuer: issuerDid,
            validFrom: '2026-01-15T00:00:00Z',
            credentialSubject: {
              id: holderDid,
              employeeName: 'Jordan Lee',
              active: true,
              hireDate: '2025-06-01',
            },
          },
        })
      }
      throw new Error(`Unexpected fetch: ${url}`)
    }) as typeof fetch

    const claim = await claimIncomingCredentialOffer(
      routed.offer,
      holderDid,
      undefined,
      async (nonce, aud) =>
        signJws(
          { iss: holderDid, aud, nonce, iat: Math.floor(Date.now() / 1000) },
          holderKp.privateKey,
          `${holderDid}#${holderDid.slice('did:key:'.length)}`,
          'openid4vci-proof+jwt',
        ),
    )

    expect(claim.format).toBe('vc-ld')
    expect(claim.issuer).toBe(issuerDid)
    expect(claim.issuerName).toBe('Acme Corp HR')
    expect(claim.issuerOrigin).toBe('issuer.example.com')
    expect(claim.preview).toEqual({
      title: 'Employment Credential',
      subtitle: 'Jordan Lee',
    })
  })

  it('recognizes raw VC-LD JSON and VC-JWT QR payloads for fail-closed import', () => {
    const rawVcLd = JSON.stringify({
      '@context': ['https://www.w3.org/ns/credentials/v2'],
      type: ['VerifiableCredential', 'MembershipCard'],
      issuer: { id: 'did:web:club.example.org', name: 'Alpine Club' },
      credentialSubject: { id: 'did:key:z6MkHolder', givenName: 'Maya', familyName: 'Patel' },
    })
    const parsedLd = parseIncomingCredentialQr(rawVcLd)
    expect(parsedLd?.protocol).toBe('direct-credential')
    expect(classifyIncomingPayload(rawVcLd).kind).toBe('offer')

    const kp = generateEd25519KeyPair()
    const issDid = publicKeyToDidKey(kp.publicKey)
    const rawJwt = signJws(
      {
        iss: issDid,
        sub: 'did:key:z6MkHolder',
        vc: {
          type: ['VerifiableCredential', 'StudentId'],
          credentialSubject: { studentName: 'Sam Kim' },
        },
      },
      kp.privateKey,
      `${issDid}#${issDid.slice('did:key:'.length)}`,
      'JWT',
    )
    expect(parseIncomingCredentialQr(rawJwt)?.protocol).toBe('direct-credential')
  })
})

describe('vc-ld claim preview, title humanization, subtitle keys, dates & contrast', () => {
  it('humanizes PascalCase titles while preserving already-spaced display titles', () => {
    expect(humanizeCredentialTitle('EmploymentCredential')).toBe('Employment Credential')
    expect(humanizeCredentialTitle('FAAAirspaceAuthorization')).toBe('FAA Airspace Authorization')
    expect(humanizeCredentialTitle('employee_badge')).toBe('Employee Badge')
    expect(humanizeCredentialTitle('University Degree')).toBe('University Degree')
  })

  it('extracts expanded subject subtitle keys including givenName + familyName', () => {
    expect(extractSubjectSubtitle({ employeeName: 'Alex Rivera' })).toBe('Alex Rivera')
    expect(extractSubjectSubtitle({ recipientName: 'Taylor Chen' })).toBe('Taylor Chen')
    expect(extractSubjectSubtitle({ studentName: 'Morgan Blake' })).toBe('Morgan Blake')
    expect(extractSubjectSubtitle({ holderName: 'Casey Diaz' })).toBe('Casey Diaz')
    expect(extractSubjectSubtitle({ givenName: 'Ada', familyName: 'Lovelace' })).toBe('Ada Lovelace')
  })

  it('formats booleans as Yes/No, ISO dates cleanly, and renders vc-ld claims & issued date', () => {
    expect(formatClaimValue(true)).toBe('Yes')
    expect(formatClaimValue(false)).toBe('No')
    expect(formatClaimValue('2026-05-15')).toMatch(/2026/)
    expect(formatClaimValue('2026-05-15T14:30:00Z')).toMatch(/2026/)

    const vcLd = {
      '@context': ['https://www.w3.org/ns/credentials/v2'],
      type: ['VerifiableCredential', 'EmploymentCredential'],
      issuer: { id: 'did:web:acme.example.com', name: 'Acme Corp' },
      validFrom: '2026-01-10T00:00:00Z',
      validUntil: '2028-01-10T00:00:00Z',
      credentialSubject: {
        id: 'did:key:z6MkHolder',
        employeeName: 'Jordan Lee',
        fullTime: true,
        contractor: false,
      },
    }
    const cred: StoredCredential = {
      id: 'cred-1',
      format: 'vc-ld',
      credential: JSON.stringify(vcLd),
      receivedAt: '2026-01-11T00:00:00Z',
      issuerDid: 'did:web:acme.example.com',
      issuerName: 'Acme Corp',
      trustSource: 'confirmed',
      type: ['VerifiableCredential', 'EmploymentCredential'],
      subjectDid: 'did:key:z6MkHolder',
      preview: { title: 'EmploymentCredential', subtitle: 'Jordan Lee' },
      selectivelyDisclosable: [],
    }

    const summary = credentialSummary(cred)
    expect(summary.title).toBe('Employment Credential')
    expect(extractCredentialIssuedEpoch(cred)).toBe(Math.floor(Date.parse('2026-01-10T00:00:00Z') / 1000))

    const rows = extractClaimsForDisplay(cred)
    expect(rows).toEqual([
      { key: 'employeeName', label: 'Employee Name', value: 'Jordan Lee', depth: 0, shareable: false },
      { key: 'fullTime', label: 'Full Time', value: 'Yes', depth: 0, shareable: false },
      { key: 'contractor', label: 'Contractor', value: 'No', depth: 0, shareable: false },
    ])
  })

  it('uses darkened WCAG AA teal accent (#0f766e) and updated public verification copy', () => {
    const accents = new Set(
      ['a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j', 'k', 'l'].map((s) => credentialAccent(s)),
    )
    expect(accents.has('#0d9488')).toBe(false)
    expect(accents.has('#0f766e')).toBe(true)

    const copy = explainPublicVerificationUrlMisscan()
    expect(copy).not.toContain('Share tab')
    expect(copy).not.toContain('/verifier')
  })
})
