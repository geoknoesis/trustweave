/**
 * Fail-closed credential import verification for the Expo mobile wallet.
 *
 * Parity with `reference-wallet/lib/credential-verification.ts` (web) and
 * `reference-wallet/android/.../lib/CredentialVerification.kt` (Android).
 *
 * Supported cryptographic import profile:
 *   - Ed25519 `did:key` issuer proofs (`alg=EdDSA`) for `vc+jwt` and `vc+sd-jwt`.
 *   - Fail-closed issuer trust policy (throws `UntrustedIssuerError` when issuer
 *     is valid cryptographically but not yet trusted).
 *   - Holder binding (`sub`, plus `cnf.kid` for SD-JWT VC and optional for VC-JWT).
 *   - Whole-second `exp`/`nbf`/`iat` checks.
 *   - SD-JWT VC disclosure digest checks against signed top-level `_sd` array.
 */
import { b64uDecodeString, didKeyToPublicKey, parseJwsHeader, verifyJws } from './crypto'
import { IssuerTrustPolicy, UntrustedIssuerError } from './issuerTrust'
import {
  DATA_INTEGRITY_PROOF_TYPE,
  EDDSA_JCS_2022_CRYPTOSUITE,
  verifyLeanVc2EddsaJcs,
  type PublicKeyResolver,
} from './leanEddsaJcsVerifier'
import { decodeSdJwtVc } from './sdjwt'

const MAX_BYTES = 1_048_576
const RESERVED_DISCLOSURE_NAMES = new Set([
  'iss',
  'sub',
  'iat',
  'nbf',
  'exp',
  'vct',
  'cnf',
  '_sd',
  '_sd_alg',
  '...',
  '__proto__',
  'constructor',
  'prototype',
])

export interface VerifyImportOptions {
  /** Which issuers are trusted. Defaults to `IssuerTrustPolicy.NONE` (fail closed). */
  issuerPolicy?: IssuerTrustPolicy
  /** Plain VC-JWT only: require `cnf.kid == sub`. SD-JWT VC always requires it. */
  requireHolderKeyBinding?: boolean
  /** Expected holder DID bound to this wallet. */
  holderDid?: string
  /** Optional override for current epoch seconds (testing). */
  nowEpochSeconds?: number
  /** Optional display title forwarded into UntrustedIssuerError for the trust prompt. */
  credentialTitle?: string
  /** Optional custom public key resolver for Data Integrity VC-LD (e.g. `did:web`). */
  resolvePublicKey?: PublicKeyResolver
}

export interface VerifyImportResult {
  /** True when the issuer cryptographic signature was verified locally; false for legacy VC-LD JSON. */
  signatureVerified: boolean
}

const isRecord = (value: unknown): value is Record<string, unknown> =>
  Boolean(value) && typeof value === 'object' && !Array.isArray(value)

