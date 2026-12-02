/**
 * Native WebCrypto (`globalThis.crypto.subtle`) vault & backup encryption
 * for the TrustWeave Chrome Extension.
 *
 * - Vault key hierarchy:
 *     passphrase --[PBKDF2-HMAC-SHA256, 150k iters]--> KEK (AES-256-GCM)
 *     KEK wraps random 256-bit DEK (`tw.vault.dek.v1`)
 *     DEK encrypts vault JSON (`tw-ext-v1`, AES-256-GCM, 12-byte random IV, AAD)
 * - Encrypted credential-only backups use the cross-platform
 *   `trustweave-backup-encrypted-v1` schema (PBKDF2-HMAC-SHA256 + AES-256-GCM,
 *   separate 16-byte `tag` and `ciphertext` fields, AAD = schema name,
 *   `containsPrivateKeys: false`) for 100% compatibility with TrustWeave web/mobile.
 */
import { base64ToBytes, bytesToBase64 } from './crypto'

export const VAULT_ENVELOPE_SCHEMA = 'tw-ext-v1'
export const WRAPPED_DEK_SCHEMA = 'tw-ext-dek-v1'
export const WRAPPED_DEK_PRF_SCHEMA = 'tw-dek-prf-v1'
export const ENCRYPTED_BACKUP_SCHEMA = 'trustweave-backup-encrypted-v1'
export const LEGACY_PLAINTEXT_BACKUP_SCHEMA = 'trustweave-credential-backup-v1'

export const DEFAULT_PBKDF2_ITERATIONS = 150_000
export const MIN_PASSPHRASE_LENGTH = 8

const PRF_HKDF_INFO = 'trustweave-wallet-dek-wrap-v1'
const AES_KEY_BITS = 256
const AES_KEY_BYTES = 32
const SALT_BYTES = 16
const MIN_PRF_KEY_BYTES = 16
const GCM_IV_BYTES = 12
const GCM_TAG_BYTES = 16
const MIN_ALLOWED_ITERATIONS = 10_000
const MAX_ALLOWED_ITERATIONS = 2_000_000

const textEncoder = new TextEncoder()
const textDecoder = new TextDecoder()

function toCleanBytes(bytes: Uint8Array): Uint8Array<ArrayBuffer> {
  const out = new Uint8Array(new ArrayBuffer(bytes.byteLength))
  out.set(bytes)
  return out
}

function subtle(): SubtleCrypto {
  const s = globalThis.crypto?.subtle
  if (!s) {
    throw new Error('WebCrypto SubtleCrypto is unavailable in this environment.')
  }
  return s
}

function randomBytes(length: number): Uint8Array<ArrayBuffer> {
  const bytes = new Uint8Array(new ArrayBuffer(length))
  globalThis.crypto.getRandomValues(bytes)
  return bytes
}

export function assertValidPassphrase(passphrase: string, label = 'Passphrase'): void {
  if (typeof passphrase !== 'string' || passphrase.length < MIN_PASSPHRASE_LENGTH) {
    throw new Error(`${label} must be at least ${MIN_PASSPHRASE_LENGTH} characters long.`)
  }
}

export interface WrappedDekEnvelope {
  schema: typeof WRAPPED_DEK_SCHEMA
  kdf: 'PBKDF2-HMAC-SHA256'
  iterations: number
  salt: string
  cipher: 'AES-256-GCM'
  iv: string
  ciphertext: string
}

export interface WrappedDekPrfEnvelope {
  schema: typeof WRAPPED_DEK_PRF_SCHEMA
  kdf: 'HKDF-SHA256'
  salt: string
  cipher: 'AES-256-GCM'
  iv: string
  ciphertext: string
}

export interface EncryptedVaultEnvelope {
  schema: typeof VAULT_ENVELOPE_SCHEMA
  cipher: 'AES-256-GCM'
  iv: string
  ciphertext: string
}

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

/**
 * Derive a 256-bit AES-GCM Key Encryption Key (KEK) from a user passphrase and salt
 * using PBKDF2-HMAC-SHA256 (default 150,000 iterations).
 */
