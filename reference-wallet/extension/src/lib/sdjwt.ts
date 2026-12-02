/**
 * SD-JWT and SD-JWT VC helpers (IETF draft-ietf-oauth-selective-disclosure-jwt & sd-jwt-vc).
 *
 * Compact format: `<issuer-jwt>~<disclosure1>~<disclosure2>~...~[<kb-jwt>]`
 */
import { sha256 } from '@noble/hashes/sha2.js'
import {
  b64uDecodeString,
  b64uEncode,
  b64uEncodeString,
  signJws,
} from './crypto'

const textEncoder = new TextEncoder()

function sha256OfString(s: string): Uint8Array {
  return sha256(textEncoder.encode(s))
}

/** SD-JWT spec hash function (`_sd_alg = "sha-256"`): `base64url(SHA-256(disclosure))`. */
export function disclosureHash(disclosure: string): string {
  return b64uEncode(sha256OfString(disclosure))
}

function randomSalt(): string {
  const bytes = new Uint8Array(16)
  globalThis.crypto.getRandomValues(bytes)
  return b64uEncode(bytes)
}

/** Build one object-property disclosure: `base64url(JSON.stringify([salt, name, value]))`. */
export function createObjectDisclosure(
  name: string,
  value: unknown,
): { disclosure: string; hash: string; salt: string } {
  const salt = randomSalt()
  const disclosure = b64uEncodeString(JSON.stringify([salt, name, value]))
  return { disclosure, hash: disclosureHash(disclosure), salt }
}

/** Parse a disclosure back into `[salt, name, value]`. */
export function parseDisclosure(d: string): [string, string, unknown] {
  const arr: unknown = JSON.parse(b64uDecodeString(d))
  if (
    !Array.isArray(arr) ||
    arr.length !== 3 ||
    typeof arr[0] !== 'string' ||
    !arr[0] ||
    typeof arr[1] !== 'string' ||
    !arr[1] ||
    ['_sd', '...', '__proto__', 'constructor', 'prototype'].includes(arr[1])
  ) {
    throw new Error('Object disclosure must contain a string salt and a supported string claim name')
  }
  return [arr[0], arr[1], arr[2]]
}

export interface SelectivelyDisclosableClaim {
  name: string
  value: unknown
}

export interface DecodedSdJwtVc {
  issuerJwt: string
  issuerPayload: Record<string, unknown>
  disclosures: Array<{ raw: string; name: string; value: unknown; hash: string }>
  kbJwt?: string
}

/**
 * Issue an SD-JWT VC (used by tests and local verification fixtures).
 */
export function issueSdJwtVc(args: {
  issuerDid: string
  issuerPrivateKey: Uint8Array
  issuerKid: string
  holderDid: string
  alwaysVisible: Record<string, unknown>
  selectivelyDisclosable: SelectivelyDisclosableClaim[]
  vct: string
  now: number
  oneYear?: number
}): string {
  const oneYear = args.oneYear ?? 365 * 24 * 60 * 60
  const disclosures: string[] = []
  const sdHashes: string[] = []
  const reserved = new Set([
    'iss', 'iat', 'nbf', 'exp', 'vct', 'sub', 'cnf',
    '_sd', '_sd_alg', '...', '__proto__', 'constructor', 'prototype',
  ])
  if (Object.keys(args.alwaysVisible).some((name) => reserved.has(name))) {
    throw new Error('Always-visible claims cannot override issuer or holder binding')
  }
  const names = new Set<string>()
  for (const c of args.selectivelyDisclosable) {
    if (!c.name || reserved.has(c.name) || names.has(c.name) || Object.hasOwn(args.alwaysVisible, c.name)) {
      throw new Error('Selective claims must be unique and must not overlap always-visible or reserved claims')
    }
    names.add(c.name)
    const d = createObjectDisclosure(c.name, c.value)
    disclosures.push(d.disclosure)
    sdHashes.push(d.hash)
  }

  const payload = {
    iss: args.issuerDid,
    iat: args.now,
    nbf: args.now,
    exp: args.now + oneYear,
    vct: args.vct,
    sub: args.holderDid,
    cnf: { kid: args.holderDid },
    _sd: sdHashes,
    _sd_alg: 'sha-256',
    ...args.alwaysVisible,
  }

  const issuerJwt = signJws(payload, args.issuerPrivateKey, args.issuerKid, 'vc+sd-jwt')
  return [issuerJwt, ...disclosures, ''].join('~')
}

/**
 * Decode an SD-JWT VC into its issuer JWT, disclosures, and optional KB-JWT (without verifying).
 */
export function decodeSdJwtVc(sdJwtVc: string): DecodedSdJwtVc {
  const parts = sdJwtVc.split('~')
  if (parts.length < 1 || !parts[0]) {
    throw new Error('Empty SD-JWT VC')
  }
  const issuerJwt = parts[0]
  let kbJwt: string | undefined
  let lastIdx = parts.length - 1
  if (lastIdx > 0 && parts[lastIdx].includes('.')) {
    kbJwt = parts[lastIdx]
    lastIdx -= 1
  }
  const disclosureSegments = parts.slice(1, lastIdx + 1).filter((p) => p.length > 0)
  const disclosures = disclosureSegments.map((raw) => {
    const [, name, value] = parseDisclosure(raw)
    return { raw, name, value, hash: disclosureHash(raw) }
  })

  const jwtParts = issuerJwt.split('.')
  if (jwtParts.length !== 3) {
    throw new Error('Issuer JWT must have three parts')
  }
  const issuerPayload = JSON.parse(b64uDecodeString(jwtParts[1])) as Record<string, unknown>
  return { issuerJwt, issuerPayload, disclosures, kbJwt }
}

/**
 * Build a holder presentation from an SD-JWT VC, retaining only the selected disclosure claim names
 * and appending a holder-signed `kb+jwt` covering `nonce`, `aud`, `iat`, and `sd_hash`.
 */
export function buildSdJwtPresentation(args: {
  sdJwtVc: string
  selectDisclose: string[]
  holderPrivateKey: Uint8Array
  holderDid: string
  audience: string
  nonce: string
  now?: number
}): string {
  const decoded = decodeSdJwtVc(args.sdJwtVc)
  const selectedSet = new Set(args.selectDisclose)
  const selected = decoded.disclosures
    .filter((d) => selectedSet.has(d.name))
    .map((d) => d.raw)

  const prefix = [decoded.issuerJwt, ...selected, ''].join('~')
  const sdHash = b64uEncode(sha256OfString(prefix))
  const now = args.now ?? Math.floor(Date.now() / 1000)

  const kbPayload = {
    iat: now,
    aud: args.audience,
    nonce: args.nonce,
    sd_hash: sdHash,
  }
  const kbJwt = signJws(kbPayload, args.holderPrivateKey, args.holderDid, 'kb+jwt')
  return prefix + kbJwt
}
