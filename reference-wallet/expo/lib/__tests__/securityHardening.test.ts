/**
 * Production security hardening unit tests for the Expo Reference Mobile Wallet:
 *  1. Transport security: app.json ATS / cleartext removal + JS HTTPS enforcement unless developerMode === true
 *  2. At-rest AsyncStorage encryption: AES-256-GCM DEK in SecureStore, round-trip, tamper detection, legacy migration
 *  3. Passphrase-encrypted credential backups: PBKDF2-HMAC-SHA256 (100k) + AES-256-GCM round-trip,
 *     wrong-passphrase rejection, tamper rejection, and legacy plaintext fallback
 *  4. VC-LD expiry enforcement (`validFrom`, `validUntil`, `expirationDate`, honest `signatureVerified: false`)
 *     & OpenID4VP `client_id` vs `response_uri` host mismatch blocking when `developerMode` is `false`
 */
const mockSecureStoreMap = new Map<string, string>()
const mockAsyncStoreMap = new Map<string, string>()

jest.mock('expo-secure-store', () => ({
  getItemAsync: jest.fn(async (k: string) => mockSecureStoreMap.get(k) ?? null),
  setItemAsync: jest.fn(async (k: string, v: string) => {
    mockSecureStoreMap.set(k, v)
  }),
  deleteItemAsync: jest.fn(async (k: string) => {
    mockSecureStoreMap.delete(k)
  }),
}))

jest.mock('@react-native-async-storage/async-storage', () => ({
  __esModule: true,
  default: {
    getItem: jest.fn(async (k: string) => mockAsyncStoreMap.get(k) ?? null),
    setItem: jest.fn(async (k: string, v: string) => {
      mockAsyncStoreMap.set(k, v)
    }),
    removeItem: jest.fn(async (k: string) => {
      mockAsyncStoreMap.delete(k)
    }),
  },
}))

import * as fs from 'node:fs'
import * as path from 'node:path'

import {
  BACKUP_PBKDF2_ITERATIONS,
  decryptAtRest,
  decryptBackupWithPassphrase,
  decryptEnvelope,
  ENCRYPTED_BACKUP_SCHEMA,
  ENCRYPTED_ENVELOPE_PREFIX,
  encryptAtRest,
  encryptBackupWithPassphrase,
  encryptEnvelope,
  inspectBackupFormat,
  isEncryptedEnvelope,
  STORAGE_DEK_KEY,
} from '../atRestCrypto'
import { claimIncomingCredentialOffer } from '../credentialOfferIngress'
import { verifyImportedCredential } from '../credentialVerification'
import { generateEd25519KeyPair, publicKeyToDidKey } from '../crypto'
import {
  assertAllowedTransport,
  fetchWithTimeout,
  INSECURE_HTTP_ERROR_MESSAGE,
} from '../fetchWithTimeout'
import { IssuerTrustPolicy } from '../issuerTrust'
import {
  fetchPresentationRequestFromQr,
  notifyDirectPostDeclined,
  submitPresentationToVerifier,
} from '../presentationClient'
import { analyzeVerifierIdentity, evaluatePresentationShareGuard } from '../presentationRequestQr'
import {
  addAcceptedIssuer,
  addCredential,
  appendActivity,
  loadAcceptedIssuers,
  loadActivity,
  loadCredentials,
  resetWallet,
  type StoredCredential,
} from '../storage'
import { mapUserFriendlyError } from '../userFriendlyErrors'
import {
  bootstrap,
  exportCredentialBackup,
  restoreCredentialBackup,
  storeFromClaim,
} from '../wallet'

function jsonResponse(body: unknown, status = 200): Response {
  return {
    ok: status >= 200 && status < 300,
    status,
    json: async () => body,
  } as unknown as Response
}