export async function deriveKek(
  passphrase: string,
  salt: Uint8Array<ArrayBuffer>,
  iterations: number = DEFAULT_PBKDF2_ITERATIONS,
): Promise<CryptoKey> {
  const baseKey = await subtle().importKey(
    'raw',
    textEncoder.encode(passphrase),
    'PBKDF2',
    false,
    ['deriveKey'],
  )
  return subtle().deriveKey(
    {
      name: 'PBKDF2',
      salt,
      iterations,
      hash: 'SHA-256',
    },
    baseKey,
    { name: 'AES-GCM', length: AES_KEY_BITS },
    false,
    ['encrypt', 'decrypt'],
  )
}

/** Generate a fresh random 256-bit AES-GCM Data Encryption Key (DEK). */
export async function generateDek(): Promise<CryptoKey> {
  return subtle().generateKey(
    { name: 'AES-GCM', length: AES_KEY_BITS },
    true,
    ['encrypt', 'decrypt'],
  )
}

/** Export a DEK to base64 for ephemeral in-memory `chrome.storage.session` caching ONLY. */
export async function exportDekRaw(dek: CryptoKey): Promise<string> {
  const raw = new Uint8Array(await subtle().exportKey('raw', dek))
  if (raw.length !== AES_KEY_BYTES) {
    throw new Error('Unexpected DEK byte length.')
  }
  return bytesToBase64(raw)
}

/** Import a raw base64 DEK from ephemeral `chrome.storage.session`. */
export async function importDekRaw(b64: string): Promise<CryptoKey> {
  const raw = base64ToBytes(b64)
  if (raw.length !== AES_KEY_BYTES) {
    throw new Error('Invalid DEK byte length.')
  }
  return subtle().importKey('raw', raw, { name: 'AES-GCM', length: AES_KEY_BITS }, true, [
    'encrypt',
    'decrypt',
  ])
}

/** Wrap a DEK under a passphrase-derived KEK so it can be persisted safely in `chrome.storage.local`. */
export async function wrapDek(
  dek: CryptoKey,
  passphrase: string,
  iterations: number = DEFAULT_PBKDF2_ITERATIONS,
): Promise<WrappedDekEnvelope> {
  assertValidPassphrase(passphrase, 'Vault passphrase')
  const salt = randomBytes(SALT_BYTES)
  const iv = randomBytes(GCM_IV_BYTES)
  const kek = await deriveKek(passphrase, salt, iterations)
  const rawDek = new Uint8Array(await subtle().exportKey('raw', dek))
  const encrypted = new Uint8Array(
    await subtle().encrypt(
      {
        name: 'AES-GCM',
        iv,
        additionalData: textEncoder.encode(WRAPPED_DEK_SCHEMA),
        tagLength: GCM_TAG_BYTES * 8,
      },
      kek,
      rawDek,
    ),
  )
  return {
    schema: WRAPPED_DEK_SCHEMA,
    kdf: 'PBKDF2-HMAC-SHA256',
    iterations,
    salt: bytesToBase64(salt),
    cipher: 'AES-256-GCM',
    iv: bytesToBase64(iv),
    ciphertext: bytesToBase64(encrypted),
  }
}

