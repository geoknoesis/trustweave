/**
 * Storage abstraction for the TrustWeave Chrome Extension.
 *
 * Security boundaries:
 *  - `chrome.storage.local` holds ONLY ciphertext (`tw.vault.enc.v1`), the passphrase-wrapped
 *    DEK (`tw.vault.dek.v1`), and non-sensitive public metadata (`tw.vault.meta.v1`).
 *  - `chrome.storage.session` (in-memory only, wiped on browser close or auto-lock alarm)
 *    holds the unlocked raw DEK (`tw.session.dek.v1`) and transient pending approval state
 *    (`tw.pending.approval.v1`).
 */
import type { CredentialFormat, IssuerTrustSource, ClaimRow } from './credentialVerify'
import type {
  EncryptedVaultEnvelope,
  WrappedDekEnvelope,
  WrappedDekPrfEnvelope,
} from './vaultCrypto'
import type { PresentationRequestParams, VerifierIdentityAssessment } from './presentation'
import { DEFAULT_BIOMETRIC_BRIDGE_URL } from './biometricAuth'

export const STORAGE_KEYS = {
  VAULT_ENC: 'tw.vault.enc.v1',
  VAULT_DEK: 'tw.vault.dek.v1',
  VAULT_DEK_BIOMETRIC: 'tw.vault.dek.biometric.v1',
  VAULT_META: 'tw.vault.meta.v1',
  SESSION_DEK: 'tw.session.dek.v1',
  PENDING_APPROVAL: 'tw.pending.approval.v1',
} as const

export const DEFAULT_AUTO_LOCK_MINUTES = 15

export interface HolderIdentity {
  did: string
  /** Base64url-encoded 32-byte Ed25519 public key. */
  publicKey: string
  /** Base64url-encoded 32-byte Ed25519 private key (encrypted inside vault blob). */
  privateKey: string
  createdAt: string
}

export interface StoredCredential {
  id: string
  format: CredentialFormat
  credential: string
  receivedAt: string
  issuerDid: string
  issuerName?: string
  issuerOrigin?: string
  trustSource: IssuerTrustSource
  signatureVerified: boolean
  subjectDid: string
  type: string[]
  preview: {
    title: string
    subtitle?: string
  }
  selectivelyDisclosable: string[]
  validFrom?: string
  validUntil?: string
}

export type ActivityKind =
  | 'added'
  | 'updated'
  | 'shared'
  | 'removed'
  | 'trusted_issuer'
  | 'backup'
  | 'restored'
  | 'declined'

export interface ActivityEntry {
  id: string
  timestamp: string
  kind: ActivityKind
  title: string
  subtitle?: string
  counterparty?: string
  detailsShared?: number
  totalDetails?: number
  status: 'success' | 'failed'
}

export interface VaultData {
  version: 1
  holder: HolderIdentity
  credentials: StoredCredential[]
  acceptedIssuers: string[]
  activity: ActivityEntry[]
}

export interface VaultPublicMeta {
  initialized: boolean
  autoLockMinutes: number
  developerMode: boolean
  biometricEnabled: boolean
  biometricPrfSupported: boolean
  biometricCredentialId?: string
  biometricSaltB64u?: string
  biometricRpId?: string
  biometricBridgeUrl: string
  requireBiometricForShare: boolean
  requireFaceMatchForPortrait: boolean
}

export const DEFAULT_VAULT_META: VaultPublicMeta = {
  initialized: false,
  autoLockMinutes: DEFAULT_AUTO_LOCK_MINUTES,
  developerMode: false,
  biometricEnabled: false,
  biometricPrfSupported: false,
  biometricBridgeUrl: DEFAULT_BIOMETRIC_BRIDGE_URL,
  requireBiometricForShare: false,
  requireFaceMatchForPortrait: false,
}

export interface PendingClaimApproval {
  id: string
  kind: 'claim'
  createdAt: string
  sourceUri: string
  tabOrigin?: string
  issuerDid: string
  issuerName?: string
  issuerOrigin?: string
  issuerTransport?: 'https' | 'http'
  issuerAlreadyTrusted: boolean
  signatureVerified: boolean
  format: CredentialFormat
  credential: string
  subjectDid: string
  type: string[]
  selectivelyDisclosable: string[]
  preview: { title: string; subtitle?: string }
  claims: ClaimRow[]
  validFrom?: string
  validUntil?: string
}

