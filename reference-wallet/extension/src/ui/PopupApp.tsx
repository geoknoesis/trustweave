import { useCallback, useEffect, useMemo, useRef, useState, type FormEvent } from 'react'
import {
  DEFAULT_BIOMETRIC_BRIDGE_URL,
  generateBiometricSaltB64u,
  runBiometricBridge,
  validateBiometricBridgeUrl,
} from '../lib/biometricAuth'
import {
  extractDisplayClaims,
  shortDidFingerprint,
  type CredentialFormat,
} from '../lib/credentialVerify'
import { classifyIncomingPayload } from '../lib/ingress'
import {
  sendWalletMessage,
  type BackupRestoreResult,
  type WalletStateSnapshot,
} from '../lib/messages'
import { extractPortraitFromCredential } from '../lib/portraitExtract'
import type { ActivityEntry, StoredCredential } from '../lib/storage'
import {
  decodeQrFromDataUrl,
  extractCandidateUrisFromPageData,
  type PageScanData,
} from '../lib/tabScanner'
import { inspectBackupFormat, MIN_PASSPHRASE_LENGTH } from '../lib/vaultCrypto'

type TabId = 'wallet' | 'scan' | 'settings'

interface PendingPermissionGrant {
  uri: string
  tabOrigin?: string
  origins: string[]
  hostsLabel: string
}

const RESTRICTED_URL_PREFIXES = [
  'chrome://',
  'edge://',
  'about:',
  'chrome-extension://',
  'devtools://',
  'view-source:',
  'https://chrome.google.com/webstore',
  'https://chromewebstore.google.com',
]

function isCredentialExpired(cred: StoredCredential): boolean {
  if (!cred.validUntil) return false
  const ms = Date.parse(cred.validUntil)
  return Number.isFinite(ms) && ms <= Date.now()
}

function formatDate(iso?: string): string {
  if (!iso) return '—'
  const ms = Date.parse(iso)
  if (!Number.isFinite(ms)) return iso
  return new Date(ms).toLocaleDateString('en-US', {
    month: 'short',
    day: 'numeric',
    year: 'numeric',
  })
}

function formatDateTime(iso: string): string {
  const ms = Date.parse(iso)
  if (!Number.isFinite(ms)) return iso
  return new Date(ms).toLocaleString('en-US', {
    month: 'short',
    day: 'numeric',
    hour: 'numeric',
    minute: '2-digit',
  })
}

function formatVerificationProfile(format: CredentialFormat): string {
  if (format === 'vc+sd-jwt') return 'vc+sd-jwt'
  if (format === 'vc+jwt') return 'vc+jwt'
  return 'eddsa-jcs-2022'
}

function formatCredentialTypeBadge(format: CredentialFormat): string {
  if (format === 'vc+sd-jwt') return 'SD-JWT'
  if (format === 'vc+jwt') return 'VC-JWT'
  return 'VC-LD'
}

function toPermissionPattern(rawUrl: string | undefined): string | null {
  if (!rawUrl) return null
  try {
    const parsed = new URL(rawUrl)
    if (parsed.protocol === 'https:') {
      return `https://${parsed.hostname}/*`
    }
    if (
      parsed.protocol === 'http:' &&
      (parsed.hostname === 'localhost' || parsed.hostname === '127.0.0.1')
    ) {
      return `http://${parsed.hostname}/*`
    }
    return null
  } catch {
    return null
  }
}

function extractPermissionOrigins(uri: string, tabOrigin?: string): string[] {
  const patterns = new Set<string>()
  const add = (raw?: string) => {
    const p = toPermissionPattern(raw)
    if (p) patterns.add(p)
  }

  add(tabOrigin)
  const classified = classifyIncomingPayload(uri)
  if (classified.kind === 'credential-offer') {
    if (classified.offer.protocol === 'hosted-claim') {
      add(classified.offer.baseUrl)
    } else if (classified.offer.protocol === 'oid4vci-pre-authorized') {
      add(classified.offer.issuerBase)
    } else if (classified.offer.protocol === 'oid4vci-offer-uri') {
      add(classified.offer.offerUri)
    }
  } else if (classified.kind === 'presentation-request') {
    add(classified.request.verifierUrl)
    add(classified.request.requestUri)
    add(classified.request.responseUri)
  }
  return Array.from(patterns)
}

