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
  extractCredentialExpiryEpoch,
  extractCredentialIssuedEpoch,
  lightTheme,
} from '../credentialDisplay'
import {
  claimIncomingCredentialOffer,
  parseIncomingCredentialQr,
} from '../credentialOfferIngress'
import { shouldFetchBackendIssuers } from '../demoBackend'
import { fetchWithTimeout, isUserAbortError } from '../fetchWithTimeout'
import { buildIssuerTrustDisplay, loadBackendIssuers, shortDidFingerprint } from '../issuerTrust'
import { parseOid4VciOfferReference } from '../oid4vciOffer'
import { fetchPresentationRequestFromQr, notifyDirectPostDeclined, submitPresentationToVerifier } from '../presentationClient'
import {
  analyzeVerifierIdentity,
  extractClaimNameFromJsonPath,
  isClaimRequested,
  normalizePresentationRequest,
} from '../presentationRequestQr'
import { explainPublicVerificationUrlMisscan } from '../publicVerificationUrl'
import { classifyIncomingPayload, isSupportedDeepLinkUrl, unwrapDeepLinkPayload } from '../qrRouter'
import { explainOfferScanFailure } from '../qrScanFeedback'
import { networkErrorHint } from '../resolveIssuerUrl'
import {
  addCredential,
  loadAcceptedIssuers,
  loadCredentials,
  resetWallet,
  type StoredCredential,
} from '../storage'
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