export function verifyImportedCredential(
  compact: string,
  format: 'vc+jwt' | 'vc+sd-jwt' | 'vc-ld',
  options: VerifyImportOptions = {},
): VerifyImportResult {
  const issuerPolicy = options.issuerPolicy ?? IssuerTrustPolicy.NONE
  if (new TextEncoder().encode(compact).byteLength > MAX_BYTES) {
    throw new Error('Credential exceeds the 1 MiB import limit')
  }

  if (format === 'vc-ld') {
    return verifyVcLdImport(
      compact,
      issuerPolicy,
      options.holderDid,
      options.credentialTitle,
      options.nowEpochSeconds,
      options.resolvePublicKey,
    )
  }

  if (format !== 'vc+jwt' && format !== 'vc+sd-jwt') {
    throw new Error('Unsupported credential format')
  }
  if (format === 'vc+jwt' && compact.includes('~')) {
    throw new Error('SD-JWT cannot be imported as a plain VC-JWT')
  }
  if (format === 'vc+sd-jwt' && !compact.includes('~')) {
    throw new Error('SD-JWT serialization requires a separator')
  }

  const jwt = compact.split('~')[0]
  const segments = jwt.split('.')
  if (segments.length !== 3) {
    throw new Error('Issuer credential is not a compact JWS')
  }

  let untrusted: unknown
  try {
    untrusted = JSON.parse(b64uDecodeString(segments[1]))
  } catch {
    throw new Error('Credential payload is not valid JSON')
  }
  if (!isRecord(untrusted) || typeof untrusted.iss !== 'string' || !untrusted.iss) {
    throw new Error('Credential issuer is missing')
  }

  const header = parseJwsHeader(jwt)
  if (!header || header.alg !== 'EdDSA' || header.crit !== undefined || header.b64 !== undefined) {
    throw new Error('Unsupported issuer signature profile')
  }
  if (header.typ !== undefined && !['JWT', format].includes(String(header.typ))) {
    throw new Error('Unsupported credential token type')
  }
  const canonicalKid = `${untrusted.iss}#${untrusted.iss.slice('did:key:'.length)}`
  if (header.kid !== undefined && header.kid !== untrusted.iss && header.kid !== canonicalKid) {
    throw new Error('Issuer signing key does not match the credential issuer')
  }

  const payload = verifyJws(jwt, didKeyToPublicKey(untrusted.iss))
  const titleHint =
    options.credentialTitle ??
    (typeof payload.vct === 'string'
      ? payload.vct
      : isRecord(payload.vc) && Array.isArray(payload.vc.type)
        ? String(payload.vc.type.find((t) => t !== 'VerifiableCredential') ?? 'Credential')
        : undefined)

  if (!issuerPolicy.isTrusted(untrusted.iss)) {
    throw new UntrustedIssuerError(untrusted.iss, titleHint)
  }

  if (typeof payload.sub !== 'string' || !payload.sub) {
    throw new Error('Credential holder is missing')
  }
  if (options.holderDid !== undefined && payload.sub !== options.holderDid) {
    throw new Error('This credential was issued to a different wallet identity.')
  }

  if (format === 'vc+jwt') {
    if (!isRecord(payload.vc) || payload.vct !== undefined || payload._sd !== undefined) {
      throw new Error('Unsupported VC-JWT payload profile')
    }
    const vc = payload.vc
    if (options.requireHolderKeyBinding) {
      const cnf = payload.cnf
      if (!isRecord(cnf) || cnf.kid !== payload.sub || Object.keys(cnf).some((k) => k !== 'kid')) {
        throw new Error('Credential has no holder key binding (cnf.kid) for its holder')
      }
    }
    if (
      !Array.isArray(vc.type) ||
      vc.type.length === 0 ||
      vc.type.some((type) => typeof type !== 'string' || !type)
    ) {
      throw new Error('Invalid credential types')
    }
    if (
      vc.issuer !== undefined &&
      vc.issuer !== payload.iss &&
      (!isRecord(vc.issuer) || vc.issuer.id !== payload.iss)
    ) {
      throw new Error('Conflicting credential issuer')
    }
    if (
      vc.credentialSubject !== undefined &&
      (!isRecord(vc.credentialSubject) ||
        (vc.credentialSubject.id !== undefined && vc.credentialSubject.id !== payload.sub))
    ) {
      throw new Error('Conflicting credential holder')
    }
  } else {
    if (typeof payload.vct !== 'string' || !payload.vct || payload.vc !== undefined) {
      throw new Error('Unsupported SD-JWT payload profile')
    }
    if (
      !isRecord(payload.cnf) ||
      payload.cnf.kid !== payload.sub ||
      Object.keys(payload.cnf).some((k) => k !== 'kid')
    ) {
      throw new Error('Unsupported or conflicting holder key binding')
    }
  }

  for (const claim of ['exp', 'nbf', 'iat'] as const) {
    if (
      payload[claim] !== undefined &&
      (typeof payload[claim] !== 'number' || !Number.isFinite(payload[claim]))
    ) {
      throw new Error('Invalid credential time claim')
    }
  }

  const now = options.nowEpochSeconds ?? Math.floor(Date.now() / 1000)
  const seconds = (claim: 'exp' | 'nbf' | 'iat'): number | undefined =>
    typeof payload[claim] === 'number' ? Math.trunc(payload[claim]) : undefined
  const exp = seconds('exp')
  const nbf = seconds('nbf')
  const iat = seconds('iat')

  if (exp !== undefined && exp <= now) throw new Error('This credential has expired.')
  if (nbf !== undefined && nbf > now) throw new Error('This credential is not valid yet.')
  if (iat !== undefined && iat > now) throw new Error('Credential issue time is in the future.')
  if (exp !== undefined && ((nbf !== undefined && nbf >= exp) || (iat !== undefined && iat >= exp))) {
    throw new Error('Inconsistent credential validity interval')
  }

  if (format === 'vc+sd-jwt') {
    verifySdJwtDisclosures(compact, payload)
  }

  return { signatureVerified: true }
}

