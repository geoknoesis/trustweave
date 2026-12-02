/**
 * Strongly-typed discriminated union messages between UI pages (popup / approve window)
 * and the MV3 background service worker.
 *
 * Security invariant: private key bytes NEVER cross the message boundary.
 */
import type {
  ActivityEntry,
  PendingApproval,
  StoredCredential,
  VaultPublicMeta,
} from './storage'
import type { VerificationSubmissionResult } from './presentation'

export type WalletRequest =
  | { type: 'VAULT_GET_STATE' }
  | { type: 'VAULT_CREATE'; passphrase: string }
  | { type: 'VAULT_UNLOCK'; passphrase: string }
  | {
      type: 'VAULT_ENROLL_BIOMETRIC'
      credentialId: string
      prfSupported: boolean
      prfKeyB64u?: string
      saltB64u: string
      rpId?: string
      bridgeUrl?: string
    }
  | { type: 'VAULT_UNLOCK_BIOMETRIC'; prfKeyB64u: string }
  | { type: 'VAULT_DISABLE_BIOMETRIC' }
  | { type: 'VAULT_LOCK' }
  | { type: 'VAULT_RESET' }
  | {
      type: 'VAULT_UPDATE_SETTINGS'
      autoLockMinutes?: number
      developerMode?: boolean
      biometricBridgeUrl?: string
      requireBiometricForShare?: boolean
      requireFaceMatchForPortrait?: boolean
    }
  | { type: 'VAULT_DELETE_CREDENTIAL'; credentialId: string }
  | { type: 'VAULT_REMOVE_TRUSTED_ISSUER'; issuerDid: string }
  | { type: 'VAULT_EXPORT_BACKUP'; passphrase: string }
  | {
      type: 'VAULT_RESTORE_BACKUP'
      backupJson: string
      passphrase?: string
      confirmUntrustedIssuers?: boolean
    }
  | {
      type: 'INGRESS_HANDLE_URI'
      uri: string
      tabOrigin?: string
      openApprovalWindow?: boolean
    }
  | { type: 'APPROVAL_GET_PENDING' }
  | {
      type: 'APPROVAL_RESOLVE_CLAIM'
      approvalId: string
      approve: boolean
      trustIssuer?: boolean
    }
  | {
      type: 'APPROVAL_RESOLVE_SHARE'
      approvalId: string
      approve: boolean
      credentialId?: string
      disclosedClaims?: string[]
    }
  | { type: 'APPROVAL_CANCEL'; approvalId?: string }

export interface WalletStateSnapshot {
  meta: VaultPublicMeta
  unlocked: boolean
  holderDid: string | null
  credentials: StoredCredential[]
  acceptedIssuers: string[]
  activity: ActivityEntry[]
  pendingApproval: PendingApproval | null
}

export interface BackupRestoreResult {
  restored: number
  skipped: number
  untrustedIssuers: string[]
  wasLegacyUnencrypted: boolean
}

export interface IngressHandleResult {
  pending: PendingApproval
}

export interface ApprovalResolveClaimResult {
  stored: boolean
  credential?: StoredCredential
  replaced?: boolean
}

export interface ApprovalResolveShareResult {
  shared: boolean
  declined: boolean
  verification?: VerificationSubmissionResult
}

export interface WalletResponsePayloadMap {
  VAULT_GET_STATE: WalletStateSnapshot
  VAULT_CREATE: WalletStateSnapshot
  VAULT_UNLOCK: WalletStateSnapshot
  VAULT_ENROLL_BIOMETRIC: WalletStateSnapshot
  VAULT_UNLOCK_BIOMETRIC: WalletStateSnapshot
  VAULT_DISABLE_BIOMETRIC: WalletStateSnapshot
  VAULT_LOCK: WalletStateSnapshot
  VAULT_RESET: WalletStateSnapshot
  VAULT_UPDATE_SETTINGS: WalletStateSnapshot
  VAULT_DELETE_CREDENTIAL: WalletStateSnapshot
  VAULT_REMOVE_TRUSTED_ISSUER: WalletStateSnapshot
  VAULT_EXPORT_BACKUP: { backupJson: string; credentialCount: number }
  VAULT_RESTORE_BACKUP: BackupRestoreResult
  INGRESS_HANDLE_URI: IngressHandleResult
  APPROVAL_GET_PENDING: { pending: PendingApproval | null }
  APPROVAL_RESOLVE_CLAIM: ApprovalResolveClaimResult
  APPROVAL_RESOLVE_SHARE: ApprovalResolveShareResult
  APPROVAL_CANCEL: { cancelled: boolean }
}

export type WalletResponse<T extends WalletRequest['type']> =
  | { ok: true; data: WalletResponsePayloadMap[T] }
  | { ok: false; error: string }

/**
 * Send a typed message from an extension UI page (`popup.html` / `approve.html`)
 * to the background service worker. Throws on runtime or controller error.
 */
export async function sendWalletMessage<M extends WalletRequest>(
  message: M,
): Promise<WalletResponsePayloadMap[M['type']]> {
  if (typeof chrome === 'undefined' || !chrome.runtime?.sendMessage) {
    throw new Error('Chrome extension runtime is not available.')
  }
  const response = (await chrome.runtime.sendMessage(message)) as WalletResponse<M['type']> | undefined
  if (!response) {
    throw new Error('No response from TrustWeave wallet service worker.')
  }
  if (!response.ok) {
    throw new Error(response.error || 'Wallet operation failed.')
  }
  return response.data
}