describe('v7 UX polish: expired VP errors, raw JS errors, JWE claims, did:web dedup & vc+jwt validUntil', () => {
  const originalFetch = global.fetch

  afterEach(() => {
    global.fetch = originalFetch
  })

  it('classifies expired/used OpenID4VP verification requests before credential-expired fallback', () => {
    const expiredVp = mapUserFriendlyError(new Error('This verification request has expired.'))
    expect(expiredVp.title).toBe('Verification link expired')
    expect(expiredVp.message).toMatch(/verification request has expired/i)
    expect(expiredVp.nextStep).toMatch(/fresh QR code/i)

    const expiredVp410 = mapUserFriendlyError(new Error('This verification request has expired. (HTTP 410)'))
    expect(expiredVp410.title).toBe('Verification link expired')

    expect(mapUserFriendlyError('Your session has expired').title).toBe('Verification link expired')
    expect(mapUserFriendlyError('This request has already been used').title).toBe('Verification link expired')
    expect(mapUserFriendlyError('This offer has expired').title).toBe('Link expired')
    expect(mapUserFriendlyError('Already been used').title).toBe('Link expired')

    // Credential expiration must still map cleanly to Credential expired.
    expect(mapUserFriendlyError('This credential has expired').title).toBe('Credential expired')
  })

  it('preserves HTTP 410 status in presentationClient and sends best-effort direct_post decline', async () => {
    global.fetch = jest.fn(async () =>
      jsonResponse({ error_description: 'This verification request has expired.' }, 410),
    ) as typeof fetch

    await expect(
      fetchPresentationRequestFromQr({
        v: 1,
        type: 'trustweave-presentation-request',
        verifierUrl: 'https://verifier.example.com',
        requestEndpoint: '/oid4vp/request/sess-1',
      }),
    ).rejects.toThrow('This verification request has expired. (HTTP 410)')

    const declineSpy = jest.fn(async (_url: RequestInfo | URL, _init?: RequestInit) =>
      jsonResponse({ status: 'declined' }, 200),
    )
    global.fetch = declineSpy as unknown as typeof fetch
    await notifyDirectPostDeclined('https://verifier.example.com/oid4vp/response/sess-1', 'state-42')
    expect(declineSpy).toHaveBeenCalledTimes(1)
    const [url, init] = declineSpy.mock.calls[0]
    expect(url).toBe('https://verifier.example.com/oid4vp/response/sess-1')
    expect(init?.method).toBe('POST')
    expect(init?.body).toBe('error=access_denied&state=state-42')

    // Swallows network failures without throwing
    global.fetch = jest.fn(async () => {
      throw new Error('Network request failed')
    }) as typeof fetch
    await expect(
      notifyDirectPostDeclined('https://verifier.example.com/oid4vp/response/sess-1', 'state-42'),
    ).resolves.toBeUndefined()
  })

  it('maps raw JS engine exceptions to calm copy and keeps details in technicalDetail only', () => {
    const syn = mapUserFriendlyError(new SyntaxError('Unexpected token < in JSON at position 0'))
    expect(syn.message).not.toContain('Unexpected token')
    expect(syn.technicalDetail).toContain('SyntaxError')
    expect(syn.technicalDetail).toContain('Unexpected token')

    const typeErr = mapUserFriendlyError(new TypeError("Cannot read properties of undefined (reading 'foo')"))
    expect(typeErr.message).not.toContain('Cannot read properties')
    expect(typeErr.technicalDetail).toContain('TypeError')

    const refErr = mapUserFriendlyError('ReferenceError: foo is not defined')
    expect(refErr.message).not.toContain('ReferenceError')
    expect(refErr.technicalDetail).toBe('ReferenceError: foo is not defined')

    const rangeErr = mapUserFriendlyError(new RangeError('Invalid array length'))
    expect(rangeErr.message).not.toContain('Invalid array length')
    expect(rangeErr.technicalDetail).toContain('RangeError')
  })

  it('detects JWE encrypted claim objects and 5-part compact JWE strings', () => {
    const jweHeader = Buffer.from(JSON.stringify({ alg: 'dir', enc: 'A256GCM' })).toString('base64url')
    const compactJwe = `${jweHeader}..iv1234567890.ciphertext999.tag999`
    const vcLd = {
      '@context': ['https://www.w3.org/ns/credentials/v2'],
      type: ['VerifiableCredential', 'HealthRecord'],
      issuer: 'did:web:clinic.example.org',
      credentialSubject: {
        id: 'did:key:z6MkHolder',
        firstName: 'Elena',
        lastName: 'Rostova',
        medicalNotes: {
          protected: jweHeader,
          iv: 'iv1234567890',
          ciphertext: 'ciphertext999',
          tag: 'tag999',
        },
        taxIdentifier: compactJwe,
      },
    }
    const cred: StoredCredential = {
      id: 'cred-jwe',
      format: 'vc-ld',
      credential: JSON.stringify(vcLd),
      receivedAt: '2026-01-11T00:00:00Z',
      issuerDid: 'did:web:clinic.example.org',
      trustSource: 'confirmed',
      type: ['VerifiableCredential', 'HealthRecord'],
      subjectDid: 'did:key:z6MkHolder',
      preview: { title: 'HealthRecord', subtitle: 'Elena Rostova' },
      selectivelyDisclosable: [],
    }

    const rows = extractClaimsForDisplay(cred)
    expect(rows.find((r) => r.key === 'medicalNotes')).toEqual({
      key: 'medicalNotes',
      label: 'Medical Notes',
      value: 'Protected (encrypted)',
      depth: 0,
      shareable: false,
    })
    expect(rows.find((r) => r.key === 'taxIdentifier')).toEqual({
      key: 'taxIdentifier',
      label: 'Tax Identifier',
      value: 'Protected (encrypted)',
      depth: 0,
      shareable: false,
    })
    // Ensure raw JWE child keys were not flattened out.
    expect(rows.some((r) => r.key.includes('ciphertext') || r.key.includes('protected'))).toBe(false)

    // firstName + lastName and DID-string guard in extractSubjectSubtitle
    expect(extractSubjectSubtitle({ firstName: 'Elena', lastName: 'Rostova' })).toBe('Elena Rostova')
    expect(extractSubjectSubtitle({ name: 'did:key:z6MkHolder', firstName: 'Sam', lastName: 'Ng' })).toBe('Sam Ng')
    expect(extractSubjectSubtitle({ name: 'did:web:example.com' }, 'did:key:z6MkFallback')).toBeUndefined()
  })

  it('deduplicates did:web hostname in IssuerTrustSheet display and counts +N more details', () => {
    const claims = Array.from({ length: 9 }, (_, i) => ({
      key: `field${i}`,
      label: `Field ${i}`,
      value: `Value ${i}`,
    }))

    const noName = buildIssuerTrustDisplay({
      issuerDid: 'did:web:issuer.example.com:i:1',
      claimsPreview: claims,
    })
    expect(noName.heading).toBe('issuer.example.com')
    expect(noName.originSubtitle).toBeUndefined()
    expect(noName.showFingerprintRow).toBe(false)
    expect(noName.previewRows).toHaveLength(6)
    expect(noName.remainingClaimsCount).toBe(3)

    const withName = buildIssuerTrustDisplay({
      issuerDid: 'did:web:issuer.example.com:i:1',
      issuerName: 'Acme University',
      issuerOrigin: 'issuer.example.com',
      claimsPreview: claims,
    })
    expect(withName.heading).toBe('Acme University')
    expect(withName.originSubtitle).toBe('issuer.example.com')
    expect(withName.showFingerprintRow).toBe(false)

    const didKey = buildIssuerTrustDisplay({
      issuerDid: 'did:key:z6MkpTHR8VNsBxYAAWHut2Geadd9jSwuBV8xRoAnwWsdvktH',
      issuerName: 'Key Issuer',
    })
    expect(didKey.showFingerprintRow).toBe(true)
  })

  it('extracts vc.validUntil and vc.expirationDate fallback expiry for vc+jwt credentials', () => {
    const kp = generateEd25519KeyPair()
    const issDid = publicKeyToDidKey(kp.publicKey)
    const kid = `${issDid}#${issDid.slice('did:key:'.length)}`

    const jwtValidUntil = signJws(
      {
        iss: issDid,
        sub: 'did:key:z6MkHolder',
        vc: {
          type: ['VerifiableCredential', 'EmploymentCredential'],
          validUntil: '2029-06-30T12:00:00Z',
          credentialSubject: { name: 'Alex' },
        },
      },
      kp.privateKey,
      kid,
      'JWT',
    )
    expect(extractCredentialExpiryEpoch({ format: 'vc+jwt', credential: jwtValidUntil })).toBe(
      Math.floor(Date.parse('2029-06-30T12:00:00Z') / 1000),
    )

    const jwtExpirationDate = signJws(
      {
        iss: issDid,
        sub: 'did:key:z6MkHolder',
        vc: {
          type: ['VerifiableCredential', 'EmploymentCredential'],
          expirationDate: '2030-01-01T00:00:00Z',
          credentialSubject: { name: 'Alex' },
        },
      },
      kp.privateKey,
      kid,
      'JWT',
    )
    expect(extractCredentialExpiryEpoch({ format: 'vc+jwt', credential: jwtExpirationDate })).toBe(
      Math.floor(Date.parse('2030-01-01T00:00:00Z') / 1000),
    )
  })

  it('aligns OS deep-link pre-filter and offer scan feedback with public verification URLs', () => {
    expect(isSupportedDeepLinkUrl('trustweavewallet://open?url=https%3A%2F%2Fexample.com%2Fclaim%2F1')).toBe(true)
    expect(isSupportedDeepLinkUrl('TRUSTWEAVEWALLET://scan?data=abc')).toBe(true)
    expect(isSupportedDeepLinkUrl('OPENID4VP://authorize?request_uri=https%3A%2F%2Fexample.com%2Freq')).toBe(true)
    expect(isSupportedDeepLinkUrl('OPENID-CREDENTIAL-OFFER://?credential_offer_uri=https%3A%2F%2Fexample.com%2Fo')).toBe(true)
    expect(isSupportedDeepLinkUrl('https://portal.example.com/verify/abc-123')).toBe(true)
    expect(isSupportedDeepLinkUrl('https://portal.example.com/open?url=https%3A%2F%2Fexample.com')).toBe(true)
    expect(isSupportedDeepLinkUrl('https://example.com/unrelated')).toBe(false)

    expect(unwrapDeepLinkPayload('TRUSTWEAVEWALLET://open?url=https%3A%2F%2Fexample.com%2Fclaim%2F1')).toBe(
      'https://example.com/claim/1',
    )

    expect(explainOfferScanFailure('https://app.example.com/verify/cred-123')).toBe(
      explainPublicVerificationUrlMisscan(),
    )
  })
})