/** Unwrap a persisted DEK using the user's vault passphrase. Throws on wrong passphrase or tampering. */
export async function unwrapDek(
  wrapped: WrappedDekEnvelope,
  passphrase: string,
): Promise<CryptoKey> {
  if (!wrapped || wrapped.schema !== WRAPPED_DEK_SCHEMA) {
    throw new Error('Unrecognized wrapped vault key format.')
  }
  if (wrapped.kdf !== 'PBKDF2-HMAC-SHA256' || wrapped.cipher !== 'AES-256-GCM') {
    throw new Error('Unsupported vault key encryption parameters.')
  }
  if (
    typeof wrapped.iterations !== 'number' ||
    !Number.isInteger(wrapped.iterations) ||
    wrapped.iterations < MIN_ALLOWED_ITERATIONS ||
    wrapped.iterations > MAX_ALLOWED_ITERATIONS
  ) {
    throw new Error('Invalid vault key derivation iteration count.')
  }
  if (typeof passphrase !== 'string' || passphrase.length === 0) {
    throw new Error('Enter your vault passphrase to unlock.')
  }
  const salt = base64ToBytes(wrapped.salt)
  const iv = base64ToBytes(wrapped.iv)
  const ciphertext = base64ToBytes(wrapped.ciphertext)
  if (salt.length < SALT_BYTES || iv.length !== GCM_IV_BYTES || ciphertext.length <= GCM_TAG_BYTES) {
    throw new Error('Incorrect passphrase or corrupted vault key.')
  }
  const kek = await deriveKek(passphrase, salt, wrapped.iterations)
  try {
    const rawDek = new Uint8Array(
      await subtle().decrypt(
        {
          name: 'AES-GCM',
          iv,
          additionalData: textEncoder.encode(WRAPPED_DEK_SCHEMA),
          tagLength: GCM_TAG_BYTES * 8,
        },
        kek,
        ciphertext,
      ),
    )
    if (rawDek.length !== AES_KEY_BYTES) {
      throw new Error('Decrypted vault key has invalid length.')
    }
    return await subtle().importKey('raw', rawDek, { name: 'AES-GCM', length: AES_KEY_BITS }, true, [
      'encrypt',
      'decrypt',
    ])
  } catch {
    throw new Error('Incorrect passphrase or corrupted vault key.')
  }
}

/**
 * Derive a 256-bit AES-GCM Key Encryption Key (KEK) from WebAuthn PRF output bytes
 * and a random salt using HKDF-SHA256 (`info = 'trustweave-wallet-dek-wrap-v1'`).
 */
export async function derivePrfKek(
  prfKeyBytes: Uint8Array,
  salt: Uint8Array,
): Promise<CryptoKey> {
  if (!(prfKeyBytes instanceof Uint8Array) || prfKeyBytes.byteLength < MIN_PRF_KEY_BYTES) {
    throw new Error(`WebAuthn PRF key must be at least ${MIN_PRF_KEY_BYTES} bytes.`)
  }
  if (!(salt instanceof Uint8Array) || salt.byteLength < SALT_BYTES) {
    throw new Error(`WebAuthn PRF salt must be at least ${SALT_BYTES} bytes.`)
  }
  const baseKey = await subtle().importKey(
    'raw',
    toCleanBytes(prfKeyBytes),
    'HKDF',
    false,
    ['deriveKey'],
  )
  return subtle().deriveKey(
    {
      name: 'HKDF',
      hash: 'SHA-256',
      salt: toCleanBytes(salt),
      info: textEncoder.encode(PRF_HKDF_INFO),
    },
    baseKey,
    { name: 'AES-GCM', length: AES_KEY_BITS },
    false,
    ['encrypt', 'decrypt'],
  )
}

/**
 * Wrap the vault DEK under a WebAuthn PRF-derived KEK (`tw-dek-prf-v1`, HKDF-SHA256 + AES-256-GCM)
 * so the vault can be unlocked via OS biometrics while retaining the passphrase-wrapped DEK for recovery.
 */
export async function wrapDekWithPrf(
  dek: CryptoKey,
  prfKeyBytes: Uint8Array,
  saltBytes: Uint8Array,
): Promise<WrappedDekPrfEnvelope> {
  const cleanSalt = toCleanBytes(saltBytes)
  const iv = randomBytes(GCM_IV_BYTES)
  const kek = await derivePrfKek(prfKeyBytes, cleanSalt)
  const rawDek = new Uint8Array(await subtle().exportKey('raw', dek))
  const encrypted = new Uint8Array(
    await subtle().encrypt(
      {
        name: 'AES-GCM',
        iv,
        additionalData: textEncoder.encode(WRAPPED_DEK_PRF_SCHEMA),
        tagLength: GCM_TAG_BYTES * 8,
      },
      kek,
      rawDek,
    ),
  )
  return {
    schema: WRAPPED_DEK_PRF_SCHEMA,
    kdf: 'HKDF-SHA256',
    salt: bytesToBase64(cleanSalt),
    cipher: 'AES-256-GCM',
    iv: bytesToBase64(iv),
    ciphertext: bytesToBase64(encrypted),
  }
}

