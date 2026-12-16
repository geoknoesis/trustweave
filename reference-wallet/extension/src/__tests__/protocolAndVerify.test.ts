import { describe, expect, it } from 'vitest'
import {
  b64uDecodeString,
  canonicalDidKeyKid,
  didKeyToPublicKey,
  generateEd25519KeyPair,
  parseJwsHeader,
  publicKeyToDidKey,
  signJws,
  signOid4VciProofJwt,
  verifyJws,
} from '../lib/crypto'
import {
  extractCredentialSummary,
  extractDisplayClaims,
  IssuerTrustPolicy,
  UntrustedIssuerError,
  verifyImportedCredential,
} from '../lib/credentialVerify'
import { claimCredentialFromUri, classifyIncomingPayload } from '../lib/ingress'
import {
  canonicalizeJcs,
  signLeanVc2EddsaJcs,
  VC_2_0_CONTEXT,
  verifyLeanVc2EddsaJcs,
} from '../lib/leanEddsaJcsVerifier'
import {
  analyzeVerifierIdentity,
  buildPresentation,
  declinePresentation,
  evaluateShareGuard,
  extractRequestedFields,
  fetchPresentationRequest,
  normalizeVerificationChecks,
  parsePresentationRequestUri,
  submitPresentation,
} from '../lib/presentation'
import { decodeSdJwtVc, issueSdJwtVc } from '../lib/sdjwt'
import { extractCandidateUrisFromPageData } from '../lib/tabScanner'

const NOW = 1_780_000_000

