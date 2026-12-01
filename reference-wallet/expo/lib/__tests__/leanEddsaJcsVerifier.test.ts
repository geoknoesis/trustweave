import bs58 from 'bs58'
import { generateEd25519KeyPair, publicKeyToDidKey } from '../crypto'
import { verifyImportedCredential } from '../credentialVerification'
import { IssuerTrustPolicy, UntrustedIssuerError } from '../issuerTrust'
import {
  canonicalizeJcs,
  signLeanVc2EddsaJcs,
  VC_2_0_CONTEXT,
  verifyLeanVc2EddsaJcs,
} from '../leanEddsaJcsVerifier'

const FIXED_NOW = Math.floor(Date.parse('2026-06-15T12:00:00Z') / 1000)

function makeBaseVc2(issuer: string | { id: string; name: string }, holderDid: string) {
  return {
    '@context': [VC_2_0_CONTEXT, 'https://www.w3.org/ns/credentials/examples/v2'],
    id: 'urn:uuid:11111111-2222-3333-4444-555555555555',
    type: ['VerifiableCredential', 'UniversityDegreeCredential'],
    issuer,
    validFrom: '2026-01-01T00:00:00Z',
    validUntil: '2027-01-01T00:00:00Z',
    credentialSubject: {
      id: holderDid,
      degree: {
        type: 'BachelorDegree',
        name: 'Bachelor of Science in Computer Science',
      },
    },
  }
}

describe('canonicalizeJcs (RFC 8785)', () => {
  it('sorts object keys strictly by UTF-16 code units (RFC 8785 §3.2.3)', () => {
    // In UTF-16 code units:
    //   \r (0x000D) < "1" (0x0031) < \u0080 (0x0080) < \u20ac (0x20AC)
    //   < \ud83d\ude00 (0xD83D 0xDE00) < \ufb33 (0xFB33)
    // Note: UTF-8/code-point order would wrongly put 😀 (U+1F600) after \ufb33.
    const input: Record<string, string> = {
      '\u20ac': 'Euro Sign',
      '\r': 'Carriage Return',
      '1': 'One',
      '\u0080': 'Control',
      '\ufb33': 'Hebrew Letter Dalet With Dagesh',
      '\ud83d\ude00': 'Emoji: Grinning Face',
    }
    expect(canonicalizeJcs(input)).toBe(
      '{"\\r":"Carriage Return","1":"One","\u0080":"Control","\u20ac":"Euro Sign","\ud83d\ude00":"Emoji: Grinning Face","\ufb33":"Hebrew Letter Dalet With Dagesh"}',
    )
  })

  it('canonicalizes nested objects, arrays, -0, booleans, nulls, and Unicode strings', () => {
    const nested = {
      z: [3, 1, 2, -0, null, true, false, undefined],
      a: {
        b: 'line1\nline2\t"quoted"\\slash\u0000',
        a: 'café 日本語 🎓',
        skipMe: undefined,
      },
    }
    expect(canonicalizeJcs(nested)).toBe(
      '{"a":{"a":"café 日本語 🎓","b":"line1\\nline2\\t\\"quoted\\"\\\\slash\\u0000"},"z":[3,1,2,0,null,true,false,null]}',
    )
    expect(canonicalizeJcs(-0)).toBe('0')
  })

  it('rejects non-finite numbers and unsupported top-level values', () => {
    expect(() => canonicalizeJcs(Number.NaN)).toThrow(/non-finite/i)
    expect(() => canonicalizeJcs(Number.POSITIVE_INFINITY)).toThrow(/non-finite/i)
    expect(() => canonicalizeJcs(Number.NEGATIVE_INFINITY)).toThrow(/non-finite/i)
    expect(() => canonicalizeJcs({ bad: Number.NaN })).toThrow(/non-finite/i)
    expect(() => canonicalizeJcs(undefined)).toThrow()
  })
})