/**
 * Unwrap a biometric PRF-wrapped DEK (`tw-dek-prf-v1`). Fails closed on wrong PRF key or tampering.
 */
export async function unwrapDekWithPrf(
  wrapped: WrappedDekPrfEnvelope,
  prfKeyBytes: Uint8Array,
): Promise<CryptoKey> {
  if (!wrapped || wrapped.schema !== WRAPPED_DEK_PRF_SCHEMA) {
    throw new Error('Unrecognized biometric wrapped vault key format.')
  }
  if (wrapped.kdf !== 'HKDF-SHA256' || wrapped.cipher !== 'AES-256-GCM') {
    throw new Error('Unsupported biometric vault key encryption parameters.')
  }
  if (!(prfKeyBytes instanceof Uint8Array) || prfKeyBytes.byteLength < MIN_PRF_KEY_BYTES) {
    throw new Error('Invalid biometric PRF key.')
  }
  let salt: Uint8Array<ArrayBuffer>
  let iv: Uint8Array<ArrayBuffer>
  let ciphertext: Uint8Array<ArrayBuffer>
  try {
    salt = base64ToBytes(wrapped.salt)
    iv = base64ToBytes(wrapped.iv)
    ciphertext = base64ToBytes(wrapped.ciphertext)
  } catch {
    throw new Error('Biometric unlock failed: invalid PRF key or corrupted vault key.')
  }
  if (salt.length < SALT_BYTES || iv.length !== GCM_IV_BYTES || ciphertext.length <= GCM_TAG_BYTES) {
    throw new Error('Biometric unlock failed: invalid PRF key or corrupted vault key.')
  }
  const kek = await derivePrfKek(prfKeyBytes, salt)
  try {
    const rawDek = new Uint8Array(
      await subtle().decrypt(
        {
          name: 'AES-GCM',
          iv,
          additionalData: textEncoder.encode(WRAPPED_DEK_PRF_SCHEMA),
          tagLength: GCM_TAG_BYTES * 8,
        },
        kek,
        ciphertext,
      ),
    )
    if (rawDek.length !== AES_KEY_BYTES) {
      throw new Error('Decrypted vault key has invalid length.')
    }
    return await subtle().importKey('raw', rawDek, { name: 'AES-GCM', length: AES_KEY_BITS }, true, [
      'encrypt',
      'decrypt',
    ])
  } catch {
    throw new Error('Biometric unlock failed: invalid PRF key or corrupted vault key.')
  }
}

/** Encrypt any JSON-serializable value using AES-256-GCM (`tw-ext-v1`) with a fresh 12-byte IV. */
export async function encryptJson<T>(value: T, dek: CryptoKey): Promise<EncryptedVaultEnvelope> {
  const iv = randomBytes(GCM_IV_BYTES)
  const plaintext = textEncoder.encode(JSON.stringify(value))
  const ciphertext = new Uint8Array(
    await subtle().encrypt(
      {
        name: 'AES-GCM',
        iv,
        additionalData: textEncoder.encode(VAULT_ENVELOPE_SCHEMA),
        tagLength: GCM_TAG_BYTES * 8,
      },
      dek,
      plaintext,
    ),
  )
  return {
    schema: VAULT_ENVELOPE_SCHEMA,
    cipher: 'AES-256-GCM',
    iv: bytesToBase64(iv),
    ciphertext: bytesToBase64(ciphertext),
  }
}

