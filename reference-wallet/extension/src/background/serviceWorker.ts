/**
 * MV3 Background Service Worker & testable Wallet Controller for the TrustWeave Chrome Extension.
 *
 * All sensitive key operations (vault unlock, Ed25519 signing, OpenID4VCI proof JWT,
 * OpenID4VP presentation signing, backup encryption) execute exclusively inside the
 * controller; UI pages receive only sanitized snapshots (never private keys).
 */
import {
  b64uDecode,
  b64uEncode,
  generateEd25519KeyPair,
  publicKeyToDidKey,
  type Ed25519KeyPair,
} from '../lib/crypto'
import { validateBiometricBridgeUrl } from '../lib/biometricAuth'
import {
  extractCredentialSummary,
  extractDisplayClaims,
  IssuerTrustPolicy,
  UntrustedIssuerError,
  verifyImportedCredential,
  withAcceptedIssuer,
  type CredentialFormat,
} from '../lib/credentialVerify'
import { claimCredentialFromUri, classifyIncomingPayload } from '../lib/ingress'
import type {
  ApprovalResolveClaimResult,
  ApprovalResolveShareResult,
  BackupRestoreResult,
  IngressHandleResult,
  WalletRequest,
  WalletResponse,
  WalletStateSnapshot,
} from '../lib/messages'
import {
  analyzeVerifierIdentity,
  buildPresentation,
  credentialMatchesRequest,
  declinePresentation,
  evaluateShareGuard,
  fetchPresentationRequest,
  submitPresentation,
} from '../lib/presentation'
import {
  clearBiometricWrappedDek,
  clearSessionDek,
  createChromeStorageAdapter,
  DEFAULT_VAULT_META,
  readBiometricWrappedDek,
  readEncryptedVault,
  readPendingApproval,
  readSessionDekRaw,
  readVaultMeta,
  readWrappedDek,
  writeBiometricWrappedDek,
  writeEncryptedVault,
  writePendingApproval,
  writeSessionDekRaw,
  writeVaultMeta,
  writeWrappedDek,
  type ActivityEntry,
  type ExtensionStorageAdapter,
  type PendingClaimApproval,
  type PendingShareApproval,
  type StoredCredential,
  type VaultData,
  type VaultPublicMeta,
} from '../lib/storage'
import {
  assertValidPassphrase,
  decryptBackup,
  decryptJson,
  DEFAULT_PBKDF2_ITERATIONS,
  encryptBackup,
  encryptJson,
  exportDekRaw,
  generateDek,
  importDekRaw,
  inspectBackupFormat,
  LEGACY_PLAINTEXT_BACKUP_SCHEMA,
  unwrapDek,
  unwrapDekWithPrf,
  wrapDek,
  wrapDekWithPrf,
} from '../lib/vaultCrypto'

export const AUTO_LOCK_ALARM_NAME = 'trustweave-auto-lock'
const MAX_ACTIVITY_ENTRIES = 100

export interface WalletControllerDeps {
  storage: ExtensionStorageAdapter
  fetchImpl?: typeof fetch
  pbkdf2Iterations?: number
  scheduleAutoLock?: (minutes: number) => Promise<void> | void
  clearAutoLock?: () => Promise<void> | void
  openApprovalWindow?: () => Promise<void> | void
  nowEpochSeconds?: () => number
}

interface CredentialBackupPayload {
  schema: typeof LEGACY_PLAINTEXT_BACKUP_SCHEMA
  exportedAt: string
  holderDid: string
  containsPrivateKeys: false
  credentials: Array<{
    format: CredentialFormat
    credential: string
    selectivelyDisclosable: string[]
    issuerName?: string
  }>
}

function newId(): string {
  return globalThis.crypto.randomUUID()
}

function holderKeyPairFromVault(vault: VaultData): Ed25519KeyPair {
  return {
    publicKey: b64uDecode(vault.holder.publicKey),
    privateKey: b64uDecode(vault.holder.privateKey),
  }
}

function appendActivityEntry(
  vault: VaultData,
  entry: Omit<ActivityEntry, 'id' | 'timestamp'>,
): void {
  vault.activity.unshift({
    id: newId(),
    timestamp: new Date().toISOString(),
    ...entry,
  })
  if (vault.activity.length > MAX_ACTIVITY_ENTRIES) {
    vault.activity.length = MAX_ACTIVITY_ENTRIES
  }
}