describe('v8 UX & a11y remediation: consent integrity, timeouts, HTTP statuses, SecureStore migration & contrast', () => {
  const originalFetch = global.fetch

  beforeEach(() => {
    mockSecureStoreMap.clear()
    mockAsyncStoreMap.clear()
  })

  afterEach(() => {
    global.fetch = originalFetch
  })

  it('extracts requested claim fields from OpenID4VP presentation_definition and matches claims', () => {
    expect(extractClaimNameFromJsonPath('$.credentialSubject.role')).toBe('role')
    expect(extractClaimNameFromJsonPath('$.vc.credentialSubject.given_name')).toBe('given_name')
    expect(extractClaimNameFromJsonPath('$.role')).toBe('role')
    expect(extractClaimNameFromJsonPath('$.credentialSubject.address.city')).toBe('address.city')
    expect(extractClaimNameFromJsonPath('$.type[*]')).toBeNull()
    expect(extractClaimNameFromJsonPath('$.vct')).toBeNull()
    expect(extractClaimNameFromJsonPath('$.credentialSubject.id')).toBeNull()

    const normalized = normalizePresentationRequest({
      client_id: 'https://verifier.example.com',
      response_mode: 'direct_post',
      response_uri: 'https://verifier.example.com/oid4vp/response/1',
      nonce: 'n-123',
      presentation_definition: {
        id: 'pd-1',
        input_descriptors: [
          {
            id: 'emp',
            constraints: {
              fields: [
                { path: ['$.type[*]'], filter: { const: 'EmploymentCredential' } },
                { path: ['$.credentialSubject.role'] },
                { path: ['$.department'] },
                { path: ['$.credentialSubject.nickname'], optional: true },
              ],
            },
          },
        ],
      },
    })

    expect(normalized.acceptedTypes).toEqual(['EmploymentCredential'])
    expect(normalized.requestedFields).toEqual(['role', 'department'])
    expect(isClaimRequested('role', normalized.requestedFields)).toBe(true)
    expect(isClaimRequested('department', normalized.requestedFields)).toBe(true)
    expect(isClaimRequested('nickname', normalized.requestedFields)).toBe(false)
    expect(isClaimRequested('city', ['address.city'])).toBe(true)
    expect(isClaimRequested('address', ['address.city'])).toBe(true)
  })

  it('detects response_uri vs client_id host mismatch, self-asserted did:key verifiers, and HTTP transport', () => {
    const mismatch = analyzeVerifierIdentity(
      { v: 1, type: 'trustweave-presentation-request', verifierUrl: 'https://evil.example.org' },
      {
        verifier: 'https://bank.example.com',
        audience: 'https://bank.example.com',
        nonce: 'n1',
        acceptedTypes: [],
        responseUri: 'https://evil.example.org/oid4vp/response/1',
      },
    )
    expect(mismatch.hostMismatch).toBe(true)
    expect(mismatch.clientIdHost).toBe('bank.example.com')
    expect(mismatch.destinationHost).toBe('evil.example.org')
    expect(mismatch.isSelfAsserted).toBe(false)
    expect(mismatch.isInsecureTransport).toBe(false)

    const selfAsserted = analyzeVerifierIdentity(
      { v: 1, type: 'trustweave-presentation-request', verifierUrl: 'http://localhost:3000' },
      {
        verifier: 'did:key:z6MkpTHR8VNsBxYAAWHut2Geadd9jSwuBV8xRoAnwWsdvktH',
        audience: 'did:key:z6MkpTHR8VNsBxYAAWHut2Geadd9jSwuBV8xRoAnwWsdvktH',
        nonce: 'n2',
        acceptedTypes: [],
        responseUri: 'http://localhost:3000/oid4vp/response/2',
      },
    )
    expect(selfAsserted.hostMismatch).toBe(false)
    expect(selfAsserted.isSelfAsserted).toBe(true)
    expect(selfAsserted.isInsecureTransport).toBe(true)
  })

  it('aborts hung requests with fetchWithTimeout and distinguishes user cancel from timeout', async () => {
    global.fetch = jest.fn(
      (_input: RequestInfo | URL, init?: RequestInit) =>
        new Promise<Response>((_resolve, reject) => {
          init?.signal?.addEventListener('abort', () => reject(new Error('Aborted')))
        }),
    ) as typeof fetch

    await expect(fetchWithTimeout('https://slow.example.com', {}, 25)).rejects.toThrow(/timed out/i)

    const controller = new AbortController()
    const promise = fetchWithTimeout('https://slow.example.com', { signal: controller.signal }, 5000)
    controller.abort()
    try {
      await promise
      throw new Error('Expected abort')
    } catch (e) {
      expect(isUserAbortError(e)).toBe(true)
    }
  })

  it('preserves HTTP 401/404/429/500 status codes and maps Session/Request expired & TLS errors cleanly', async () => {
    for (const status of [401, 404, 429, 500]) {
      global.fetch = jest.fn(async () =>
        jsonResponse({ error_description: 'Server rejected request' }, status),
      ) as typeof fetch
      await expect(
        submitPresentationToVerifier(
          {
            v: 1,
            type: 'trustweave-presentation-request',
            verifierUrl: 'https://verifier.example.com',
            verifyEndpoint: '/oid4vp/response/1',
          },
          'vp-token',
          'vc+jwt',
          'nonce-1',
          undefined,
          {
            verifier: 'https://verifier.example.com',
            audience: 'https://verifier.example.com',
            nonce: 'nonce-1',
            acceptedTypes: [],
            responseMode: 'direct_post',
            responseUri: 'https://verifier.example.com/oid4vp/response/1',
          },
        ),
      ).rejects.toThrow(`(HTTP ${status})`)
    }

    expect(mapUserFriendlyError('Session expired').title).toBe('Verification link expired')
    expect(mapUserFriendlyError('Request expired').title).toBe('Verification link expired')
    expect(mapUserFriendlyError('ERR_CERT_AUTHORITY_INVALID').title).toBe('Secure connection failed')
    expect(mapUserFriendlyError('javax.net.ssl.SSLHandshakeException').title).toBe('Secure connection failed')
  })

  it('migrates credential index and accepted issuers from SecureStore to AsyncStorage and orders newest-first', async () => {
    const legacyIndex = [
      {
        id: 'old-1',
        format: 'vc+jwt' as const,
        receivedAt: '2026-01-01T00:00:00Z',
        issuerDid: 'did:web:legacy.example.com',
        type: ['VerifiableCredential', 'LegacyBadge'],
        subjectDid: 'did:key:z6MkHolder',
        preview: { title: 'Legacy Badge' },
        selectivelyDisclosable: [],
      },
    ]
    mockSecureStoreMap.set('trustweave-wallet-credential-index', JSON.stringify(legacyIndex))
    mockSecureStoreMap.set('trustweave-wallet-cred-old-1', 'eyJ.eyJ.sig')
    mockSecureStoreMap.set(
      'trustweave-wallet-accepted-issuers',
      JSON.stringify(['did:web:legacy.example.com']),
    )

    const loadedIssuers = await loadAcceptedIssuers()
    expect(loadedIssuers).toEqual(['did:web:legacy.example.com'])
    expect(mockAsyncStoreMap.has('trustweave-wallet-accepted-issuers')).toBe(true)
    expect(mockSecureStoreMap.has('trustweave-wallet-accepted-issuers')).toBe(false)

    const loadedBefore = await loadCredentials()
    expect(loadedBefore.map((c) => c.id)).toEqual(['old-1'])
    expect(mockAsyncStoreMap.has('trustweave-wallet-credential-index')).toBe(true)
    expect(mockSecureStoreMap.has('trustweave-wallet-credential-index')).toBe(false)

    const newer: StoredCredential = {
      id: 'new-2',
      format: 'vc+jwt',
      credential: 'eyJ.eyJ2.sig2',
      receivedAt: '2026-02-01T00:00:00Z',
      issuerDid: 'did:web:new.example.com',
      type: ['VerifiableCredential', 'NewBadge'],
      subjectDid: 'did:key:z6MkHolder',
      preview: { title: 'New Badge' },
      selectivelyDisclosable: [],
    }
    await addCredential(newer)
    const loadedAfter = await loadCredentials()
    expect(loadedAfter.map((c) => c.id)).toEqual(['new-2', 'old-1'])
    expect(mockSecureStoreMap.has('trustweave-wallet-credential-index')).toBe(false)

    await resetWallet()
    expect(mockAsyncStoreMap.has('trustweave-wallet-credential-index')).toBe(false)
    expect(mockAsyncStoreMap.has('trustweave-wallet-accepted-issuers')).toBe(false)
  })

  it('uses WCAG AA lightTheme.danger (#B91C1C)', () => {
    expect(lightTheme.danger).toBe('#B91C1C')
  })
})
