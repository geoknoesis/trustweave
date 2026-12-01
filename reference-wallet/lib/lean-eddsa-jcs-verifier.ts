/**
 * Lean W3C Verifiable Credentials 2.0 Data Integrity (`eddsa-jcs-2022`) Verifier & Signer
 * for the Web Reference Wallet.
 *
 * Parity with `reference-wallet/expo/lib/leanEddsaJcsVerifier.ts`.
 *
 * Implements:
 *  - RFC 8785 JSON Canonicalization Scheme (JCS) — pure ES2015 serialization, zero extra deps.
 *  - W3C Data Integrity v1.0 & EdDSA Cryptosuites v1.0 (`eddsa-jcs-2022`), including
 *    proof sets and `previousProof` proof chains (§2.3).
 *  - Ed25519 `did:key` resolution and optional custom `resolvePublicKey` hook (`did:web`, etc.).
 *  - W3C VC 2.0 / 1.1 temporal window (`validFrom`, `validUntil`, `expirationDate`, `proof.expires`),
 *    holder binding (`credentialSubject.id`), and optional fail-closed `IssuerTrustPolicy`.
 */
import * as ed25519 from '@noble/ed25519'
import { sha256, sha512 } from '@noble/hashes/sha2.js'
import bs58 from 'bs58'
import { didKeyToPublicKey } from './crypto'
import type { IssuerTrustPolicy } from './credential-verification'

// Ensure synchronous SHA-512 is wired even if this module is imported standalone (@noble/ed25519 v3).
if (!ed25519.hashes.sha512) {
  ed25519.hashes.sha512 = sha512
}

export const VC_2_0_CONTEXT = 'https://www.w3.org/ns/credentials/v2'
export const DATA_INTEGRITY_PROOF_TYPE = 'DataIntegrityProof'
export const EDDSA_JCS_2022_CRYPTOSUITE = 'eddsa-jcs-2022'
export const DEFAULT_CLOCK_SKEW_SECONDS = 60
export const MAX_CREDENTIAL_BYTES = 1_048_576
const MAX_JCS_DEPTH = 64

const textEncoder = new TextEncoder()

export type PublicKeyResolver = (
  verificationMethod: string,
  issuerDid: string,
) => Uint8Array | null | undefined

export interface LeanVc2VerifyOptions {
  /** Require `"https://www.w3.org/ns/credentials/v2"` in `@context`. Defaults to `true`. */
  requireVc2Context?: boolean
  /** Expected `proof.proofPurpose`. Defaults to `'assertionMethod'`. */
  expectedProofPurpose?: string
  /** If set, every proof's `challenge` must match exactly. */
  expectedChallenge?: string
  /** If set, every proof's `domain` must match (string equality or array inclusion). */
  expectedDomain?: string
  /** If set, validates `credentialSubject.id` matches this holder DID when present. */
  holderDid?: string
  /** Optional issuer trust policy checked AFTER cryptographic verification. */
  issuerPolicy?: IssuerTrustPolicy
  /** Clock skew tolerance in seconds. Defaults to `60`. */
  clockSkewSeconds?: number
  /** Current time override in epoch seconds (for deterministic tests). */
  nowEpochSeconds?: number
  /** Optional custom public key resolver (e.g. for `did:web` or pre-resolved DID docs). */
  resolvePublicKey?: PublicKeyResolver
}

export type LeanVc2ErrorCode =
  | 'SIZE_LIMIT_EXCEEDED'
  | 'MALFORMED_JSON'
  | 'INVALID_STRUCTURE'
  | 'MISSING_VC2_CONTEXT'
  | 'MISSING_PROOF'
  | 'UNSUPPORTED_CRYPTOSUITE'
  | 'INVALID_PROOF_PURPOSE'
  | 'PROOF_EXPIRED'
  | 'CHALLENGE_MISMATCH'
  | 'DOMAIN_MISMATCH'
  | 'UNRESOLVED_VERIFICATION_METHOD'
  | 'VERIFICATION_METHOD_MISMATCH'
  | 'INVALID_PROOF_VALUE'
  | 'INVALID_SIGNATURE'
  | 'INVALID_PROOF_CHAIN'
  | 'INVALID_DATE'
  | 'CREDENTIAL_EXPIRED'
  | 'CREDENTIAL_NOT_YET_VALID'
  | 'INCONSISTENT_VALIDITY_INTERVAL'
  | 'HOLDER_MISMATCH'
  | 'UNTRUSTED_ISSUER'

