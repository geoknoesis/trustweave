/**
 * Fail-closed credential import verification, issuer trust policy, and
 * human-readable claim / summary extraction for the TrustWeave Chrome Extension.
 */
import { b64uDecodeString, didKeyToPublicKey, parseJwsHeader, verifyJws } from './crypto'
import {
  DATA_INTEGRITY_PROOF_TYPE,
  DEFAULT_CLOCK_SKEW_SECONDS,
  EDDSA_JCS_2022_CRYPTOSUITE,
  MAX_CREDENTIAL_BYTES,
  verifyLeanVc2EddsaJcs,
  type PublicKeyResolver,
} from './leanEddsaJcsVerifier'
import { decodeSdJwtVc } from './sdjwt'

export type CredentialFormat = 'vc+jwt' | 'vc+sd-jwt' | 'vc-ld'

export const MAX_ACCEPTED_ISSUERS = 200
export const MAX_DID_LENGTH = 256

const DID_SHAPE = /^did:[a-z0-9]+:[A-Za-z0-9._:%#-]+$/

const RESERVED_DISCLOSURE_NAMES = new Set([
  'iss', 'sub', 'iat', 'nbf', 'exp', 'vct', 'cnf',
  '_sd', '_sd_alg', '...', '__proto__', 'constructor', 'prototype',
])

const ENVELOPE_KEYS = new Set([
  'iss', 'sub', 'aud', 'iat', 'exp', 'nbf', 'jti', 'cnf',
  'vct', 'vc', 'type', '@context', 'id', '_sd', '_sd_alg', 'status', 'proof',
])

const IMAGE_KEY = /portrait|photo|image|picture|avatar/i
const ISO_DATE_ONLY = /^\d{4}-\d{2}-\d{2}$/
const ISO_TIMESTAMP = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(?::\d{2}(?:\.\d+)?)?(?:Z|[+-]\d{2}:?\d{2})?$/

const isRecord = (value: unknown): value is Record<string, unknown> =>
  Boolean(value) && typeof value === 'object' && !Array.isArray(value)

// ---------------------------------------------------------------------------
// Issuer Trust Policy
// ---------------------------------------------------------------------------

export interface IssuerTrustPolicy {
  isTrusted(issuerDid: string): boolean
}

export const IssuerTrustPolicy = {
  /** Fail-closed default: trusts nothing. */
  NONE: { isTrusted: () => false } as IssuerTrustPolicy,
  /** Trusts exact DID matches only (no prefix/wildcard matching). */
  allowList(trusted: Iterable<string | null | undefined>): IssuerTrustPolicy {
    const allowed = new Set(
      [...trusted].filter((id): id is string => typeof id === 'string' && id.length > 0),
    )
    return { isTrusted: (issuerDid: string) => allowed.has(issuerDid) }
  },
}

export class UntrustedIssuerError extends Error {
  constructor(
    readonly issuerDid: string,
    readonly credentialTitle?: string,
  ) {
    super(`Issuer ${issuerDid} is not trusted by this wallet`)
    this.name = 'UntrustedIssuerError'
  }
}

export type IssuerTrustSource = 'configured' | 'confirmed' | 'unverified'

export function isPlausibleIssuerDid(value: unknown): value is string {
  return typeof value === 'string' && value.length <= MAX_DID_LENGTH && DID_SHAPE.test(value)
}

export function sanitizeAcceptedIssuers(raw: unknown): string[] {
  if (!Array.isArray(raw)) return []
  const seen = new Set<string>()
  const out: string[] = []
  for (const item of raw) {
    if (!isPlausibleIssuerDid(item) || seen.has(item)) continue
    seen.add(item)
    out.push(item)
    if (out.length >= MAX_ACCEPTED_ISSUERS) break
  }
  return out
}

export function withAcceptedIssuer(current: string[], did: string): string[] {
  if (!isPlausibleIssuerDid(did)) {
    throw new Error('Not a valid issuer identifier')
  }
  const clean = sanitizeAcceptedIssuers(current)
  if (clean.includes(did)) return clean
  if (clean.length >= MAX_ACCEPTED_ISSUERS) {
    throw new Error(`At most ${MAX_ACCEPTED_ISSUERS} accepted issuers are supported. Remove one first.`)
  }
  return [...clean, did]
}

export function shortDidFingerprint(did: string): string {
  if (!did) return 'Unknown'
  if (did.startsWith('did:web:')) {
    const rawHost = did.slice('did:web:'.length).split(':')[0] ?? ''
    if (rawHost) {
      let decoded = rawHost
      try {
        decoded = decodeURIComponent(rawHost)
      } catch {
        decoded = rawHost
      }
      if (decoded.length <= 36) return decoded
      return `${decoded.slice(0, 18)}…${decoded.slice(-12)}`
    }
  }
  const lastSegment = did.split(':').pop() ?? did
  if (lastSegment.length <= 12) return lastSegment
  return `${lastSegment.slice(0, 6)}…${lastSegment.slice(-4)}`
}

// ---------------------------------------------------------------------------
// Fail-closed Verification
// ---------------------------------------------------------------------------

export interface VerifyImportOptions {
  /** Which issuers are trusted. Defaults to `IssuerTrustPolicy.NONE` (fail closed). */
  issuerPolicy?: IssuerTrustPolicy
  /** Plain VC-JWT only: require `cnf.kid == sub`. SD-JWT VC always requires it. */
  requireHolderKeyBinding?: boolean
  /** Expected holder DID bound to this wallet. */
  holderDid?: string
  /** Current time override in epoch seconds (for deterministic tests). */
  nowEpochSeconds?: number
  /** Clock skew tolerance in seconds for `validFrom` / `nbf` / `iat`. Defaults to `60`. */
  clockSkewSeconds?: number
  /** Display title forwarded into `UntrustedIssuerError`. */
  credentialTitle?: string
  /** Optional custom public key resolver for Data Integrity VC-LD (e.g. `did:web`). */
  resolvePublicKey?: PublicKeyResolver
}

export interface VerifyImportResult {
  /** True when the issuer cryptographic signature was verified locally; false for legacy/unresolvable VC-LD. */
  signatureVerified: boolean
  issuerDid: string
  subjectDid?: string
}

export function verifyImportedCredential(
  compact: string,
  format: CredentialFormat,
  options: VerifyImportOptions = {},
): VerifyImportResult {
  const issuerPolicy = options.issuerPolicy ?? IssuerTrustPolicy.NONE
  if (new TextEncoder().encode(compact).byteLength > MAX_CREDENTIAL_BYTES) {
    throw new Error('Credential exceeds the 1 MiB import limit')
  }

  if (format === 'vc-ld') {
    return verifyVcLdImport(compact, issuerPolicy, options)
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
  const skew = Math.max(0, options.clockSkewSeconds ?? DEFAULT_CLOCK_SKEW_SECONDS)
  const seconds = (claim: 'exp' | 'nbf' | 'iat'): number | undefined =>
    typeof payload[claim] === 'number' ? Math.trunc(payload[claim]) : undefined
  const exp = seconds('exp')
  const nbf = seconds('nbf')
  const iat = seconds('iat')

  if (exp !== undefined && exp <= now) throw new Error('This credential has expired.')
  if (nbf !== undefined && nbf > now + skew) throw new Error('This credential is not valid yet.')
  if (iat !== undefined && iat > now + skew) throw new Error('Credential issue time is in the future.')
  if (exp !== undefined && ((nbf !== undefined && nbf >= exp) || (iat !== undefined && iat >= exp))) {
    throw new Error('Inconsistent credential validity interval')
  }

  if (format === 'vc+sd-jwt') {
    verifySdJwtDisclosures(compact, payload)
  }

  return { signatureVerified: true, issuerDid: untrusted.iss, subjectDid: payload.sub }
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

function verifyVcLdImport(
  rawJson: string,
  issuerPolicy: IssuerTrustPolicy,
  options: VerifyImportOptions,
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
  const fallbackTitle = options.credentialTitle ?? types.find((t) => t !== 'VerifiableCredential') ?? 'Credential'
  const skew = Math.max(0, options.clockSkewSeconds ?? DEFAULT_CLOCK_SKEW_SECONDS)

  if (hasEddsaJcs2022Proof(parsed) && (isEd25519DidKey(issuerDid) || options.resolvePublicKey !== undefined)) {
    const result = verifyLeanVc2EddsaJcs(parsed, {
      requireVc2Context: false,
      issuerPolicy,
      holderDid: options.holderDid,
      nowEpochSeconds: options.nowEpochSeconds,
      clockSkewSeconds: skew,
      resolvePublicKey: options.resolvePublicKey,
    })
    if (!result.valid) {
      if (result.code === 'UNTRUSTED_ISSUER') {
        throw new UntrustedIssuerError(issuerDid, fallbackTitle)
      }
      throw new Error(result.reason)
    }
    return { signatureVerified: true, issuerDid: result.issuerDid, subjectDid: result.subjectDid }
  }

  if (!issuerPolicy.isTrusted(issuerDid)) {
    throw new UntrustedIssuerError(issuerDid, fallbackTitle)
  }

  const subject = isRecord(parsed.credentialSubject) ? parsed.credentialSubject : undefined
  const subjectId = typeof subject?.id === 'string' ? subject.id : undefined
  if (options.holderDid && subjectId && subjectId !== options.holderDid) {
    throw new Error('This credential was issued to a different wallet identity.')
  }

  const now = options.nowEpochSeconds ?? Math.floor(Date.now() / 1000)
  const validFrom = parseVcLdDateEpoch('validFrom', parsed.validFrom)
  const validUntil = parseVcLdDateEpoch('validUntil', parsed.validUntil)
  const expirationDate = parseVcLdDateEpoch('expirationDate', parsed.expirationDate)
  const effectiveExpiry =
    validUntil !== undefined && expirationDate !== undefined
      ? Math.min(validUntil, expirationDate)
      : (validUntil ?? expirationDate)

  if (effectiveExpiry !== undefined && effectiveExpiry <= now) {
    throw new Error('This credential has expired.')
  }
  if (validFrom !== undefined && validFrom > now + skew) {
    throw new Error('This credential is not valid yet.')
  }
  if (validFrom !== undefined && effectiveExpiry !== undefined && validFrom >= effectiveExpiry) {
    throw new Error('Inconsistent credential validity interval')
  }

  return { signatureVerified: false, issuerDid, subjectDid: subjectId }
}

// ---------------------------------------------------------------------------
// Human-Readable Claim & Summary Extraction
// ---------------------------------------------------------------------------

export interface ClaimRow {
  key: string
  claimName: string
  label: string
  value: string | null
  depth: number
  shareable: boolean
}

export interface CredentialSummary {
  issuerDid: string
  issuerName?: string
  subjectDid?: string
  types: string[]
  title: string
  subtitle?: string
  selectivelyDisclosable: string[]
  validFrom?: string
  validUntil?: string
}

export function humanClaimName(name: string): string {
  return name
    .replace(/([a-z0-9])([A-Z])/g, '$1 $2')
    .replace(/([A-Z]+)([A-Z][a-z])/g, '$1 $2')
    .replace(/[_-]+/g, ' ')
    .replace(/\s+/g, ' ')
    .trim()
    .replace(/\b\w/g, (c) => c.toUpperCase())
}

export function humanizeCredentialTitle(raw: string): string {
  const trimmed = raw.trim()
  if (!trimmed) return 'Credential'
  if (trimmed.includes(' ') && !trimmed.includes('_')) return trimmed
  return trimmed
    .replace(/([a-z0-9])([A-Z])/g, '$1 $2')
    .replace(/([A-Z]+)([A-Z][a-z])/g, '$1 $2')
    .replace(/[_-]+/g, ' ')
    .replace(/\s+/g, ' ')
    .trim()
    .replace(/(^|\s)([a-z])/g, (_m, sp: string, ch: string) => `${sp}${ch.toUpperCase()}`)
}

function cleanSubtitleValue(val: unknown): string | undefined {
  if (typeof val !== 'string') return undefined
  const trimmed = val.trim()
  if (!trimmed || trimmed.toLowerCase().startsWith('did:')) return undefined
  return trimmed
}

export function extractSubjectSubtitle(
  claims: Record<string, unknown> | undefined,
  fallback?: string,
): string | undefined {
  if (claims) {
    for (const key of ['name', 'fullName', 'employeeName', 'recipientName', 'studentName', 'holderName'] as const) {
      const clean = cleanSubtitleValue(claims[key])
      if (clean) return clean
    }
    const given = cleanSubtitleValue(claims.givenName ?? claims.given_name) ?? ''
    const family = cleanSubtitleValue(claims.familyName ?? claims.family_name) ?? ''
    if (given || family) return [given, family].filter(Boolean).join(' ')
    const first = cleanSubtitleValue(claims.firstName ?? claims.first_name) ?? ''
    const last = cleanSubtitleValue(claims.lastName ?? claims.last_name) ?? ''
    if (first || last) return [first, last].filter(Boolean).join(' ')
    for (const key of ['degree', 'title', 'role'] as const) {
      const clean = cleanSubtitleValue(claims[key])
      if (clean) return clean
    }
  }
  return cleanSubtitleValue(fallback)
}

function isImageish(name: string, value: unknown): boolean {
  if (IMAGE_KEY.test(name)) return true
  if (typeof value === 'string' && value.startsWith('data:image/')) return true
  return false
}

function isPrimitive(v: unknown): v is string | number | boolean {
  return typeof v === 'string' || typeof v === 'number' || typeof v === 'boolean'
}

export function formatClaimValue(value: string | number | boolean): string {
  if (typeof value === 'boolean') return value ? 'Yes' : 'No'
  if (typeof value === 'string') {
    const trimmed = value.trim()
    if (ISO_DATE_ONLY.test(trimmed)) {
      const [y, m, d] = trimmed.split('-').map(Number)
      const dt = new Date(Date.UTC(y, m - 1, d))
      if (!Number.isNaN(dt.getTime())) {
        return dt.toLocaleDateString('en-US', { day: 'numeric', month: 'short', year: 'numeric', timeZone: 'UTC' })
      }
    } else if (ISO_TIMESTAMP.test(trimmed)) {
      const ms = Date.parse(trimmed)
      if (Number.isFinite(ms)) {
        return new Date(ms).toLocaleDateString('en-US', { day: 'numeric', month: 'short', year: 'numeric' })
      }
    }
    return value
  }
  return String(value)
}

function flattenClaim(
  rawName: string,
  value: unknown,
  depth: number,
  shareable: boolean,
  keyPath: string,
  out: ClaimRow[],
): void {
  if (value === null || value === undefined) return
  if (isImageish(rawName, value)) return
  const label = humanClaimName(rawName)

  if (isPrimitive(value)) {
    const text = formatClaimValue(value)
    if (text === '') return
    out.push({ key: keyPath, claimName: rawName, label, value: text, depth, shareable })
    return
  }

  if (Array.isArray(value)) {
    if (value.length === 0) return
    if (value.every(isPrimitive)) {
      out.push({
        key: keyPath,
        claimName: rawName,
        label,
        value: value.map(formatClaimValue).join(', '),
        depth,
        shareable,
      })
      return
    }
    out.push({ key: keyPath, claimName: rawName, label, value: null, depth, shareable })
    if (depth >= 4) return
    value.forEach((item, i) => flattenClaim(`${rawName} ${i + 1}`, item, depth + 1, false, `${keyPath}.${i}`, out))
    return
  }

  if (isRecord(value)) {
    const shown = Object.entries(value).filter(([k, v]) => !isImageish(k, v) && v !== null && v !== undefined)
    if (shown.length === 0) return
    out.push({ key: keyPath, claimName: rawName, label, value: null, depth, shareable })
    if (depth >= 4) return
    for (const [k, v] of shown) {
      flattenClaim(k, v, depth + 1, false, `${keyPath}.${k}`, out)
    }
  }
}

export function extractDisplayClaims(
  credential: string,
  format: CredentialFormat,
  selectivelyDisclosable: string[] = [],
): ClaimRow[] {
  const raw: Record<string, unknown> = {}
  try {
    if (format === 'vc+sd-jwt') {
      const decoded = decodeSdJwtVc(credential)
      for (const [k, v] of Object.entries(decoded.issuerPayload)) raw[k] = v
      for (const d of decoded.disclosures) raw[d.name] = d.value
    } else if (format === 'vc-ld') {
      const parsed = JSON.parse(credential) as Record<string, unknown>
      const subject = isRecord(parsed.credentialSubject) ? parsed.credentialSubject : {}
      for (const [k, v] of Object.entries(subject)) raw[k] = v
    } else {
      const parts = credential.split('.')
      if (parts.length === 3) {
        const payload = JSON.parse(b64uDecodeString(parts[1])) as Record<string, unknown>
        const vc = isRecord(payload.vc) ? payload.vc : {}
        const subject = isRecord(vc.credentialSubject) ? vc.credentialSubject : {}
        for (const [k, v] of Object.entries(subject)) raw[k] = v
      }
    }
  } catch {
    return []
  }

  const shareableSet = new Set(selectivelyDisclosable)
  const rows: ClaimRow[] = []
  for (const [name, value] of Object.entries(raw)) {
    if (ENVELOPE_KEYS.has(name)) continue
    if (isImageish(name, value)) continue
    flattenClaim(name, value, 0, shareableSet.has(name), name, rows)
  }
  return rows
}

export function extractCredentialSummary(
  credential: string,
  format: CredentialFormat,
  fallback?: { issuerDid?: string; issuerName?: string; title?: string; subjectDid?: string },
): CredentialSummary {
  if (format === 'vc+sd-jwt') {
    const decoded = decodeSdJwtVc(credential)
    const p = decoded.issuerPayload
    const issuerDid = typeof p.iss === 'string' ? p.iss : (fallback?.issuerDid ?? '')
    const subjectDid = typeof p.sub === 'string' ? p.sub : fallback?.subjectDid
    const vct = typeof p.vct === 'string' ? p.vct : (fallback?.title ?? 'Credential')
    const claims: Record<string, unknown> = {}
    for (const [k, v] of Object.entries(p)) claims[k] = v
    for (const d of decoded.disclosures) claims[d.name] = d.value
    return {
      issuerDid,
      issuerName: fallback?.issuerName,
      subjectDid,
      types: [vct],
      title: humanizeCredentialTitle(fallback?.title ?? vct),
      subtitle: extractSubjectSubtitle(claims, fallback?.issuerName),
      selectivelyDisclosable: decoded.disclosures.map((d) => d.name),
      validFrom: typeof p.nbf === 'number' ? new Date(p.nbf * 1000).toISOString() : undefined,
      validUntil: typeof p.exp === 'number' ? new Date(p.exp * 1000).toISOString() : undefined,
    }
  }

  if (format === 'vc-ld') {
    const parsed = JSON.parse(credential) as Record<string, unknown>
    const rawIssuer = parsed.issuer
    const issuerDid =
      typeof rawIssuer === 'string'
        ? rawIssuer
        : isRecord(rawIssuer) && typeof rawIssuer.id === 'string'
          ? rawIssuer.id
          : (fallback?.issuerDid ?? '')
    const issuerName =
      (isRecord(rawIssuer) && typeof rawIssuer.name === 'string' && rawIssuer.name.trim())
        ? rawIssuer.name.trim()
        : fallback?.issuerName
    const subject = isRecord(parsed.credentialSubject) ? parsed.credentialSubject : undefined
    const subjectDid = (typeof subject?.id === 'string' && subject.id.trim()) ? subject.id : fallback?.subjectDid
    const t = parsed.type
    const types = Array.isArray(t) ? t.map(String) : typeof t === 'string' ? [t] : ['VerifiableCredential']
    const rawTitle = fallback?.title ?? types.find((x) => x !== 'VerifiableCredential') ?? 'Credential'
    return {
      issuerDid,
      issuerName,
      subjectDid,
      types,
      title: humanizeCredentialTitle(rawTitle),
      subtitle: extractSubjectSubtitle(subject, issuerName),
      selectivelyDisclosable: [],
      validFrom: typeof parsed.validFrom === 'string' ? parsed.validFrom : undefined,
      validUntil:
        typeof parsed.validUntil === 'string'
          ? parsed.validUntil
          : typeof parsed.expirationDate === 'string'
            ? parsed.expirationDate
            : undefined,
    }
  }

  const parts = credential.split('.')
  if (parts.length !== 3) {
    throw new Error('VC-JWT must have three parts')
  }
  const payload = JSON.parse(b64uDecodeString(parts[1])) as Record<string, unknown>
  const vc = isRecord(payload.vc) ? payload.vc : {}
  const vcIssuer = vc.issuer
  const issuerDid =
    typeof payload.iss === 'string'
      ? payload.iss
      : typeof vcIssuer === 'string'
        ? vcIssuer
        : isRecord(vcIssuer) && typeof vcIssuer.id === 'string'
          ? vcIssuer.id
          : (fallback?.issuerDid ?? '')
  const issuerName =
    (isRecord(vcIssuer) && typeof vcIssuer.name === 'string' && vcIssuer.name.trim())
      ? vcIssuer.name.trim()
      : fallback?.issuerName
  const subject = isRecord(vc.credentialSubject) ? vc.credentialSubject : {}
  const subjectDid = typeof payload.sub === 'string' ? payload.sub : fallback?.subjectDid
  const t = vc.type
  const types = Array.isArray(t) ? t.map(String) : typeof t === 'string' ? [t] : ['VerifiableCredential']
  const rawTitle = fallback?.title ?? types.find((x) => x !== 'VerifiableCredential') ?? 'Credential'
  return {
    issuerDid,
    issuerName,
    subjectDid,
    types,
    title: humanizeCredentialTitle(rawTitle),
    subtitle: extractSubjectSubtitle(subject, issuerName),
    selectivelyDisclosable: [],
    validFrom: typeof payload.nbf === 'number' ? new Date(payload.nbf * 1000).toISOString() : undefined,
    validUntil: typeof payload.exp === 'number' ? new Date(payload.exp * 1000).toISOString() : undefined,
  }
}
