/**
 * At-rest and backup encryption helpers for the Expo mobile wallet.
 *
 * Uses:
 *  - AES-256-GCM from the vendored, security-audited `node-forge` submodules
 *    (`forge`, `aes`, `cipher` — pure JS, no Node `crypto`/`buffer` imports).
 *  - PBKDF2-HMAC-SHA256 (100,000 iterations) from `@noble/hashes/pbkdf2.js`.
 *  - Cryptographically secure randomness from `expo-crypto` (`getRandomBytes`).
 *  - Random 256-bit Data Encryption Key (DEK) stored in `expo-secure-store`
 *    under `trustweave.wallet.storage_dek.v1` (44 bytes base64 — well under
 *    Android's ~2 KB SecureStore per-key limit).
 */
import { pbkdf2Async } from '@noble/hashes/pbkdf2.js'
import { sha256 } from '@noble/hashes/sha2.js'
import * as ExpoCrypto from 'expo-crypto'
import * as SecureStore from 'expo-secure-store'
import { Platform } from 'react-native'

interface ForgeByteBuffer {
  getBytes(): string
}

interface ForgeCipher {
  start(options: {
    iv: string
    tagLength?: number
    tag?: ForgeByteBuffer
    additionalData?: string
  }): void
  update(input: ForgeByteBuffer): void
  finish(): boolean
  output: ForgeByteBuffer
  mode: {
    tag: ForgeByteBuffer
  }
}

interface ForgeMinimal {
  cipher: {
    createCipher(algorithm: 'AES-GCM', key: string): ForgeCipher
    createDecipher(algorithm: 'AES-GCM', key: string): ForgeCipher
  }
  util: {
    createBuffer(input?: string): ForgeByteBuffer
    encode64(input: string): string
    decode64(input: string): string
  }
}

// Import only the pure-JS AES-GCM submodules so Metro never pulls in Node built-ins.
// eslint-disable-next-line @typescript-eslint/no-require-imports
const forge = require('node-forge/lib/forge') as ForgeMinimal
// eslint-disable-next-line @typescript-eslint/no-require-imports
require('node-forge/lib/aes')
// eslint-disable-next-line @typescript-eslint/no-require-imports
require('node-forge/lib/cipher')

export const STORAGE_DEK_KEY = 'trustweave.wallet.storage_dek.v1'
export const ENCRYPTED_ENVELOPE_PREFIX = 'tw-enc:v1:'

export const ENCRYPTED_BACKUP_SCHEMA = 'trustweave-backup-encrypted-v1'
export const LEGACY_PLAINTEXT_BACKUP_SCHEMA = 'trustweave-credential-backup-v1'
export const BACKUP_PBKDF2_ITERATIONS = 100_000
export const MIN_BACKUP_PASSPHRASE_LENGTH = 8

const AES_KEY_BYTES = 32
const GCM_IV_BYTES = 12
const GCM_TAG_BYTES = 16
const BACKUP_SALT_BYTES = 16
const MIN_ALLOWED_PBKDF2_ITERATIONS = 10_000
const MAX_ALLOWED_PBKDF2_ITERATIONS = 2_000_000

const BASE64_PATTERN = /^[A-Za-z0-9+/]*={0,2}$/

export interface SecureKeyStore {
  getItemAsync(key: string): Promise<string | null>
  setItemAsync(key: string, value: string): Promise<void>
  deleteItemAsync(key: string): Promise<void>
}

const defaultKeyStore: SecureKeyStore =
  Platform.OS === 'web'
    ? {
        getItemAsync: async (key: string) => localStorage.getItem(key),
        setItemAsync: async (key: string, value: string) => {
          localStorage.setItem(key, value)
        },
        deleteItemAsync: async (key: string) => {
          localStorage.removeItem(key)
        },
      }
    : SecureStore

function utf8ToBytes(str: string): Uint8Array {
  return new TextEncoder().encode(str)
}

function bytesToUtf8(bytes: Uint8Array): string {
  return new TextDecoder().decode(bytes)
}

function bytesToBinary(bytes: Uint8Array): string {
  const CHUNK = 0x8000
  let binary = ''
  for (let i = 0; i < bytes.length; i += CHUNK) {
    binary += String.fromCharCode.apply(null, Array.from(bytes.subarray(i, i + CHUNK)))
  }
  return binary
}