export type LeanVc2VerificationResult =
  | {
      valid: true
      issuerDid: string
      subjectDid?: string
      types: string[]
      cryptosuite: typeof EDDSA_JCS_2022_CRYPTOSUITE
      proofCount: number
      verificationMethods: string[]
      validFromEpoch?: number
      validUntilEpoch?: number
    }
  | {
      valid: false
      code: LeanVc2ErrorCode
      reason: string
      issuerDid?: string
    }

export interface LeanVc2SignOptions {
  proofPurpose?: string
  created?: string
  id?: string
  expires?: string
  domain?: string | string[]
  challenge?: string
  nonce?: string
  /** Reference prior proof ID(s) when creating a chained proof (W3C Data Integrity §2.3). */
  previousProof?: string | string[]
  /** Optional extra proof fields (excluding `proofValue`). */
  additionalProofProperties?: Record<string, unknown>
}

const isRecord = (value: unknown): value is Record<string, unknown> =>
  Boolean(value) && typeof value === 'object' && !Array.isArray(value)

// ---------------------------------------------------------------------------
// RFC 8785 JSON Canonicalization Scheme (JCS)
// ---------------------------------------------------------------------------

/**
 * Canonicalize a JSON-compatible value according to RFC 8785 (JCS).
 *
 * - Primitives follow ES2015 JSON serialization (`-0` normalized to `"0"`, non-finite numbers rejected).
 * - Strings are escaped via ES2015 `JSON.stringify`.
 * - Arrays preserve order (`undefined` elements become `"null"`).
 * - Object keys are sorted strictly by UTF-16 code units; `undefined` properties are omitted.
 * - Zero insignificant whitespace.
 */
export function canonicalizeJcs(value: unknown): string {
  return serializeJcs(value, 0)
}

function serializeJcs(value: unknown, depth: number): string {
  if (depth > MAX_JCS_DEPTH) {
    throw new Error(`JCS canonicalization exceeded maximum nesting depth (${MAX_JCS_DEPTH})`)
  }
  if (value === null) return 'null'

  const type = typeof value
  if (type === 'boolean') return value ? 'true' : 'false'

  if (type === 'number') {
    if (!Number.isFinite(value as number)) {
      throw new Error(`JCS does not permit non-finite number: ${String(value)}`)
    }
    if (Object.is(value, -0)) return '0'
    return JSON.stringify(value)
  }

  if (type === 'string') {
    return JSON.stringify(value)
  }

  if (type === 'undefined' || type === 'function' || type === 'symbol' || type === 'bigint') {
    throw new Error(`JCS cannot serialize value of type ${type}`)
  }

  if (typeof (value as { toJSON?: unknown }).toJSON === 'function') {
    const converted = (value as { toJSON: () => unknown }).toJSON()
    if (converted !== value) {
      return serializeJcs(converted, depth + 1)
    }
  }

  if (Array.isArray(value)) {
    const parts: string[] = new Array(value.length)
    for (let i = 0; i < value.length; i++) {
      const item = value[i]
      if (item === undefined || typeof item === 'function' || typeof item === 'symbol') {
        parts[i] = 'null'
      } else {
        parts[i] = serializeJcs(item, depth + 1)
      }
    }
    return `[${parts.join(',')}]`
  }

  const obj = value as Record<string, unknown>
  const keys = Object.keys(obj).sort((a, b) => (a < b ? -1 : a > b ? 1 : 0))
  const entries: string[] = []
  for (const key of keys) {
    const prop = obj[key]
    if (prop === undefined || typeof prop === 'function' || typeof prop === 'symbol') {
      continue
    }
    entries.push(`${JSON.stringify(key)}:${serializeJcs(prop, depth + 1)}`)
  }
  return `{${entries.join(',')}}`
}

// ---------------------------------------------------------------------------
// Internal helpers
// ---------------------------------------------------------------------------

function concatBytes(a: Uint8Array, b: Uint8Array): Uint8Array {
  const out = new Uint8Array(a.length + b.length)
  out.set(a, 0)
  out.set(b, a.length)
  return out
}

function computeVerifyData(
  proofConfig: Record<string, unknown>,
  docToVerify: Record<string, unknown>,
): Uint8Array {
  const proofHash = sha256(textEncoder.encode(canonicalizeJcs(proofConfig)))
  const docHash = sha256(textEncoder.encode(canonicalizeJcs(docToVerify)))
  return concatBytes(proofHash, docHash)
}