describe('crypto, JCS, and fail-closed credential verification', () => {
  it('roundtrips Ed25519 did:key and OpenID4VCI proof JWT', () => {
    const kp = generateEd25519KeyPair()
    const did = publicKeyToDidKey(kp.publicKey)
    expect(did.startsWith('did:key:z')).toBe(true)
    expect(didKeyToPublicKey(did)).toEqual(kp.publicKey)

    const proof = signOid4VciProofJwt(did, kp.privateKey, 'nonce-42', 'https://issuer.example', NOW)
    const header = parseJwsHeader(proof)
    expect(header?.typ).toBe('openid4vci-proof+jwt')
    expect(header?.alg).toBe('EdDSA')
    expect(header?.kid).toBe(canonicalDidKeyKid(did))

    const payload = verifyJws(proof, kp.publicKey)
    expect(payload.iss).toBe(did)
    expect(payload.aud).toBe('https://issuer.example')
    expect(payload.nonce).toBe('nonce-42')
  })

  it('verifies and fails closed on VC 2.0 eddsa-jcs-2022, VC-JWT, and SD-JWT VC', () => {
    const issuer = generateEd25519KeyPair()
    const issuerDid = publicKeyToDidKey(issuer.publicKey)
    const issuerKid = canonicalDidKeyKid(issuerDid)
    const holder = generateEd25519KeyPair()
    const holderDid = publicKeyToDidKey(holder.publicKey)
    const policy = IssuerTrustPolicy.allowList([issuerDid])

    // 1. Canonicalization check (RFC 8785)
    expect(canonicalizeJcs({ b: 2, a: -0, c: [1, true] })).toBe('{"a":0,"b":2,"c":[1,true]}')

    // 2. VC-LD with eddsa-jcs-2022
    const unsignedVcLd = {
      '@context': [VC_2_0_CONTEXT],
      type: ['VerifiableCredential', 'EmploymentCredential'],
      issuer: issuerDid,
      validFrom: new Date((NOW + 30) * 1000).toISOString(), // within 60s skew
      validUntil: new Date((NOW + 3600) * 1000).toISOString(),
      credentialSubject: { id: holderDid, fullName: 'Ada Lovelace', role: 'Lead Architect' },
    }
    const signedVcLd = signLeanVc2EddsaJcs(unsignedVcLd, issuer.privateKey, issuerKid, {
      created: new Date(NOW * 1000).toISOString(),
    })
    const vcLdStr = JSON.stringify(signedVcLd)

    const vcLdVerified = verifyImportedCredential(vcLdStr, 'vc-ld', {
      issuerPolicy: policy,
      holderDid,
      nowEpochSeconds: NOW,
    })
    expect(vcLdVerified.signatureVerified).toBe(true)

    // Tampered VC-LD fails closed
    const tamperedVcLd = JSON.stringify({
      ...signedVcLd,
      credentialSubject: { id: holderDid, fullName: 'Eve Mallory', role: 'Admin' },
    })
    expect(() =>
      verifyImportedCredential(tamperedVcLd, 'vc-ld', {
        issuerPolicy: policy,
        holderDid,
        nowEpochSeconds: NOW,
      }),
    ).toThrow(/signature verification failed/i)

    // Future validFrom beyond 60s skew fails closed
    const futureVcLd = signLeanVc2EddsaJcs(
      { ...unsignedVcLd, validFrom: new Date((NOW + 180) * 1000).toISOString() },
      issuer.privateKey,
      issuerKid,
    )
    const futureRes = verifyLeanVc2EddsaJcs(futureVcLd, {
      issuerPolicy: policy,
      holderDid,
      nowEpochSeconds: NOW,
    })
    expect(futureRes.valid).toBe(false)
    if (!futureRes.valid) expect(futureRes.code).toBe('CREDENTIAL_NOT_YET_VALID')

    // Untrusted issuer throws UntrustedIssuerError
    expect(() =>
      verifyImportedCredential(vcLdStr, 'vc-ld', {
        issuerPolicy: IssuerTrustPolicy.NONE,
        holderDid,
        nowEpochSeconds: NOW,
      }),
    ).toThrow(UntrustedIssuerError)

    // 3. SD-JWT VC
    const sdJwt = issueSdJwtVc({
      issuerDid,
      issuerPrivateKey: issuer.privateKey,
      issuerKid,
      holderDid,
      vct: 'EmployeeBadge',
      alwaysVisible: { organization: 'TrustWeave' },
      selectivelyDisclosable: [
        { name: 'fullName', value: 'Ada Lovelace' },
        { name: 'clearance', value: 'L4' },
      ],
      now: NOW,
    })
    const sdRes = verifyImportedCredential(sdJwt, 'vc+sd-jwt', {
      issuerPolicy: policy,
      holderDid,
      nowEpochSeconds: NOW,
    })
    expect(sdRes.signatureVerified).toBe(true)

    const summary = extractCredentialSummary(sdJwt, 'vc+sd-jwt')
    expect(summary.title).toBe('Employee Badge')
    expect(summary.subtitle).toBe('Ada Lovelace')
    expect(summary.selectivelyDisclosable).toEqual(['fullName', 'clearance'])

    const rows = extractDisplayClaims(sdJwt, 'vc+sd-jwt', summary.selectivelyDisclosable)
    expect(rows.some((r) => r.claimName === 'clearance' && r.shareable)).toBe(true)

    // 4. Plain VC-JWT
    const vcJwt = signJws(
      {
        iss: issuerDid,
        sub: holderDid,
        iat: NOW,
        exp: NOW + 3600,
        vc: {
          '@context': [VC_2_0_CONTEXT],
          type: ['VerifiableCredential', 'UniversityDegree'],
          issuer: issuerDid,
          credentialSubject: { id: holderDid, degree: 'MSc Computer Science' },
        },
      },
      issuer.privateKey,
      issuerKid,
    )
    expect(
      verifyImportedCredential(vcJwt, 'vc+jwt', {
        issuerPolicy: policy,
        holderDid,
        nowEpochSeconds: NOW,
      }).signatureVerified,
    ).toBe(true)

    // Wrong holder fails closed
    const otherHolder = publicKeyToDidKey(generateEd25519KeyPair().publicKey)
    expect(() =>
      verifyImportedCredential(vcJwt, 'vc+jwt', {
        issuerPolicy: policy,
        holderDid: otherHolder,
        nowEpochSeconds: NOW,
      }),
    ).toThrow(/different wallet identity/i)
  })
})