export interface PendingShareApproval {
  id: string
  kind: 'share'
  createdAt: string
  sourceUri: string
  tabOrigin?: string
  request: PresentationRequestParams
  verifierIdentity: VerifierIdentityAssessment
  shareBlocked: boolean
  shareBlockedReason: 'host_mismatch' | 'insecure_transport' | null
  shareBlockedMessage: string | null
  matchingCredentialIds: string[]
}

export type PendingApproval = PendingClaimApproval | PendingShareApproval

export interface StorageAreaLike {
  get(keys: string | string[]): Promise<Record<string, unknown>>
  set(items: Record<string, unknown>): Promise<void>
  remove(keys: string | string[]): Promise<void>
  clear(): Promise<void>
}

export interface ExtensionStorageAdapter {
  local: StorageAreaLike
  session: StorageAreaLike
}

/** Real Chrome MV3 storage adapter backed by `chrome.storage.local` and `chrome.storage.session`. */
export function createChromeStorageAdapter(): ExtensionStorageAdapter {
  if (typeof chrome === 'undefined' || !chrome.storage?.local || !chrome.storage?.session) {
    throw new Error('chrome.storage API is not available in this environment.')
  }
  return {
    local: {
      get: (keys) => chrome.storage.local.get(keys),
      set: (items) => chrome.storage.local.set(items),
      remove: (keys) => chrome.storage.local.remove(keys),
      clear: () => chrome.storage.local.clear(),
    },
    session: {
      get: (keys) => chrome.storage.session.get(keys),
      set: (items) => chrome.storage.session.set(items),
      remove: (keys) => chrome.storage.session.remove(keys),
      clear: () => chrome.storage.session.clear(),
    },
  }
}

function createMemoryArea(): StorageAreaLike {
  const map = new Map<string, unknown>()
  return {
    async get(keys) {
      const list = Array.isArray(keys) ? keys : [keys]
      const out: Record<string, unknown> = {}
      for (const k of list) {
        if (map.has(k)) {
          out[k] = structuredClone(map.get(k))
        }
      }
      return out
    },
    async set(items) {
      for (const [k, v] of Object.entries(items)) {
        map.set(k, structuredClone(v))
      }
    },
    async remove(keys) {
      const list = Array.isArray(keys) ? keys : [keys]
      for (const k of list) map.delete(k)
    },
    async clear() {
      map.clear()
    },
  }
}

/** In-memory storage adapter for Vitest unit tests (simulates local + session separation). */
export function createMemoryStorageAdapter(): ExtensionStorageAdapter {
  return {
    local: createMemoryArea(),
    session: createMemoryArea(),
  }
}

// ---------------------------------------------------------------------------
// Typed Storage Accessors
// ---------------------------------------------------------------------------

export async function readVaultMeta(storage: ExtensionStorageAdapter): Promise<VaultPublicMeta> {
  const res = await storage.local.get(STORAGE_KEYS.VAULT_META)
  const raw = res[STORAGE_KEYS.VAULT_META] as Partial<VaultPublicMeta> | undefined
  return {
    initialized: Boolean(raw?.initialized),
    autoLockMinutes:
      typeof raw?.autoLockMinutes === 'number' && Number.isFinite(raw.autoLockMinutes) && raw.autoLockMinutes > 0
        ? raw.autoLockMinutes
        : DEFAULT_AUTO_LOCK_MINUTES,
    developerMode: Boolean(raw?.developerMode),
    biometricEnabled: Boolean(raw?.biometricEnabled),
    biometricPrfSupported: Boolean(raw?.biometricPrfSupported),
    ...(typeof raw?.biometricCredentialId === 'string' && raw.biometricCredentialId.length > 0
      ? { biometricCredentialId: raw.biometricCredentialId }
      : {}),
    ...(typeof raw?.biometricSaltB64u === 'string' && raw.biometricSaltB64u.length > 0
      ? { biometricSaltB64u: raw.biometricSaltB64u }
      : {}),
    ...(typeof raw?.biometricRpId === 'string' && raw.biometricRpId.length > 0
      ? { biometricRpId: raw.biometricRpId }
      : {}),
    biometricBridgeUrl:
      typeof raw?.biometricBridgeUrl === 'string' && raw.biometricBridgeUrl.trim().length > 0
        ? raw.biometricBridgeUrl.trim()
        : DEFAULT_BIOMETRIC_BRIDGE_URL,
    requireBiometricForShare: Boolean(raw?.requireBiometricForShare),
    requireFaceMatchForPortrait: Boolean(raw?.requireFaceMatchForPortrait),
  }
}