function binaryToBytes(binary: string): Uint8Array {
  const out = new Uint8Array(binary.length)
  for (let i = 0; i < binary.length; i++) {
    out[i] = binary.charCodeAt(i) & 0xff
  }
  return out
}

export function bytesToBase64(bytes: Uint8Array): string {
  return forge.util.encode64(bytesToBinary(bytes))
}

export function base64ToBytes(b64: string): Uint8Array {
  const trimmed = b64.trim()
  if (trimmed.length === 0) return new Uint8Array(0)
  if (trimmed.length % 4 !== 0 || !BASE64_PATTERN.test(trimmed)) {
    throw new Error('Malformed base64 encoding in encrypted payload.')
  }
  return binaryToBytes(forge.util.decode64(trimmed))
}

function aesGcmEncrypt(
  plaintext: string,
  keyBytes: Uint8Array,
  aad?: string,
): { iv: Uint8Array; tag: Uint8Array; ciphertext: Uint8Array } {
  if (keyBytes.length !== AES_KEY_BYTES) {
    throw new Error(`AES-256-GCM requires a 32-byte key (got ${keyBytes.length}).`)
  }
  const iv = ExpoCrypto.getRandomBytes(GCM_IV_BYTES)
  const cipher = forge.cipher.createCipher('AES-GCM', bytesToBinary(keyBytes))
  cipher.start({
    iv: bytesToBinary(iv),
    tagLength: GCM_TAG_BYTES * 8,
    ...(aad !== undefined ? { additionalData: bytesToBinary(utf8ToBytes(aad)) } : {}),
  })
  const plainBytes = utf8ToBytes(plaintext)
  if (plainBytes.length > 0) {
    cipher.update(forge.util.createBuffer(bytesToBinary(plainBytes)))
  }
  cipher.finish()
  const ciphertext = binaryToBytes(cipher.output.getBytes())
  const tag = binaryToBytes(cipher.mode.tag.getBytes())
  return { iv, tag, ciphertext }
}

function aesGcmDecrypt(
  params: { iv: Uint8Array; tag: Uint8Array; ciphertext: Uint8Array },
  keyBytes: Uint8Array,
  aad?: string,
  authErrorMessage = 'Encrypted data authentication failed (corrupted or tampered payload).',
): string {
  if (keyBytes.length !== AES_KEY_BYTES) {
    throw new Error(`AES-256-GCM requires a 32-byte key (got ${keyBytes.length}).`)
  }
  if (params.iv.length !== GCM_IV_BYTES || params.tag.length !== GCM_TAG_BYTES) {
    throw new Error(authErrorMessage)
  }
  const decipher = forge.cipher.createDecipher('AES-GCM', bytesToBinary(keyBytes))
  decipher.start({
    iv: bytesToBinary(params.iv),
    tagLength: GCM_TAG_BYTES * 8,
    tag: forge.util.createBuffer(bytesToBinary(params.tag)),
    ...(aad !== undefined ? { additionalData: bytesToBinary(utf8ToBytes(aad)) } : {}),
  })
  if (params.ciphertext.length > 0) {
    decipher.update(forge.util.createBuffer(bytesToBinary(params.ciphertext)))
  }
  const ok = decipher.finish()
  if (!ok) {
    throw new Error(authErrorMessage)
  }
  return bytesToUtf8(binaryToBytes(decipher.output.getBytes()))
}

// ----- Storage-at-rest DEK & versioned envelope (`tw-enc:v1:...`) -----

let inflightDek: Promise<Uint8Array> | null = null

export async function getOrCreateStorageDek(
  keyStore: SecureKeyStore = defaultKeyStore,
): Promise<Uint8Array> {
  if (keyStore === defaultKeyStore && inflightDek) {
    return inflightDek
  }
  const work = (async () => {
    const existing = await keyStore.getItemAsync(STORAGE_DEK_KEY)
    if (existing) {
      const decoded = base64ToBytes(existing)
      if (decoded.length !== AES_KEY_BYTES) {
        throw new Error('Stored wallet encryption key is invalid.')
      }
      return decoded
    }
    const fresh = ExpoCrypto.getRandomBytes(AES_KEY_BYTES)
    await keyStore.setItemAsync(STORAGE_DEK_KEY, bytesToBase64(fresh))
    return fresh
  })()

  if (keyStore === defaultKeyStore) {
    inflightDek = work
    try {
      return await work
    } finally {
      inflightDek = null
    }
  }
  return work
}