function verifySdJwtDisclosures(compact: string, payload: Record<string, unknown>): void {
  if (payload._sd_alg !== undefined && payload._sd_alg !== 'sha-256') {
    throw new Error('Unsupported disclosure digest algorithm')
  }
  const decoded = decodeSdJwtVc(compact)
  if (decoded.kbJwt) {
    throw new Error('Import the issuer credential, not a holder presentation')
  }

  const hashes = new Set<string>()
  const collect = (node: unknown, depth = 0): void => {
    if (depth > 32) throw new Error('Credential nesting exceeds 32 levels')
    if (Array.isArray(node)) {
      node.forEach((value) => collect(value, depth + 1))
      return
    }
    if (node && typeof node === 'object') {
      for (const [key, value] of Object.entries(node)) {
        if (key === '...') throw new Error('Array selective disclosures are not supported by this wallet')
        if (key === '_sd') {
          if (!Array.isArray(value) || value.some((item) => typeof item !== 'string')) {
            throw new Error('Invalid disclosure digests')
          }
          if (depth !== 0) throw new Error('Nested selective disclosures are not supported by this wallet')
          for (const item of value) {
            if (hashes.has(item)) throw new Error('Duplicate disclosure digest')
            hashes.add(item)
          }
        } else {
          collect(value, depth + 1)
        }
      }
    }
  }
  collect(payload)

  const names = new Set<string>()
  for (const disclosure of decoded.disclosures) {
    if (
      !hashes.has(disclosure.hash) ||
      names.has(disclosure.name) ||
      RESERVED_DISCLOSURE_NAMES.has(disclosure.name) ||
      Object.prototype.hasOwnProperty.call(payload, disclosure.name)
    ) {
      throw new Error('Disclosure is not uniquely bound to the issuer signature')
    }
    collect(disclosure.value, 1)
    names.add(disclosure.name)
  }
}

function parseVcLdDateEpoch(
  field: 'validFrom' | 'validUntil' | 'expirationDate',
  value: unknown,
): number | undefined {
  if (value === undefined || value === null) return undefined
  if (typeof value !== 'string' || !value.trim()) {
    throw new Error(`Invalid credential ${field} date`)
  }
  const ms = Date.parse(value)
  if (!Number.isFinite(ms)) {
    throw new Error(`Invalid credential ${field} date`)
  }
  return Math.floor(ms / 1000)
}

function extractVcLdProofs(value: unknown): Record<string, unknown>[] {
  if (isRecord(value)) return [value]
  if (Array.isArray(value)) return value.filter(isRecord)
  return []
}

function hasEddsaJcs2022Proof(parsed: Record<string, unknown>): boolean {
  return extractVcLdProofs(parsed.proof).some(
    (p) => p.type === DATA_INTEGRITY_PROOF_TYPE && p.cryptosuite === EDDSA_JCS_2022_CRYPTOSUITE,
  )
}

function isEd25519DidKey(did: string): boolean {
  try {
    didKeyToPublicKey(did)
    return true
  } catch {
    return false
  }
}

