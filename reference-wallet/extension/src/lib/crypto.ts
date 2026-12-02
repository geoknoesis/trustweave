/**
 * Ed25519 + did:key + compact JWS helpers for the TrustWeave Chrome Extension.
 *
 * Uses @noble/ed25519 v3.2.0 and @noble/hashes v2.4.0 with pure standard Web APIs.
 */
import * as ed25519 from '@noble/ed25519'
import { sha512 } from '@noble/hashes/sha2.js'
import bs58 from 'bs58'

// @noble/ed25519 v3 requires SHA-512 to be wired explicitly for synchronous signing/verifying.
if (!ed25519.hashes.sha512) {
  ed25519.hashes.sha512 = sha512
}

/** Raw 32-byte Ed25519 key pair. */
export interface Ed25519KeyPair {
  publicKey: Uint8Array
  privateKey: Uint8Array
}

/** Generate a new Ed25519 key pair using a cryptographically secure RNG. */
export function generateEd25519KeyPair(): Ed25519KeyPair {
  const privateKey = ed25519.utils.randomSecretKey()
  const publicKey = ed25519.getPublicKey(privateKey)
  return { privateKey, publicKey }
}

/**
 * Encode a raw 32-byte Ed25519 public key as a W3C `did:key`.
 * Format: `did:key:z<base58btc(0xED 0x01 || pubkey)>`.
 */
export function publicKeyToDidKey(publicKey: Uint8Array): string {
  if (publicKey.length !== 32) {
    throw new Error(`Ed25519 public key must be 32 bytes, got ${publicKey.length}`)
  }
  const prefixed = new Uint8Array(34)
  prefixed[0] = 0xed
  prefixed[1] = 0x01
  prefixed.set(publicKey, 2)
  return `did:key:z${bs58.encode(prefixed)}`
}

/**
 * Resolve an Ed25519 `did:key` back to its raw 32-byte public key.
 * Throws if the DID is not an Ed25519 `did:key`.
 */
export function didKeyToPublicKey(did: string): Uint8Array {
  if (!did.startsWith('did:key:z')) {
    throw new Error(`Not a did:key: ${did}`)
  }
  const decoded = bs58.decode(did.slice('did:key:z'.length))
  if (decoded.length !== 34 || decoded[0] !== 0xed || decoded[1] !== 0x01) {
    throw new Error(`Not an Ed25519 did:key: ${did}`)
  }
  return decoded.slice(2)
}

/** Return the canonical `did:key:z...#z...` verification method / `kid` for a `did:key`. */
export function canonicalDidKeyKid(did: string): string {
  if (!did.startsWith('did:key:')) return did
  return `${did}#${did.slice('did:key:'.length)}`
}

/** Sign a UTF-8 string payload with an Ed25519 private key. */
export function signEd25519(payload: string, privateKey: Uint8Array): Uint8Array {
  return ed25519.sign(new TextEncoder().encode(payload), privateKey)
}

/** Verify an Ed25519 signature over a UTF-8 string payload. */
export function verifyEd25519(
  signature: Uint8Array,
  payload: string,
  publicKey: Uint8Array,
): boolean {
  return ed25519.verify(signature, new TextEncoder().encode(payload), publicKey)
}

const BASE64_PATTERN = /^[A-Za-z0-9+/]*={0,2}$/

/** Standard base64-encode a byte array. */
export function bytesToBase64(bytes: Uint8Array): string {
  let binary = ''
  const chunk = 0x8000
  for (let i = 0; i < bytes.length; i += chunk) {
    binary += String.fromCharCode(...bytes.subarray(i, i + chunk))
  }
  return btoa(binary)
}

/** Standard base64-decode into a byte array. */
export function base64ToBytes(b64: string): Uint8Array<ArrayBuffer> {
  const trimmed = b64.trim()
  if (trimmed.length === 0) return new Uint8Array(new ArrayBuffer(0))
  if (trimmed.length % 4 !== 0 || !BASE64_PATTERN.test(trimmed)) {
    throw new Error('Malformed base64 string.')
  }
  const binary = atob(trimmed)
  const buf = new ArrayBuffer(binary.length)
  const bytes = new Uint8Array(buf)
  for (let i = 0; i < binary.length; i++) {
    bytes[i] = binary.charCodeAt(i) & 0xff
  }
  return bytes
}