export async function getExistingStorageDek(
  keyStore: SecureKeyStore = defaultKeyStore,
): Promise<Uint8Array | null> {
  if (keyStore === defaultKeyStore && inflightDek) {
    return inflightDek
  }
  const existing = await keyStore.getItemAsync(STORAGE_DEK_KEY)
  if (!existing) return null
  const decoded = base64ToBytes(existing)
  if (decoded.length !== AES_KEY_BYTES) {
    throw new Error('Stored wallet encryption key is invalid.')
  }
  return decoded
}

export async function deleteStorageDek(
  keyStore: SecureKeyStore = defaultKeyStore,
): Promise<void> {
  await keyStore.deleteItemAsync(STORAGE_DEK_KEY).catch(() => {})
}

export function isEncryptedEnvelope(value: string): boolean {
  return value.startsWith(ENCRYPTED_ENVELOPE_PREFIX)
}

export function encryptEnvelope(plaintext: string, keyBytes: Uint8Array): string {
  const { iv, tag, ciphertext } = aesGcmEncrypt(plaintext, keyBytes, ENCRYPTED_ENVELOPE_PREFIX)
  return `${ENCRYPTED_ENVELOPE_PREFIX}${bytesToBase64(iv)}.${bytesToBase64(tag)}.${bytesToBase64(ciphertext)}`
}

export function decryptEnvelope(envelope: string, keyBytes: Uint8Array): string {
  if (!isEncryptedEnvelope(envelope)) {
    throw new Error('Value is not a versioned encrypted storage envelope.')
  }
  const body = envelope.slice(ENCRYPTED_ENVELOPE_PREFIX.length)
  const parts = body.split('.')
  if (parts.length !== 3) {
    throw new Error('Encrypted storage envelope is malformed.')
  }
  const [ivB64, tagB64, ctB64] = parts
  const iv = base64ToBytes(ivB64)
  const tag = base64ToBytes(tagB64)
  const ciphertext = base64ToBytes(ctB64)
  return aesGcmDecrypt({ iv, tag, ciphertext }, keyBytes, ENCRYPTED_ENVELOPE_PREFIX)
}

export async function encryptAtRest(
  plaintext: string,
  keyStore: SecureKeyStore = defaultKeyStore,
): Promise<string> {
  const dek = await getOrCreateStorageDek(keyStore)
  return encryptEnvelope(plaintext, dek)
}

export async function decryptAtRest(
  envelope: string,
  keyStore: SecureKeyStore = defaultKeyStore,
): Promise<string> {
  const dek = await getExistingStorageDek(keyStore)
  if (!dek) {
    throw new Error('Wallet storage encryption key is missing.')
  }
  return decryptEnvelope(envelope, dek)
}

// ----- Passphrase-encrypted credential backup (`trustweave-backup-encrypted-v1`) -----

export interface EncryptedBackupEnvelope {
  schema: typeof ENCRYPTED_BACKUP_SCHEMA
  kdf: 'PBKDF2-HMAC-SHA256'
  iterations: number
  salt: string
  cipher: 'AES-256-GCM'
  iv: string
  tag: string
  ciphertext: string
  containsPrivateKeys: false
}

export function assertValidBackupPassphrase(passphrase: string): void {
  if (typeof passphrase !== 'string' || passphrase.length < MIN_BACKUP_PASSPHRASE_LENGTH) {
    throw new Error(`Backup passphrase must be at least ${MIN_BACKUP_PASSPHRASE_LENGTH} characters long.`)
  }
}