function describeOrigins(origins: string[]): string {
  return origins
    .map((o) => o.replace(/^https?:\/\//, '').replace(/\/\*$/, ''))
    .join(', ')
}

async function openApprovalWindow(): Promise<void> {
  if (typeof chrome !== 'undefined' && chrome.runtime?.getURL) {
    const url = chrome.runtime.getURL('approve.html')
    if (chrome.windows?.create) {
      try {
        await chrome.windows.create({
          url,
          type: 'popup',
          width: 420,
          height: 660,
          focused: true,
        })
        return
      } catch {
        // Fallback to window.open below
      }
    }
    window.open(url, '_blank', 'width=420,height=660')
  }
}

function activityKindLabel(kind: ActivityEntry['kind']): string {
  switch (kind) {
    case 'added':
      return 'Added'
    case 'updated':
      return 'Updated'
    case 'shared':
      return 'Shared'
    case 'removed':
      return 'Removed'
    case 'trusted_issuer':
      return 'Trusted'
    case 'backup':
      return 'Backup'
    case 'restored':
      return 'Restored'
    case 'declined':
      return 'Declined'
  }
}

export function PopupApp() {
  const [state, setState] = useState<WalletStateSnapshot | null>(null)
  const [loading, setLoading] = useState(true)
  const [fatalError, setFatalError] = useState<string | null>(null)

  // Setup & Unlock forms
  const [passphrase, setPassphrase] = useState('')
  const [confirmPassphrase, setConfirmPassphrase] = useState('')
  const [authBusy, setAuthBusy] = useState(false)
  const [biometricUnlockBusy, setBiometricUnlockBusy] = useState(false)
  const [authError, setAuthError] = useState<string | null>(null)
  const [resetConfirmLocked, setResetConfirmLocked] = useState(false)

  // Main shell state
  const [activeTab, setActiveTab] = useState<TabId>('wallet')
  const [searchQuery, setSearchQuery] = useState('')
  const [selectedCredentialId, setSelectedCredentialId] = useState<string | null>(null)
  const [confirmDeleteId, setConfirmDeleteId] = useState<string | null>(null)
  const [copiedKey, setCopiedKey] = useState<string | null>(null)

  // Scan tab state
  const [scanningTab, setScanningTab] = useState(false)
  const [scanStatus, setScanStatus] = useState<string | null>(null)
  const [scanError, setScanError] = useState<string | null>(null)
  const [pastedUri, setPastedUri] = useState('')
  const [submittingUri, setSubmittingUri] = useState(false)
  const [pendingPermission, setPendingPermission] = useState<PendingPermissionGrant | null>(null)

  // Settings tab state
  const [settingsBusy, setSettingsBusy] = useState(false)
  const [settingsError, setSettingsError] = useState<string | null>(null)
  const [biometricBusy, setBiometricBusy] = useState(false)
  const [biometricError, setBiometricError] = useState<string | null>(null)
  const [biometricStatus, setBiometricStatus] = useState<string | null>(null)
  const [bridgeUrlInput, setBridgeUrlInput] = useState(DEFAULT_BIOMETRIC_BRIDGE_URL)
  const [bridgeUrlSaved, setBridgeUrlSaved] = useState(false)
  const [exportPass, setExportPass] = useState('')
  const [exportPassConfirm, setExportPassConfirm] = useState('')
  const [exportBusy, setExportBusy] = useState(false)
  const [exportError, setExportError] = useState<string | null>(null)
  const [exportedBackup, setExportedBackup] = useState<{
    backupJson: string
    credentialCount: number
  } | null>(null)

  const [restoreJson, setRestoreJson] = useState('')
  const [restorePass, setRestorePass] = useState('')
  const [restoreBusy, setRestoreBusy] = useState(false)
  const [restoreError, setRestoreError] = useState<string | null>(null)
  const [restoreResult, setRestoreResult] = useState<BackupRestoreResult | null>(null)
  const [confirmResetSettings, setConfirmResetSettings] = useState(false)

  const unlockInputRef = useRef<HTMLInputElement | null>(null)

  const refreshState = useCallback(async () => {
    try {
      const next = await sendWalletMessage({ type: 'VAULT_GET_STATE' })
      setState(next)
      setFatalError(null)
    } catch (err) {
      setFatalError(err instanceof Error ? err.message : 'Unable to reach wallet service worker.')
    } finally {
      setLoading(false)
    }
  }, [])

  useEffect(() => {
    void refreshState()
  }, [refreshState])

  useEffect(() => {
    if (typeof chrome === 'undefined' || !chrome.storage?.onChanged) return
    const listener = () => {
      void refreshState()
    }
    chrome.storage.onChanged.addListener(listener)
    return () => {
      chrome.storage.onChanged.removeListener(listener)
    }
  }, [refreshState])

  useEffect(() => {
    if (state?.meta.initialized && !state.unlocked) {
      unlockInputRef.current?.focus()
    }
  }, [state?.meta.initialized, state?.unlocked])

  useEffect(() => {
    if (state?.meta.biometricBridgeUrl) {
      setBridgeUrlInput(state.meta.biometricBridgeUrl)
    }
  }, [state?.meta.biometricBridgeUrl])

  const copyText = useCallback(async (text: string, key: string) => {
    try {
      await navigator.clipboard.writeText(text)
      setCopiedKey(key)
      window.setTimeout(() => {
        setCopiedKey((curr) => (curr === key ? null : curr))
      }, 1800)
    } catch {
      // Fallback ignored if clipboard is unavailable
    }
  }, [])

  const handleCreateVault = async (e: FormEvent) => {
    e.preventDefault()
    setAuthError(null)
    if (passphrase.length < MIN_PASSPHRASE_LENGTH) {
      setAuthError(`Passphrase must be at least ${MIN_PASSPHRASE_LENGTH} characters long.`)
      return
    }
    if (passphrase !== confirmPassphrase) {
      setAuthError('Passphrases do not match.')
      return
    }
    setAuthBusy(true)
    try {
      const next = await sendWalletMessage({ type: 'VAULT_CREATE', passphrase })
      setState(next)
      setPassphrase('')
      setConfirmPassphrase('')
    } catch (err) {
      setAuthError(err instanceof Error ? err.message : 'Failed to create vault.')
    } finally {
      setAuthBusy(false)
    }
  }

  const handleUnlockVault = async (e: FormEvent) => {
    e.preventDefault()
    setAuthError(null)
    if (!passphrase) {
      setAuthError('Enter your vault passphrase to unlock.')
      return
    }
    setAuthBusy(true)
    try {
      const next = await sendWalletMessage({ type: 'VAULT_UNLOCK', passphrase })
      setState(next)
      setPassphrase('')
      setResetConfirmLocked(false)
    } catch (err) {
      setAuthError(err instanceof Error ? err.message : 'Incorrect passphrase.')
    } finally {
      setAuthBusy(false)
    }
  }

  const handleBiometricUnlock = async () => {
    if (
      !state?.meta.biometricEnabled ||
      !state.meta.biometricPrfSupported ||
      !state.meta.biometricCredentialId ||
      !state.meta.biometricSaltB64u
    ) {
      return
    }
    setAuthError(null)
    setBiometricUnlockBusy(true)
    try {
      const res = await runBiometricBridge({
        mode: 'authenticate',
        bridgeUrl: state.meta.biometricBridgeUrl,
        saltB64u: state.meta.biometricSaltB64u,
        credentialId: state.meta.biometricCredentialId,
        allowHttp: state.meta.developerMode,
      })
      if (!res.ok) {
        setAuthError(res.error || 'Biometric unlock was cancelled or failed.')
        return
      }
      if (!res.prfKeyB64u) {
        setAuthError(
          'Your authenticator did not return a PRF unlock key. Unlock with your vault passphrase instead.',
        )
        return
      }
      const next = await sendWalletMessage({
        type: 'VAULT_UNLOCK_BIOMETRIC',
        prfKeyB64u: res.prfKeyB64u,
      })
      setState(next)
      setPassphrase('')
      setResetConfirmLocked(false)
    } catch (err) {
      setAuthError(err instanceof Error ? err.message : 'Biometric unlock failed.')
    } finally {
      setBiometricUnlockBusy(false)
    }
  }

  const handleLockVault = async () => {
    try {
      const next = await sendWalletMessage({ type: 'VAULT_LOCK' })
      setState(next)
      setSelectedCredentialId(null)
      setConfirmDeleteId(null)
      setPassphrase('')
      setAuthError(null)
    } catch (err) {
      setFatalError(err instanceof Error ? err.message : 'Failed to lock vault.')
    }
  }

  const handleResetVault = async () => {
    setAuthBusy(true)
    setSettingsBusy(true)
    setAuthError(null)
    setSettingsError(null)
    try {
      const next = await sendWalletMessage({ type: 'VAULT_RESET' })
      setState(next)
      setPassphrase('')
      setConfirmPassphrase('')
      setSelectedCredentialId(null)
      setConfirmDeleteId(null)
      setResetConfirmLocked(false)
      setConfirmResetSettings(false)
      setExportedBackup(null)
      setRestoreResult(null)
      setActiveTab('wallet')
    } catch (err) {
      const msg = err instanceof Error ? err.message : 'Failed to reset vault.'
      setAuthError(msg)
      setSettingsError(msg)
    } finally {
      setAuthBusy(false)
      setSettingsBusy(false)
    }
  }

  const hasHostPermissions = async (origins: string[]): Promise<boolean> => {
    if (origins.length === 0) return true
    if (typeof chrome === 'undefined' || !chrome.permissions?.contains) {
      return true
    }
    try {
      return await chrome.permissions.contains({ origins })
    } catch {
      return true
    }
  }

  const dispatchIngressUri = async (
    uri: string,
    tabOrigin?: string,
    skipPermissionCheck = false,
  ) => {
    setScanError(null)
    setPendingPermission(null)

    setScanStatus('Fetching request details…')
    try {
      await sendWalletMessage({
        type: 'INGRESS_HANDLE_URI',
        uri,
        tabOrigin,
        openApprovalWindow: true,
      })
      setScanStatus('Approval window opened.')
      setPastedUri('')
      await refreshState()
    } catch (err) {
      const msg = err instanceof Error ? err.message : 'Could not process this link.'
      const origins = extractPermissionOrigins(uri, tabOrigin)
      const looksLikeCorsOrNetwork =
        /failed to fetch|networkerror|cors|load failed/i.test(msg)
      if (!skipPermissionCheck && looksLikeCorsOrNetwork && origins.length > 0) {
        const alreadyGranted = await hasHostPermissions(origins)
        if (!alreadyGranted && typeof chrome !== 'undefined' && typeof chrome.permissions?.request === 'function') {
          setPendingPermission({
            uri,
            tabOrigin,
            origins,
            hostsLabel: describeOrigins(origins),
          })
          setScanStatus(null)
          return
        }
      }
      setScanStatus(null)
      setScanError(msg)
    }
  }

  const handleGrantPendingPermission = async () => {
    if (!pendingPermission) return
    const { uri, tabOrigin, origins, hostsLabel } = pendingPermission
    setScanError(null)
    setSubmittingUri(true)
    try {
      if (typeof chrome !== 'undefined' && chrome.permissions?.request) {
        const granted = await chrome.permissions.request({ origins })
        if (!granted) {
          setScanError(`Host permission for ${hostsLabel} was not granted.`)
          return
        }
      }
      await dispatchIngressUri(uri, tabOrigin, true)
    } finally {
      setSubmittingUri(false)
    }
  }

  const handleScanActiveTab = async () => {
    setScanError(null)
    setScanStatus('Scanning active tab…')
    setPendingPermission(null)
    setScanningTab(true)

    try {
      if (typeof chrome === 'undefined' || !chrome.tabs?.query) {
        throw new Error('Chrome tabs API is unavailable in this context.')
      }
      const tabs = await chrome.tabs.query({ active: true, currentWindow: true })
      const tab = tabs[0]
      if (!tab || typeof tab.id !== 'number') {
        throw new Error('No active browser tab found to scan.')
      }
      const tabUrl = tab.url ?? ''
      if (RESTRICTED_URL_PREFIXES.some((prefix) => tabUrl.toLowerCase().startsWith(prefix))) {
        throw new Error(
          'Browser system pages cannot be scanned. Switch to an issuer or verifier webpage and try again.',
        )
      }

      let tabOrigin: string | undefined
      try {
        tabOrigin = tabUrl ? new URL(tabUrl).origin : undefined
      } catch {
        tabOrigin = undefined
      }

      let scanData: PageScanData | undefined
      if (chrome.scripting?.executeScript) {
        try {
          const results = await chrome.scripting.executeScript({
            target: { tabId: tab.id },
            files: ['content.js'],
          })
          scanData = results?.[0]?.result as PageScanData | undefined
        } catch {
          // Fall through to URL & visible tab screenshot fallback
        }
      }

      const effectiveOrigin = scanData?.pageOrigin ?? tabOrigin

      // 1. Direct URL, link, or embedded text candidates
      const directCandidates = extractCandidateUrisFromPageData({
        pageUrl: scanData?.pageUrl || tabUrl,
        links: scanData?.links ?? [],
        textSnippets: scanData?.textSnippets ?? [],
      })

      let foundUri: string | null = directCandidates[0]?.uri ?? null

      // 2. Decode extracted <canvas> / <img> / <svg> QR data URLs
      if (!foundUri && scanData?.qrDataUrls && scanData.qrDataUrls.length > 0) {
        setScanStatus('Decoding QR code from page…')
        for (const dataUrl of scanData.qrDataUrls) {
          const decoded = await decodeQrFromDataUrl(dataUrl)
          if (!decoded) continue
          const classified = classifyIncomingPayload(decoded)
          if (
            classified.kind === 'credential-offer' ||
            classified.kind === 'presentation-request'
          ) {
            foundUri = decoded
            break
          }
          const nested = extractCandidateUrisFromPageData({
            pageUrl: '',
            links: [],
            textSnippets: [decoded],
          })
          if (nested[0]?.uri) {
            foundUri = nested[0].uri
            break
          }
        }
      }

      // 3. Fallback: capture visible tab screenshot & decode any visible QR code
      if (!foundUri && chrome.tabs?.captureVisibleTab && typeof tab.windowId === 'number') {
        setScanStatus('Scanning visible tab for QR codes…')
        try {
          const screenshot = await chrome.tabs.captureVisibleTab(tab.windowId, {
            format: 'png',
          })
          if (screenshot) {
            const decoded = await decodeQrFromDataUrl(screenshot)
            if (decoded) {
              const classified = classifyIncomingPayload(decoded)
              if (
                classified.kind === 'credential-offer' ||
                classified.kind === 'presentation-request'
              ) {
                foundUri = decoded
              } else {
                const nested = extractCandidateUrisFromPageData({
                  pageUrl: '',
                  links: [],
                  textSnippets: [decoded],
                })
                if (nested[0]?.uri) {
                  foundUri = nested[0].uri
                }
              }
            }
          }
        } catch {
          // Screenshot capture failed or blocked on restricted tab
        }
      }

      if (!foundUri) {
        setScanStatus(null)
        setScanError(
          'No credential offer, verification request, or QR code was found on the active tab. Make sure the QR code is visible on screen or paste the link below.',
        )
        return
      }

      await dispatchIngressUri(foundUri, effectiveOrigin, false)
    } catch (err) {
      setScanStatus(null)
      setScanError(err instanceof Error ? err.message : 'Tab scan failed.')
    } finally {
      setScanningTab(false)
    }
  }

  const handleSubmitPastedUri = async (e: FormEvent) => {
    e.preventDefault()
    const trimmed = pastedUri.trim()
    if (!trimmed) {
      setScanError('Paste an OpenID4VCI offer, /claim link, or OpenID4VP URI first.')
      return
    }
    setSubmittingUri(true)
    try {
      await dispatchIngressUri(trimmed, undefined, false)
    } finally {
      setSubmittingUri(false)
    }
  }

  const handleDeleteCredential = async (credentialId: string) => {
    try {
      const next = await sendWalletMessage({ type: 'VAULT_DELETE_CREDENTIAL', credentialId })
      setState(next)
      setSelectedCredentialId(null)
      setConfirmDeleteId(null)
    } catch (err) {
      setFatalError(err instanceof Error ? err.message : 'Could not delete credential.')
    }
  }

  const handleUpdateSettings = async (patch: {
    autoLockMinutes?: number
    developerMode?: boolean
    biometricBridgeUrl?: string
    requireBiometricForShare?: boolean
    requireFaceMatchForPortrait?: boolean
  }) => {
    setSettingsBusy(true)
    setSettingsError(null)
    try {
      const next = await sendWalletMessage({ type: 'VAULT_UPDATE_SETTINGS', ...patch })
      setState(next)
      return true
    } catch (err) {
      setSettingsError(err instanceof Error ? err.message : 'Failed to update settings.')
      return false
    } finally {
      setSettingsBusy(false)
    }
  }

  const handleEnableBiometric = async () => {
    if (!state) return
    setBiometricError(null)
    setBiometricStatus(null)
    setBiometricBusy(true)
    try {
      const saltB64u = generateBiometricSaltB64u()
      const res = await runBiometricBridge({
        mode: 'register',
        bridgeUrl: state.meta.biometricBridgeUrl,
        saltB64u,
        allowHttp: state.meta.developerMode,
      })
      if (!res.ok || !res.credentialId) {
        setBiometricError(res.error || 'Windows Hello / Touch ID setup was cancelled or failed.')
        return
      }
      const prfSupported = Boolean(res.prfSupported && res.prfKeyB64u)
      const next = await sendWalletMessage({
        type: 'VAULT_ENROLL_BIOMETRIC',
        credentialId: res.credentialId,
        prfSupported,
        prfKeyB64u: res.prfKeyB64u,
        saltB64u,
        rpId: res.rpId,
        bridgeUrl: state.meta.biometricBridgeUrl,
      })
      setState(next)
      setBiometricStatus(
        prfSupported
          ? 'Windows Hello / Touch ID enabled for vault unlock and share confirmation.'
          : 'Windows Hello / Touch ID enabled for share approval (authenticator did not support PRF vault unlock).',
      )
    } catch (err) {
      setBiometricError(
        err instanceof Error ? err.message : 'Failed to enable Windows Hello / Touch ID.',
      )
    } finally {
      setBiometricBusy(false)
    }
  }

  const handleDisableBiometric = async () => {
    setBiometricError(null)
    setBiometricStatus(null)
    setBiometricBusy(true)
    try {
      const next = await sendWalletMessage({ type: 'VAULT_DISABLE_BIOMETRIC' })
      setState(next)
      setBiometricStatus('Windows Hello / Touch ID disabled.')
    } catch (err) {
      setBiometricError(
        err instanceof Error ? err.message : 'Failed to disable Windows Hello / Touch ID.',
      )
    } finally {
      setBiometricBusy(false)
    }
  }

  const handleSaveBridgeUrl = async (urlToSave: string) => {
    if (!state) return
    setBiometricError(null)
    setBiometricStatus(null)
    setBridgeUrlSaved(false)
    let normalized: string
    try {
      normalized = validateBiometricBridgeUrl(urlToSave, state.meta.developerMode).toString()
    } catch (err) {
      setBiometricError(err instanceof Error ? err.message : 'Invalid biometric bridge URL.')
      return
    }
    const ok = await handleUpdateSettings({ biometricBridgeUrl: normalized })
    if (ok) {
      setBridgeUrlInput(normalized)
      setBridgeUrlSaved(true)
      window.setTimeout(() => setBridgeUrlSaved(false), 2000)
    }
  }

  const handleRemoveTrustedIssuer = async (issuerDid: string) => {
    setSettingsBusy(true)
    setSettingsError(null)
    try {
      const next = await sendWalletMessage({ type: 'VAULT_REMOVE_TRUSTED_ISSUER', issuerDid })
      setState(next)
    } catch (err) {
      setSettingsError(err instanceof Error ? err.message : 'Failed to remove trusted issuer.')
    } finally {
      setSettingsBusy(false)
    }
  }

  const handleExportBackup = async (e: FormEvent) => {
    e.preventDefault()
    setExportError(null)
    if (exportPass.length < MIN_PASSPHRASE_LENGTH) {
      setExportError(`Backup passphrase must be at least ${MIN_PASSPHRASE_LENGTH} characters.`)
      return
    }
    if (exportPass !== exportPassConfirm) {
      setExportError('Backup passphrases do not match.')
      return
    }
    setExportBusy(true)
    try {
      const result = await sendWalletMessage({
        type: 'VAULT_EXPORT_BACKUP',
        passphrase: exportPass,
      })
      setExportedBackup(result)
      setExportPass('')
      setExportPassConfirm('')

      // Trigger file download
      const blob = new Blob([result.backupJson], { type: 'application/json' })
      const url = URL.createObjectURL(blob)
      const stamp = new Date().toISOString().slice(0, 10)
      const a = document.createElement('a')
      a.href = url
      a.download = `trustweave-backup-${stamp}.json`
      document.body.appendChild(a)
      a.click()
      document.body.removeChild(a)
      URL.revokeObjectURL(url)

      await refreshState()
    } catch (err) {
      setExportError(err instanceof Error ? err.message : 'Failed to export backup.')
    } finally {
      setExportBusy(false)
    }
  }

  const detectedBackupFormat = useMemo(() => {
    if (!restoreJson.trim()) return null
    return inspectBackupFormat(restoreJson)
  }, [restoreJson])

  const runRestoreBackup = async (confirmUntrustedIssuers: boolean) => {
    setRestoreError(null)
    if (!restoreJson.trim()) {
      setRestoreError('Upload a backup file or paste backup JSON first.')
      return
    }
    if (detectedBackupFormat === 'invalid') {
      setRestoreError('Unrecognized backup JSON format.')
      return
    }
    if (detectedBackupFormat === 'encrypted' && !restorePass) {
      setRestoreError('Enter your backup passphrase to decrypt this backup.')
      return
    }
    setRestoreBusy(true)
    try {
      const res = await sendWalletMessage({
        type: 'VAULT_RESTORE_BACKUP',
        backupJson: restoreJson.trim(),
        passphrase: restorePass || undefined,
        confirmUntrustedIssuers,
      })
      setRestoreResult(res)
      if (res.untrustedIssuers.length === 0) {
        setRestorePass('')
      }
      await refreshState()
    } catch (err) {
      setRestoreError(err instanceof Error ? err.message : 'Backup restore failed.')
    } finally {
      setRestoreBusy(false)
    }
  }

  const handleRestoreFileChange = async (file: File | null) => {
    if (!file) return
    setRestoreError(null)
    setRestoreResult(null)
    try {
      const text = await file.text()
      setRestoreJson(text)
    } catch {
      setRestoreError('Could not read the selected file.')
    }
  }

  const filteredCredentials = useMemo(() => {
    const list = state?.credentials ?? []
    const q = searchQuery.trim().toLowerCase()
    if (!q) return list
    return list.filter((c) => {
      const haystack = [
        c.preview.title,
        c.preview.subtitle ?? '',
        c.issuerName ?? '',
        c.issuerOrigin ?? '',
        c.issuerDid,
        ...c.type,
      ]
        .join(' ')
        .toLowerCase()
      return haystack.includes(q)
    })
  }, [state?.credentials, searchQuery])

  const selectedCredential = useMemo(
    () => state?.credentials.find((c) => c.id === selectedCredentialId) ?? null,
    [state?.credentials, selectedCredentialId],
  )

  const selectedClaims = useMemo(() => {
    if (!selectedCredential) return []
    return extractDisplayClaims(
      selectedCredential.credential,
      selectedCredential.format,
      selectedCredential.selectivelyDisclosable,
    )
  }, [selectedCredential])

  const selectedPortrait = useMemo(() => {
    if (!selectedCredential) return null
    return extractPortraitFromCredential(
      selectedCredential.credential,
      selectedCredential.format,
      { allowHttp: state?.meta.developerMode },
    )
  }, [selectedCredential, state?.meta.developerMode])

  // ---------------------------------------------------------------------------
  // Loading / Fatal Error
  // ---------------------------------------------------------------------------

  if (loading) {
    return (
      <div className="tw-center-screen" aria-busy="true">
        <div className="tw-row" style={{ justifyContent: 'center', color: 'var(--tw-text-muted)' }}>
          <span className="tw-spinner" />
          <span>Loading TrustWeave Wallet…</span>
        </div>
      </div>
    )
  }

  if (fatalError && !state) {
    return (
      <div className="tw-center-screen">
        <div className="tw-alert tw-alert-danger" role="alert">
          <div className="tw-alert-title">Wallet Unavailable</div>
          <div>{fatalError}</div>
        </div>
        <button type="button" className="tw-btn tw-btn-primary tw-btn-full" onClick={() => void refreshState()}>
          Retry
        </button>
      </div>
    )
  }

  // ---------------------------------------------------------------------------
  // First-Run Onboarding (Create Vault)
  // ---------------------------------------------------------------------------

  if (!state?.meta.initialized) {
    return (
      <main className="tw-center-screen">
        <div className="tw-col" style={{ alignItems: 'center', textAlign: 'center' }}>
          <img src="./icons/icon-48.png" alt="TrustWeave logo" width={48} height={48} style={{ borderRadius: 12 }} />
          <div>
            <h1 className="tw-heading">Welcome to TrustWeave</h1>
            <p className="tw-subheading">Self-custody Verifiable Credential wallet</p>
          </div>
        </div>

        <div className="tw-card tw-col">
          <p className="tw-hint" style={{ color: 'var(--tw-text-secondary)' }}>
            TrustWeave generates a local <strong>Ed25519</strong> identity (<code>did:key</code>)
            and encrypts your vault with <strong>AES-256-GCM</strong>. Your private key never leaves
            this browser extension.
          </p>

          {authError && (
            <div className="tw-alert tw-alert-danger" role="alert">
              {authError}
            </div>
          )}

          <form className="tw-col" onSubmit={handleCreateVault}>
            <div className="tw-field">
              <label className="tw-label" htmlFor="setup-pass">
                Vault passphrase
              </label>
              <input
                id="setup-pass"
                type="password"
                className="tw-input"
                autoComplete="new-password"
                placeholder="At least 8 characters"
                value={passphrase}
                onChange={(e) => setPassphrase(e.target.value)}
                autoFocus
                disabled={authBusy}
              />
            </div>

            <div className="tw-field">
              <label className="tw-label" htmlFor="setup-pass-confirm">
                Confirm passphrase
              </label>
              <input
                id="setup-pass-confirm"
                type="password"
                className="tw-input"
                autoComplete="new-password"
                placeholder="Re-enter passphrase"
                value={confirmPassphrase}
                onChange={(e) => setConfirmPassphrase(e.target.value)}
                disabled={authBusy}
              />
            </div>

            <button
              type="submit"
              className="tw-btn tw-btn-primary tw-btn-full"
              disabled={authBusy}
              style={{ marginTop: 4 }}
            >
              {authBusy ? (
                <>
                  <span className="tw-spinner" />
                  Creating encrypted vault…
                </>
              ) : (
                'Create Encrypted Vault'
              )}
            </button>
          </form>
        </div>
      </main>
    )
  }

  // ---------------------------------------------------------------------------
  // Locked Vault Screen
  // ---------------------------------------------------------------------------

  if (!state.unlocked) {
    const canBiometricUnlock = Boolean(
      state.meta.biometricEnabled &&
        state.meta.biometricPrfSupported &&
        state.meta.biometricCredentialId &&
        state.meta.biometricSaltB64u,
    )

    return (
      <main className="tw-center-screen">
        <div className="tw-col" style={{ alignItems: 'center', textAlign: 'center' }}>
          <img src="./icons/icon-48.png" alt="TrustWeave logo" width={48} height={48} style={{ borderRadius: 12 }} />
          <div>
            <h1 className="tw-heading">TrustWeave Wallet</h1>
            <p className="tw-subheading">
              {canBiometricUnlock
                ? 'Unlock with Windows Hello / Touch ID or passphrase'
                : 'Enter your passphrase to unlock'}
            </p>
          </div>
        </div>

        <div className="tw-card tw-col">
          {authError && (
            <div className="tw-alert tw-alert-danger" role="alert">
              {authError}
            </div>
          )}

          {canBiometricUnlock && (
            <>
              <button
                type="button"
                className="tw-btn tw-btn-primary tw-btn-full tw-biometric-btn"
                onClick={() => void handleBiometricUnlock()}
                disabled={biometricUnlockBusy || authBusy}
              >
                {biometricUnlockBusy ? (
                  <>
                    <span className="tw-spinner" />
                    Verifying biometrics…
                  </>
                ) : (
                  <>
                    <svg
                      width="16"
                      height="16"
                      viewBox="0 0 24 24"
                      fill="none"
                      stroke="currentColor"
                      strokeWidth="2"
                      strokeLinecap="round"
                      strokeLinejoin="round"
                      aria-hidden="true"
                    >
                      <path d="M12 10a2 2 0 0 0-2 2c0 1.02-.1 2.51-.26 4" />
                      <path d="M14 13.12c0 2.38 0 6.38-1 8.88" />
                      <path d="M17.29 21.02c.12-.6.43-2.3.5-3.02" />
                      <path d="M2 12a10 10 0 0 1 18-6" />
                      <path d="M2 16h.01" />
                      <path d="M21.8 16c.2-2 .131-5.354 0-6" />
                      <path d="M5 19.5C5.5 18 6 15 6 12a6 6 0 0 1 .34-2" />
                      <path d="M8.65 22c.21-.66.45-1.32.57-2" />
                      <path d="M9 6.8a6 6 0 0 1 9 5.2v2" />
                    </svg>
                    Unlock with Windows Hello / Touch ID
                  </>
                )}
              </button>
              <div className="tw-or-divider" aria-hidden="true">
                <span>or unlock with passphrase</span>
              </div>
            </>
          )}

          <form className="tw-col" onSubmit={handleUnlockVault}>
            <div className="tw-field">
              <label className="tw-label" htmlFor="unlock-pass">
                Vault passphrase
              </label>
              <input
                ref={unlockInputRef}
                id="unlock-pass"
                type="password"
                className="tw-input"
                autoComplete="current-password"
                placeholder="Enter passphrase"
                value={passphrase}
                onChange={(e) => setPassphrase(e.target.value)}
                autoFocus={!canBiometricUnlock}
                disabled={authBusy || biometricUnlockBusy}
              />
            </div>

            <button
              type="submit"
              className={`tw-btn ${canBiometricUnlock ? 'tw-btn-secondary' : 'tw-btn-primary'} tw-btn-full`}
              disabled={authBusy || biometricUnlockBusy}
            >
              {authBusy ? (
                <>
                  <span className="tw-spinner" />
                  Unlocking…
                </>
              ) : (
                'Unlock Wallet'
              )}
            </button>
          </form>
        </div>

        <details
          className="tw-details"
          open={resetConfirmLocked}
          onToggle={(e) => setResetConfirmLocked((e.currentTarget as HTMLDetailsElement).open)}
        >
          <summary>Forgot passphrase? Reset vault</summary>
          <div className="tw-col">
            <div className="tw-alert tw-alert-danger">
              Resetting permanently deletes your local private key, stored credentials, and trusted
              issuers. This cannot be undone.
            </div>
            <button
              type="button"
              className="tw-btn tw-btn-danger-solid tw-btn-full tw-btn-sm"
              onClick={() => void handleResetVault()}
              disabled={authBusy}
            >
              Permanently Reset Vault
            </button>
          </div>
        </details>
      </main>
    )
  }

  // ---------------------------------------------------------------------------
  // Unlocked Main Vault Shell
  // ---------------------------------------------------------------------------

  const recentActivity = state.activity.slice(0, 15)

  return (
    <div className="tw-shell">
      {/* Header */}
      <header className="tw-header">
        <div className="tw-brand">
          <img src="./icons/icon-32.png" alt="" className="tw-brand-logo" />
          <h1 className="tw-brand-name">TrustWeave</h1>
          {state.meta.developerMode && (
            <span className="tw-badge tw-badge-warning" title="Developer Mode allows http:// for local testing">
              Dev
            </span>
          )}
        </div>
        <div className="tw-header-actions">
          <button
            type="button"
            className="tw-icon-btn"
            onClick={() => void handleLockVault()}
            aria-label="Lock wallet"
            title="Lock wallet"
          >
            <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
              <rect x="3" y="11" width="18" height="11" rx="2" ry="2" />
              <path d="M7 11V7a5 5 0 0 1 10 0v4" />
            </svg>
          </button>
        </div>
      </header>

      {/* Pending Approval Banner */}
      {state.pendingApproval && (
        <button
          type="button"
          className="tw-pending-banner"
          onClick={() => void openApprovalWindow()}
        >
          <span>
            {state.pendingApproval.kind === 'claim'
              ? `Pending credential: ${state.pendingApproval.preview.title}`
              : 'Pending verification request'}
          </span>
          <span>Review →</span>
        </button>
      )}

      {/* Segmented Navigation Tabs */}
      <nav className="tw-tabs-wrap" aria-label="Wallet sections">
        <div className="tw-tabs" role="tablist">
          <button
            type="button"
            role="tab"
            aria-selected={activeTab === 'wallet'}
            className={`tw-tab ${activeTab === 'wallet' ? 'tw-tab-active' : ''}`}
            onClick={() => {
              setActiveTab('wallet')
              setSelectedCredentialId(null)
              setConfirmDeleteId(null)
            }}
          >
            Wallet ({state.credentials.length})
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={activeTab === 'scan'}
            className={`tw-tab ${activeTab === 'scan' ? 'tw-tab-active' : ''}`}
            onClick={() => {
              setActiveTab('scan')
              setSelectedCredentialId(null)
            }}
          >
            Scan
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={activeTab === 'settings'}
            className={`tw-tab ${activeTab === 'settings' ? 'tw-tab-active' : ''}`}
            onClick={() => {
              setActiveTab('settings')
              setSelectedCredentialId(null)
            }}
          >
            Settings
          </button>
        </div>
      </nav>

      {/* Tab Body */}
      <main className="tw-scroll-body">
        {fatalError && (
          <div className="tw-alert tw-alert-danger" role="alert">
            {fatalError}
          </div>
        )}

        {/* ===============================================================
            WALLET TAB
            =============================================================== */}
        {activeTab === 'wallet' && !selectedCredential && (
          <>
            {state.credentials.length >= 3 && (
              <div>
                <label className="tw-sr-only" htmlFor="cred-search">
                  Search credentials
                </label>
                <input
                  id="cred-search"
                  type="search"
                  className="tw-input"
                  placeholder="Search credentials or issuers…"
                  value={searchQuery}
                  onChange={(e) => setSearchQuery(e.target.value)}
                />
              </div>
            )}

            {state.credentials.length === 0 ? (
              <div className="tw-empty">
                <div className="tw-empty-icon" aria-hidden="true">
                  <svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
                    <rect x="2" y="5" width="20" height="14" rx="2" />
                    <line x1="2" y1="10" x2="22" y2="10" />
                  </svg>
                </div>
                <div>
                  <div style={{ fontWeight: 700, fontSize: 14 }}>No credentials yet</div>
                  <p className="tw-hint" style={{ marginTop: 4 }}>
                    Scan a webpage QR code or paste a claim link to add your first Verifiable
                    Credential.
                  </p>
                </div>
                <button
                  type="button"
                  className="tw-btn tw-btn-primary"
                  onClick={() => setActiveTab('scan')}
                >
                  Scan Active Tab or Paste Link
                </button>
              </div>
            ) : filteredCredentials.length === 0 ? (
              <div className="tw-card-muted" style={{ textAlign: 'center', color: 'var(--tw-text-muted)' }}>
                No credentials match &ldquo;{searchQuery}&rdquo;.
              </div>
            ) : (
              <div className="tw-col">
                {filteredCredentials.map((cred) => {
                  const expired = isCredentialExpired(cred)
                  const issuerLabel =
                    cred.issuerName || cred.issuerOrigin || shortDidFingerprint(cred.issuerDid)
                  return (
                    <button
                      key={cred.id}
                      type="button"
                      className="tw-card-interactive"
                      onClick={() => {
                        setSelectedCredentialId(cred.id)
                        setConfirmDeleteId(null)
                      }}
                    >
                      <div className="tw-row-between" style={{ width: '100%' }}>
                        <span style={{ fontWeight: 700, fontSize: 14 }} className="tw-truncate">
                          {cred.preview.title}
                        </span>
                        {expired ? (
                          <span className="tw-badge tw-badge-danger">Expired</span>
                        ) : cred.signatureVerified ? (
                          <span className="tw-badge tw-badge-success">Verified</span>
                        ) : (
                          <span className="tw-badge tw-badge-warning">Local</span>
                        )}
                      </div>
                      {cred.preview.subtitle && (
                        <div style={{ fontSize: 12.5, color: 'var(--tw-text-secondary)' }} className="tw-truncate">
                          {cred.preview.subtitle}
                        </div>
                      )}
                      <div className="tw-row-between" style={{ width: '100%', fontSize: 11.5, color: 'var(--tw-text-muted)' }}>
                        <span className="tw-truncate">{issuerLabel}</span>
                        <span style={{ flexShrink: 0 }}>{formatDate(cred.receivedAt)}</span>
                      </div>
                    </button>
                  )
                })}
              </div>
            )}
          </>
        )}

        {/* ===============================================================
            CREDENTIAL DETAIL VIEW (Inline inside Wallet Tab)
            =============================================================== */}
        {activeTab === 'wallet' && selectedCredential && (
          <div className="tw-col">
            <div className="tw-row-between">
              <button
                type="button"
                className="tw-btn tw-btn-ghost tw-btn-sm"
                onClick={() => {
                  setSelectedCredentialId(null)
                  setConfirmDeleteId(null)
                }}
              >
                ← Back to Wallet
              </button>
              <div className="tw-row">
                <span className="tw-badge tw-badge-neutral">
                  {formatCredentialTypeBadge(selectedCredential.format)}
                </span>
                {isCredentialExpired(selectedCredential) ? (
                  <span className="tw-badge tw-badge-danger">Expired</span>
                ) : selectedCredential.signatureVerified ? (
                  <span className="tw-badge tw-badge-success">Verified</span>
                ) : (
                  <span className="tw-badge tw-badge-warning">Local</span>
                )}
              </div>
            </div>

            <div className="tw-card tw-col">
              <div className={selectedPortrait ? 'tw-row' : undefined} style={selectedPortrait ? { alignItems: 'center', gap: 12 } : undefined}>
                {selectedPortrait && (
                  <img
                    src={selectedPortrait}
                    alt={`${selectedCredential.preview.title} portrait`}
                    className="tw-portrait-thumb"
                  />
                )}
                <div style={{ minWidth: 0, flex: 1 }}>
                  <h2 className="tw-heading">{selectedCredential.preview.title}</h2>
                  {selectedCredential.preview.subtitle && (
                    <p className="tw-subheading">{selectedCredential.preview.subtitle}</p>
                  )}
                </div>
              </div>

              {selectedCredential.signatureVerified ? (
                <div className="tw-alert tw-alert-success">
                  <strong>
                    Verified locally ({formatVerificationProfile(selectedCredential.format)})
                  </strong>
                  <span>Issuer signature and key binding checked inside this extension.</span>
                </div>
              ) : (
                <div className="tw-alert tw-alert-warning">
                  <strong>Stored locally (signature not verified locally)</strong>
                  <span>
                    This legacy VC-LD credential could not be cryptographically verified locally and
                    is kept only because you confirmed its issuer.
                  </span>
                </div>
              )}

              <div>
                <div className="tw-section-title">Claims</div>
                {selectedClaims.length === 0 ? (
                  <p className="tw-hint">No displayable claims in this credential.</p>
                ) : (
                  <div className="tw-claims-list">
                    {selectedClaims.map((row) => (
                      <div
                        key={row.key}
                        className="tw-claim-row"
                        style={{ paddingLeft: row.depth > 0 ? row.depth * 12 : 0 }}
                      >
                        <div className="tw-claim-label">
                          <span>{row.label}</span>
                          {row.shareable && (
                            <span className="tw-badge tw-badge-indigo">Selective</span>
                          )}
                        </div>
                        {row.value !== null && (
                          <div className="tw-claim-value">{row.value}</div>
                        )}
                      </div>
                    ))}
                  </div>
                )}
              </div>

              <hr className="tw-divider" />

              <div className="tw-col-sm">
                <div className="tw-section-title" style={{ marginBottom: 4 }}>
                  Issuer &amp; Validity
                </div>
                {selectedCredential.issuerName && (
                  <div className="tw-row-between" style={{ fontSize: 12.5 }}>
                    <span style={{ color: 'var(--tw-text-muted)' }}>Issuer</span>
                    <span style={{ fontWeight: 600 }}>{selectedCredential.issuerName}</span>
                  </div>
                )}
                {selectedCredential.issuerOrigin && (
                  <div className="tw-row-between" style={{ fontSize: 12.5 }}>
                    <span style={{ color: 'var(--tw-text-muted)' }}>Domain</span>
                    <span style={{ fontWeight: 600 }}>{selectedCredential.issuerOrigin}</span>
                  </div>
                )}
                <div className="tw-col-sm" style={{ marginTop: 4 }}>
                  <div className="tw-row-between">
                    <span style={{ fontSize: 12, color: 'var(--tw-text-muted)' }}>Issuer DID</span>
                    <button
                      type="button"
                      className="tw-btn tw-btn-secondary tw-btn-sm"
                      onClick={() => void copyText(selectedCredential.issuerDid, 'issuer-did')}
                    >
                      {copiedKey === 'issuer-did' ? 'Copied ✓' : 'Copy'}
                    </button>
                  </div>
                  <div className="tw-card-muted tw-mono">{selectedCredential.issuerDid}</div>
                </div>

                <div className="tw-row-between" style={{ fontSize: 12.5, marginTop: 4 }}>
                  <span style={{ color: 'var(--tw-text-muted)' }}>Received</span>
                  <span>{formatDate(selectedCredential.receivedAt)}</span>
                </div>
                {selectedCredential.validUntil && (
                  <div className="tw-row-between" style={{ fontSize: 12.5 }}>
                    <span style={{ color: 'var(--tw-text-muted)' }}>Expires</span>
                    <span
                      style={{
                        fontWeight: 600,
                        color: isCredentialExpired(selectedCredential)
                          ? 'var(--tw-danger-text)'
                          : 'var(--tw-text)',
                      }}
                    >
                      {formatDate(selectedCredential.validUntil)}
                    </span>
                  </div>
                )}
              </div>
            </div>

            {/* Delete Credential Confirmation */}
            {confirmDeleteId === selectedCredential.id ? (
              <div className="tw-alert tw-alert-danger tw-col">
                <div className="tw-alert-title">Delete this credential?</div>
                <div>
                  Removing &ldquo;{selectedCredential.preview.title}&rdquo; from your wallet cannot
                  be undone unless you restore from a backup.
                </div>
                <div className="tw-row">
                  <button
                    type="button"
                    className="tw-btn tw-btn-secondary tw-btn-flex tw-btn-sm"
                    onClick={() => setConfirmDeleteId(null)}
                  >
                    Cancel
                  </button>
                  <button
                    type="button"
                    className="tw-btn tw-btn-danger-solid tw-btn-flex tw-btn-sm"
                    onClick={() => void handleDeleteCredential(selectedCredential.id)}
                  >
                    Confirm Delete
                  </button>
                </div>
              </div>
            ) : (
              <button
                type="button"
                className="tw-btn tw-btn-danger tw-btn-full"
                onClick={() => setConfirmDeleteId(selectedCredential.id)}
              >
                Delete Credential
              </button>
            )}
          </div>
        )}

        {/* ===============================================================
            SCAN TAB
            =============================================================== */}
        {activeTab === 'scan' && (
          <div className="tw-col">
            <div className="tw-card tw-col">
              <div>
                <h2 className="tw-heading">Scan Current Page</h2>
                <p className="tw-subheading">
                  Detect a TrustWeave claim link, OpenID4VCI offer, or OpenID4VP verification QR
                  code right on your active browser tab.
                </p>
              </div>

              <button
                type="button"
                className="tw-btn tw-btn-primary tw-btn-full"
                onClick={() => void handleScanActiveTab()}
                disabled={scanningTab || submittingUri}
              >
                {scanningTab ? (
                  <>
                    <span className="tw-spinner" />
                    {scanStatus || 'Scanning active tab…'}
                  </>
                ) : (
                  <>
                    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
                      <path d="M3 7V5a2 2 0 0 1 2-2h2" />
                      <path d="M17 3h2a2 2 0 0 1 2 2v2" />
                      <path d="M21 17v2a2 2 0 0 1-2 2h-2" />
                      <path d="M7 21H5a2 2 0 0 1-2-2v-2" />
                      <rect x="7" y="7" width="10" height="10" rx="1" />
                    </svg>
                    Scan Active Tab
                  </>
                )}
              </button>

              {scanStatus && !scanningTab && (
                <div className="tw-alert tw-alert-info" role="status">
                  {scanStatus}
                </div>
              )}

              {pendingPermission && (
                <div className="tw-alert tw-alert-warning tw-col" role="status">
                  <div className="tw-alert-title">Permission needed</div>
                  <div>
                    Allow TrustWeave to connect to <strong>{pendingPermission.hostsLabel}</strong>{' '}
                    to fetch this request.
                  </div>
                  <button
                    type="button"
                    className="tw-btn tw-btn-primary tw-btn-sm"
                    onClick={() => void handleGrantPendingPermission()}
                    disabled={submittingUri}
                  >
                    Allow &amp; Continue
                  </button>
                </div>
              )}

              {scanError && (
                <div className="tw-alert tw-alert-danger" role="alert">
                  {scanError}
                </div>
              )}
            </div>

            <div className="tw-card tw-col">
              <div>
                <h2 className="tw-heading" style={{ fontSize: 14.5 }}>
                  Paste URI or Claim Link
                </h2>
                <p className="tw-hint" style={{ marginTop: 3 }}>
                  Supports <code>openid-credential-offer://</code>,{' '}
                  <code>https://…/claim/…</code>, and <code>openid4vp://</code>.
                </p>
              </div>

              <form className="tw-col" onSubmit={handleSubmitPastedUri}>
                <label className="tw-sr-only" htmlFor="paste-uri">
                  Credential offer or verification URI
                </label>
                <textarea
                  id="paste-uri"
                  className="tw-textarea"
                  placeholder="openid-credential-offer://… or openid4vp://… or https://…/claim/…"
                  value={pastedUri}
                  onChange={(e) => setPastedUri(e.target.value)}
                  disabled={submittingUri || scanningTab}
                />
                <button
                  type="submit"
                  className="tw-btn tw-btn-secondary tw-btn-full"
                  disabled={submittingUri || scanningTab || !pastedUri.trim()}
                >
                  {submittingUri ? (
                    <>
                      <span className="tw-spinner" />
                      Processing…
                    </>
                  ) : (
                    'Continue'
                  )}
                </button>
              </form>
            </div>
          </div>
        )}

        {/* ===============================================================
            SETTINGS TAB
            =============================================================== */}
        {activeTab === 'settings' && (
          <div className="tw-col">
            {settingsError && (
              <div className="tw-alert tw-alert-danger" role="alert">
                {settingsError}
              </div>
            )}

            {/* Holder Identity */}
            <section className="tw-card tw-col">
              <div className="tw-row-between">
                <h2 className="tw-section-title" style={{ margin: 0 }}>
                  Holder Identity (did:key)
                </h2>
                <button
                  type="button"
                  className="tw-btn tw-btn-secondary tw-btn-sm"
                  onClick={() => state.holderDid && void copyText(state.holderDid, 'holder-did')}
                  disabled={!state.holderDid}
                >
                  {copiedKey === 'holder-did' ? 'Copied ✓' : 'Copy DID'}
                </button>
              </div>
              <div className="tw-card-muted tw-mono">
                {state.holderDid ?? 'Unavailable'}
              </div>
            </section>

            {/* Security & Developer Settings */}
            <section className="tw-card tw-col">
              <h2 className="tw-section-title" style={{ margin: 0 }}>
                Security
              </h2>

              <div className="tw-row-between">
                <div>
                  <label htmlFor="autolock-select" className="tw-label">
                    Auto-lock timeout
                  </label>
                  <p className="tw-hint">Lock vault after inactivity</p>
                </div>
                <select
                  id="autolock-select"
                  className="tw-select"
                  style={{ width: 120 }}
                  value={state.meta.autoLockMinutes}
                  onChange={(e) =>
                    void handleUpdateSettings({ autoLockMinutes: Number(e.target.value) })
                  }
                  disabled={settingsBusy}
                >
                  <option value={5}>5 min</option>
                  <option value={15}>15 min</option>
                  <option value={30}>30 min</option>
                  <option value={60}>60 min</option>
                </select>
              </div>

              <hr className="tw-divider" />

              <div className="tw-row-between">
                <div>
                  <div className="tw-label" id="dev-mode-label">
                    Developer Mode
                  </div>
                  <p className="tw-hint">Allow http:// for local testing</p>
                </div>
                <button
                  type="button"
                  role="switch"
                  aria-checked={state.meta.developerMode}
                  aria-labelledby="dev-mode-label"
                  className="tw-switch"
                  disabled={settingsBusy}
                  onClick={() =>
                    void handleUpdateSettings({ developerMode: !state.meta.developerMode })
                  }
                >
                  <span className="tw-switch-thumb" />
                </button>
              </div>

              {state.meta.developerMode && (
                <div className="tw-alert tw-alert-warning">
                  Developer Mode is active. Turn it off when using production issuers and verifiers.
                </div>
              )}
            </section>

            {/* Biometric & Facial Recognition */}
            <section className="tw-card tw-col">
              <h2 className="tw-section-title" style={{ margin: 0 }}>
                Biometric &amp; Facial Recognition
              </h2>

              {biometricError && (
                <div className="tw-alert tw-alert-danger" role="alert">
                  {biometricError}
                </div>
              )}

              {biometricStatus && (
                <div className="tw-alert tw-alert-success" role="status">
                  {biometricStatus}
                </div>
              )}

              <div className="tw-col-sm">
                <div className="tw-row-between" style={{ flexWrap: 'wrap' }}>
                  <span className="tw-label">Windows Hello / Touch ID</span>
                  {state.meta.biometricEnabled ? (
                    state.meta.biometricPrfSupported ? (
                      <span className="tw-badge tw-badge-success">Active (PRF unlock + approval)</span>
                    ) : (
                      <span className="tw-badge tw-badge-indigo">Active (Approval gate only)</span>
                    )
                  ) : (
                    <span className="tw-badge tw-badge-neutral">Off</span>
                  )}
                </div>

                {state.meta.biometricEnabled ? (
                  <div className="tw-row-between" style={{ marginTop: 4 }}>
                    <p className="tw-hint" style={{ flex: 1 }}>
                      {state.meta.biometricPrfSupported
                        ? 'Unlock your vault and approve shares with your OS biometric authenticator.'
                        : 'Authenticator supports approval confirmation. Passphrase is still required to unlock.'}
                    </p>
                    <button
                      type="button"
                      className="tw-btn tw-btn-danger tw-btn-sm"
                      onClick={() => void handleDisableBiometric()}
                      disabled={biometricBusy || settingsBusy}
                    >
                      {biometricBusy ? 'Disabling…' : 'Disable'}
                    </button>
                  </div>
                ) : (
                  <>
                    <p className="tw-hint">
                      Enroll your OS biometric passkey (Windows Hello or Touch ID) for faster vault
                      unlock and presentation approval.
                    </p>
                    <button
                      type="button"
                      className="tw-btn tw-btn-primary tw-btn-full tw-biometric-btn"
                      style={{ marginTop: 4 }}
                      onClick={() => void handleEnableBiometric()}
                      disabled={biometricBusy || settingsBusy}
                    >
                      {biometricBusy ? (
                        <>
                          <span className="tw-spinner" />
                          Enrolling biometrics…
                        </>
                      ) : (
                        'Enable Windows Hello / Touch ID'
                      )}
                    </button>
                  </>
                )}
              </div>

              <hr className="tw-divider" />

              <div className="tw-row-between">
                <div style={{ flex: 1, minWidth: 0 }}>
                  <div className="tw-label" id="require-biometric-share-label">
                    Require Windows Hello / Touch ID before sharing
                  </div>
                  <p className="tw-hint">
                    {state.meta.biometricEnabled
                      ? 'Confirm OS biometrics before presenting credentials.'
                      : 'Enable Windows Hello / Touch ID above to turn this on.'}
                  </p>
                </div>
                <button
                  type="button"
                  role="switch"
                  aria-checked={state.meta.requireBiometricForShare}
                  aria-labelledby="require-biometric-share-label"
                  className="tw-switch"
                  disabled={settingsBusy || biometricBusy || !state.meta.biometricEnabled}
                  onClick={() =>
                    void handleUpdateSettings({
                      requireBiometricForShare: !state.meta.requireBiometricForShare,
                    })
                  }
                >
                  <span className="tw-switch-thumb" />
                </button>
              </div>

              <hr className="tw-divider" />

              <div className="tw-row-between">
                <div style={{ flex: 1, minWidth: 0 }}>
                  <div className="tw-label" id="require-face-match-label">
                    Require webcam face match for portrait credentials
                  </div>
                  <p className="tw-hint">
                    Matches live webcam against credential photo 100% on-device before sharing.
                  </p>
                </div>
                <button
                  type="button"
                  role="switch"
                  aria-checked={state.meta.requireFaceMatchForPortrait}
                  aria-labelledby="require-face-match-label"
                  className="tw-switch"
                  disabled={settingsBusy || biometricBusy}
                  onClick={() =>
                    void handleUpdateSettings({
                      requireFaceMatchForPortrait: !state.meta.requireFaceMatchForPortrait,
                    })
                  }
                >
                  <span className="tw-switch-thumb" />
                </button>
              </div>

              <details className="tw-details tw-details-neutral" style={{ marginTop: 4 }}>
                <summary>Advanced: Biometric bridge URL</summary>
                <div className="tw-col">
                  <div className="tw-field">
                    <label className="tw-label" htmlFor="biometric-bridge-url">
                      Biometric bridge URL
                    </label>
                    <input
                      id="biometric-bridge-url"
                      type="url"
                      className="tw-input"
                      placeholder={DEFAULT_BIOMETRIC_BRIDGE_URL}
                      value={bridgeUrlInput}
                      onChange={(e) => {
                        setBridgeUrlInput(e.target.value)
                        setBridgeUrlSaved(false)
                      }}
                      disabled={settingsBusy || biometricBusy}
                    />
                    <p className="tw-hint">
                      HTTPS WebAuthn PRF bridge (defaults to{' '}
                      <code>{DEFAULT_BIOMETRIC_BRIDGE_URL}</code>).
                    </p>
                  </div>
                  <div className="tw-row">
                    <button
                      type="button"
                      className="tw-btn tw-btn-secondary tw-btn-sm"
                      onClick={() => void handleSaveBridgeUrl(bridgeUrlInput)}
                      disabled={settingsBusy || biometricBusy || !bridgeUrlInput.trim()}
                    >
                      {bridgeUrlSaved ? 'Saved ✓' : 'Save'}
                    </button>
                    {state.meta.biometricBridgeUrl !== DEFAULT_BIOMETRIC_BRIDGE_URL && (
                      <button
                        type="button"
                        className="tw-btn tw-btn-ghost tw-btn-sm"
                        onClick={() => void handleSaveBridgeUrl(DEFAULT_BIOMETRIC_BRIDGE_URL)}
                        disabled={settingsBusy || biometricBusy}
                      >
                        Reset Default
                      </button>
                    )}
                  </div>
                </div>
              </details>
            </section>

            {/* Trusted Issuers */}
            <section className="tw-card tw-col">
              <h2 className="tw-section-title" style={{ margin: 0 }}>
                Trusted Issuers ({state.acceptedIssuers.length})
              </h2>
              {state.acceptedIssuers.length === 0 ? (
                <p className="tw-hint">
                  No trusted issuers yet. Issuers are added when you approve a credential offer.
                </p>
              ) : (
                <div className="tw-col-sm">
                  {state.acceptedIssuers.map((did) => (
                    <div
                      key={did}
                      className="tw-row-between tw-card-muted"
                      style={{ padding: '7px 10px' }}
                    >
                      <span
                        className="tw-mono tw-truncate"
                        title={did}
                        style={{ maxWidth: 215 }}
                      >
                        {shortDidFingerprint(did)}
                      </span>
                      <button
                        type="button"
                        className="tw-btn tw-btn-danger tw-btn-sm"
                        onClick={() => void handleRemoveTrustedIssuer(did)}
                        disabled={settingsBusy}
                      >
                        Remove
                      </button>
                    </div>
                  ))}
                </div>
              )}
            </section>

            {/* Encrypted Backup Export */}
            <section className="tw-card tw-col">
              <div>
                <h2 className="tw-section-title" style={{ margin: 0 }}>
                  Export Encrypted Backup
                </h2>
                <p className="tw-hint" style={{ marginTop: 3 }}>
                  Exports credentials encrypted with AES-256-GCM (private keys are never exported).
                </p>
              </div>

              {exportError && (
                <div className="tw-alert tw-alert-danger" role="alert">
                  {exportError}
                </div>
              )}

              <form className="tw-col" onSubmit={handleExportBackup}>
                <input
                  type="password"
                  className="tw-input"
                  aria-label="Backup passphrase"
                  placeholder="Backup passphrase (min 8 chars)"
                  value={exportPass}
                  onChange={(e) => setExportPass(e.target.value)}
                  disabled={exportBusy}
                />
                <input
                  type="password"
                  className="tw-input"
                  aria-label="Confirm backup passphrase"
                  placeholder="Confirm backup passphrase"
                  value={exportPassConfirm}
                  onChange={(e) => setExportPassConfirm(e.target.value)}
                  disabled={exportBusy}
                />
                <button
                  type="submit"
                  className="tw-btn tw-btn-secondary tw-btn-full"
                  disabled={exportBusy}
                >
                  {exportBusy ? 'Encrypting backup…' : 'Download Encrypted Backup'}
                </button>
              </form>

              {exportedBackup && (
                <div className="tw-alert tw-alert-success tw-col">
                  <div>
                    Exported {exportedBackup.credentialCount} credential
                    {exportedBackup.credentialCount === 1 ? '' : 's'}.
                  </div>
                  <button
                    type="button"
                    className="tw-btn tw-btn-secondary tw-btn-sm"
                    onClick={() => void copyText(exportedBackup.backupJson, 'backup-json')}
                  >
                    {copiedKey === 'backup-json' ? 'Copied JSON ✓' : 'Copy Backup JSON'}
                  </button>
                </div>
              )}
            </section>

            {/* Restore Backup */}
            <section className="tw-card tw-col">
              <div className="tw-row-between">
                <h2 className="tw-section-title" style={{ margin: 0 }}>
                  Restore Backup
                </h2>
                <label className="tw-file-label">
                  Upload .json
                  <input
                    type="file"
                    accept=".json,application/json"
                    className="tw-sr-only"
                    onChange={(e) => void handleRestoreFileChange(e.target.files?.[0] ?? null)}
                  />
                </label>
              </div>

              <textarea
                className="tw-textarea"
                aria-label="Backup JSON"
                placeholder="Paste backup JSON or upload a .json file above…"
                value={restoreJson}
                onChange={(e) => {
                  setRestoreJson(e.target.value)
                  setRestoreResult(null)
                  setRestoreError(null)
                }}
                disabled={restoreBusy}
              />

              {detectedBackupFormat === 'legacy-plaintext' && (
                <div className="tw-alert tw-alert-warning">
                  Legacy unencrypted backup detected. Consider re-exporting an encrypted backup
                  after restoring.
                </div>
              )}

              {detectedBackupFormat === 'invalid' && (
                <div className="tw-alert tw-alert-danger" role="alert">
                  Unrecognized backup JSON format.
                </div>
              )}

              {detectedBackupFormat === 'encrypted' && (
                <input
                  type="password"
                  className="tw-input"
                  aria-label="Backup decryption passphrase"
                  placeholder="Enter backup passphrase"
                  value={restorePass}
                  onChange={(e) => setRestorePass(e.target.value)}
                  disabled={restoreBusy}
                />
              )}

              {restoreError && (
                <div className="tw-alert tw-alert-danger" role="alert">
                  {restoreError}
                </div>
              )}

              <button
                type="button"
                className="tw-btn tw-btn-secondary tw-btn-full"
                onClick={() => void runRestoreBackup(false)}
                disabled={
                  restoreBusy || !restoreJson.trim() || detectedBackupFormat === 'invalid'
                }
              >
                {restoreBusy ? 'Restoring…' : 'Restore Credentials'}
              </button>

              {restoreResult && (
                <div className="tw-col">
                  <div className="tw-alert tw-alert-info">
                    Restored <strong>{restoreResult.restored}</strong> credential
                    {restoreResult.restored === 1 ? '' : 's'}
                    {restoreResult.skipped > 0 ? ` (${restoreResult.skipped} skipped)` : ''}.
                  </div>
                  {restoreResult.untrustedIssuers.length > 0 && (
                    <div className="tw-alert tw-alert-warning tw-col">
                      <div className="tw-alert-title">Untrusted issuers skipped</div>
                      <div>
                        {restoreResult.untrustedIssuers.map((did) => (
                          <div key={did} className="tw-mono">
                            {shortDidFingerprint(did)}
                          </div>
                        ))}
                      </div>
                      <button
                        type="button"
                        className="tw-btn tw-btn-primary tw-btn-sm"
                        onClick={() => void runRestoreBackup(true)}
                        disabled={restoreBusy}
                      >
                        Trust Issuers &amp; Restore Remaining
                      </button>
                    </div>
                  )}
                </div>
              )}
            </section>

            {/* Recent Activity */}
            <section className="tw-card tw-col">
              <h2 className="tw-section-title" style={{ margin: 0 }}>
                Recent Activity
              </h2>
              {recentActivity.length === 0 ? (
                <p className="tw-hint">No wallet activity recorded yet.</p>
              ) : (
                <div>
                  {recentActivity.map((item) => (
                    <div key={item.id} className="tw-activity-item">
                      <div className="tw-col-sm" style={{ minWidth: 0 }}>
                        <div className="tw-row" style={{ flexWrap: 'wrap' }}>
                          <span
                            className={`tw-badge ${
                              item.status === 'failed'
                                ? 'tw-badge-danger'
                                : item.kind === 'shared' || item.kind === 'added'
                                  ? 'tw-badge-success'
                                  : 'tw-badge-neutral'
                            }`}
                          >
                            {activityKindLabel(item.kind)}
                          </span>
                          <span style={{ fontWeight: 600 }} className="tw-truncate">
                            {item.title}
                          </span>
                        </div>
                        {item.counterparty && (
                          <span className="tw-hint tw-truncate">{item.counterparty}</span>
                        )}
                        {typeof item.detailsShared === 'number' &&
                          typeof item.totalDetails === 'number' && (
                            <span className="tw-hint">
                              Shared {item.detailsShared} of {item.totalDetails} optional details
                            </span>
                          )}
                      </div>
                      <span
                        className="tw-hint"
                        style={{ flexShrink: 0, fontSize: 11, whiteSpace: 'nowrap' }}
                      >
                        {formatDateTime(item.timestamp)}
                      </span>
                    </div>
                  ))}
                </div>
              )}
            </section>

            {/* Danger Zone */}
            <section className="tw-card tw-col" style={{ borderColor: 'var(--tw-danger-border)' }}>
              <h2 className="tw-section-title" style={{ margin: 0, color: 'var(--tw-danger-text)' }}>
                Danger Zone
              </h2>
              {confirmResetSettings ? (
                <div className="tw-alert tw-alert-danger tw-col">
                  <div className="tw-alert-title">Reset entire vault?</div>
                  <div>
                    This permanently wipes your Ed25519 key, all credentials, trusted issuers, and
                    activity history.
                  </div>
                  <div className="tw-row">
                    <button
                      type="button"
                      className="tw-btn tw-btn-secondary tw-btn-flex tw-btn-sm"
                      onClick={() => setConfirmResetSettings(false)}
                      disabled={settingsBusy}
                    >
                      Cancel
                    </button>
                    <button
                      type="button"
                      className="tw-btn tw-btn-danger-solid tw-btn-flex tw-btn-sm"
                      onClick={() => void handleResetVault()}
                      disabled={settingsBusy}
                    >
                      Yes, Reset Vault
                    </button>
                  </div>
                </div>
              ) : (
                <button
                  type="button"
                  className="tw-btn tw-btn-danger tw-btn-full"
                  onClick={() => setConfirmResetSettings(true)}
                >
                  Reset Vault
                </button>
              )}
            </section>
          </div>
        )}
      </main>
    </div>
  )
}