describe('verifyLeanVc2EddsaJcs & signLeanVc2EddsaJcs', () => {
  const issuerKp = generateEd25519KeyPair()
  const issuerDid = publicKeyToDidKey(issuerKp.publicKey)
  const canonicalVm = `${issuerDid}#${issuerDid.slice('did:key:'.length)}`
  const holderDid = publicKeyToDidKey(generateEd25519KeyPair().publicKey)

  it('signs and verifies a valid VC 2.0 credential using did:key (canonical fragment and bare DID)', () => {
    const unsigned = makeBaseVc2(issuerDid, holderDid)
    const signed = signLeanVc2EddsaJcs(unsigned, issuerKp.privateKey, canonicalVm, {
      created: '2026-06-15T11:55:00Z',
    })

    const res = verifyLeanVc2EddsaJcs(JSON.stringify(signed), {
      nowEpochSeconds: FIXED_NOW,
      holderDid,
      issuerPolicy: IssuerTrustPolicy.allowList([issuerDid]),
    })
    expect(res).toEqual({
      valid: true,
      issuerDid,
      subjectDid: holderDid,
      types: ['VerifiableCredential', 'UniversityDegreeCredential'],
      cryptosuite: 'eddsa-jcs-2022',
      proofCount: 1,
      verificationMethods: [canonicalVm],
      validFromEpoch: Math.floor(Date.parse('2026-01-01T00:00:00Z') / 1000),
      validUntilEpoch: Math.floor(Date.parse('2027-01-01T00:00:00Z') / 1000),
    })

    // Also accepts issuer object `{ id }` and bare `did:key` verificationMethod
    const signedBare = signLeanVc2EddsaJcs(
      makeBaseVc2({ id: issuerDid, name: 'Example University' }, holderDid),
      issuerKp.privateKey,
      issuerDid,
      { created: '2026-06-15T11:55:00Z' },
    )
    const bareRes = verifyLeanVc2EddsaJcs(signedBare, { nowEpochSeconds: FIXED_NOW, holderDid })
    expect(bareRes.valid).toBe(true)
  })

  it('verifies did:web credentials using a custom resolvePublicKey callback', () => {
    const webIssuerDid = 'did:web:issuer.example.edu'
    const webVm = `${webIssuerDid}#key-1`
    const signed = signLeanVc2EddsaJcs(
      makeBaseVc2(webIssuerDid, holderDid),
      issuerKp.privateKey,
      webVm,
      { created: '2026-06-15T11:55:00Z' },
    )

    // Without resolver -> unresolved verification method
    const unresolved = verifyLeanVc2EddsaJcs(signed, { nowEpochSeconds: FIXED_NOW })
    expect(unresolved).toMatchObject({ valid: false, code: 'UNRESOLVED_VERIFICATION_METHOD' })

    // With resolver -> valid
    const resolved = verifyLeanVc2EddsaJcs(signed, {
      nowEpochSeconds: FIXED_NOW,
      holderDid,
      resolvePublicKey: (vm, did) =>
        vm === webVm && did === webIssuerDid ? issuerKp.publicKey : null,
    })
    expect(resolved.valid).toBe(true)
  })

  it('rejects tampered credential claims and tampered proof properties', () => {
    const signed = signLeanVc2EddsaJcs(makeBaseVc2(issuerDid, holderDid), issuerKp.privateKey, canonicalVm, {
      created: '2026-06-15T11:55:00Z',
      domain: 'verifier.example.org',
      challenge: 'nonce-123',
    })

    // Tamper claim
    const tamperedClaim = JSON.parse(JSON.stringify(signed)) as Record<string, unknown>
    ;(tamperedClaim.credentialSubject as Record<string, unknown>).degree = { name: 'Fake PhD' }
    expect(verifyLeanVc2EddsaJcs(tamperedClaim, { nowEpochSeconds: FIXED_NOW })).toMatchObject({
      valid: false,
      code: 'INVALID_SIGNATURE',
    })

    // Tamper proof property (created timestamp)
    const tamperedProof = JSON.parse(JSON.stringify(signed)) as Record<string, unknown>
    ;(tamperedProof.proof as Record<string, unknown>).created = '2026-06-15T11:56:00Z'
    expect(verifyLeanVc2EddsaJcs(tamperedProof, { nowEpochSeconds: FIXED_NOW })).toMatchObject({
      valid: false,
      code: 'INVALID_SIGNATURE',
    })
  })

  it('rejects wrong issuer key and cross-issuer verificationMethod spoofing', () => {
    const attackerKp = generateEd25519KeyPair()
    const attackerDid = publicKeyToDidKey(attackerKp.publicKey)
    const attackerVm = `${attackerDid}#${attackerDid.slice('did:key:'.length)}`

    // Signed by attacker private key claiming victim issuer + victim VM
    const wrongKey = signLeanVc2EddsaJcs(makeBaseVc2(issuerDid, holderDid), attackerKp.privateKey, canonicalVm)
    expect(verifyLeanVc2EddsaJcs(wrongKey, { nowEpochSeconds: FIXED_NOW })).toMatchObject({
      valid: false,
      code: 'INVALID_SIGNATURE',
    })

    // Cross-issuer VM spoofing: victim `issuer`, attacker `verificationMethod` signed with attacker key
    const spoofedVm = signLeanVc2EddsaJcs(makeBaseVc2(issuerDid, holderDid), attackerKp.privateKey, attackerVm)
    expect(verifyLeanVc2EddsaJcs(spoofedVm, { nowEpochSeconds: FIXED_NOW })).toMatchObject({
      valid: false,
      code: 'VERIFICATION_METHOD_MISMATCH',
    })

    // Arbitrary DID fragment on did:key
    const badFragment = signLeanVc2EddsaJcs(
      makeBaseVc2(issuerDid, holderDid),
      issuerKp.privateKey,
      `${issuerDid}#arbitrary-key`,
    )
    expect(verifyLeanVc2EddsaJcs(badFragment, { nowEpochSeconds: FIXED_NOW })).toMatchObject({
      valid: false,
      code: 'VERIFICATION_METHOD_MISMATCH',
    })
  })

  it('rejects invalid multibase proofValue encodings and wrong signature lengths', () => {
    const signed = signLeanVc2EddsaJcs(makeBaseVc2(issuerDid, holderDid), issuerKp.privateKey, canonicalVm)

    const wrongPrefix = JSON.parse(JSON.stringify(signed)) as Record<string, unknown>
    ;(wrongPrefix.proof as Record<string, unknown>).proofValue = 'u' + 'A'.repeat(86)
    expect(verifyLeanVc2EddsaJcs(wrongPrefix, { nowEpochSeconds: FIXED_NOW })).toMatchObject({
      valid: false,
      code: 'INVALID_PROOF_VALUE',
    })

    const badBase58 = JSON.parse(JSON.stringify(signed)) as Record<string, unknown>
    ;(badBase58.proof as Record<string, unknown>).proofValue = 'z0OIl_not_base58'
    expect(verifyLeanVc2EddsaJcs(badBase58, { nowEpochSeconds: FIXED_NOW })).toMatchObject({
      valid: false,
      code: 'INVALID_PROOF_VALUE',
    })

    const shortSig = JSON.parse(JSON.stringify(signed)) as Record<string, unknown>
    ;(shortSig.proof as Record<string, unknown>).proofValue = `z${bs58.encode(new Uint8Array(32))}`
    expect(verifyLeanVc2EddsaJcs(shortSig, { nowEpochSeconds: FIXED_NOW })).toMatchObject({
      valid: false,
      code: 'INVALID_PROOF_VALUE',
    })
  })

  it('enforces VC validity window with 60s clock skew, proof.expires, challenge, domain, and VC 2.0 @context', () => {
    // 1. Expired beyond 60s skew -> rejected
    const expiredBeyondSkew = signLeanVc2EddsaJcs(
      { ...makeBaseVc2(issuerDid, holderDid), validUntil: '2026-06-15T11:58:59Z' },
      issuerKp.privateKey,
      canonicalVm,
    )
    expect(verifyLeanVc2EddsaJcs(expiredBeyondSkew, { nowEpochSeconds: FIXED_NOW })).toMatchObject({
      valid: false,
      code: 'CREDENTIAL_EXPIRED',
    })

    // 2. Expired 30s ago (within 60s skew) -> accepted
    const expiredWithinSkew = signLeanVc2EddsaJcs(
      { ...makeBaseVc2(issuerDid, holderDid), validUntil: '2026-06-15T11:59:30Z' },
      issuerKp.privateKey,
      canonicalVm,
    )
    expect(verifyLeanVc2EddsaJcs(expiredWithinSkew, { nowEpochSeconds: FIXED_NOW }).valid).toBe(true)

    // 3. Not yet valid beyond 60s skew -> rejected
    const notYetValidBeyondSkew = signLeanVc2EddsaJcs(
      { ...makeBaseVc2(issuerDid, holderDid), validFrom: '2026-06-15T12:01:01Z' },
      issuerKp.privateKey,
      canonicalVm,
    )
    expect(verifyLeanVc2EddsaJcs(notYetValidBeyondSkew, { nowEpochSeconds: FIXED_NOW })).toMatchObject({
      valid: false,
      code: 'CREDENTIAL_NOT_YET_VALID',
    })

    // 4. validFrom 30s ahead (within 60s skew) -> accepted
    const notYetValidWithinSkew = signLeanVc2EddsaJcs(
      { ...makeBaseVc2(issuerDid, holderDid), validFrom: '2026-06-15T12:00:30Z' },
      issuerKp.privateKey,
      canonicalVm,
    )
    expect(verifyLeanVc2EddsaJcs(notYetValidWithinSkew, { nowEpochSeconds: FIXED_NOW }).valid).toBe(true)

    // 5. Inconsistent validFrom >= validUntil -> rejected
    const invertedWindow = signLeanVc2EddsaJcs(
      {
        ...makeBaseVc2(issuerDid, holderDid),
        validFrom: '2026-06-15T12:00:00Z',
        validUntil: '2026-06-15T11:00:00Z',
      },
      issuerKp.privateKey,
      canonicalVm,
    )
    expect(verifyLeanVc2EddsaJcs(invertedWindow, { nowEpochSeconds: FIXED_NOW })).toMatchObject({
      valid: false,
      code: 'INCONSISTENT_VALIDITY_INTERVAL',
    })

    // 6. Expired proof (beyond 60s skew)
    const expiredProof = signLeanVc2EddsaJcs(makeBaseVc2(issuerDid, holderDid), issuerKp.privateKey, canonicalVm, {
      expires: '2026-06-15T11:58:00Z',
    })
    expect(verifyLeanVc2EddsaJcs(expiredProof, { nowEpochSeconds: FIXED_NOW })).toMatchObject({
      valid: false,
      code: 'PROOF_EXPIRED',
    })

    // 7. Challenge and domain validation
    const scoped = signLeanVc2EddsaJcs(makeBaseVc2(issuerDid, holderDid), issuerKp.privateKey, canonicalVm, {
      challenge: 'expected-nonce',
      domain: 'verifier.example.com',
    })
    expect(
      verifyLeanVc2EddsaJcs(scoped, {
        nowEpochSeconds: FIXED_NOW,
        expectedChallenge: 'expected-nonce',
        expectedDomain: 'verifier.example.com',
      }).valid,
    ).toBe(true)
    expect(
      verifyLeanVc2EddsaJcs(scoped, { nowEpochSeconds: FIXED_NOW, expectedChallenge: 'wrong-nonce' }),
    ).toMatchObject({ valid: false, code: 'CHALLENGE_MISMATCH' })
    expect(
      verifyLeanVc2EddsaJcs(scoped, { nowEpochSeconds: FIXED_NOW, expectedDomain: 'other.example.com' }),
    ).toMatchObject({ valid: false, code: 'DOMAIN_MISMATCH' })

    // 8. Missing VC 2.0 @context rejected by default, allowed when requireVc2Context: false
    const vc11 = signLeanVc2EddsaJcs(
      {
        ...makeBaseVc2(issuerDid, holderDid),
        '@context': ['https://www.w3.org/2018/credentials/v1'],
      },
      issuerKp.privateKey,
      canonicalVm,
    )
    expect(verifyLeanVc2EddsaJcs(vc11, { nowEpochSeconds: FIXED_NOW })).toMatchObject({
      valid: false,
      code: 'MISSING_VC2_CONTEXT',
    })
    expect(
      verifyLeanVc2EddsaJcs(vc11, { nowEpochSeconds: FIXED_NOW, requireVc2Context: false }).valid,
    ).toBe(true)
  })

  it('verifies proof chains (previousProof) in any array order and rejects broken or cyclic chains', () => {
    const base = makeBaseVc2(issuerDid, holderDid)
    const step1 = signLeanVc2EddsaJcs(base, issuerKp.privateKey, canonicalVm, {
      id: 'urn:uuid:proof-1',
      created: '2026-06-15T11:50:00Z',
    })
    const step2 = signLeanVc2EddsaJcs(step1, issuerKp.privateKey, canonicalVm, {
      id: 'urn:uuid:proof-2',
      created: '2026-06-15T11:55:00Z',
      previousProof: 'urn:uuid:proof-1',
    })

    const res = verifyLeanVc2EddsaJcs(step2, { nowEpochSeconds: FIXED_NOW, holderDid })
    expect(res).toMatchObject({ valid: true, proofCount: 2 })

    // Reverse proof order in array — topological sort still verifies proof-1 before proof-2
    const reversed = {
      ...step2,
      proof: [...(step2.proof as Record<string, unknown>[])].reverse(),
    }
    expect(verifyLeanVc2EddsaJcs(reversed, { nowEpochSeconds: FIXED_NOW, holderDid })).toMatchObject({
      valid: true,
      proofCount: 2,
    })

    // Missing previousProof reference -> INVALID_PROOF_CHAIN
    const dangling = JSON.parse(JSON.stringify(step2)) as Record<string, unknown>
    ;(dangling.proof as Record<string, unknown>[])[1].previousProof = 'urn:uuid:does-not-exist'
    expect(verifyLeanVc2EddsaJcs(dangling, { nowEpochSeconds: FIXED_NOW })).toMatchObject({
      valid: false,
      code: 'INVALID_PROOF_CHAIN',
    })

    // Cyclic previousProof reference -> INVALID_PROOF_CHAIN
    const cyclic = JSON.parse(JSON.stringify(step2)) as Record<string, unknown>
    ;(cyclic.proof as Record<string, unknown>[])[0].previousProof = 'urn:uuid:proof-2'
    expect(verifyLeanVc2EddsaJcs(cyclic, { nowEpochSeconds: FIXED_NOW })).toMatchObject({
      valid: false,
      code: 'INVALID_PROOF_CHAIN',
    })
  })
})