describe('1. Transport security: app.json & JS HTTPS enforcement', () => {
  const originalFetch = global.fetch

  afterEach(() => {
    global.fetch = originalFetch
  })

  it('removes global NSAllowsArbitraryLoads and Android usesCleartextTraffic from app.json', () => {
    const appJsonPath = path.resolve(__dirname, '../../app.json')
    const appJson = JSON.parse(fs.readFileSync(appJsonPath, 'utf8')) as {
      expo: {
        ios?: { infoPlist?: { NSAppTransportSecurity?: Record<string, unknown> } }
        android?: { usesCleartextTraffic?: unknown }
      }
    }

    const ats = appJson.expo.ios?.infoPlist?.NSAppTransportSecurity
    expect(ats?.NSAllowsArbitraryLoads).toBeUndefined()
    expect(ats?.NSAllowsLocalNetworking).toBe(true)
    expect(appJson.expo.android?.usesCleartextTraffic).not.toBe(true)
  })

  it('rejects http:// URLs when allowHttp / developerMode is false and allows https:// or developerMode === true', async () => {
    expect(() => assertAllowedTransport('https://issuer.example.com/offer')).not.toThrow()
    expect(() => assertAllowedTransport('http://issuer.example.com/offer')).toThrow(
      INSECURE_HTTP_ERROR_MESSAGE,
    )
    expect(() => assertAllowedTransport('http://192.168.1.50:3000/offer', { allowHttp: false })).toThrow(
      INSECURE_HTTP_ERROR_MESSAGE,
    )
    expect(() =>
      assertAllowedTransport('http://192.168.1.50:3000/offer', { allowHttp: true }),
    ).not.toThrow()
    expect(() => assertAllowedTransport('file:///etc/passwd', { allowHttp: true })).toThrow(/https:\/\//i)

    const fetchSpy = jest.fn(async () => jsonResponse({ ok: true }))
    global.fetch = fetchSpy as unknown as typeof fetch

    await expect(fetchWithTimeout('http://insecure.example.com/api')).rejects.toThrow(
      INSECURE_HTTP_ERROR_MESSAGE,
    )
    expect(fetchSpy).not.toHaveBeenCalled()

    await expect(
      fetchWithTimeout('http://127.0.0.1:3000/api', { allowHttp: true }),
    ).resolves.toBeDefined()
    expect(fetchSpy).toHaveBeenCalledTimes(1)

    const mapped = mapUserFriendlyError(new Error(INSECURE_HTTP_ERROR_MESSAGE))
    expect(mapped.title).toBe('Unencrypted link blocked')
    expect(mapped.message).toBe(INSECURE_HTTP_ERROR_MESSAGE)
  })

  it('blocks http:// in credential offer ingress, presentation client, and decline notification unless developerMode is true', async () => {
    const fetchSpy = jest.fn(async () => jsonResponse({ ok: true }))
    global.fetch = fetchSpy as unknown as typeof fetch

    await expect(
      claimIncomingCredentialOffer(
        { protocol: 'hosted-claim', baseUrl: 'http://issuer.local:3000', offerCode: 'abc' },
        'did:key:z6MkHolder',
      ),
    ).rejects.toThrow(INSECURE_HTTP_ERROR_MESSAGE)

    await expect(
      fetchPresentationRequestFromQr({
        v: 1,
        type: 'trustweave-presentation-request',
        verifierUrl: 'http://verifier.local:3000',
        requestEndpoint: '/oid4vp/request/1',
      }),
    ).rejects.toThrow(INSECURE_HTTP_ERROR_MESSAGE)

    await expect(
      submitPresentationToVerifier(
        {
          v: 1,
          type: 'trustweave-presentation-request',
          verifierUrl: 'http://verifier.local:3000',
          verifyEndpoint: '/oid4vp/response/1',
        },
        'vp-token',
        'vc+jwt',
        'nonce-1',
      ),
    ).rejects.toThrow(INSECURE_HTTP_ERROR_MESSAGE)

    // Decline notification silently refuses cleartext http:// when allowHttp is false.
    await notifyDirectPostDeclined('http://verifier.local:3000/oid4vp/response/1', 's1')
    expect(fetchSpy).not.toHaveBeenCalled()

    // With allowHttp: true, decline notification proceeds.
    await notifyDirectPostDeclined('http://verifier.local:3000/oid4vp/response/1', 's1', 2000, {
      allowHttp: true,
    })
    expect(fetchSpy).toHaveBeenCalledTimes(1)
  })
})

describe('2. At-rest AsyncStorage encryption (AES-256-GCM + SecureStore DEK)', () => {
  beforeEach(async () => {
    mockSecureStoreMap.clear()
    mockAsyncStoreMap.clear()
    await resetWallet()
  })

  it('encrypts and decrypts round-trip including UTF-8 / emoji payloads with a 44-byte SecureStore DEK', async () => {
    const plaintext = JSON.stringify({
      fullName: 'Renée Müller-佐藤 🎓',
      ssn: '123-45-6789',
      notes: 'Confidential credential record',
    })
    const encrypted = await encryptAtRest(plaintext)
    expect(isEncryptedEnvelope(encrypted)).toBe(true)
    expect(encrypted.startsWith(ENCRYPTED_ENVELOPE_PREFIX)).toBe(true)
    expect(encrypted).not.toContain('Renée')
    expect(encrypted).not.toContain('123-45-6789')

    const storedDek = mockSecureStoreMap.get(STORAGE_DEK_KEY)
    expect(storedDek).toBeDefined()
    expect(storedDek!.length).toBe(44) // 32 bytes base64 == 44 bytes (far under Android's 2 KB limit)

    const decrypted = await decryptAtRest(encrypted)
    expect(decrypted).toBe(plaintext)

    // Empty string round-trip
    const emptyEnc = await encryptAtRest('')
    expect(await decryptAtRest(emptyEnc)).toBe('')
  })

  it('detects tampering via AES-GCM authentication tag failure', () => {
    const key = new Uint8Array(32).fill(0x42)
    const envelope = encryptEnvelope('sensitive-secret-data', key)
    const body = envelope.slice(ENCRYPTED_ENVELOPE_PREFIX.length)
    const [ivB64, tagB64, ctB64] = body.split('.')

    // Flip a byte in ciphertext
    const ctBuf = Buffer.from(ctB64, 'base64')
    ctBuf[0] ^= 0xff
    const tamperedCt = `${ENCRYPTED_ENVELOPE_PREFIX}${ivB64}.${tagB64}.${ctBuf.toString('base64')}`
    expect(() => decryptEnvelope(tamperedCt, key)).toThrow(/authentication failed/i)

    // Flip a byte in GCM tag
    const tagBuf = Buffer.from(tagB64, 'base64')
    tagBuf[0] ^= 0x01
    const tamperedTag = `${ENCRYPTED_ENVELOPE_PREFIX}${ivB64}.${tagBuf.toString('base64')}.${ctB64}`
    expect(() => decryptEnvelope(tamperedTag, key)).toThrow(/authentication failed/i)

    // Wrong key
    const wrongKey = new Uint8Array(32).fill(0x24)
    expect(() => decryptEnvelope(envelope, wrongKey)).toThrow(/authentication failed/i)
  })

  it('encrypts credentials, index, accepted issuers, and activity in AsyncStorage and migrates legacy plaintext on read', async () => {
    const cred: StoredCredential = {
      id: 'cred-enc-1',
      format: 'vc-ld',
      credential: JSON.stringify({
        type: ['VerifiableCredential', 'HealthCard'],
        issuer: 'did:web:clinic.example.org',
        credentialSubject: { id: 'did:key:z6MkHolder', patientName: 'Top Secret Patient' },
      }),
      receivedAt: '2026-03-01T00:00:00Z',
      issuerDid: 'did:web:clinic.example.org',
      issuerName: 'Clinic Example',
      trustSource: 'confirmed',
      type: ['VerifiableCredential', 'HealthCard'],
      subjectDid: 'did:key:z6MkHolder',
      preview: { title: 'Health Card', subtitle: 'Top Secret Patient' },
      selectivelyDisclosable: [],
    }

    await addCredential(cred)
    await addAcceptedIssuer('did:web:clinic.example.org')
    await appendActivity({
      id: 'act-1',
      timestamp: '2026-03-01T00:00:00Z',
      kind: 'added',
      title: 'Health Card',
      subtitle: 'Top Secret Patient',
      counterparty: 'Clinic Example',
      status: 'success',
    })

    // Raw AsyncStorage values MUST be encrypted envelopes without plaintext PII.
    for (const key of [
      'trustweave-wallet-credential-index',
      'trustweave-wallet-cred-cred-enc-1',
      'trustweave-wallet-accepted-issuers',
      'trustweave-wallet-activity-v1',
    ]) {
      const raw = mockAsyncStoreMap.get(key)
      expect(raw).toBeDefined()
      expect(isEncryptedEnvelope(raw!)).toBe(true)
      expect(raw).not.toContain('Top Secret Patient')
      expect(raw).not.toContain('clinic.example.org')
    }

    // Decrypted reads return original data.
    expect((await loadCredentials())[0]?.preview.subtitle).toBe('Top Secret Patient')
    expect(await loadAcceptedIssuers()).toEqual(['did:web:clinic.example.org'])
    expect((await loadActivity())[0]?.subtitle).toBe('Top Secret Patient')

    // Tampered credential body fails closed.
    const rawCred = mockAsyncStoreMap.get('trustweave-wallet-cred-cred-enc-1')!
    const parts = rawCred.slice(ENCRYPTED_ENVELOPE_PREFIX.length).split('.')
    const ctBuf = Buffer.from(parts[2], 'base64')
    ctBuf[0] ^= 0xff
    mockAsyncStoreMap.set(
      'trustweave-wallet-cred-cred-enc-1',
      `${ENCRYPTED_ENVELOPE_PREFIX}${parts[0]}.${parts[1]}.${ctBuf.toString('base64')}`,
    )
    await expect(loadCredentials()).rejects.toThrow(/authentication failed/i)

    // Reset still works cleanly even if storage was tampered, and deletes the DEK.
    await resetWallet()
    expect(mockSecureStoreMap.has(STORAGE_DEK_KEY)).toBe(false)

    // Legacy plaintext JSON directly in AsyncStorage is read transparently and migrated to encrypted form.
    const legacyIndex = [{ ...cred, credential: undefined }]
    delete (legacyIndex[0] as { credential?: unknown }).credential
    mockAsyncStoreMap.set('trustweave-wallet-credential-index', JSON.stringify(legacyIndex))
    mockAsyncStoreMap.set('trustweave-wallet-cred-cred-enc-1', cred.credential)
    mockAsyncStoreMap.set(
      'trustweave-wallet-accepted-issuers',
      JSON.stringify(['did:web:legacy.example.org']),
    )
    mockAsyncStoreMap.set(
      'trustweave-wallet-activity-v1',
      JSON.stringify([
        { id: 'legacy-act', timestamp: '2026-01-01T00:00:00Z', kind: 'added', title: 'Legacy', status: 'success' },
      ]),
    )

    const migratedCreds = await loadCredentials()
    expect(migratedCreds).toHaveLength(1)
    expect(migratedCreds[0].credential).toBe(cred.credential)
    expect(await loadAcceptedIssuers()).toEqual(['did:web:legacy.example.org'])
    expect((await loadActivity())[0]?.id).toBe('legacy-act')

    // All migrated entries are now encrypted at rest in AsyncStorage.
    expect(isEncryptedEnvelope(mockAsyncStoreMap.get('trustweave-wallet-credential-index')!)).toBe(true)
    expect(isEncryptedEnvelope(mockAsyncStoreMap.get('trustweave-wallet-cred-cred-enc-1')!)).toBe(true)
    expect(isEncryptedEnvelope(mockAsyncStoreMap.get('trustweave-wallet-accepted-issuers')!)).toBe(true)
    expect(isEncryptedEnvelope(mockAsyncStoreMap.get('trustweave-wallet-activity-v1')!)).toBe(true)
  })
})

describe('3. Passphrase-encrypted credential backups (PBKDF2-HMAC-SHA256 + AES-256-GCM)', () => {
  beforeEach(async () => {
    mockSecureStoreMap.clear()
    mockAsyncStoreMap.clear()
    await resetWallet()
  })

  it('encrypts with PBKDF2-HMAC-SHA256 (100,000 iterations) + AES-256-GCM, round-trips, and rejects short/wrong passphrases', async () => {
    await expect(exportCredentialBackup('')).rejects.toThrow(/at least 8 characters/i)
    await expect(exportCredentialBackup('short77')).rejects.toThrow(/at least 8 characters/i)

    const state = await bootstrap()
    const issuerDid = 'did:web:uni.example.edu'
    const vcLd = JSON.stringify({
      '@context': ['https://www.w3.org/ns/credentials/v2'],
      type: ['VerifiableCredential', 'UniversityDegree'],
      issuer: issuerDid,
      validFrom: '2025-01-01T00:00:00Z',
      validUntil: '2035-01-01T00:00:00Z',
      credentialSubject: { id: state.holder.did, fullName: 'Ada Lovelace', degree: 'B.S. Mathematics' },
    })
    await storeFromClaim(
      { format: 'vc-ld', credential: vcLd, issuer: issuerDid, subjectDid: state.holder.did },
      { configuredIssuers: [], confirmedIssuer: issuerDid },
    )

    const passphrase = 'strong-backup-passphrase!'
    const exported = await exportCredentialBackup(passphrase)
    expect(inspectBackupFormat(exported)).toBe('encrypted')
    expect(exported).not.toContain('Ada Lovelace')
    expect(exported).not.toContain(state.holder.privateKey)

    const envelope = JSON.parse(exported) as {
      schema: string
      kdf: string
      iterations: number
      salt: string
      cipher: string
      iv: string
      tag: string
      ciphertext: string
      containsPrivateKeys: boolean
    }
    expect(envelope.schema).toBe(ENCRYPTED_BACKUP_SCHEMA)
    expect(envelope.kdf).toBe('PBKDF2-HMAC-SHA256')
    expect(envelope.iterations).toBe(BACKUP_PBKDF2_ITERATIONS)
    expect(envelope.cipher).toBe('AES-256-GCM')
    expect(Buffer.from(envelope.salt, 'base64').byteLength).toBe(16)
    expect(Buffer.from(envelope.iv, 'base64').byteLength).toBe(12)
    expect(Buffer.from(envelope.tag, 'base64').byteLength).toBe(16)
    expect(envelope.containsPrivateKeys).toBe(false)

    // Missing passphrase rejected immediately (no PBKDF2 needed)
    await expect(restoreCredentialBackup(exported)).rejects.toThrow(/enter your backup passphrase/i)

    // Wrong passphrase rejected cleanly
    await expect(restoreCredentialBackup(exported, 'wrong-passphrase-99')).rejects.toThrow(
      /wrong backup passphrase/i,
    )

    // Valid restore succeeds
    const restored = await restoreCredentialBackup(exported, passphrase, {
      configuredIssuers: [],
      confirmedIssuer: issuerDid,
    })
    expect(restored.restored).toBe(1)
    expect(restored.skipped).toBe(0)
    expect(restored.wasLegacyUnencrypted).toBe(false)
  }, 20_000)

  it('rejects tampered encrypted backups and gracefully restores legacy unencrypted backups with warning flag', async () => {
    const state = await bootstrap()
    const issuerDid = 'did:web:uni.example.edu'
    const vcLd = JSON.stringify({
      '@context': ['https://www.w3.org/ns/credentials/v2'],
      type: ['VerifiableCredential', 'UniversityDegree'],
      issuer: issuerDid,
      validFrom: '2025-01-01T00:00:00Z',
      validUntil: '2035-01-01T00:00:00Z',
      credentialSubject: { id: state.holder.did, fullName: 'Ada Lovelace', degree: 'B.S. Mathematics' },
    })

    const passphrase = 'strong-backup-passphrase!'
    const helperEnc = await encryptBackupWithPassphrase('{"hello":"world"}', passphrase, 10_000)
    expect(await decryptBackupWithPassphrase(helperEnc, passphrase)).toBe('{"hello":"world"}')

    const parsed = JSON.parse(helperEnc) as { ciphertext: string }
    const ctBuf = Buffer.from(parsed.ciphertext, 'base64')
    ctBuf[0] ^= 0xff
    parsed.ciphertext = ctBuf.toString('base64')
    await expect(decryptBackupWithPassphrase(JSON.stringify(parsed), passphrase)).rejects.toThrow(
      /wrong backup passphrase/i,
    )

    // Legacy unencrypted backup still restores with `wasLegacyUnencrypted: true`
    const legacyPlaintext = JSON.stringify({
      schema: 'trustweave-credential-backup-v1',
      exportedAt: new Date().toISOString(),
      holderDid: state.holder.did,
      containsPrivateKeys: false,
      credentials: [{ format: 'vc-ld', credential: vcLd, selectivelyDisclosable: [] }],
    })
    expect(inspectBackupFormat(legacyPlaintext)).toBe('legacy-plaintext')
    const legacyResult = await restoreCredentialBackup(legacyPlaintext, undefined, {
      configuredIssuers: [],
      confirmedIssuer: issuerDid,
    })
    expect(legacyResult.restored).toBe(1)
    expect(legacyResult.wasLegacyUnencrypted).toBe(true)
  }, 20_000)
})

describe('4. VC-LD expiry validation & OpenID4VP host mismatch blocking', () => {
  const issuerDid = 'did:web:issuer.example.org'
  const holderDid = publicKeyToDidKey(generateEd25519KeyPair().publicKey)
  const policy = IssuerTrustPolicy.allowList([issuerDid])
  const fixedNow = Math.floor(Date.parse('2026-06-15T12:00:00Z') / 1000)

  it('validates validFrom, validUntil, and expirationDate on VC-LD import and discloses signatureVerified: false', () => {
    const validVcLd = JSON.stringify({
      '@context': ['https://www.w3.org/ns/credentials/v2'],
      type: ['VerifiableCredential', 'EmploymentCredential'],
      issuer: issuerDid,
      validFrom: '2026-01-01T00:00:00Z',
      validUntil: '2027-01-01T00:00:00Z',
      credentialSubject: { id: holderDid, role: 'Engineer' },
    })
    const result = verifyImportedCredential(validVcLd, 'vc-ld', {
      issuerPolicy: policy,
      holderDid,
      nowEpochSeconds: fixedNow,
    })
    expect(result).toEqual({ signatureVerified: false })

    // Expired via validUntil
    const expiredValidUntil = JSON.stringify({
      type: ['VerifiableCredential', 'EmploymentCredential'],
      issuer: issuerDid,
      validFrom: '2025-01-01T00:00:00Z',
      validUntil: '2026-06-01T00:00:00Z',
      credentialSubject: { id: holderDid },
    })
    expect(() =>
      verifyImportedCredential(expiredValidUntil, 'vc-ld', {
        issuerPolicy: policy,
        holderDid,
        nowEpochSeconds: fixedNow,
      }),
    ).toThrow(/expired/i)

    // Expired via VC v1.1 expirationDate
    const expiredExpirationDate = JSON.stringify({
      type: ['VerifiableCredential', 'EmploymentCredential'],
      issuer: issuerDid,
      expirationDate: '2026-06-15T11:59:59Z',
      credentialSubject: { id: holderDid },
    })
    expect(() =>
      verifyImportedCredential(expiredExpirationDate, 'vc-ld', {
        issuerPolicy: policy,
        holderDid,
        nowEpochSeconds: fixedNow,
      }),
    ).toThrow(/expired/i)

    // Not yet valid via validFrom
    const futureValidFrom = JSON.stringify({
      type: ['VerifiableCredential', 'EmploymentCredential'],
      issuer: issuerDid,
      validFrom: '2026-07-01T00:00:00Z',
      validUntil: '2027-07-01T00:00:00Z',
      credentialSubject: { id: holderDid },
    })
    expect(() =>
      verifyImportedCredential(futureValidFrom, 'vc-ld', {
        issuerPolicy: policy,
        holderDid,
        nowEpochSeconds: fixedNow,
      }),
    ).toThrow(/not valid yet/i)

    // Malformed date rejected
    const badDate = JSON.stringify({
      type: ['VerifiableCredential', 'EmploymentCredential'],
      issuer: issuerDid,
      validUntil: 'not-a-real-date',
      credentialSubject: { id: holderDid },
    })
    expect(() =>
      verifyImportedCredential(badDate, 'vc-ld', {
        issuerPolicy: policy,
        holderDid,
        nowEpochSeconds: fixedNow,
      }),
    ).toThrow(/invalid credential validUntil date/i)
  })

  it('blocks OpenID4VP client_id vs response_uri host mismatch when developerMode is false, and allows override when true', async () => {
    const mismatchIdentity = analyzeVerifierIdentity(
      { v: 1, type: 'trustweave-presentation-request', verifierUrl: 'https://evil.example.net' },
      {
        verifier: 'https://trusted-bank.example.com',
        audience: 'https://trusted-bank.example.com',
        nonce: 'nonce-mismatch',
        acceptedTypes: [],
        responseMode: 'direct_post',
        responseUri: 'https://evil.example.net/oid4vp/response/1',
      },
    )
    expect(mismatchIdentity.hostMismatch).toBe(true)

    const prodGuard = evaluatePresentationShareGuard(mismatchIdentity, { developerMode: false })
    expect(prodGuard.blocked).toBe(true)
    expect(prodGuard.reason).toBe('host_mismatch')
    expect(prodGuard.message).toMatch(/client_id/i)
    expect(prodGuard.message).toMatch(/response_uri/i)

    const devGuard = evaluatePresentationShareGuard(mismatchIdentity, { developerMode: true })
    expect(devGuard.blocked).toBe(false)
    expect(devGuard.reason).toBeNull()

    // Defense-in-depth in submitPresentationToVerifier also blocks host mismatch when developerMode is false
    const originalFetch = global.fetch
    const fetchSpy = jest.fn(async () => jsonResponse({ status: 'accepted' }))
    global.fetch = fetchSpy as unknown as typeof fetch
    try {
      await expect(
        submitPresentationToVerifier(
          {
            v: 1,
            type: 'trustweave-presentation-request',
            verifierUrl: 'https://evil.example.net',
            verifyEndpoint: '/oid4vp/response/1',
          },
          'vp-token',
          'vc+jwt',
          'nonce-mismatch',
          undefined,
          {
            verifier: 'https://trusted-bank.example.com',
            audience: 'https://trusted-bank.example.com',
            nonce: 'nonce-mismatch',
            acceptedTypes: [],
            responseMode: 'direct_post',
            responseUri: 'https://evil.example.net/oid4vp/response/1',
          },
          { developerMode: false },
        ),
      ).rejects.toThrow(/client_id.*response_uri/i)
      expect(fetchSpy).not.toHaveBeenCalled()

      // Developer mode explicitly allows override
      const devResult = await submitPresentationToVerifier(
        {
          v: 1,
          type: 'trustweave-presentation-request',
          verifierUrl: 'https://evil.example.net',
          verifyEndpoint: '/oid4vp/response/1',
        },
        'vp-token',
        'vc+jwt',
        'nonce-mismatch',
        undefined,
        {
          verifier: 'https://trusted-bank.example.com',
          audience: 'https://trusted-bank.example.com',
          nonce: 'nonce-mismatch',
          acceptedTypes: [],
          responseMode: 'direct_post',
          responseUri: 'https://evil.example.net/oid4vp/response/1',
        },
        { developerMode: true },
      )
      expect(devResult.valid).toBe(true)
      expect(fetchSpy).toHaveBeenCalledTimes(1)
    } finally {
      global.fetch = originalFetch
    }
  })
})