describe('OpenID4VCI ingress & OpenID4VP presentation protocols', () => {
  it('classifies offers, hosted /claim links, openid4vp URIs, and enforces HTTPS by default', async () => {
    const offerObj = {
      credential_issuer: 'http://127.0.0.1:4000',
      credential_configuration_ids: ['EmployeeBadge'],
      grants: {
        'urn:ietf:params:oauth:grant-type:pre-authorized_code': {
          'pre-authorized_code': 'code-123',
        },
      },
    }
    const httpOfferUri = `openid-credential-offer://?credential_offer=${encodeURIComponent(JSON.stringify(offerObj))}`
    expect(classifyIncomingPayload(httpOfferUri).kind).toBe('credential-offer')
    expect(classifyIncomingPayload('https://app.trustweave.io/claim/abc-999').kind).toBe('credential-offer')
    expect(
      classifyIncomingPayload('openid4vp://?request_uri=https%3A%2F%2Fverifier.example%2Freq%2F1').kind,
    ).toBe('presentation-request')
    expect(classifyIncomingPayload('hello world').kind).toBe('unknown')

    const holder = generateEd25519KeyPair()
    // HTTP blocked when developerMode is false
    await expect(
      claimCredentialFromUri(httpOfferUri, holder, { developerMode: false }),
    ).rejects.toThrow(/Unencrypted http:\/\/ links are blocked/i)
  })

  it('redeems a hosted /claim/<code> -> OpenID4VCI offer with verified proof JWT', async () => {
    const issuer = generateEd25519KeyPair()
    const issuerDid = publicKeyToDidKey(issuer.publicKey)
    const issuerKid = canonicalDidKeyKid(issuerDid)
    const holder = generateEd25519KeyPair()
    const holderDid = publicKeyToDidKey(holder.publicKey)

    const offerObj = {
      credential_issuer: 'https://issuer.trustweave.io',
      credential_configuration_ids: ['EmployeeBadge'],
      grants: {
        'urn:ietf:params:oauth:grant-type:pre-authorized_code': {
          'pre-authorized_code': 'pre-auth-xyz',
        },
      },
    }
    const offerUri = `openid-credential-offer://?credential_offer=${encodeURIComponent(JSON.stringify(offerObj))}`
    let verifiedProofPayload: Record<string, unknown> | null = null

    const mockFetch: typeof fetch = async (input, init) => {
      const url = typeof input === 'string' ? input : input.toString()
      if (url === 'https://issuer.trustweave.io/api/public/claim/invite-1') {
        return new Response(
          JSON.stringify({
            found: true,
            alreadyClaimed: false,
            offerUri,
            issuerName: 'Acme Corp',
            credentialTypeName: 'EmployeeBadge',
          }),
          { status: 200 },
        )
      }
      if (url === 'https://issuer.trustweave.io/.well-known/openid-credential-issuer') {
        return new Response(
          JSON.stringify({
            credential_endpoint: 'https://issuer.trustweave.io/oid4vci/credential',
            display: [{ name: 'Acme Corp' }],
          }),
          { status: 200 },
        )
      }
      if (url === 'https://issuer.trustweave.io/.well-known/oauth-authorization-server') {
        return new Response(
          JSON.stringify({ token_endpoint: 'https://issuer.trustweave.io/oid4vci/token' }),
          { status: 200 },
        )
      }
      if (url === 'https://issuer.trustweave.io/oid4vci/token') {
        expect(String(init?.body)).toContain('pre-authorized_code=pre-auth-xyz')
        return new Response(JSON.stringify({ access_token: 'tok-99', c_nonce: 'cnonce-77' }), { status: 200 })
      }
      if (url === 'https://issuer.trustweave.io/oid4vci/credential') {
        const body = JSON.parse(String(init?.body)) as {
          credential_configuration_id?: string
          proof?: { jwt?: string }
        }
        expect(body.credential_configuration_id).toBe('EmployeeBadge')
        const proofJwt = body.proof?.jwt ?? ''
        const header = parseJwsHeader(proofJwt)
        expect(header?.typ).toBe('openid4vci-proof+jwt')
        verifiedProofPayload = verifyJws(proofJwt, holder.publicKey)
        expect(verifiedProofPayload.nonce).toBe('cnonce-77')
        expect(verifiedProofPayload.aud).toBe('https://issuer.trustweave.io')

        const issued = issueSdJwtVc({
          issuerDid,
          issuerPrivateKey: issuer.privateKey,
          issuerKid,
          holderDid,
          vct: 'EmployeeBadge',
          alwaysVisible: { company: 'Acme Corp' },
          selectivelyDisclosable: [
            { name: 'fullName', value: 'Grace Hopper' },
            { name: 'department', value: 'Compilers' },
          ],
          now: NOW,
        })
        return new Response(JSON.stringify({ credential: issued }), { status: 200 })
      }
      return new Response('not found', { status: 404 })
    }

    const claimed = await claimCredentialFromUri(
      'https://issuer.trustweave.io/claim/invite-1',
      holder,
      { fetchImpl: mockFetch },
    )
    expect(verifiedProofPayload).not.toBeNull()
    expect(claimed.format).toBe('vc+sd-jwt')
    expect(claimed.issuer).toBe(issuerDid)
    expect(claimed.issuerName).toBe('Acme Corp')
    expect(claimed.selectivelyDisclosable).toEqual(['fullName', 'department'])
  })

  it('handles OpenID4VP fetch, requestedFields, verifier guard, SD-JWT & VC-LD VP building, direct_post submit and decline', async () => {
    const issuer = generateEd25519KeyPair()
    const issuerDid = publicKeyToDidKey(issuer.publicKey)
    const issuerKid = canonicalDidKeyKid(issuerDid)
    const holder = generateEd25519KeyPair()
    const holderDid = publicKeyToDidKey(holder.publicKey)

    const pd = {
      id: 'pd-employee-check',
      input_descriptors: [
        {
          id: 'emp-desc',
          purpose: 'Verify your role for portal login',
          constraints: {
            fields: [
              { path: ['$.vct', '$.type'], filter: { const: 'EmployeeBadge' } },
              { path: ['$.credentialSubject.fullName', '$.fullName'] },
              { path: ['$.vc.credentialSubject.department'] },
              { path: ['$.credentialSubject.optionalNick'], optional: true },
            ],
          },
        },
      ],
    }
    const extracted = extractRequestedFields(pd)
    expect(extracted.acceptedTypes).toEqual(['EmployeeBadge'])
    expect(extracted.requestedFields).toEqual(['fullName', 'department'])
    expect(extracted.purpose).toBe('Verify your role for portal login')

    const reqUri = 'openid4vp://?request_uri=https%3A%2F%2Fverifier.acme.example%2Foid4vp%2Freq%2F1'
    expect(parsePresentationRequestUri(reqUri)?.verifierUrl).toBe('https://verifier.acme.example')

    let postedBody = ''
    let declinedBody = ''
    const mockFetch: typeof fetch = async (input, init) => {
      const url = typeof input === 'string' ? input : input.toString()
      if (url === 'https://verifier.acme.example/oid4vp/req/1') {
        return new Response(
          JSON.stringify({
            client_id: 'https://verifier.acme.example',
            response_mode: 'direct_post',
            response_uri: 'https://verifier.acme.example/oid4vp/response/1',
            nonce: 'vp-nonce-1',
            state: 'state-1',
            presentation_definition: pd,
          }),
          { status: 200 },
        )
      }
      if (url === 'https://verifier.acme.example/oid4vp/response/1') {
        const body = String(init?.body ?? '')
        if (body.includes('error=access_denied')) {
          declinedBody = body
          return new Response(JSON.stringify({ status: 'declined' }), { status: 200 })
        }
        postedBody = body
        return new Response(JSON.stringify({ status: 'accepted' }), { status: 200 })
      }
      return new Response('not found', { status: 404 })
    }

    const req = await fetchPresentationRequest(reqUri, { fetchImpl: mockFetch })
    expect(req.nonce).toBe('vp-nonce-1')
    expect(req.requestedFields).toEqual(['fullName', 'department'])

    // Same-origin tab & matching client_id passes guard
    const okIdentity = analyzeVerifierIdentity(req, 'https://verifier.acme.example')
    expect(okIdentity.hostMismatch).toBe(false)
    expect(okIdentity.tabOriginMismatch).toBe(false)
    expect(evaluateShareGuard(okIdentity, false).blocked).toBe(false)

    // Different tabOrigin is detected
    const crossTabIdentity = analyzeVerifierIdentity(req, 'https://phishing.evil.example')
    expect(crossTabIdentity.tabOriginMismatch).toBe(true)

    // Mismatched client_id vs response_uri blocks unless developerMode === true
    const spoofedReq = { ...req, responseUri: 'https://evil.attacker.example/collect' }
    const spoofedIdentity = analyzeVerifierIdentity(spoofedReq, 'https://verifier.acme.example')
    expect(spoofedIdentity.hostMismatch).toBe(true)
    expect(evaluateShareGuard(spoofedIdentity, false).blocked).toBe(true)
    expect(evaluateShareGuard(spoofedIdentity, true).blocked).toBe(false)

    // Build selective SD-JWT presentation (disclose ONLY fullName, withhold department)
    const sdJwt = issueSdJwtVc({
      issuerDid,
      issuerPrivateKey: issuer.privateKey,
      issuerKid,
      holderDid,
      vct: 'EmployeeBadge',
      alwaysVisible: {},
      selectivelyDisclosable: [
        { name: 'fullName', value: 'Grace Hopper' },
        { name: 'department', value: 'Compilers' },
      ],
      now: NOW,
    })
    const vp = buildPresentation(
      { format: 'vc+sd-jwt', credential: sdJwt, subjectDid: holderDid },
      holder,
      req,
      ['fullName'],
      NOW,
    )
    const decodedVp = decodeSdJwtVc(vp)
    expect(decodedVp.disclosures.map((d) => d.name)).toEqual(['fullName'])
    expect(decodedVp.kbJwt).toBeDefined()
    const kbPayload = verifyJws(decodedVp.kbJwt!, holder.publicKey)
    expect(kbPayload.nonce).toBe('vp-nonce-1')
    expect(kbPayload.aud).toBe('https://verifier.acme.example')
    expect(typeof kbPayload.sd_hash).toBe('string')

    // Build VC-LD VP with TrustWeaveSignedVp proof
    const vcLd = JSON.stringify(
      signLeanVc2EddsaJcs(
        {
          '@context': [VC_2_0_CONTEXT],
          type: ['VerifiableCredential', 'EmployeeBadge'],
          issuer: issuerDid,
          credentialSubject: { id: holderDid, fullName: 'Grace Hopper' },
        },
        issuer.privateKey,
        issuerKid,
      ),
    )
    const vpLdStr = buildPresentation(
      { format: 'vc-ld', credential: vcLd, subjectDid: holderDid },
      holder,
      req,
      [],
      NOW,
    )
    const vpLdObj = JSON.parse(vpLdStr) as { proof: { type: string; jws: string } }
    expect(vpLdObj.proof.type).toBe('TrustWeaveSignedVp')
    const vpLdProofPayload = verifyJws(vpLdObj.proof.jws, holder.publicKey)
    expect(vpLdProofPayload.nonce).toBe('vp-nonce-1')
    expect(vpLdProofPayload.challenge).toBe('vp-nonce-1')

    // Submit direct_post
    const submitRes = await submitPresentation(req, vp, 'vc+sd-jwt', { fetchImpl: mockFetch })
    expect(submitRes.valid).toBe(true)
    const params = new URLSearchParams(postedBody)
    expect(params.get('vp_token')).toBe(vp)
    expect(params.get('state')).toBe('state-1')
    const submission = JSON.parse(params.get('presentation_submission') ?? '{}') as {
      definition_id: string
      descriptor_map: Array<{ id: string; format: string }>
    }
    expect(submission.definition_id).toBe('pd-employee-check')
    expect(submission.descriptor_map[0]?.format).toBe('vc+sd-jwt')

    // Decline direct_post
    await declinePresentation(req, { fetchImpl: mockFetch })
    expect(declinedBody).toBe('error=access_denied&state=state-1')

    // Verify helper decode
    expect(JSON.parse(b64uDecodeString(decodedVp.kbJwt!.split('.')[0])).typ).toBe('kb+jwt')
  })

  it('extracts and deduplicates candidate URIs from scraped page data', () => {
    const candidates = extractCandidateUrisFromPageData({
      pageUrl: 'https://portal.trustweave.io/claim/abc123',
      links: [
        'https://portal.trustweave.io/claim/abc123',
        'openid4vp://?request_uri=https%3A%2F%2Fverifier.example%2Freq%2F9',
        'https://example.com/about',
      ],
      textSnippets: [
        'Scan this offer: openid-credential-offer://?credential_offer_uri=https%3A%2F%2Fissuer.example%2Foffer%2F1.',
      ],
    })
    expect(candidates).toHaveLength(3)
    expect(candidates.map((c) => c.kind)).toEqual([
      'credential-offer',
      'presentation-request',
      'credential-offer',
    ])
    expect(candidates[2]?.uri).toBe(
      'openid-credential-offer://?credential_offer_uri=https%3A%2F%2Fissuer.example%2Foffer%2F1',
    )
  })

  it('normalizes verification checks across step/name/label shapes with detail and fallback labels', () => {
    const normalized = normalizeVerificationChecks([
      { name: 'Issuer SD-JWT signature', passed: true, detail: 'Valid Ed25519 signature' },
      { step: 'Holder key binding (kb+jwt)', passed: true },
      { label: 'Single-use nonce', passed: false, message: 'Nonce already consumed' },
      { check: 'Revocation status', passed: false, evaluated: false, description: 'Status list unavailable' },
      { passed: true },
    ])
    expect(normalized).toEqual([
      { step: 'Issuer SD-JWT signature', passed: true, detail: 'Valid Ed25519 signature' },
      { step: 'Holder key binding (kb+jwt)', passed: true },
      { step: 'Single-use nonce', passed: false, detail: 'Nonce already consumed' },
      {
        step: 'Revocation status',
        passed: false,
        detail: 'Status list unavailable',
        evaluated: false,
      },
      { step: 'Verification check 5', passed: true },
    ])
  })
})