function upsertStoredCredential(
  vault: VaultData,
  cred: StoredCredential,
): { credential: StoredCredential; replaced: boolean } {
  const existingIdx = vault.credentials.findIndex(
    (c) =>
      c.credential === cred.credential ||
      (c.issuerDid === cred.issuerDid &&
        c.format === cred.format &&
        c.type.join('|') === cred.type.join('|') &&
        c.preview.title === cred.preview.title),
  )
  if (existingIdx >= 0) {
    const existingId = vault.credentials[existingIdx].id
    const updated: StoredCredential = { ...cred, id: existingId }
    vault.credentials[existingIdx] = updated
    return { credential: updated, replaced: true }
  }
  vault.credentials.unshift(cred)
  return { credential: cred, replaced: false }
}

export interface WalletController {
  handleMessage<M extends WalletRequest>(message: M): Promise<WalletResponse<M['type']>>
  lockVault(): Promise<void>
}

export function createWalletController(deps: WalletControllerDeps): WalletController {
  const { storage } = deps
  const iterations = deps.pbkdf2Iterations ?? DEFAULT_PBKDF2_ITERATIONS
  const nowSec = () => (deps.nowEpochSeconds ? deps.nowEpochSeconds() : Math.floor(Date.now() / 1000))

  async function refreshAutoLock(): Promise<void> {
    const meta = await readVaultMeta(storage)
    if (deps.scheduleAutoLock && meta.autoLockMinutes > 0) {
      await deps.scheduleAutoLock(meta.autoLockMinutes)
    }
  }

  async function getUnlockedContext(): Promise<{ dek: CryptoKey; vault: VaultData } | null> {
    const rawDek = await readSessionDekRaw(storage)
    if (!rawDek) return null
    const encrypted = await readEncryptedVault(storage)
    if (!encrypted) return null
    try {
      const dek = await importDekRaw(rawDek)
      const vault = await decryptJson<VaultData>(encrypted, dek)
      return { dek, vault }
    } catch {
      await clearSessionDek(storage)
      return null
    }
  }

  async function requireUnlocked(): Promise<{ dek: CryptoKey; vault: VaultData }> {
    const ctx = await getUnlockedContext()
    if (!ctx) {
      throw new Error('Wallet is locked. Unlock your vault to continue.')
    }
    await refreshAutoLock()
    return ctx
  }

  async function persistVault(vault: VaultData, dek: CryptoKey): Promise<void> {
    const envelope = await encryptJson(vault, dek)
    await writeEncryptedVault(storage, envelope)
  }

  async function buildStateSnapshot(): Promise<WalletStateSnapshot> {
    const meta = await readVaultMeta(storage)
    const pendingApproval = await readPendingApproval(storage)
    const ctx = await getUnlockedContext()
    if (!ctx) {
      return {
        meta,
        unlocked: false,
        holderDid: null,
        credentials: [],
        acceptedIssuers: [],
        activity: [],
        pendingApproval,
      }
    }
    return {
      meta,
      unlocked: true,
      holderDid: ctx.vault.holder.did,
      credentials: ctx.vault.credentials,
      acceptedIssuers: ctx.vault.acceptedIssuers,
      activity: ctx.vault.activity,
      pendingApproval,
    }
  }

  async function lockVault(): Promise<void> {
    await clearSessionDek(storage)
    await writePendingApproval(storage, null)
    if (deps.clearAutoLock) {
      await deps.clearAutoLock()
    }
  }

  async function dispatch(message: WalletRequest): Promise<unknown> {
    switch (message.type) {
      case 'VAULT_GET_STATE': {
        return buildStateSnapshot()
      }

      case 'VAULT_CREATE': {
        const meta = await readVaultMeta(storage)
        if (meta.initialized) {
          throw new Error('Vault is already initialized. Unlock it or reset your wallet first.')
        }
        assertValidPassphrase(message.passphrase, 'Vault passphrase')
        const kp = generateEd25519KeyPair()
        const holderDid = publicKeyToDidKey(kp.publicKey)
        const dek = await generateDek()
        const wrapped = await wrapDek(dek, message.passphrase, iterations)
        const vault: VaultData = {
          version: 1,
          holder: {
            did: holderDid,
            publicKey: b64uEncode(kp.publicKey),
            privateKey: b64uEncode(kp.privateKey),
            createdAt: new Date().toISOString(),
          },
          credentials: [],
          acceptedIssuers: [],
          activity: [],
        }
        await writeWrappedDek(storage, wrapped)
        await persistVault(vault, dek)
        await writeVaultMeta(storage, { ...DEFAULT_VAULT_META, initialized: true })
        await writeSessionDekRaw(storage, await exportDekRaw(dek))
        await refreshAutoLock()
        return buildStateSnapshot()
      }

      case 'VAULT_UNLOCK': {
        const meta = await readVaultMeta(storage)
        if (!meta.initialized) {
          throw new Error('No wallet vault found. Create a new vault first.')
        }
        const wrapped = await readWrappedDek(storage)
        const encrypted = await readEncryptedVault(storage)
        if (!wrapped || !encrypted) {
          throw new Error('Wallet vault data is missing or corrupted.')
        }
        const dek = await unwrapDek(wrapped, message.passphrase)
        // Verify vault ciphertext decrypts cleanly before caching session DEK.
        const vault = await decryptJson<VaultData>(encrypted, dek)
        const derivedDid = publicKeyToDidKey(b64uDecode(vault.holder.publicKey))
        if (derivedDid !== vault.holder.did) {
          throw new Error('Wallet identity key consistency check failed.')
        }
        await writeSessionDekRaw(storage, await exportDekRaw(dek))
        await refreshAutoLock()
        return buildStateSnapshot()
      }

      case 'VAULT_ENROLL_BIOMETRIC': {
        const { dek, vault } = await requireUnlocked()
        const meta = await readVaultMeta(storage)
        const credentialId = typeof message.credentialId === 'string' ? message.credentialId.trim() : ''
        if (!credentialId) {
          throw new Error('Biometric credential ID is required.')
        }
        const saltB64u = typeof message.saltB64u === 'string' ? message.saltB64u.trim() : ''
        if (!saltB64u) {
          throw new Error('Biometric salt is required.')
        }
        let saltBytes: Uint8Array<ArrayBuffer>
        try {
          saltBytes = b64uDecode(saltB64u)
        } catch {
          throw new Error('Biometric salt is not valid base64url.')
        }
        if (saltBytes.length < 16) {
          throw new Error('Biometric salt must be at least 16 bytes.')
        }

        const validatedBridgeUrl =
          typeof message.bridgeUrl === 'string' && message.bridgeUrl.trim().length > 0
            ? validateBiometricBridgeUrl(message.bridgeUrl, meta.developerMode).toString()
            : meta.biometricBridgeUrl

        const hasPrfKey = Boolean(
          message.prfSupported &&
            typeof message.prfKeyB64u === 'string' &&
            message.prfKeyB64u.trim().length > 0,
        )

        if (hasPrfKey) {
          let prfKeyBytes: Uint8Array<ArrayBuffer>
          try {
            prfKeyBytes = b64uDecode(message.prfKeyB64u!.trim())
          } catch {
            throw new Error('Biometric PRF key is not valid base64url.')
          }
          const wrappedPrf = await wrapDekWithPrf(dek, prfKeyBytes, saltBytes)
          await writeBiometricWrappedDek(storage, wrappedPrf)
        } else {
          await clearBiometricWrappedDek(storage)
        }

        const rpId = typeof message.rpId === 'string' ? message.rpId.trim() : ''
        const nextMeta: VaultPublicMeta = {
          initialized: meta.initialized,
          autoLockMinutes: meta.autoLockMinutes,
          developerMode: meta.developerMode,
          biometricEnabled: true,
          biometricPrfSupported: hasPrfKey,
          biometricCredentialId: credentialId,
          biometricSaltB64u: saltB64u,
          ...(rpId ? { biometricRpId: rpId } : {}),
          biometricBridgeUrl: validatedBridgeUrl,
          requireBiometricForShare: meta.requireBiometricForShare,
          requireFaceMatchForPortrait: meta.requireFaceMatchForPortrait,
        }
        await writeVaultMeta(storage, nextMeta)

        appendActivityEntry(vault, {
          kind: 'updated',
          title: 'Enabled OS biometric security',
          subtitle: hasPrfKey
            ? 'WebAuthn PRF unlock and biometric confirmation enabled'
            : 'OS biometric confirmation enabled (passphrase required to unlock)',
          status: 'success',
        })
        await persistVault(vault, dek)
        return buildStateSnapshot()
      }

      case 'VAULT_UNLOCK_BIOMETRIC': {
        const meta = await readVaultMeta(storage)
        if (!meta.initialized) {
          throw new Error('No wallet vault found. Create a new vault first.')
        }
        if (!meta.biometricEnabled || !meta.biometricPrfSupported) {
          throw new Error('Biometric unlock is not enabled for this wallet.')
        }
        const prfKeyB64u = typeof message.prfKeyB64u === 'string' ? message.prfKeyB64u.trim() : ''
        if (!prfKeyB64u) {
          throw new Error('Biometric PRF key is required to unlock.')
        }
        const wrappedPrf = await readBiometricWrappedDek(storage)
        const encrypted = await readEncryptedVault(storage)
        if (!wrappedPrf || !encrypted) {
          throw new Error('Biometric vault key is missing or corrupted. Unlock with your passphrase.')
        }
        let prfKeyBytes: Uint8Array<ArrayBuffer>
        try {
          prfKeyBytes = b64uDecode(prfKeyB64u)
        } catch {
          throw new Error('Biometric unlock failed: invalid PRF key.')
        }
        const dek = await unwrapDekWithPrf(wrappedPrf, prfKeyBytes)
        // Verify vault ciphertext decrypts cleanly before caching session DEK.
        const vault = await decryptJson<VaultData>(encrypted, dek)
        const derivedDid = publicKeyToDidKey(b64uDecode(vault.holder.publicKey))
        if (derivedDid !== vault.holder.did) {
          throw new Error('Wallet identity key consistency check failed.')
        }
        await writeSessionDekRaw(storage, await exportDekRaw(dek))
        await refreshAutoLock()
        return buildStateSnapshot()
      }

      case 'VAULT_DISABLE_BIOMETRIC': {
        const { dek, vault } = await requireUnlocked()
        await clearBiometricWrappedDek(storage)
        const meta = await readVaultMeta(storage)
        const nextMeta: VaultPublicMeta = {
          initialized: meta.initialized,
          autoLockMinutes: meta.autoLockMinutes,
          developerMode: meta.developerMode,
          biometricEnabled: false,
          biometricPrfSupported: false,
          biometricBridgeUrl: meta.biometricBridgeUrl,
          requireBiometricForShare: false,
          requireFaceMatchForPortrait: meta.requireFaceMatchForPortrait,
        }
        await writeVaultMeta(storage, nextMeta)
        appendActivityEntry(vault, {
          kind: 'updated',
          title: 'Disabled OS biometric security',
          subtitle: 'Removed biometric wrapped key from this device',
          status: 'success',
        })
        await persistVault(vault, dek)
        return buildStateSnapshot()
      }

      case 'VAULT_LOCK': {
        await lockVault()
        return buildStateSnapshot()
      }

      case 'VAULT_RESET': {
        await clearBiometricWrappedDek(storage)
        await storage.local.clear()
        await storage.session.clear()
        if (deps.clearAutoLock) {
          await deps.clearAutoLock()
        }
        return buildStateSnapshot()
      }

      case 'VAULT_UPDATE_SETTINGS': {
        const current = await readVaultMeta(storage)
        const nextDeveloperMode =
          typeof message.developerMode === 'boolean' ? message.developerMode : current.developerMode
        const nextBridgeUrl =
          typeof message.biometricBridgeUrl === 'string'
            ? validateBiometricBridgeUrl(message.biometricBridgeUrl, nextDeveloperMode).toString()
            : current.biometricBridgeUrl
        const next: VaultPublicMeta = {
          ...current,
          ...(typeof message.autoLockMinutes === 'number' &&
          Number.isFinite(message.autoLockMinutes) &&
          message.autoLockMinutes > 0
            ? { autoLockMinutes: Math.min(1440, Math.max(1, Math.round(message.autoLockMinutes))) }
            : {}),
          developerMode: nextDeveloperMode,
          biometricBridgeUrl: nextBridgeUrl,
          ...(typeof message.requireBiometricForShare === 'boolean'
            ? { requireBiometricForShare: message.requireBiometricForShare }
            : {}),
          ...(typeof message.requireFaceMatchForPortrait === 'boolean'
            ? { requireFaceMatchForPortrait: message.requireFaceMatchForPortrait }
            : {}),
        }
        await writeVaultMeta(storage, next)
        if (await readSessionDekRaw(storage)) {
          await refreshAutoLock()
        }
        return buildStateSnapshot()
      }

      case 'VAULT_DELETE_CREDENTIAL': {
        const { dek, vault } = await requireUnlocked()
        const idx = vault.credentials.findIndex((c) => c.id === message.credentialId)
        if (idx >= 0) {
          const [removed] = vault.credentials.splice(idx, 1)
          appendActivityEntry(vault, {
            kind: 'removed',
            title: removed.preview.title,
            subtitle: removed.preview.subtitle,
            status: 'success',
          })
          await persistVault(vault, dek)
        }
        return buildStateSnapshot()
      }

      case 'VAULT_REMOVE_TRUSTED_ISSUER': {
        const { dek, vault } = await requireUnlocked()
        vault.acceptedIssuers = vault.acceptedIssuers.filter((did) => did !== message.issuerDid)
        await persistVault(vault, dek)
        return buildStateSnapshot()
      }

      case 'VAULT_EXPORT_BACKUP': {
        const { dek, vault } = await requireUnlocked()
        assertValidPassphrase(message.passphrase, 'Backup passphrase')
        const payload: CredentialBackupPayload = {
          schema: LEGACY_PLAINTEXT_BACKUP_SCHEMA,
          exportedAt: new Date().toISOString(),
          holderDid: vault.holder.did,
          containsPrivateKeys: false,
          credentials: vault.credentials.map((c) => ({
            format: c.format,
            credential: c.credential,
            selectivelyDisclosable: c.selectivelyDisclosable,
            issuerName: c.issuerName,
          })),
        }
        const backupJson = await encryptBackup(payload, message.passphrase, iterations)
        appendActivityEntry(vault, {
          kind: 'backup',
          title: 'Exported encrypted credential backup',
          subtitle: `${payload.credentials.length} credential${payload.credentials.length === 1 ? '' : 's'} (no private keys)`,
          status: 'success',
        })
        await persistVault(vault, dek)
        return { backupJson, credentialCount: payload.credentials.length }
      }

      case 'VAULT_RESTORE_BACKUP': {
        const { dek, vault } = await requireUnlocked()
        const kind = inspectBackupFormat(message.backupJson)
        if (kind === 'invalid') {
          throw new Error('Unrecognized backup format.')
        }
        let parsed: Partial<CredentialBackupPayload>
        const wasLegacyUnencrypted = kind === 'legacy-plaintext'
        if (kind === 'encrypted') {
          if (!message.passphrase) {
            throw new Error('This backup is encrypted. Enter your backup passphrase to restore it.')
          }
          parsed = await decryptBackup<Partial<CredentialBackupPayload>>(
            message.backupJson,
            message.passphrase,
          )
        } else {
          parsed = JSON.parse(message.backupJson) as Partial<CredentialBackupPayload>
        }

        if (parsed.schema !== LEGACY_PLAINTEXT_BACKUP_SCHEMA || !Array.isArray(parsed.credentials)) {
          throw new Error('Unrecognized backup payload.')
        }
        if (parsed.holderDid && parsed.holderDid !== vault.holder.did) {
          throw new Error(
            'This backup belongs to a different wallet key. Ask your issuers to reissue credentials for this wallet.',
          )
        }

        let restored = 0
        let skipped = 0
        const untrustedIssuers = new Set<string>()
        const now = nowSec()

        for (const item of parsed.credentials) {
          try {
            const summary = extractCredentialSummary(item.credential, item.format, {
              issuerName: item.issuerName,
              subjectDid: vault.holder.did,
            })
            const policy = message.confirmUntrustedIssuers
              ? IssuerTrustPolicy.allowList([...vault.acceptedIssuers, summary.issuerDid])
              : IssuerTrustPolicy.allowList(vault.acceptedIssuers)

            const verified = verifyImportedCredential(item.credential, item.format, {
              issuerPolicy: policy,
              holderDid: vault.holder.did,
              nowEpochSeconds: now,
              credentialTitle: summary.title,
            })

            if (message.confirmUntrustedIssuers && !vault.acceptedIssuers.includes(verified.issuerDid)) {
              vault.acceptedIssuers = withAcceptedIssuer(vault.acceptedIssuers, verified.issuerDid)
            }

            upsertStoredCredential(vault, {
              id: newId(),
              format: item.format,
              credential: item.credential,
              receivedAt: new Date().toISOString(),
              issuerDid: verified.issuerDid,
              issuerName: item.issuerName ?? summary.issuerName,
              trustSource: 'confirmed',
              signatureVerified: verified.signatureVerified,
              subjectDid: verified.subjectDid ?? vault.holder.did,
              type: summary.types,
              preview: { title: summary.title, subtitle: summary.subtitle },
              selectivelyDisclosable: item.selectivelyDisclosable ?? summary.selectivelyDisclosable,
              validFrom: summary.validFrom,
              validUntil: summary.validUntil,
            })
            restored += 1
          } catch (err) {
            if (err instanceof UntrustedIssuerError) {
              untrustedIssuers.add(err.issuerDid)
            }
            skipped += 1
          }
        }

        if (restored > 0) {
          appendActivityEntry(vault, {
            kind: 'restored',
            title: 'Restored credential backup',
            subtitle: `${restored} credential${restored === 1 ? '' : 's'} verified and restored`,
            status: 'success',
          })
          await persistVault(vault, dek)
        }

        const result: BackupRestoreResult = {
          restored,
          skipped,
          untrustedIssuers: [...untrustedIssuers],
          wasLegacyUnencrypted,
        }
        return result
      }

      case 'INGRESS_HANDLE_URI': {
        const { vault } = await requireUnlocked()
        const meta = await readVaultMeta(storage)
        const classified = classifyIncomingPayload(message.uri)
        if (classified.kind === 'unknown') {
          throw new Error('Unrecognized link or QR payload. Expected an OpenID4VCI offer, /claim link, or OpenID4VP request.')
        }

        if (classified.kind === 'credential-offer') {
          const kp = holderKeyPairFromVault(vault)
          const claimed = await claimCredentialFromUri(message.uri, kp, {
            developerMode: meta.developerMode,
            fetchImpl: deps.fetchImpl,
          })

          // Cryptographic & structural verification happens BEFORE showing approval UI.
          // We run with a policy allowing the claimed issuer to verify the signature & bounds,
          // and separately check whether the issuer is already in `vault.acceptedIssuers`.
          const issuerAlreadyTrusted = vault.acceptedIssuers.includes(claimed.issuer)
          const verified = verifyImportedCredential(claimed.credential, claimed.format, {
            issuerPolicy: IssuerTrustPolicy.allowList([claimed.issuer]),
            holderDid: vault.holder.did,
            nowEpochSeconds: nowSec(),
            credentialTitle: claimed.preview.title,
          })

          const pending: PendingClaimApproval = {
            id: newId(),
            kind: 'claim',
            createdAt: new Date().toISOString(),
            sourceUri: message.uri,
            tabOrigin: message.tabOrigin,
            issuerDid: verified.issuerDid,
            issuerName: claimed.issuerName,
            issuerOrigin: claimed.issuerOrigin,
            issuerTransport: claimed.issuerTransport,
            issuerAlreadyTrusted,
            signatureVerified: verified.signatureVerified,
            format: claimed.format,
            credential: claimed.credential,
            subjectDid: verified.subjectDid ?? claimed.subjectDid,
            type: claimed.type,
            selectivelyDisclosable: claimed.selectivelyDisclosable,
            preview: claimed.preview,
            claims: extractDisplayClaims(claimed.credential, claimed.format, claimed.selectivelyDisclosable),
            validFrom: claimed.validFrom,
            validUntil: claimed.validUntil,
          }
          await writePendingApproval(storage, pending)
          if (message.openApprovalWindow && deps.openApprovalWindow) {
            await deps.openApprovalWindow()
          }
          const result: IngressHandleResult = { pending }
          return result
        }

        // OpenID4VP presentation request
        const req = await fetchPresentationRequest(message.uri, {
          developerMode: meta.developerMode,
          fetchImpl: deps.fetchImpl,
        })
        const verifierIdentity = analyzeVerifierIdentity(req, message.tabOrigin)
        const guard = evaluateShareGuard(verifierIdentity, meta.developerMode)
        const trustedSet = new Set(vault.acceptedIssuers)
        const matchingCredentialIds = vault.credentials
          .filter(
            (c) =>
              trustedSet.has(c.issuerDid) &&
              credentialMatchesRequest(c.type, req.acceptedTypes),
          )
          .map((c) => c.id)

        const pending: PendingShareApproval = {
          id: newId(),
          kind: 'share',
          createdAt: new Date().toISOString(),
          sourceUri: message.uri,
          tabOrigin: message.tabOrigin,
          request: req,
          verifierIdentity,
          shareBlocked: guard.blocked,
          shareBlockedReason: guard.reason,
          shareBlockedMessage: guard.message,
          matchingCredentialIds,
        }
        await writePendingApproval(storage, pending)
        if (message.openApprovalWindow && deps.openApprovalWindow) {
          await deps.openApprovalWindow()
        }
        const result: IngressHandleResult = { pending }
        return result
      }

      case 'APPROVAL_GET_PENDING': {
        const pending = await readPendingApproval(storage)
        return { pending }
      }

      case 'APPROVAL_RESOLVE_CLAIM': {
        const { dek, vault } = await requireUnlocked()
        const pending = await readPendingApproval(storage)
        if (!pending || pending.kind !== 'claim' || pending.id !== message.approvalId) {
          throw new Error('No matching pending credential claim found.')
        }

        if (!message.approve) {
          await writePendingApproval(storage, null)
          const res: ApprovalResolveClaimResult = { stored: false }
          return res
        }

        const allowIssuer = message.trustIssuer ? pending.issuerDid : null
        const policy = IssuerTrustPolicy.allowList([
          ...vault.acceptedIssuers,
          ...(allowIssuer ? [allowIssuer] : []),
        ])

        // Re-verify fail-closed right before persisting!
        const verified = verifyImportedCredential(pending.credential, pending.format, {
          issuerPolicy: policy,
          holderDid: vault.holder.did,
          nowEpochSeconds: nowSec(),
          credentialTitle: pending.preview.title,
        })

        const wasUntrusted = !vault.acceptedIssuers.includes(verified.issuerDid)
        if (wasUntrusted && allowIssuer === verified.issuerDid) {
          vault.acceptedIssuers = withAcceptedIssuer(vault.acceptedIssuers, verified.issuerDid)
          appendActivityEntry(vault, {
            kind: 'trusted_issuer',
            title: 'Trusted new issuer',
            subtitle: pending.preview.title,
            counterparty: pending.issuerName ?? verified.issuerDid,
            status: 'success',
          })
        }

        const stored = upsertStoredCredential(vault, {
          id: newId(),
          format: pending.format,
          credential: pending.credential,
          receivedAt: new Date().toISOString(),
          issuerDid: verified.issuerDid,
          issuerName: pending.issuerName,
          issuerOrigin: pending.issuerOrigin,
          trustSource: 'confirmed',
          signatureVerified: verified.signatureVerified,
          subjectDid: verified.subjectDid ?? vault.holder.did,
          type: pending.type,
          preview: pending.preview,
          selectivelyDisclosable: pending.selectivelyDisclosable,
          validFrom: pending.validFrom,
          validUntil: pending.validUntil,
        })

        appendActivityEntry(vault, {
          kind: stored.replaced ? 'updated' : 'added',
          title: pending.preview.title,
          subtitle: pending.preview.subtitle,
          counterparty: pending.issuerName ?? verified.issuerDid,
          status: 'success',
        })

        await persistVault(vault, dek)
        await writePendingApproval(storage, null)

        const res: ApprovalResolveClaimResult = {
          stored: true,
          credential: stored.credential,
          replaced: stored.replaced,
        }
        return res
      }

      case 'APPROVAL_RESOLVE_SHARE': {
        const { dek, vault } = await requireUnlocked()
        const meta = await readVaultMeta(storage)
        const pending = await readPendingApproval(storage)
        if (!pending || pending.kind !== 'share' || pending.id !== message.approvalId) {
          throw new Error('No matching pending presentation request found.')
        }

        if (!message.approve) {
          await declinePresentation(pending.request, {
            developerMode: meta.developerMode,
            fetchImpl: deps.fetchImpl,
          })
          appendActivityEntry(vault, {
            kind: 'declined',
            title: 'Declined share request',
            counterparty: pending.verifierIdentity.destinationHost ?? pending.request.verifier,
            status: 'success',
          })
          await persistVault(vault, dek)
          await writePendingApproval(storage, null)
          const res: ApprovalResolveShareResult = { shared: false, declined: true }
          return res
        }

        const guard = evaluateShareGuard(pending.verifierIdentity, meta.developerMode)
        if (guard.blocked) {
          throw new Error(guard.message ?? 'Presentation sharing is blocked for security reasons.')
        }

        const cred = vault.credentials.find((c) => c.id === message.credentialId)
        if (!cred) {
          throw new Error('Selected credential was not found in your wallet.')
        }
        if (!vault.acceptedIssuers.includes(cred.issuerDid)) {
          throw new Error(
            'This credential’s issuer was removed from your trusted issuers list and can no longer be shared.',
          )
        }

        const disclosed = message.disclosedClaims ?? cred.selectivelyDisclosable
        const kp = holderKeyPairFromVault(vault)
        const vp = buildPresentation(cred, kp, pending.request, disclosed, nowSec())
        const verification = await submitPresentation(pending.request, vp, cred.format, {
          developerMode: meta.developerMode,
          fetchImpl: deps.fetchImpl,
          tabOrigin: pending.tabOrigin,
        })

        appendActivityEntry(vault, {
          kind: 'shared',
          title: cred.preview.title,
          subtitle: cred.preview.subtitle,
          counterparty: pending.verifierIdentity.destinationHost ?? pending.request.verifier,
          detailsShared:
            cred.format === 'vc+sd-jwt' ? disclosed.length : undefined,
          totalDetails:
            cred.format === 'vc+sd-jwt' ? cred.selectivelyDisclosable.length : undefined,
          status: verification.valid ? 'success' : 'failed',
        })
        await persistVault(vault, dek)
        await writePendingApproval(storage, null)

        const res: ApprovalResolveShareResult = {
          shared: true,
          declined: false,
          verification,
        }
        return res
      }

      case 'APPROVAL_CANCEL': {
        const pending = await readPendingApproval(storage)
        if (!pending) return { cancelled: false }
        if (message.approvalId && pending.id !== message.approvalId) {
          return { cancelled: false }
        }
        if (pending.kind === 'share') {
          const meta = await readVaultMeta(storage)
          await declinePresentation(pending.request, {
            developerMode: meta.developerMode,
            fetchImpl: deps.fetchImpl,
          })
        }
        await writePendingApproval(storage, null)
        return { cancelled: true }
      }
    }
  }

  return {
    lockVault,
    async handleMessage<M extends WalletRequest>(message: M): Promise<WalletResponse<M['type']>> {
      try {
        const data = await dispatch(message)
        return { ok: true, data: data as never }
      } catch (err) {
        const error = err instanceof Error ? err.message : String(err)
        return { ok: false, error }
      }
    },
  }
}