/** Base64url-encode a Uint8Array (RFC 4648 §5, no padding). */
export function b64uEncode(bytes: Uint8Array): string {
  return bytesToBase64(bytes).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '')
}

/** Base64url-decode into a Uint8Array backed by a clean ArrayBuffer. */
export function b64uDecode(s: string): Uint8Array<ArrayBuffer> {
  const padded = s.replace(/-/g, '+').replace(/_/g, '/') + '==='.slice((s.length + 3) % 4)
  const binary = atob(padded)
  const buf = new ArrayBuffer(binary.length)
  const bytes = new Uint8Array(buf)
  for (let i = 0; i < binary.length; i++) {
    bytes[i] = binary.charCodeAt(i) & 0xff
  }
  return bytes
}

/** Encode a UTF-8 string as base64url. */
export function b64uEncodeString(s: string): string {
  return b64uEncode(new TextEncoder().encode(s))
}

/** Decode a base64url string as UTF-8. */
export function b64uDecodeString(s: string): string {
  return new TextDecoder().decode(b64uDecode(s))
}

/**
 * Build a compact JWS (`alg: 'EdDSA'`) over a JSON payload.
 */
export function signJws(
  payload: Record<string, unknown>,
  privateKey: Uint8Array,
  kid: string,
  typ: string = 'JWT',
): string {
  const header = { alg: 'EdDSA', typ, kid }
  const encodedHeader = b64uEncodeString(JSON.stringify(header))
  const encodedPayload = b64uEncodeString(JSON.stringify(payload))
  const signingInput = `${encodedHeader}.${encodedPayload}`
  const signature = signEd25519(signingInput, privateKey)
  return `${signingInput}.${b64uEncode(signature)}`
}

/**
 * Verify a compact JWS (`EdDSA`) and return its parsed JSON payload.
 * Throws if malformed or signature verification fails.
 */
export function verifyJws(
  jws: string,
  publicKey: Uint8Array,
): Record<string, unknown> {
  const parts = jws.split('.')
  if (parts.length !== 3) {
    throw new Error('JWS must have three parts')
  }
  const [encodedHeader, encodedPayload, encodedSignature] = parts
  const signingInput = `${encodedHeader}.${encodedPayload}`
  const signature = b64uDecode(encodedSignature)
  if (!verifyEd25519(signature, signingInput, publicKey)) {
    throw new Error('JWS signature verification failed')
  }
  const parsed = JSON.parse(b64uDecodeString(encodedPayload)) as unknown
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
    throw new Error('JWS payload must be a JSON object')
  }
  return parsed as Record<string, unknown>
}

/** Parse a compact JWS header without verifying the signature. Returns `null` if malformed. */
export function parseJwsHeader(jws: string): Record<string, unknown> | null {
  const parts = jws.split('.')
  if (parts.length !== 3) return null
  try {
    const parsed = JSON.parse(b64uDecodeString(parts[0])) as unknown
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return null
    return parsed as Record<string, unknown>
  } catch {
    return null
  }
}

/**
 * Sign an OpenID4VCI key-possession proof JWT (`typ: 'openid4vci-proof+jwt'`).
 * Matches TrustWeave SaaS `CredentialOfferService` expectations (`iss`, `aud`, `iat`, `nonce`, `kid`).
 */
export function signOid4VciProofJwt(
  holderDid: string,
  privateKey: Uint8Array,
  nonce: string,
  audience: string,
  nowEpochSeconds: number = Math.floor(Date.now() / 1000),
): string {
  const kid = canonicalDidKeyKid(holderDid)
  const payload = {
    iss: holderDid,
    aud: audience,
    iat: nowEpochSeconds,
    nonce,
  }
  return signJws(payload, privateKey, kid, 'openid4vci-proof+jwt')
}