export async function encryptBackupWithPassphrase(
  plaintext: string,
  passphrase: string,
  iterations: number = BACKUP_PBKDF2_ITERATIONS,
): Promise<string> {
  assertValidBackupPassphrase(passphrase)
  const salt = ExpoCrypto.getRandomBytes(BACKUP_SALT_BYTES)
  const key = await pbkdf2Async(sha256, utf8ToBytes(passphrase), salt, {
    c: iterations,
    dkLen: AES_KEY_BYTES,
    asyncTick: 25,
  })
  const { iv, tag, ciphertext } = aesGcmEncrypt(plaintext, key, ENCRYPTED_BACKUP_SCHEMA)
  const envelope: EncryptedBackupEnvelope = {
    schema: ENCRYPTED_BACKUP_SCHEMA,
    kdf: 'PBKDF2-HMAC-SHA256',
    iterations,
    salt: bytesToBase64(salt),
    cipher: 'AES-256-GCM',
    iv: bytesToBase64(iv),
    tag: bytesToBase64(tag),
    ciphertext: bytesToBase64(ciphertext),
    containsPrivateKeys: false,
  }
  return JSON.stringify(envelope, null, 2)
}

export async function decryptBackupWithPassphrase(
  rawJson: string,
  passphrase: string,
): Promise<string> {
  let parsed: Partial<EncryptedBackupEnvelope>
  try {
    parsed = JSON.parse(rawJson) as Partial<EncryptedBackupEnvelope>
  } catch {
    throw new Error('Backup text is not valid JSON.')
  }
  if (parsed.schema !== ENCRYPTED_BACKUP_SCHEMA) {
    throw new Error('Unrecognized encrypted backup format.')
  }
  if (parsed.kdf !== 'PBKDF2-HMAC-SHA256' || parsed.cipher !== 'AES-256-GCM') {
    throw new Error('Unsupported backup encryption parameters.')
  }
  if (
    typeof parsed.iterations !== 'number' ||
    !Number.isInteger(parsed.iterations) ||
    parsed.iterations < MIN_ALLOWED_PBKDF2_ITERATIONS ||
    parsed.iterations > MAX_ALLOWED_PBKDF2_ITERATIONS
  ) {
    throw new Error('Invalid backup key derivation iteration count.')
  }
  if (typeof passphrase !== 'string' || passphrase.length === 0) {
    throw new Error('This backup is encrypted. Enter your backup passphrase to restore it.')
  }
  if (
    typeof parsed.salt !== 'string' ||
    typeof parsed.iv !== 'string' ||
    typeof parsed.tag !== 'string' ||
    typeof parsed.ciphertext !== 'string'
  ) {
    throw new Error('Encrypted backup envelope is missing required cryptographic fields.')
  }

  let salt: Uint8Array
  let iv: Uint8Array
  let tag: Uint8Array
  let ciphertext: Uint8Array
  try {
    salt = base64ToBytes(parsed.salt)
    iv = base64ToBytes(parsed.iv)
    tag = base64ToBytes(parsed.tag)
    ciphertext = base64ToBytes(parsed.ciphertext)
  } catch {
    throw new Error('Wrong backup passphrase or corrupted backup data.')
  }

  if (salt.length < BACKUP_SALT_BYTES || iv.length !== GCM_IV_BYTES || tag.length !== GCM_TAG_BYTES) {
    throw new Error('Wrong backup passphrase or corrupted backup data.')
  }

  const key = await pbkdf2Async(sha256, utf8ToBytes(passphrase), salt, {
    c: parsed.iterations,
    dkLen: AES_KEY_BYTES,
    asyncTick: 25,
  })
  return aesGcmDecrypt(
    { iv, tag, ciphertext },
    key,
    ENCRYPTED_BACKUP_SCHEMA,
    'Wrong backup passphrase or corrupted backup data.',
  )
}

export type BackupFormatKind = 'encrypted' | 'legacy-plaintext' | 'invalid'

export function inspectBackupFormat(raw: string): BackupFormatKind {
  const trimmed = raw.trim()
  if (!trimmed) return 'invalid'
  try {
    const parsed = JSON.parse(trimmed) as { schema?: unknown; credentials?: unknown }
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return 'invalid'
    if (parsed.schema === ENCRYPTED_BACKUP_SCHEMA) return 'encrypted'
    if (parsed.schema === LEGACY_PLAINTEXT_BACKUP_SCHEMA && Array.isArray(parsed.credentials)) {
      return 'legacy-plaintext'
    }
    return 'invalid'
  } catch {
    return 'invalid'
  }
}

export function isEncryptedBackupPayload(raw: string): boolean {
  return inspectBackupFormat(raw) === 'encrypted'
}