function parseIsoEpochSeconds(
  field: string,
  value: unknown,
): { ok: true; epoch: number | undefined } | { ok: false; reason: string } {
  if (value === undefined || value === null) return { ok: true, epoch: undefined }
  if (typeof value !== 'string' || !value.trim()) {
    return { ok: false, reason: `Invalid credential ${field} date` }
  }
  const ms = Date.parse(value)
  if (!Number.isFinite(ms)) {
    return { ok: false, reason: `Invalid credential ${field} date` }
  }
  return { ok: true, epoch: Math.floor(ms / 1000) }
}

function normalizePreviousProof(
  value: unknown,
): { ok: true; ids: string[] } | { ok: false; reason: string } {
  if (value === undefined) return { ok: true, ids: [] }
  if (typeof value === 'string') {
    if (!value.trim()) {
      return { ok: false, reason: 'proof.previousProof must not be empty' }
    }
    return { ok: true, ids: [value] }
  }
  if (Array.isArray(value)) {
    if (value.length === 0 || value.some((v) => typeof v !== 'string' || !v.trim())) {
      return { ok: false, reason: 'proof.previousProof array must contain non-empty strings' }
    }
    return { ok: true, ids: value as string[] }
  }
  return { ok: false, reason: 'proof.previousProof must be a string or string array' }
}

function topologicalOrderProofs(
  proofs: Record<string, unknown>[],
):
  | { ok: true; ordered: Array<{ proof: Record<string, unknown>; prevIds: string[] }> }
  | { ok: false; reason: string } {
  const byId = new Map<string, number>()
  const prevByIndex: string[][] = new Array(proofs.length)

  for (let i = 0; i < proofs.length; i++) {
    const p = proofs[i]
    if (p.id !== undefined) {
      if (typeof p.id !== 'string' || !p.id.trim()) {
        return { ok: false, reason: 'proof.id must be a non-empty string when present' }
      }
      if (byId.has(p.id)) {
        return { ok: false, reason: `Duplicate proof.id '${p.id}' in proof set` }
      }
      byId.set(p.id, i)
    }
    const prev = normalizePreviousProof(p.previousProof)
    if (!prev.ok) return prev
    prevByIndex[i] = prev.ids
  }

  for (let i = 0; i < proofs.length; i++) {
    for (const prevId of prevByIndex[i]) {
      if (!byId.has(prevId)) {
        return { ok: false, reason: `Proof chain references unknown previousProof '${prevId}'` }
      }
    }
  }

  const visited = new Set<number>()
  const visiting = new Set<number>()
  const ordered: Array<{ proof: Record<string, unknown>; prevIds: string[] }> = []

  const visit = (idx: number): boolean => {
    if (visited.has(idx)) return true
    if (visiting.has(idx)) return false
    visiting.add(idx)
    for (const prevId of prevByIndex[idx]) {
      const depIdx = byId.get(prevId)
      if (depIdx === undefined || !visit(depIdx)) return false
    }
    visiting.delete(idx)
    visited.add(idx)
    ordered.push({ proof: proofs[idx], prevIds: prevByIndex[idx] })
    return true
  }

  for (let i = 0; i < proofs.length; i++) {
    if (!visit(i)) {
      return { ok: false, reason: 'Cyclic previousProof reference in DataIntegrityProof chain' }
    }
  }

  return { ok: true, ordered }
}

function resolveVerificationPublicKey(
  verificationMethod: string,
  issuerDid: string,
  customResolver?: PublicKeyResolver,
):
  | { ok: true; publicKey: Uint8Array }
  | { ok: false; code: 'VERIFICATION_METHOD_MISMATCH' | 'UNRESOLVED_VERIFICATION_METHOD'; reason: string } {
  if (customResolver) {
    const resolved = customResolver(verificationMethod, issuerDid)
    if (resolved instanceof Uint8Array) {
      if (resolved.length !== 32) {
        return {
          ok: false,
          code: 'UNRESOLVED_VERIFICATION_METHOD',
          reason: `Resolved Ed25519 public key must be 32 bytes, got ${resolved.length}`,
        }
      }
      return { ok: true, publicKey: resolved }
    }
  }

  if (issuerDid.startsWith('did:key:')) {
    const canonicalVm = `${issuerDid}#${issuerDid.slice('did:key:'.length)}`
    if (verificationMethod !== issuerDid && verificationMethod !== canonicalVm) {
      return {
        ok: false,
        code: 'VERIFICATION_METHOD_MISMATCH',
        reason: 'Proof verificationMethod does not match the credential issuer did:key',
      }
    }
    try {
      return { ok: true, publicKey: didKeyToPublicKey(issuerDid) }
    } catch {
      return {
        ok: false,
        code: 'UNRESOLVED_VERIFICATION_METHOD',
        reason: `Could not extract Ed25519 public key from issuer ${issuerDid}`,
      }
    }
  }

  return {
    ok: false,
    code: 'UNRESOLVED_VERIFICATION_METHOD',
    reason: `Could not resolve verificationMethod '${verificationMethod}' for issuer '${issuerDid}'`,
  }
}