/**
 * Verify a VC-LD credential on import.
 *
 * - For W3C Data Integrity `eddsa-jcs-2022` proofs with an Ed25519 `did:key` issuer (or an
 *   explicit `resolvePublicKey` hook): performs full local cryptographic verification via
 *   `verifyLeanVc2EddsaJcs`, failing closed on any signature or proof error, checking issuer
 *   trust after cryptographic verification, and reporting `signatureVerified: true`.
 * - For legacy suites (`Ed25519Signature2020`, `eddsa-rdfc-2022`) or `did:web` without a
 *   local resolver: fails closed on issuer trust, holder binding, and validity window, and
 *   honestly reports `signatureVerified: false`.
 */
function verifyVcLdImport(
  rawJson: string,
  issuerPolicy: IssuerTrustPolicy,
  holderDid?: string,
  titleHint?: string,
  nowEpochSeconds?: number,
  resolvePublicKey?: PublicKeyResolver,
): VerifyImportResult {
  let parsed: unknown
  try {
    parsed = JSON.parse(rawJson)
  } catch {
    throw new Error('Credential JSON is malformed')
  }
  if (!isRecord(parsed)) throw new Error('Credential payload is not a JSON object')
  const issuer = parsed.issuer
  const issuerDid =
    typeof issuer === 'string' ? issuer : isRecord(issuer) && typeof issuer.id === 'string' ? issuer.id : ''
  if (!issuerDid) throw new Error('Credential issuer is missing')
  const types = Array.isArray(parsed.type) ? parsed.type.map(String) : []
  const fallbackTitle = titleHint ?? types.find((t) => t !== 'VerifiableCredential') ?? 'Credential'

  if (hasEddsaJcs2022Proof(parsed) && (isEd25519DidKey(issuerDid) || resolvePublicKey !== undefined)) {
    const result = verifyLeanVc2EddsaJcs(parsed, {
      requireVc2Context: false,
      issuerPolicy,
      holderDid,
      nowEpochSeconds,
      resolvePublicKey,
    })
    if (!result.valid) {
      if (result.code === 'UNTRUSTED_ISSUER') {
        throw new UntrustedIssuerError(issuerDid, fallbackTitle)
      }
      throw new Error(result.reason)
    }
    return { signatureVerified: true }
  }

  if (!issuerPolicy.isTrusted(issuerDid)) {
    throw new UntrustedIssuerError(issuerDid, fallbackTitle)
  }
  const subject = isRecord(parsed.credentialSubject) ? parsed.credentialSubject : undefined
  const subjectId = typeof subject?.id === 'string' ? subject.id : undefined
  if (holderDid && subjectId && subjectId !== holderDid) {
    throw new Error('This credential was issued to a different wallet identity.')
  }

  const now = nowEpochSeconds ?? Math.floor(Date.now() / 1000)
  const validFrom = parseVcLdDateEpoch('validFrom', parsed.validFrom)
  const validUntil = parseVcLdDateEpoch('validUntil', parsed.validUntil)
  const expirationDate = parseVcLdDateEpoch('expirationDate', parsed.expirationDate)
  const effectiveExpiry =
    validUntil !== undefined && expirationDate !== undefined
      ? Math.min(validUntil, expirationDate)
      : (validUntil ?? expirationDate)

  // Allow standard 60-second clock skew for freshly issued credentials whose
  // issuer server clock is slightly ahead of the mobile device clock.
  const VC_LD_CLOCK_SKEW_SECONDS = 60
  if (effectiveExpiry !== undefined && effectiveExpiry <= now) {
    throw new Error('This credential has expired.')
  }
  if (validFrom !== undefined && validFrom > now + VC_LD_CLOCK_SKEW_SECONDS) {
    throw new Error('This credential is not valid yet.')
  }
  if (validFrom !== undefined && effectiveExpiry !== undefined && validFrom >= effectiveExpiry) {
    throw new Error('Inconsistent credential validity interval')
  }

  return { signatureVerified: false }
}