describe('verifyImportedCredential vc-ld integration (Expo wallet)', () => {
  const issuerKp = generateEd25519KeyPair()
  const issuerDid = publicKeyToDidKey(issuerKp.publicKey)
  const canonicalVm = `${issuerDid}#${issuerDid.slice('did:key:'.length)}`
  const holderDid = publicKeyToDidKey(generateEd25519KeyPair().publicKey)
  const trustedPolicy = IssuerTrustPolicy.allowList([issuerDid])

  it('returns { signatureVerified: true } for valid eddsa-jcs-2022 VC-LD (VC 2.0 and VC 1.1)', () => {
    const signedVc2 = signLeanVc2EddsaJcs(
      makeBaseVc2(issuerDid, holderDid),
      issuerKp.privateKey,
      canonicalVm,
      { created: '2026-06-15T11:55:00Z' },
    )
    const result = verifyImportedCredential(JSON.stringify(signedVc2), 'vc-ld', {
      issuerPolicy: trustedPolicy,
      holderDid,
      nowEpochSeconds: FIXED_NOW,
    })
    expect(result).toEqual({ signatureVerified: true })

    // VC 1.1 context also verified locally
    const signedVc11 = signLeanVc2EddsaJcs(
      {
        ...makeBaseVc2(issuerDid, holderDid),
        '@context': ['https://www.w3.org/2018/credentials/v1'],
      },
      issuerKp.privateKey,
      canonicalVm,
    )
    expect(
      verifyImportedCredential(JSON.stringify(signedVc11), 'vc-ld', {
        issuerPolicy: trustedPolicy,
        holderDid,
        nowEpochSeconds: FIXED_NOW,
      }),
    ).toEqual({ signatureVerified: true })
  })

  it('fails closed (throws Error, never falls back or prompts UntrustedIssuerError) on tampered eddsa-jcs-2022', () => {
    const signed = signLeanVc2EddsaJcs(makeBaseVc2(issuerDid, holderDid), issuerKp.privateKey, canonicalVm)
    const tampered = JSON.parse(JSON.stringify(signed)) as Record<string, unknown>
    ;(tampered.credentialSubject as Record<string, unknown>).honors = 'Summa Cum Laude'

    // Even when issuer is trusted, tampered signature throws
    expect(() =>
      verifyImportedCredential(JSON.stringify(tampered), 'vc-ld', {
        issuerPolicy: trustedPolicy,
        holderDid,
        nowEpochSeconds: FIXED_NOW,
      }),
    ).toThrow(/signature/i)

    // Even when issuer is UNTRUSTED, tampered signature throws generic Error — NOT UntrustedIssuerError!
    let caught: unknown
    try {
      verifyImportedCredential(JSON.stringify(tampered), 'vc-ld', {
        issuerPolicy: IssuerTrustPolicy.NONE,
        holderDid,
        nowEpochSeconds: FIXED_NOW,
      })
    } catch (err) {
      caught = err
    }
    expect(caught).toBeInstanceOf(Error)
    expect(caught).not.toBeInstanceOf(UntrustedIssuerError)
  })

  it('throws UntrustedIssuerError for cryptographically valid eddsa-jcs-2022 from untrusted issuer', () => {
    const signed = signLeanVc2EddsaJcs(makeBaseVc2(issuerDid, holderDid), issuerKp.privateKey, canonicalVm)
    expect(() =>
      verifyImportedCredential(JSON.stringify(signed), 'vc-ld', {
        issuerPolicy: IssuerTrustPolicy.NONE,
        holderDid,
        nowEpochSeconds: FIXED_NOW,
      }),
    ).toThrow(UntrustedIssuerError)
  })

  it('preserves { signatureVerified: false } fallback for legacy suites and did:web without resolver', () => {
    const webDid = 'did:web:issuer.example.org'
    const webSigned = signLeanVc2EddsaJcs(
      makeBaseVc2(webDid, holderDid),
      issuerKp.privateKey,
      `${webDid}#key-1`,
    )

    // Without resolver -> falls back to honest signatureVerified: false
    expect(
      verifyImportedCredential(JSON.stringify(webSigned), 'vc-ld', {
        issuerPolicy: IssuerTrustPolicy.allowList([webDid]),
        holderDid,
        nowEpochSeconds: FIXED_NOW,
      }),
    ).toEqual({ signatureVerified: false })

    // With resolver -> verified locally!
    expect(
      verifyImportedCredential(JSON.stringify(webSigned), 'vc-ld', {
        issuerPolicy: IssuerTrustPolicy.allowList([webDid]),
        holderDid,
        nowEpochSeconds: FIXED_NOW,
        resolvePublicKey: (vm, did) =>
          vm === `${webDid}#key-1` && did === webDid ? issuerKp.publicKey : null,
      }),
    ).toEqual({ signatureVerified: true })

    // Legacy eddsa-rdfc-2022 -> honest signatureVerified: false
    const legacyRdfc = {
      ...makeBaseVc2(issuerDid, holderDid),
      proof: {
        type: 'DataIntegrityProof',
        cryptosuite: 'eddsa-rdfc-2022',
        verificationMethod: canonicalVm,
        proofPurpose: 'assertionMethod',
        proofValue: 'zDummySignature',
      },
    }
    expect(
      verifyImportedCredential(JSON.stringify(legacyRdfc), 'vc-ld', {
        issuerPolicy: trustedPolicy,
        holderDid,
        nowEpochSeconds: FIXED_NOW,
      }),
    ).toEqual({ signatureVerified: false })
  })
})