function decodeMultibaseEd25519Signature(
  proofValue: unknown,
): { ok: true; signature: Uint8Array } | { ok: false; reason: string } {
  if (typeof proofValue !== 'string' || !proofValue.startsWith('z') || proofValue.length < 2) {
    return { ok: false, reason: 'proofValue must be a multibase base58btc (z...) string' }
  }
  try {
    const bytes = bs58.decode(proofValue.slice(1))
    if (bytes.length !== 64) {
      return {
        ok: false,
        reason: `Ed25519 signature must be 64 bytes, got ${bytes.length}`,
      }
    }
    return { ok: true, signature: bytes }
  } catch {
    return { ok: false, reason: 'proofValue contains invalid base58btc encoding' }
  }
}

// ---------------------------------------------------------------------------
// Public API: Verify & Sign
// ---------------------------------------------------------------------------

/**
 * Verify a W3C Verifiable Credential with `DataIntegrityProof` (`eddsa-jcs-2022`).
 *
 * Returns a structured `LeanVc2VerificationResult` (never throws on untrusted input).
 */
export function verifyLeanVc2EddsaJcs(
  input: string | Record<string, unknown>,
  options: LeanVc2VerifyOptions = {},
): LeanVc2VerificationResult {
  let doc: unknown
  if (typeof input === 'string') {
    if (textEncoder.encode(input).byteLength > MAX_CREDENTIAL_BYTES) {
      return {
        valid: false,
        code: 'SIZE_LIMIT_EXCEEDED',
        reason: 'Credential exceeds the 1 MiB import limit',
      }
    }
    try {
      doc = JSON.parse(input)
    } catch {
      return {
        valid: false,
        code: 'MALFORMED_JSON',
        reason: 'Credential JSON is malformed',
      }
    }
  } else {
    doc = input
  }

  if (!isRecord(doc)) {
    return {
      valid: false,
      code: 'INVALID_STRUCTURE',
      reason: 'Credential payload is not a JSON object',
    }
  }

  // 1. Validate @context
  const requireVc2Context = options.requireVc2Context ?? true
  const rawContext = doc['@context']
  let contextStrings: string[] = []
  if (typeof rawContext === 'string') {
    if (!rawContext.trim()) {
      return { valid: false, code: 'INVALID_STRUCTURE', reason: 'Credential @context is empty' }
    }
    contextStrings = [rawContext]
  } else if (Array.isArray(rawContext)) {
    if (rawContext.length === 0) {
      return { valid: false, code: 'INVALID_STRUCTURE', reason: 'Credential @context array is empty' }
    }
    contextStrings = rawContext.filter((item): item is string => typeof item === 'string')
  } else if (requireVc2Context || rawContext !== undefined) {
    return {
      valid: false,
      code: requireVc2Context ? 'MISSING_VC2_CONTEXT' : 'INVALID_STRUCTURE',
      reason: 'Credential @context must be a string or non-empty array',
    }
  }

  if (requireVc2Context && !contextStrings.includes(VC_2_0_CONTEXT)) {
    return {
      valid: false,
      code: 'MISSING_VC2_CONTEXT',
      reason: `Credential @context must include ${VC_2_0_CONTEXT}`,
    }
  }

  // 2. Validate type
  if (
    !Array.isArray(doc.type) ||
    doc.type.length === 0 ||
    doc.type.some((t) => typeof t !== 'string' || !t.trim()) ||
    !doc.type.includes('VerifiableCredential')
  ) {
    return {
      valid: false,
      code: 'INVALID_STRUCTURE',
      reason: 'Credential type must be an array containing "VerifiableCredential"',
    }
  }
  const types = doc.type as string[]

  // 3. Validate issuer
  const issuerDid =
    typeof doc.issuer === 'string'
      ? doc.issuer.trim()
      : isRecord(doc.issuer) && typeof doc.issuer.id === 'string'
        ? doc.issuer.id.trim()
        : ''
  if (!issuerDid) {
    return {
      valid: false,
      code: 'INVALID_STRUCTURE',
      reason: 'Credential issuer is missing',
    }
  }

  // 4. Validate credentialSubject
  let subjects: Record<string, unknown>[]
  if (isRecord(doc.credentialSubject)) {
    subjects = [doc.credentialSubject]
  } else if (
    Array.isArray(doc.credentialSubject) &&
    doc.credentialSubject.length > 0 &&
    doc.credentialSubject.every(isRecord)
  ) {
    subjects = doc.credentialSubject
  } else {
    return {
      valid: false,
      code: 'INVALID_STRUCTURE',
      reason: 'Credential credentialSubject must be an object or non-empty array of objects',
      issuerDid,
    }
  }

  // 5. Extract proofs & resolve proof chain order
  let proofs: Record<string, unknown>[]
  if (isRecord(doc.proof)) {
    proofs = [doc.proof]
  } else if (Array.isArray(doc.proof) && doc.proof.length > 0 && doc.proof.every(isRecord)) {
    proofs = doc.proof
  } else {
    return {
      valid: false,
      code: 'MISSING_PROOF',
      reason: 'Credential proof is missing or malformed',
      issuerDid,
    }
  }

  const orderedResult = topologicalOrderProofs(proofs)
  if (!orderedResult.ok) {
    return {
      valid: false,
      code: 'INVALID_PROOF_CHAIN',
      reason: orderedResult.reason,
      issuerDid,
    }
  }

  const now = options.nowEpochSeconds ?? Math.floor(Date.now() / 1000)
  const skew = Math.max(0, options.clockSkewSeconds ?? DEFAULT_CLOCK_SKEW_SECONDS)
  const expectedPurpose = options.expectedProofPurpose ?? 'assertionMethod'

  const { proof: _omittedProof, ...unsecuredDoc } = doc
  const verifiedById = new Map<string, Record<string, unknown>>()
  const verificationMethods: string[] = []

  // 6. Verify every proof in topological order
  for (const { proof, prevIds } of orderedResult.ordered) {
    if (proof.type !== DATA_INTEGRITY_PROOF_TYPE || proof.cryptosuite !== EDDSA_JCS_2022_CRYPTOSUITE) {
      return {
        valid: false,
        code: 'UNSUPPORTED_CRYPTOSUITE',
        reason: `Unsupported proof type/cryptosuite: ${String(proof.type)} / ${String(proof.cryptosuite)}`,
        issuerDid,
      }
    }

    if (proof.proofPurpose !== expectedPurpose) {
      return {
        valid: false,
        code: 'INVALID_PROOF_PURPOSE',
        reason: `Proof purpose '${String(proof.proofPurpose)}' rejected; expected '${expectedPurpose}'`,
        issuerDid,
      }
    }

    const createdParsed = parseIsoEpochSeconds('proof.created', proof.created)
    if (!createdParsed.ok) {
      return { valid: false, code: 'INVALID_DATE', reason: createdParsed.reason, issuerDid }
    }

    const proofExpiresParsed = parseIsoEpochSeconds('proof.expires', proof.expires)
    if (!proofExpiresParsed.ok) {
      return { valid: false, code: 'INVALID_DATE', reason: proofExpiresParsed.reason, issuerDid }
    }
    if (proofExpiresParsed.epoch !== undefined && proofExpiresParsed.epoch <= now - skew) {
      return {
        valid: false,
        code: 'PROOF_EXPIRED',
        reason: 'DataIntegrityProof has expired.',
        issuerDid,
      }
    }

    if (options.expectedChallenge !== undefined && proof.challenge !== options.expectedChallenge) {
      return {
        valid: false,
        code: 'CHALLENGE_MISMATCH',
        reason: 'Proof challenge mismatch',
        issuerDid,
      }
    }

    if (options.expectedDomain !== undefined) {
      const domainMatches =
        proof.domain === options.expectedDomain ||
        (Array.isArray(proof.domain) && proof.domain.includes(options.expectedDomain))
      if (!domainMatches) {
        return {
          valid: false,
          code: 'DOMAIN_MISMATCH',
          reason: 'Proof domain mismatch',
          issuerDid,
        }
      }
    }

    if (typeof proof.verificationMethod !== 'string' || !proof.verificationMethod.trim()) {
      return {
        valid: false,
        code: 'UNRESOLVED_VERIFICATION_METHOD',
        reason: 'Proof verificationMethod is missing',
        issuerDid,
      }
    }
    const vm = proof.verificationMethod

    const keyResult = resolveVerificationPublicKey(vm, issuerDid, options.resolvePublicKey)
    if (!keyResult.ok) {
      return {
        valid: false,
        code: keyResult.code,
        reason: keyResult.reason,
        issuerDid,
      }
    }

    const sigResult = decodeMultibaseEd25519Signature(proof.proofValue)
    if (!sigResult.ok) {
      return {
        valid: false,
        code: 'INVALID_PROOF_VALUE',
        reason: sigResult.reason,
        issuerDid,
      }
    }

    // Build docToVerify (including prior verified proofs when previousProof is present)
    let docToVerify: Record<string, unknown>
    if (prevIds.length > 0) {
      const priorProofObjs = prevIds.map((id) => verifiedById.get(id)!)
      docToVerify = {
        ...unsecuredDoc,
        proof: priorProofObjs.length === 1 ? priorProofObjs[0] : priorProofObjs,
      }
    } else {
      docToVerify = unsecuredDoc
    }

    // proofConfig = shallow copy of proof without proofValue (no @context injection per eddsa-jcs-2022)
    const { proofValue: _omittedProofValue, ...proofConfig } = proof

    let verifyData: Uint8Array
    try {
      verifyData = computeVerifyData(proofConfig, docToVerify)
    } catch (err) {
      return {
        valid: false,
        code: 'INVALID_STRUCTURE',
        reason: err instanceof Error ? err.message : 'Failed to canonicalize credential for verification',
        issuerDid,
      }
    }

    let signatureOk = false
    try {
      signatureOk = ed25519.verify(sigResult.signature, verifyData, keyResult.publicKey)
    } catch {
      signatureOk = false
    }
    if (!signatureOk) {
      return {
        valid: false,
        code: 'INVALID_SIGNATURE',
        reason: 'Ed25519 signature verification failed',
        issuerDid,
      }
    }

    if (typeof proof.id === 'string' && proof.id.length > 0) {
      verifiedById.set(proof.id, proof)
    }
    verificationMethods.push(vm)
  }

  // 7. Validate credential temporal window
  const validFromRes = parseIsoEpochSeconds('validFrom', doc.validFrom)
  if (!validFromRes.ok) {
    return { valid: false, code: 'INVALID_DATE', reason: validFromRes.reason, issuerDid }
  }
  const validUntilRes = parseIsoEpochSeconds('validUntil', doc.validUntil)
  if (!validUntilRes.ok) {
    return { valid: false, code: 'INVALID_DATE', reason: validUntilRes.reason, issuerDid }
  }
  const expirationDateRes = parseIsoEpochSeconds('expirationDate', doc.expirationDate)
  if (!expirationDateRes.ok) {
    return { valid: false, code: 'INVALID_DATE', reason: expirationDateRes.reason, issuerDid }
  }

  const validFrom = validFromRes.epoch
  const validUntil = validUntilRes.epoch
  const expirationDate = expirationDateRes.epoch
  const effectiveExpiry =
    validUntil !== undefined && expirationDate !== undefined
      ? Math.min(validUntil, expirationDate)
      : (validUntil ?? expirationDate)

  if (validFrom !== undefined && effectiveExpiry !== undefined && validFrom >= effectiveExpiry) {
    return {
      valid: false,
      code: 'INCONSISTENT_VALIDITY_INTERVAL',
      reason: 'Inconsistent credential validity interval',
      issuerDid,
    }
  }
  if (effectiveExpiry !== undefined && effectiveExpiry <= now - skew) {
    return {
      valid: false,
      code: 'CREDENTIAL_EXPIRED',
      reason: 'This credential has expired.',
      issuerDid,
    }
  }
  if (validFrom !== undefined && validFrom > now + skew) {
    return {
      valid: false,
      code: 'CREDENTIAL_NOT_YET_VALID',
      reason: 'This credential is not valid yet.',
      issuerDid,
    }
  }

  // 8. Validate holder binding (optional)
  const subjectIds = subjects
    .map((s) => (typeof s.id === 'string' && s.id.trim() ? s.id.trim() : undefined))
    .filter((id): id is string => id !== undefined)
  const subjectDid = subjectIds[0]

  if (options.holderDid !== undefined && subjectIds.length > 0 && !subjectIds.includes(options.holderDid)) {
    return {
      valid: false,
      code: 'HOLDER_MISMATCH',
      reason: `Credential is bound to ${subjectDid ?? 'another holder'}, not to this wallet's holder ${options.holderDid}`,
      issuerDid,
    }
  }

  // 9. Validate issuer trust policy (AFTER cryptographic verification)
  if (options.issuerPolicy && !options.issuerPolicy.isTrusted(issuerDid)) {
    return {
      valid: false,
      code: 'UNTRUSTED_ISSUER',
      reason: `Issuer ${issuerDid} is not trusted by this wallet`,
      issuerDid,
    }
  }

  return {
    valid: true,
    issuerDid,
    subjectDid,
    types,
    cryptosuite: EDDSA_JCS_2022_CRYPTOSUITE,
    proofCount: orderedResult.ordered.length,
    verificationMethods,
    validFromEpoch: validFrom,
    validUntilEpoch: effectiveExpiry,
  }
}