// ---------------------------------------------------------------------------
// Chrome MV3 Service Worker Registration
// ---------------------------------------------------------------------------

if (typeof chrome !== 'undefined' && chrome.runtime?.id && chrome.runtime.onMessage) {
  const controller = createWalletController({
    storage: createChromeStorageAdapter(),
    scheduleAutoLock: async (minutes) => {
      if (chrome.alarms) {
        await chrome.alarms.clear(AUTO_LOCK_ALARM_NAME)
        chrome.alarms.create(AUTO_LOCK_ALARM_NAME, { delayInMinutes: minutes })
      }
    },
    clearAutoLock: async () => {
      if (chrome.alarms) {
        await chrome.alarms.clear(AUTO_LOCK_ALARM_NAME)
      }
    },
    openApprovalWindow: async () => {
      if (!chrome.windows?.create) return
      const url = chrome.runtime.getURL('approve.html')
      await chrome.windows.create({
        url,
        type: 'popup',
        width: 420,
        height: 660,
        focused: true,
      })
    },
  })

  chrome.runtime.onMessage.addListener((message: WalletRequest, _sender, sendResponse) => {
    if (!message || typeof message !== 'object' || typeof message.type !== 'string') {
      return false
    }
    void controller.handleMessage(message).then(sendResponse)
    return true
  })

  chrome.alarms?.onAlarm.addListener((alarm) => {
    if (alarm.name === AUTO_LOCK_ALARM_NAME) {
      void controller.lockVault()
    }
  })

  chrome.runtime.onInstalled?.addListener(() => {
    // Ensure session state starts clean on extension install/update.
    void chrome.storage?.session?.remove?.(['tw.session.dek.v1', 'tw.pending.approval.v1'])
  })
}
