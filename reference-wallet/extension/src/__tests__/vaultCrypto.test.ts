import { describe, expect, it } from 'vitest'
import {
  decryptBackup,
  decryptJson,
  deriveKek,
  derivePrfKek,
  encryptBackup,
  encryptJson,
  ENCRYPTED_BACKUP_SCHEMA,
  exportDekRaw,
  generateDek,
  importDekRaw,
  inspectBackupFormat,
  LEGACY_PLAINTEXT_BACKUP_SCHEMA,
  unwrapDek,
  unwrapDekWithPrf,
  VAULT_ENVELOPE_SCHEMA,
  wrapDek,
  wrapDekWithPrf,
  WRAPPED_DEK_PRF_SCHEMA,
} from '../lib/vaultCrypto'

// Fast iteration count for unit tests (within allowed [10_000..2_000_000] bounds)
const TEST_ITERATIONS = 10_000

describe('vaultCrypto (WebCrypto PBKDF2 + AES-256-GCM)', () => {
  it('derives a KEK, wraps and unwraps a DEK, and roundtrips JSON vault envelopes', async () => {
    const dek = await generateDek()
    const rawB64 = await exportDekRaw(dek)
    const reimported = await importDekRaw(rawB64)

    const wrapped = await wrapDek(dek, 'correct-horse-battery', TEST_ITERATIONS)
    expect(wrapped.kdf).toBe('PBKDF2-HMAC-SHA256')
    expect(wrapped.cipher).toBe('AES-256-GCM')
    expect(wrapped.iterations).toBe(TEST_ITERATIONS)

    const unwrapped = await unwrapDek(wrapped, 'correct-horse-battery')
    const secretPayload = { holder: 'did:key:z6MkTest', count: 2, nested: { ok: true } }

    const env1 = await encryptJson(secretPayload, reimported)
    const env2 = await encryptJson(secretPayload, unwrapped)
    expect(env1.schema).toBe(VAULT_ENVELOPE_SCHEMA)
    // Random 12-byte IV ensures unique ciphertexts per encryption
    expect(env1.iv).not.toBe(env2.iv)
    expect(env1.ciphertext).not.toBe(env2.ciphertext)

    const dec1 = await decryptJson<typeof secretPayload>(env1, unwrapped)
    const dec2 = await decryptJson<typeof secretPayload>(env2, dek)
    expect(dec1).toEqual(secretPayload)
    expect(dec2).toEqual(secretPayload)
  })

  it('rejects wrong passphrase and tampered wrapped DEK or vault ciphertext', async () => {
    const dek = await generateDek()
    const wrapped = await wrapDek(dek, 'strong-passphrase-1', TEST_ITERATIONS)

    await expect(unwrapDek(wrapped, 'wrong-passphrase-1')).rejects.toThrow(/Incorrect passphrase/i)

    const tamperedWrapped = {
      ...wrapped,
      ciphertext: wrapped.ciphertext.slice(0, -4) + 'AAAA',
    }
    await expect(unwrapDek(tamperedWrapped, 'strong-passphrase-1')).rejects.toThrow(/Incorrect passphrase/i)

    const envelope = await encryptJson({ secret: 'value' }, dek)
    const tamperedEnv = {
      ...envelope,
      ciphertext: envelope.ciphertext.slice(0, -4) + 'BBBB',
    }
    await expect(decryptJson(tamperedEnv, dek)).rejects.toThrow(/Failed to decrypt vault/i)

    const otherDek = await generateDek()
    await expect(decryptJson(envelope, otherDek)).rejects.toThrow(/Failed to decrypt vault/i)
  })

  it('rejects passphrases shorter than 8 characters', async () => {
    const dek = await generateDek()
    await expect(wrapDek(dek, 'short', TEST_ITERATIONS)).rejects.toThrow(/at least 8 characters/i)
    await expect(encryptBackup({ credentials: [] }, '1234567', TEST_ITERATIONS)).rejects.toThrow(
      /at least 8 characters/i,
    )
  })

  it('encrypts and decrypts trustweave-backup-encrypted-v1 backups with split tag & AAD', async () => {
    const backupPayload = {
      schema: LEGACY_PLAINTEXT_BACKUP_SCHEMA,
      exportedAt: '2026-12-01T00:00:00.000Z',
      holderDid: 'did:key:z6MkHolder',
      containsPrivateKeys: false as const,
      credentials: [{ format: 'vc+sd-jwt', credential: 'a.b.c~', selectivelyDisclosable: ['role'] }],
    }

    const encrypted = await encryptBackup(backupPayload, 'backup-passphrase-99', TEST_ITERATIONS)
    expect(inspectBackupFormat(encrypted)).toBe('encrypted')

    const parsedEnvelope = JSON.parse(encrypted) as Record<string, unknown>
    expect(parsedEnvelope.schema).toBe(ENCRYPTED_BACKUP_SCHEMA)
    expect(parsedEnvelope.kdf).toBe('PBKDF2-HMAC-SHA256')
    expect(parsedEnvelope.cipher).toBe('AES-256-GCM')
    expect(parsedEnvelope.containsPrivateKeys).toBe(false)
    expect(typeof parsedEnvelope.tag).toBe('string')
    expect(typeof parsedEnvelope.ciphertext).toBe('string')
    expect(encrypted).not.toContain('did:key:z6MkHolder')

    const decrypted = await decryptBackup<typeof backupPayload>(encrypted, 'backup-passphrase-99')
    expect(decrypted).toEqual(backupPayload)

    await expect(decryptBackup(encrypted, 'wrong-backup-pass')).rejects.toThrow(/Wrong backup passphrase/i)

    const tampered = JSON.stringify({ ...parsedEnvelope, tag: 'AAAAAAAAAAAAAAAAAAAAAA==' })
    await expect(decryptBackup(tampered, 'backup-passphrase-99')).rejects.toThrow(/Wrong backup passphrase/i)
  })

  it('inspects encrypted, legacy-plaintext, and invalid backup formats accurately', async () => {
    expect(inspectBackupFormat('')).toBe('invalid')
    expect(inspectBackupFormat('not-json')).toBe('invalid')
    expect(inspectBackupFormat(JSON.stringify({ schema: 'other' }))).toBe('invalid')
    expect(
      inspectBackupFormat(
        JSON.stringify({ schema: LEGACY_PLAINTEXT_BACKUP_SCHEMA, credentials: [] }),
      ),
    ).toBe('legacy-plaintext')

    const salt = new Uint8Array(new ArrayBuffer(16))
    const kek = await deriveKek('test-pass-1234', salt, TEST_ITERATIONS)
    expect(kek.algorithm.name).toBe('AES-GCM')
  })

  it('wraps and unwraps a DEK with WebAuthn PRF (HKDF-SHA256 + AES-256-GCM) and fails closed on wrong key or tampering', async () => {
    const dek = await generateDek()
    const prfKey = new Uint8Array(32)
    globalThis.crypto.getRandomValues(prfKey)
    const salt = new Uint8Array(32)
    globalThis.crypto.getRandomValues(salt)

    const prfKek = await derivePrfKek(prfKey, salt)
    expect(prfKek.algorithm.name).toBe('AES-GCM')

    const wrapped = await wrapDekWithPrf(dek, prfKey, salt)
    expect(wrapped.schema).toBe(WRAPPED_DEK_PRF_SCHEMA)
    expect(wrapped.kdf).toBe('HKDF-SHA256')
    expect(wrapped.cipher).toBe('AES-256-GCM')

    const unwrapped = await unwrapDekWithPrf(wrapped, prfKey)
    const payload = { holder: 'did:key:z6MkBiometric', ok: true }
    const env = await encryptJson(payload, dek)
    const dec = await decryptJson<typeof payload>(env, unwrapped)
    expect(dec).toEqual(payload)

    // Wrong PRF key must fail closed
    const wrongPrfKey = new Uint8Array(prfKey)
    wrongPrfKey[0] ^= 0xff
    await expect(unwrapDekWithPrf(wrapped, wrongPrfKey)).rejects.toThrow(/Biometric unlock failed/i)

    // Tampered ciphertext must fail closed
    const tamperedCipher = {
      ...wrapped,
      ciphertext: wrapped.ciphertext.slice(0, -4) + 'AAAA',
    }
    await expect(unwrapDekWithPrf(tamperedCipher, prfKey)).rejects.toThrow(/Biometric unlock failed/i)

    // Tampered salt must fail closed
    const tamperedSalt = {
      ...wrapped,
      salt: 'AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=',
    }
    await expect(unwrapDekWithPrf(tamperedSalt, prfKey)).rejects.toThrow(/Biometric unlock failed/i)

    // Wrong schema must fail closed
    const badSchema = {
      ...wrapped,
      schema: 'tw-ext-dek-v1' as typeof WRAPPED_DEK_PRF_SCHEMA,
    }
    await expect(unwrapDekWithPrf(badSchema, prfKey)).rejects.toThrow(/Unrecognized biometric wrapped/i)

    // Short PRF key / salt must fail
    await expect(wrapDekWithPrf(dek, new Uint8Array(8), salt)).rejects.toThrow(/at least 16 bytes/i)
    await expect(wrapDekWithPrf(dek, prfKey, new Uint8Array(8))).rejects.toThrow(/at least 16 bytes/i)
  })
})