/**
 * Sign an unsecured W3C Verifiable Credential (or append a proof / chained proof)
 * using W3C Data Integrity `eddsa-jcs-2022`.
 */
export function signLeanVc2EddsaJcs(
  unsecuredDoc: Record<string, unknown>,
  privateKey: Uint8Array,
  verificationMethod: string,
  options: LeanVc2SignOptions = {},
): Record<string, unknown> {
  const existingProofs: Record<string, unknown>[] = isRecord(unsecuredDoc.proof)
    ? [unsecuredDoc.proof]
    : Array.isArray(unsecuredDoc.proof)
      ? unsecuredDoc.proof.filter(isRecord)
      : []

  const { proof: _existingProof, ...baseDoc } = unsecuredDoc

  const prevRes = normalizePreviousProof(options.previousProof)
  if (!prevRes.ok) {
    throw new Error(prevRes.reason)
  }

  let docToSign: Record<string, unknown>
  if (prevRes.ids.length > 0) {
    const byId = new Map<string, Record<string, unknown>>()
    for (const p of existingProofs) {
      if (typeof p.id === 'string' && p.id.length > 0) {
        byId.set(p.id, p)
      }
    }
    const priorProofs = prevRes.ids.map((id) => {
      const found = byId.get(id)
      if (!found) {
        throw new Error(`Cannot sign chained proof: previousProof '${id}' not found on document`)
      }
      return found
    })
    docToSign = {
      ...baseDoc,
      proof: priorProofs.length === 1 ? priorProofs[0] : priorProofs,
    }
  } else {
    docToSign = baseDoc
  }

  const proofConfig: Record<string, unknown> = {
    type: DATA_INTEGRITY_PROOF_TYPE,
    cryptosuite: EDDSA_JCS_2022_CRYPTOSUITE,
    created: options.created ?? new Date().toISOString(),
    verificationMethod,
    proofPurpose: options.proofPurpose ?? 'assertionMethod',
  }

  if (options.id !== undefined) proofConfig.id = options.id
  if (options.expires !== undefined) proofConfig.expires = options.expires
  if (options.domain !== undefined) proofConfig.domain = options.domain
  if (options.challenge !== undefined) proofConfig.challenge = options.challenge
  if (options.nonce !== undefined) proofConfig.nonce = options.nonce
  if (options.previousProof !== undefined) proofConfig.previousProof = options.previousProof
  if (options.additionalProofProperties) {
    for (const [k, v] of Object.entries(options.additionalProofProperties)) {
      if (k !== 'proofValue' && v !== undefined) {
        proofConfig[k] = v
      }
    }
  }

  const signData = computeVerifyData(proofConfig, docToSign)
  const signature = ed25519.sign(signData, privateKey)
  const proof: Record<string, unknown> = {
    ...proofConfig,
    proofValue: `z${bs58.encode(signature)}`,
  }

  if (existingProofs.length === 0) {
    return { ...baseDoc, proof }
  }
  return { ...baseDoc, proof: [...existingProofs, proof] }
}
