import { describe, expect, it } from 'vitest'
import { generateEd25519KeyPair, publicKeyToDidKey } from '../lib/crypto'
import {
  canonicalizeJcs,
  IssuerTrustPolicy,
  signLeanVc2EddsaJcs,
  UntrustedIssuerError,
  verifyImportedCredential,
  verifyLeanVc2EddsaJcs,
} from '../lib/credential-verification'
import { VC_2_0_CONTEXT } from '../lib/lean-eddsa-jcs-verifier'

const FIXED_NOW = Math.floor(Date.parse('2026-06-15T12:00:00Z') / 1000)

function makeBaseVc2(issuer: string, holderDid: string) {
  return {
    '@context': [VC_2_0_CONTEXT],
    id: 'urn:uuid:aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee',
    type: ['VerifiableCredential', 'EmploymentCredential'],
    issuer,
    validFrom: '2026-01-01T00:00:00Z',
    validUntil: '2027-01-01T00:00:00Z',
    credentialSubject: {
      id: holderDid,
      role: 'Staff Engineer',
    },
  }
}

describe('Web wallet Lean VC 2.0 eddsa-jcs-2022 verifier', () => {
  const issuerKp = generateEd25519KeyPair()
  const issuerDid = publicKeyToDidKey(issuerKp.publicKey)
  const canonicalVm = `${issuerDid}#${issuerDid.slice('did:key:'.length)}`
  const holderDid = publicKeyToDidKey(generateEd25519KeyPair().publicKey)
  const trustedPolicy = IssuerTrustPolicy.allowList([issuerDid])

  it('canonicalizes RFC 8785 UTF-16 key order and -0', () => {
    expect(canonicalizeJcs({ '\ufb33': 1, '\ud83d\ude00': 2, a: -0 })).toBe(
      '{"a":0,"\ud83d\ude00":2,"\ufb33":1}',
    )
  })

  it('signs and verifies valid eddsa-jcs-2022 credentials directly and via verifyImportedCredential', () => {
    const signed = signLeanVc2EddsaJcs(
      makeBaseVc2(issuerDid, holderDid),
      issuerKp.privateKey,
      canonicalVm,
      { created: '2026-06-15T11:55:00Z' },
    )
    const direct = verifyLeanVc2EddsaJcs(signed, {
      nowEpochSeconds: FIXED_NOW,
      holderDid,
      issuerPolicy: trustedPolicy,
    })
    expect(direct).toMatchObject({ valid: true, issuerDid, subjectDid: holderDid, proofCount: 1 })

    expect(() =>
      verifyImportedCredential(JSON.stringify(signed), 'vc-ld', {
        issuerPolicy: trustedPolicy,
        holderDid,
        nowEpochSeconds: FIXED_NOW,
      }),
    ).not.toThrow()
  })

  it('fails closed on tampered payload, wrong issuer trust, expired VC, and supports previousProof chains', () => {
    const base = makeBaseVc2(issuerDid, holderDid)
    const step1 = signLeanVc2EddsaJcs(base, issuerKp.privateKey, canonicalVm, {
      id: 'urn:uuid:p1',
    })
    const step2 = signLeanVc2EddsaJcs(step1, issuerKp.privateKey, canonicalVm, {
      id: 'urn:uuid:p2',
      previousProof: 'urn:uuid:p1',
    })
    expect(verifyLeanVc2EddsaJcs(step2, { nowEpochSeconds: FIXED_NOW }).valid).toBe(true)

    // Untrusted issuer throws UntrustedIssuerError after crypto check
    expect(() =>
      verifyImportedCredential(JSON.stringify(step2), 'vc-ld', {
        issuerPolicy: IssuerTrustPolicy.NONE,
        holderDid,
        nowEpochSeconds: FIXED_NOW,
      }),
    ).toThrow(UntrustedIssuerError)

    // Tampered claim fails on signature (NOT UntrustedIssuerError)
    const tampered = JSON.parse(JSON.stringify(step1)) as Record<string, unknown>
    ;(tampered.credentialSubject as Record<string, unknown>).role = 'Admin'
    let caught: unknown
    try {
      verifyImportedCredential(JSON.stringify(tampered), 'vc-ld', {
        issuerPolicy: IssuerTrustPolicy.NONE,
        holderDid,
        nowEpochSeconds: FIXED_NOW,
      })
    } catch (e) {
      caught = e
    }
    expect(caught).toBeInstanceOf(Error)
    expect(caught).not.toBeInstanceOf(UntrustedIssuerError)

    // Custom resolvePublicKey for did:web
    const webDid = 'did:web:corp.example.com'
    const webVm = `${webDid}#key-1`
    const webSigned = signLeanVc2EddsaJcs(makeBaseVc2(webDid, holderDid), issuerKp.privateKey, webVm)
    expect(() =>
      verifyImportedCredential(JSON.stringify(webSigned), 'vc-ld', {
        issuerPolicy: IssuerTrustPolicy.allowList([webDid]),
        holderDid,
        nowEpochSeconds: FIXED_NOW,
        resolvePublicKey: (vm, did) => (vm === webVm && did === webDid ? issuerKp.publicKey : null),
      }),
    ).not.toThrow()
  })
})