/** Decrypt a `tw-ext-v1` envelope back into its JSON value. Fails closed on tampering or wrong DEK. */
export async function decryptJson<T>(envelope: EncryptedVaultEnvelope, dek: CryptoKey): Promise<T> {
  if (!envelope || envelope.schema !== VAULT_ENVELOPE_SCHEMA || envelope.cipher !== 'AES-256-GCM') {
    throw new Error('Unrecognized encrypted vault envelope.')
  }
  const iv = base64ToBytes(envelope.iv)
  const ciphertext = base64ToBytes(envelope.ciphertext)
  if (iv.length !== GCM_IV_BYTES || ciphertext.length < GCM_TAG_BYTES) {
    throw new Error('Encrypted vault data is corrupted.')
  }
  try {
    const plain = new Uint8Array(
      await subtle().decrypt(
        {
          name: 'AES-GCM',
          iv,
          additionalData: textEncoder.encode(VAULT_ENVELOPE_SCHEMA),
          tagLength: GCM_TAG_BYTES * 8,
        },
        dek,
        ciphertext,
      ),
    )
    return JSON.parse(textDecoder.decode(plain)) as T
  } catch {
    throw new Error('Failed to decrypt vault (corrupted data or wrong key).')
  }
}

/**
 * Encrypt a credential-only backup payload into the cross-platform
 * `trustweave-backup-encrypted-v1` JSON string (PBKDF2-HMAC-SHA256 + AES-256-GCM).
 */
export async function encryptBackup(
  payload: unknown,
  passphrase: string,
  iterations: number = DEFAULT_PBKDF2_ITERATIONS,
): Promise<string> {
  assertValidPassphrase(passphrase, 'Backup passphrase')
  const salt = randomBytes(SALT_BYTES)
  const iv = randomBytes(GCM_IV_BYTES)
  const key = await deriveKek(passphrase, salt, iterations)
  const plaintext = textEncoder.encode(typeof payload === 'string' ? payload : JSON.stringify(payload))
  const combined = new Uint8Array(
    await subtle().encrypt(
      {
        name: 'AES-GCM',
        iv,
        additionalData: textEncoder.encode(ENCRYPTED_BACKUP_SCHEMA),
        tagLength: GCM_TAG_BYTES * 8,
      },
      key,
      plaintext,
    ),
  )
  // WebCrypto appends the 16-byte GCM authentication tag at the end of ciphertext.
  const ciphertext = combined.subarray(0, combined.length - GCM_TAG_BYTES)
  const tag = combined.subarray(combined.length - GCM_TAG_BYTES)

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

/**
 * Decrypt a `trustweave-backup-encrypted-v1` JSON string back to its parsed payload.
 */
export async function decryptBackup<T = unknown>(raw: string, passphrase: string): Promise<T> {
  let parsed: Partial<EncryptedBackupEnvelope>
  try {
    parsed = JSON.parse(raw) as Partial<EncryptedBackupEnvelope>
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
    parsed.iterations < MIN_ALLOWED_ITERATIONS ||
    parsed.iterations > MAX_ALLOWED_ITERATIONS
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

  let salt: Uint8Array<ArrayBuffer>
  let iv: Uint8Array<ArrayBuffer>
  let tag: Uint8Array<ArrayBuffer>
  let ciphertext: Uint8Array<ArrayBuffer>
  try {
    salt = base64ToBytes(parsed.salt)
    iv = base64ToBytes(parsed.iv)
    tag = base64ToBytes(parsed.tag)
    ciphertext = base64ToBytes(parsed.ciphertext)
  } catch {
    throw new Error('Wrong backup passphrase or corrupted backup data.')
  }

  if (salt.length < SALT_BYTES || iv.length !== GCM_IV_BYTES || tag.length !== GCM_TAG_BYTES) {
    throw new Error('Wrong backup passphrase or corrupted backup data.')
  }

  const combined = new Uint8Array(new ArrayBuffer(ciphertext.length + tag.length))
  combined.set(ciphertext, 0)
  combined.set(tag, ciphertext.length)

  const key = await deriveKek(passphrase, salt, parsed.iterations)
  try {
    const plain = new Uint8Array(
      await subtle().decrypt(
        {
          name: 'AES-GCM',
          iv,
          additionalData: textEncoder.encode(ENCRYPTED_BACKUP_SCHEMA),
          tagLength: GCM_TAG_BYTES * 8,
        },
        key,
        combined,
      ),
    )
    return JSON.parse(textDecoder.decode(plain)) as T
  } catch {
    throw new Error('Wrong backup passphrase or corrupted backup data.')
  }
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