export async function writeVaultMeta(
  storage: ExtensionStorageAdapter,
  meta: VaultPublicMeta,
): Promise<void> {
  await storage.local.set({ [STORAGE_KEYS.VAULT_META]: meta })
}

export async function readWrappedDek(
  storage: ExtensionStorageAdapter,
): Promise<WrappedDekEnvelope | null> {
  const res = await storage.local.get(STORAGE_KEYS.VAULT_DEK)
  return (res[STORAGE_KEYS.VAULT_DEK] as WrappedDekEnvelope | undefined) ?? null
}

export async function writeWrappedDek(
  storage: ExtensionStorageAdapter,
  wrapped: WrappedDekEnvelope,
): Promise<void> {
  await storage.local.set({ [STORAGE_KEYS.VAULT_DEK]: wrapped })
}

export async function readBiometricWrappedDek(
  storage: ExtensionStorageAdapter,
): Promise<WrappedDekPrfEnvelope | null> {
  const res = await storage.local.get(STORAGE_KEYS.VAULT_DEK_BIOMETRIC)
  return (res[STORAGE_KEYS.VAULT_DEK_BIOMETRIC] as WrappedDekPrfEnvelope | undefined) ?? null
}

export async function writeBiometricWrappedDek(
  storage: ExtensionStorageAdapter,
  wrapped: WrappedDekPrfEnvelope,
): Promise<void> {
  await storage.local.set({ [STORAGE_KEYS.VAULT_DEK_BIOMETRIC]: wrapped })
}

export async function clearBiometricWrappedDek(
  storage: ExtensionStorageAdapter,
): Promise<void> {
  await storage.local.remove(STORAGE_KEYS.VAULT_DEK_BIOMETRIC)
}

export async function readEncryptedVault(
  storage: ExtensionStorageAdapter,
): Promise<EncryptedVaultEnvelope | null> {
  const res = await storage.local.get(STORAGE_KEYS.VAULT_ENC)
  return (res[STORAGE_KEYS.VAULT_ENC] as EncryptedVaultEnvelope | undefined) ?? null
}

export async function writeEncryptedVault(
  storage: ExtensionStorageAdapter,
  envelope: EncryptedVaultEnvelope,
): Promise<void> {
  await storage.local.set({ [STORAGE_KEYS.VAULT_ENC]: envelope })
}

export async function readSessionDekRaw(
  storage: ExtensionStorageAdapter,
): Promise<string | null> {
  const res = await storage.session.get(STORAGE_KEYS.SESSION_DEK)
  const val = res[STORAGE_KEYS.SESSION_DEK]
  return typeof val === 'string' && val.length > 0 ? val : null
}

export async function writeSessionDekRaw(
  storage: ExtensionStorageAdapter,
  rawB64: string,
): Promise<void> {
  await storage.session.set({ [STORAGE_KEYS.SESSION_DEK]: rawB64 })
}

export async function clearSessionDek(storage: ExtensionStorageAdapter): Promise<void> {
  await storage.session.remove(STORAGE_KEYS.SESSION_DEK)
}

export async function readPendingApproval(
  storage: ExtensionStorageAdapter,
): Promise<PendingApproval | null> {
  const res = await storage.session.get(STORAGE_KEYS.PENDING_APPROVAL)
  return (res[STORAGE_KEYS.PENDING_APPROVAL] as PendingApproval | undefined) ?? null
}

export async function writePendingApproval(
  storage: ExtensionStorageAdapter,
  pending: PendingApproval | null,
): Promise<void> {
  if (!pending) {
    await storage.session.remove(STORAGE_KEYS.PENDING_APPROVAL)
    return
  }
  await storage.session.set({ [STORAGE_KEYS.PENDING_APPROVAL]: pending })
}
