import { useCallback, useState } from 'react'
import {
  ActivityIndicator,
  Alert,
  KeyboardAvoidingView,
  Platform,
  Pressable,
  ScrollView,
  Share,
  StyleSheet,
  Switch,
  Text,
  TextInput,
  TouchableOpacity,
  View,
} from 'react-native'
import { useSafeAreaInsets } from 'react-native-safe-area-context'
import { useFocusEffect, useRouter } from 'expo-router'
import { Ionicons } from '@expo/vector-icons'
import { HolderDidQr } from '@/components/HolderDidQr'
import { IssuerTrustSheet } from '@/components/IssuerTrustSheet'
import { confirmSensitiveAction, getBiometricAvailability } from '@/lib/biometrics'
import { canReadClipboard, readClipboardText } from '@/lib/clipboard'
import { formatIssuerLabel, monoFont, useWalletTheme } from '@/lib/credentialDisplay'
import { demoBackendBaseUrl, fetchBackendIssuers, receiveCredential } from '@/lib/demoBackend'
import { haptics } from '@/lib/haptics'
import { shortDidFingerprint } from '@/lib/issuerTrust'
import { mapUserFriendlyError } from '@/lib/userFriendlyErrors'
import {
  bootstrap,
  exportCredentialBackup,
  getPreferences,
  inspectBackupFormat,
  MIN_BACKUP_PASSPHRASE_LENGTH,
  recordWalletActivity,
  removeAcceptedIssuer,
  resetWallet,
  restoreCredentialBackup,
  reviewableIssuers,
  store,
  UntrustedIssuerError,
  updatePreferences,
  type WalletPreferences,
  type WalletState,
} from '@/lib/wallet'

export default function SettingsScreen() {
  const t = useWalletTheme()
  const router = useRouter()
  const insets = useSafeAreaInsets()
  const clipboardReadable = canReadClipboard()
  const [state, setState] = useState<WalletState | null>(null)
  const [prefs, setPrefs] = useState<WalletPreferences | null>(null)
  const [biometricLabel, setBiometricLabel] = useState('Biometric confirmation')
  const [issuers, setIssuers] = useState<Array<{ did: string; source: 'configured' | 'accepted' }>>([])
  const [showIdentityQr, setShowIdentityQr] = useState(false)
  const [showExportBox, setShowExportBox] = useState(false)
  const [exportPassphrase, setExportPassphrase] = useState('')
  const [exportPassphraseConfirm, setExportPassphraseConfirm] = useState('')
  const [showRestoreBox, setShowRestoreBox] = useState(false)
  const [restoreText, setRestoreText] = useState('')
  const [restorePassphrase, setRestorePassphrase] = useState('')
  const [busy, setBusy] = useState(false)
  const [notice, setNotice] = useState<string | null>(null)
  const [pendingIssuer, setPendingIssuer] = useState<{
    did: string
    onApprove: () => Promise<void>
    onCancel?: () => void
  } | null>(null)

  const refresh = useCallback(async () => {
    const [w, p, bio, rev] = await Promise.all([
      bootstrap(),
      getPreferences(),
      getBiometricAvailability(),
      reviewableIssuers(),
    ])
    setState(w)
    setPrefs(p)
    setBiometricLabel(bio.label)
    setIssuers(rev)
  }, [])

  useFocusEffect(
    useCallback(() => {
      void refresh()
    }, [refresh]),
  )

  const toggleBiometric = async (next: boolean) => {
    if (!next && prefs?.biometricLockEnabled) {
      const ok = await confirmSensitiveAction('Turn off wallet lock and confirmation')
      if (!ok) return
    }
    const updated = await updatePreferences({ biometricLockEnabled: next })
    setPrefs(updated)
  }

  const toggleDeveloper = async (next: boolean) => {
    const updated = await updatePreferences({ developerMode: next })
    setPrefs(updated)
  }

  const handleRemoveIssuer = (did: string) =>
    Alert.alert(
      'Remove trusted issuer?',
      `Credentials from issuer ${shortDidFingerprint(did)} will no longer be trusted for sharing.`,
      [
        { text: 'Cancel', style: 'cancel' },
        {
          text: 'Remove',
          style: 'destructive',
          onPress: async () => {
            await removeAcceptedIssuer(did)
            await refresh()
          },
        },
      ],
    )

  const handleExportBackup = async () => {
    if (exportPassphrase.length < MIN_BACKUP_PASSPHRASE_LENGTH) {
      Alert.alert(
        'Passphrase too short',
        `Choose a passphrase with at least ${MIN_BACKUP_PASSPHRASE_LENGTH} characters to encrypt your backup.`,
      )
      return
    }
    if (exportPassphrase !== exportPassphraseConfirm) {
      Alert.alert('Passphrases do not match', 'Enter the same passphrase in both fields before exporting.')
      return
    }
    setBusy(true)
    setNotice(null)
    try {
      const encryptedJson = await exportCredentialBackup(exportPassphrase, { recordActivity: false })
      const shareResult = await Share.share({
        title: 'TrustWeave Encrypted Credential Backup',
        message: encryptedJson,
      })
      if (shareResult.action === Share.dismissedAction) {
        return
      }
      const credCount = state?.credentials.length ?? 0
      await recordWalletActivity({
        kind: 'backup',
        title: 'Exported encrypted credential backup',
        subtitle: `${credCount} credential${credCount === 1 ? '' : 's'} (encrypted, no private keys)`,
        status: 'success',
      })
      setExportPassphrase('')
      setExportPassphraseConfirm('')
      setShowExportBox(false)
      setNotice(
        'Encrypted credential backup exported. Keep your passphrase safe — private keys are never included.',
      )
    } catch (e) {
      const err = mapUserFriendlyError(e, 'Export failed')
      Alert.alert(err.title, `${err.message}\n\n${err.nextStep}`)
    } finally {
      setBusy(false)
    }
  }

  const handlePasteBackupFromClipboard = async () => {
    const clip = await readClipboardText()
    if (clip) {
      haptics.selection()
      setRestoreText(clip)
      setNotice(null)
    } else {
      setNotice('Clipboard is empty or unavailable. Long-press the backup box to paste.')
    }
  }

  const finishRestore = async (restored: number, skipped: number, wasLegacyUnencrypted: boolean) => {
    setRestoreText('')
    setRestorePassphrase('')
    setShowRestoreBox(false)
    const legacySuffix = wasLegacyUnencrypted
      ? ' Restored from a legacy unencrypted backup — consider exporting an encrypted backup.'
      : ''
    setNotice(
      `Restored ${restored} credential${restored === 1 ? '' : 's'}${skipped > 0 ? ` (${skipped} skipped)` : ''}.${legacySuffix}`,
    )
    await refresh()
  }

  const runRestore = async (confirmedIssuer?: string, declinedIssuers: Set<string> = new Set()) => {
    const detectedFormat = inspectBackupFormat(restoreText)
    if (detectedFormat === 'encrypted' && !restorePassphrase) {
      Alert.alert(
        'Passphrase required',
        'This backup is encrypted. Enter the passphrase you used when exporting it.',
      )
      return
    }
    setBusy(true)
    setNotice(null)
    try {
      const backendIssuers = await fetchBackendIssuers()
      const res = await restoreCredentialBackup(
        restoreText,
        detectedFormat === 'encrypted' ? restorePassphrase : undefined,
        {
          backendIssuers,
          confirmedIssuer: confirmedIssuer ?? null,
        },
      )
      const remainingUntrusted = res.untrustedIssuers.filter((did) => !declinedIssuers.has(did))
      if (remainingUntrusted.length > 0) {
        const promptNextIssuer = (queue: string[], declinedSoFar: Set<string>) => {
          const [nextDid, ...rest] = queue
          if (!nextDid) {
            setPendingIssuer(null)
            void finishRestore(res.restored, res.skipped, res.wasLegacyUnencrypted)
            return
          }
          setPendingIssuer({
            did: nextDid,
            onApprove: async () => {
              setPendingIssuer(null)
              await runRestore(nextDid, declinedSoFar)
            },
            onCancel: () => {
              const nextDeclined = new Set(declinedSoFar)
              nextDeclined.add(nextDid)
              promptNextIssuer(rest, nextDeclined)
            },
          })
        }
        promptNextIssuer(remainingUntrusted, declinedIssuers)
        return
      }
      await finishRestore(res.restored, res.skipped, res.wasLegacyUnencrypted)
    } catch (e) {
      const err = mapUserFriendlyError(e, 'Restore failed')
      Alert.alert(err.title, `${err.message}\n\n${err.nextStep}`)
    } finally {
      setBusy(false)
    }
  }

  const handleDemoReceive = async () => {
    if (!state) return
    setBusy(true)
    setNotice(null)
    try {
      const [offer, backendIssuers] = await Promise.all([
        receiveCredential(state.holder.did),
        fetchBackendIssuers(),
      ])
      const finish = async (confirmedIssuer?: string) => {
        await store(offer.credential, offer.format, offer.selectivelyDisclosable ?? [], {
          backendIssuers,
          confirmedIssuer: confirmedIssuer ?? null,
        })
        setNotice('Sample demo credential added to your wallet.')
        await refresh()
      }
      try {
        await finish()
      } catch (err) {
        if (err instanceof UntrustedIssuerError) {
          setPendingIssuer({
            did: err.issuerDid,
            onApprove: async () => {
              setPendingIssuer(null)
              await finish(err.issuerDid)
            },
          })
          return
        }
        throw err
      }
    } catch (e) {
      const err = mapUserFriendlyError(e, 'Could not fetch demo credential')
      Alert.alert(err.title, `${err.message}\n\n${err.nextStep}`)
    } finally {
      setBusy(false)
    }
  }

  const handleReset = () => {
    Alert.alert(
      'Reset wallet?',
      'This permanently removes all stored credentials, trusted issuers, and your on-device signing key.',
      [
        { text: 'Cancel', style: 'cancel' },
        {
          text: 'Continue',
          style: 'destructive',
          onPress: () => {
            Alert.alert(
              'Final confirmation',
              'This cannot be undone. You will need issuers to reissue your credentials.',
              [
                { text: 'Cancel', style: 'cancel' },
                {
                  text: 'Reset wallet',
                  style: 'destructive',
                  onPress: async () => {
                    if (prefs?.biometricLockEnabled) {
                      const ok = await confirmSensitiveAction('Confirm wallet reset')
                      if (!ok) return
                    }
                    await resetWallet()
                    await refresh()
                    router.replace('/')
                  },
                },
              ],
            )
          },
        },
      ],
    )
  }

  if (!state || !prefs) {
    return (
      <View style={[s.center, s.flex, { backgroundColor: t.bg }]}>
        <ActivityIndicator color={t.primary} />
      </View>
    )
  }

  const detectedRestoreFormat = inspectBackupFormat(restoreText)
  const exportPassphraseValid =
    exportPassphrase.length >= MIN_BACKUP_PASSPHRASE_LENGTH &&
    exportPassphrase === exportPassphraseConfirm
  const exportPassphraseMismatch =
    exportPassphraseConfirm.length > 0 && exportPassphrase !== exportPassphraseConfirm
  const canSubmitRestore =
    Boolean(restoreText.trim()) &&
    !busy &&
    (detectedRestoreFormat !== 'encrypted' || restorePassphrase.length > 0)

  return (
    <>
      <KeyboardAvoidingView
        style={[s.flex, { backgroundColor: t.bg }]}
        behavior={Platform.OS === 'ios' ? 'padding' : 'height'}
        keyboardVerticalOffset={Platform.OS === 'ios' ? 96 : 0}
      >
        <ScrollView
          style={[s.flex, { backgroundColor: t.bg }]}
          contentContainerStyle={[s.container, { paddingBottom: Math.max(40, insets.bottom + 24) }]}
          keyboardShouldPersistTaps="handled"
        >
        {notice ? (
          <View
            style={[s.noticeBanner, { backgroundColor: t.infoBg, borderColor: t.primary }]}
            accessibilityRole="alert"
            accessibilityLiveRegion="polite"
          >
            <Ionicons name="information-circle-outline" size={18} color={t.primary} />
            <Text style={[s.noticeText, { color: t.text }]}>{notice}</Text>
          </View>
        ) : null}

        <Text style={[s.sectionLabel, { color: t.textMuted }]} accessibilityRole="header">
          SECURITY & PRIVACY
        </Text>
        <View style={[s.card, { backgroundColor: t.surface, borderColor: t.border }]}>
          <View style={s.switchRow}>
            <View style={{ flex: 1, gap: 2 }}>
              <Text style={[s.rowTitle, { color: t.text }]}>{biometricLabel}</Text>
              <Text style={[s.rowSub, { color: t.textMuted }]}>
                Lock when switching apps or reopening, and ask for confirmation before sharing a credential or resetting your wallet.
              </Text>
            </View>
            <Switch
              value={prefs.biometricLockEnabled}
              onValueChange={toggleBiometric}
              trackColor={{ false: t.border, true: t.primary }}
              accessibilityLabel={`Require ${biometricLabel} for wallet lock and sensitive actions`}
            />
          </View>

          <View style={[s.divider, { backgroundColor: t.border }]} />

          <View style={s.custodyBox}>
            <Ionicons name="key-outline" size={20} color={t.primary} />
            <View style={{ flex: 1, gap: 3 }}>
              <Text style={[s.rowTitle, { color: t.text }]}>
                Encrypted on-device key & storage
              </Text>
              <Text style={[s.rowSub, { color: t.textMuted }]}>
                Your signing key and AES-256-GCM storage key live in Keychain / EncryptedSharedPreferences,
                encrypting saved credentials and activity at rest. Hardware-isolated signing is not active in this Expo build.
              </Text>
            </View>
          </View>
        </View>

        <Text style={[s.sectionLabel, { color: t.textMuted }]} accessibilityRole="header">
          TRUSTED ISSUERS
        </Text>
        <View style={[s.card, { backgroundColor: t.surface, borderColor: t.border }]}>
          <Text style={[s.rowSub, { color: t.textMuted }]}>
            Credentials are only accepted from pre-configured issuers, this wallet’s configured backend, or
            issuers you explicitly confirmed.
          </Text>
          {issuers.length === 0 ? (
            <Text style={[s.emptyInline, { color: t.textMuted }]}>
              No custom issuers confirmed yet.
            </Text>
          ) : (
            issuers.map((item) => (
              <View key={item.did} style={[s.issuerRow, { borderTopColor: t.border }]}>
                <View style={{ flex: 1, gap: 2 }}>
                  <Text style={[s.rowTitle, { color: t.text }]}>
                    {formatIssuerLabel(item.did)}
                  </Text>
                  <Text style={[s.mono, { color: t.textMuted }]} numberOfLines={1}>
                    {item.did}
                  </Text>
                </View>
                {item.source === 'configured' ? (
                  <View style={[s.tag, { backgroundColor: t.successBg }]}>
                    <Text style={[s.tagText, { color: t.success }]}>Built-in</Text>
                  </View>
                ) : (
                  <TouchableOpacity
                    style={s.removeBtn}
                    onPress={() => handleRemoveIssuer(item.did)}
                    hitSlop={6}
                    accessibilityRole="button"
                    accessibilityLabel={`Remove ${formatIssuerLabel(item.did)} from trusted issuers`}
                  >
                    <Text style={[s.removeText, { color: t.danger }]}>Remove</Text>
                  </TouchableOpacity>
                )}
              </View>
            ))
          )}
        </View>

        <Text style={[s.sectionLabel, { color: t.textMuted }]} accessibilityRole="header">
          BACKUP & RECOVERY
        </Text>
        <View style={[s.card, { backgroundColor: t.surface, borderColor: t.border }]}>
          <Text style={[s.rowSub, { color: t.textMuted }]}>
            Backups are encrypted with your passphrase (AES-256-GCM) and contain credential records only —
            never your private signing key. If you lose this phone, create a new wallet and ask issuers to
            reissue your credentials.
          </Text>
          <View style={s.btnRow}>
            <TouchableOpacity
              style={[s.outlineBtn, { borderColor: t.primary, flex: 1 }]}
              onPress={() => {
                setShowExportBox((v) => !v)
                setShowRestoreBox(false)
              }}
              accessibilityRole="button"
            >
              <Text style={[s.outlineBtnText, { color: t.primary }]}>Export backup</Text>
            </TouchableOpacity>
            <TouchableOpacity
              style={[s.outlineBtn, { borderColor: t.border, flex: 1 }]}
              onPress={() => {
                setShowRestoreBox((v) => !v)
                setShowExportBox(false)
              }}
              accessibilityRole="button"
            >
              <Text style={[s.outlineBtnText, { color: t.text }]}>Restore backup</Text>
            </TouchableOpacity>
          </View>
          {showExportBox ? (
            <View style={{ gap: 8, marginTop: 4 }}>
              <Text style={[s.rowSub, { color: t.textMuted }]}>
                Set a passphrase ({MIN_BACKUP_PASSPHRASE_LENGTH}+ characters) to encrypt this backup before
                sharing. You will need it to restore.
              </Text>
              <TextInput
                style={[
                  s.passphraseInput,
                  { backgroundColor: t.surfaceElevated, borderColor: t.border, color: t.text },
                ]}
                value={exportPassphrase}
                onChangeText={setExportPassphrase}
                placeholder={`Passphrase (${MIN_BACKUP_PASSPHRASE_LENGTH}+ characters)`}
                placeholderTextColor={t.textMuted}
                secureTextEntry
                autoCapitalize="none"
                autoCorrect={false}
                accessibilityLabel="Backup encryption passphrase"
              />
              <TextInput
                style={[
                  s.passphraseInput,
                  { backgroundColor: t.surfaceElevated, borderColor: t.border, color: t.text },
                ]}
                value={exportPassphraseConfirm}
                onChangeText={setExportPassphraseConfirm}
                placeholder="Confirm passphrase"
                placeholderTextColor={t.textMuted}
                secureTextEntry
                autoCapitalize="none"
                autoCorrect={false}
                accessibilityLabel="Confirm backup encryption passphrase"
              />
              {exportPassphraseMismatch ? (
                <Text style={[s.inlineHint, { color: t.danger }]}>Passphrases do not match.</Text>
              ) : exportPassphrase.length > 0 && exportPassphrase.length < MIN_BACKUP_PASSPHRASE_LENGTH ? (
                <Text style={[s.inlineHint, { color: t.textMuted }]}>
                  {MIN_BACKUP_PASSPHRASE_LENGTH - exportPassphrase.length} more character
                  {MIN_BACKUP_PASSPHRASE_LENGTH - exportPassphrase.length === 1 ? '' : 's'} required.
                </Text>
              ) : null}
              <TouchableOpacity
                style={[
                  s.primaryBtn,
                  { backgroundColor: t.primary },
                  (!exportPassphraseValid || busy) && s.disabled,
                ]}
                disabled={!exportPassphraseValid || busy}
                onPress={() => void handleExportBackup()}
                accessibilityRole="button"
              >
                <Text style={[s.primaryBtnText, { color: t.onPrimary }]}>
                  {busy ? 'Encrypting…' : 'Encrypt & export'}
                </Text>
              </TouchableOpacity>
            </View>
          ) : null}
          {showRestoreBox ? (
            <View style={{ gap: 8, marginTop: 4 }}>
              {clipboardReadable ? (
                <TouchableOpacity
                  style={[s.pasteBtn, { borderColor: t.border, backgroundColor: t.surfaceElevated }]}
                  onPress={() => void handlePasteBackupFromClipboard()}
                  accessibilityRole="button"
                  accessibilityLabel="Paste backup JSON from clipboard"
                >
                  <Ionicons name="clipboard-outline" size={16} color={t.primary} />
                  <Text style={[s.pasteBtnText, { color: t.primary }]}>Paste from clipboard</Text>
                </TouchableOpacity>
              ) : null}
              <TextInput
                style={[
                  s.input,
                  { backgroundColor: t.surfaceElevated, borderColor: t.border, color: t.text },
                ]}
                value={restoreText}
                onChangeText={setRestoreText}
                placeholder="Paste encrypted or legacy backup JSON…"
                placeholderTextColor={t.textMuted}
                accessibilityLabel="Credential backup JSON"
                multiline
              />
              {detectedRestoreFormat === 'encrypted' ? (
                <>
                  <View
                    style={[s.backupStatusBanner, { backgroundColor: t.infoBg, borderColor: t.primary }]}
                  >
                    <Ionicons name="lock-closed-outline" size={16} color={t.primary} />
                    <Text style={[s.backupStatusText, { color: t.text }]}>
                      Encrypted backup detected. Enter your passphrase to decrypt and restore.
                    </Text>
                  </View>
                  <TextInput
                    style={[
                      s.passphraseInput,
                      { backgroundColor: t.surfaceElevated, borderColor: t.border, color: t.text },
                    ]}
                    value={restorePassphrase}
                    onChangeText={setRestorePassphrase}
                    placeholder="Enter backup passphrase"
                    placeholderTextColor={t.textMuted}
                    secureTextEntry
                    autoCapitalize="none"
                    autoCorrect={false}
                    accessibilityLabel="Backup decryption passphrase"
                  />
                </>
              ) : detectedRestoreFormat === 'legacy-plaintext' ? (
                <View
                  style={[s.backupStatusBanner, { backgroundColor: t.warningBg, borderColor: t.warning }]}
                  accessibilityRole="alert"
                >
                  <Ionicons name="warning-outline" size={16} color={t.warning} />
                  <Text style={[s.backupStatusText, { color: t.text }]}>
                    Legacy unencrypted backup detected. This older format is not passphrase-protected —
                    consider exporting a new encrypted backup after restoring.
                  </Text>
                </View>
              ) : null}
              <TouchableOpacity
                style={[s.primaryBtn, { backgroundColor: t.primary }, !canSubmitRestore && s.disabled]}
                disabled={!canSubmitRestore}
                onPress={() => void runRestore()}
                accessibilityRole="button"
              >
                <Text style={[s.primaryBtnText, { color: t.onPrimary }]}>
                  {busy
                    ? detectedRestoreFormat === 'encrypted'
                      ? 'Decrypting & restoring…'
                      : 'Restoring…'
                    : detectedRestoreFormat === 'encrypted'
                      ? 'Decrypt & restore'
                      : 'Verify & restore'}
                </Text>
              </TouchableOpacity>
            </View>
          ) : null}
        </View>

        <Text style={[s.sectionLabel, { color: t.textMuted }]} accessibilityRole="header">
          MY WALLET ID
        </Text>
        <View style={[s.card, { backgroundColor: t.surface, borderColor: t.border }]}>
          <Pressable
            style={s.collapseRow}
            hitSlop={6}
            onPress={() => setShowIdentityQr((v) => !v)}
            accessibilityRole="button"
            accessibilityState={{ expanded: showIdentityQr }}
          >
            <Text style={[s.rowTitle, { color: t.text }]}>Show Wallet ID QR</Text>
            <Ionicons
              name={showIdentityQr ? 'chevron-up' : 'chevron-down'}
              size={18}
              color={t.textMuted}
            />
          </Pressable>
          {showIdentityQr ? (
            <View style={{ marginTop: 6 }}>
              <HolderDidQr did={state.holder.did} />
            </View>
          ) : null}
        </View>

        <Text style={[s.sectionLabel, { color: t.textMuted }]} accessibilityRole="header">
          ADVANCED
        </Text>
        <View style={[s.card, { backgroundColor: t.surface, borderColor: t.border }]}>
          <View style={s.switchRow}>
            <View style={{ flex: 1, gap: 2 }}>
              <Text style={[s.rowTitle, { color: t.text }]}>Developer mode</Text>
              <Text style={[s.rowSub, { color: t.textMuted }]}>
                Allow local http:// testing links, host-mismatch overrides, and quick demo tools.
              </Text>
            </View>
            <Switch
              value={prefs.developerMode}
              onValueChange={toggleDeveloper}
              trackColor={{ false: t.border, true: t.primary }}
              accessibilityLabel="Toggle developer mode"
            />
          </View>
          {prefs.developerMode ? (
            <View style={{ gap: 10, marginTop: 6 }}>
              <Text style={[s.mono, { color: t.textMuted }]}>
                Backend: {demoBackendBaseUrl || 'Not configured (set EXPO_PUBLIC_DEMO_BACKEND_URL)'}
              </Text>
              <TouchableOpacity
                style={[
                  s.outlineBtn,
                  { borderColor: t.primary },
                  (busy || !demoBackendBaseUrl) && s.disabled,
                ]}
                onPress={handleDemoReceive}
                disabled={busy || !demoBackendBaseUrl}
                accessibilityRole="button"
              >
                <Text style={[s.outlineBtnText, { color: t.primary }]}>
                  {busy ? 'Requesting…' : 'Add sample demo credential'}
                </Text>
              </TouchableOpacity>
            </View>
          ) : null}
        </View>

        <TouchableOpacity
          style={[s.resetBtn, { borderColor: t.danger, backgroundColor: t.dangerBg }]}
          onPress={handleReset}
          accessibilityRole="button"
        >
          <Ionicons name="trash-outline" size={18} color={t.danger} />
          <Text style={[s.resetText, { color: t.danger }]}>Reset wallet</Text>
        </TouchableOpacity>
        </ScrollView>
      </KeyboardAvoidingView>

      <IssuerTrustSheet
        visible={pendingIssuer !== null}
        issuerDid={pendingIssuer?.did ?? ''}
        busy={busy}
        onConfirm={() => {
          if (pendingIssuer) void pendingIssuer.onApprove()
        }}
        onCancel={() => {
          if (pendingIssuer?.onCancel) {
            pendingIssuer.onCancel()
          } else {
            setPendingIssuer(null)
          }
        }}
      />
    </>
  )
}

const s = StyleSheet.create({
  flex: { flex: 1 },
  center: { alignItems: 'center', justifyContent: 'center' },
  container: { padding: 16, gap: 12, paddingBottom: 40 },
  sectionLabel: { fontSize: 11, fontWeight: '700', letterSpacing: 0.6, marginTop: 6, marginLeft: 4 },
  card: { borderRadius: 14, padding: 16, gap: 12, borderWidth: 1 },
  switchRow: { flexDirection: 'row', alignItems: 'center', gap: 12 },
  rowTitle: { fontSize: 15, fontWeight: '600' },
  rowSub: { fontSize: 13, lineHeight: 18 },
  divider: { height: 1 },
  custodyBox: { flexDirection: 'row', alignItems: 'flex-start', gap: 10 },
  emptyInline: { fontSize: 13, fontStyle: 'italic' },
  issuerRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 10,
    paddingTop: 10,
    borderTopWidth: 1,
  },
  mono: { fontFamily: monoFont, fontSize: 11 },
  tag: { paddingHorizontal: 8, paddingVertical: 4, borderRadius: 999 },
  tagText: { fontSize: 11, fontWeight: '700' },
  removeBtn: { minHeight: 44, justifyContent: 'center', paddingHorizontal: 6 },
  removeText: { fontSize: 13, fontWeight: '700' },
  btnRow: { flexDirection: 'row', gap: 10 },
  outlineBtn: {
    minHeight: 44,
    borderRadius: 999,
    borderWidth: 1.5,
    alignItems: 'center',
    justifyContent: 'center',
    paddingHorizontal: 14,
  },
  outlineBtnText: { fontSize: 14, fontWeight: '700' },
  primaryBtn: {
    minHeight: 46,
    borderRadius: 999,
    alignItems: 'center',
    justifyContent: 'center',
  },
  primaryBtnText: { fontSize: 14, fontWeight: '700' },
  pasteBtn: {
    flexDirection: 'row',
    alignItems: 'center',
    alignSelf: 'flex-start',
    gap: 6,
    paddingHorizontal: 14,
    minHeight: 44,
    borderRadius: 999,
    borderWidth: 1,
  },
  pasteBtnText: { fontSize: 14, fontWeight: '600' },
  input: {
    borderWidth: 1,
    borderRadius: 10,
    padding: 10,
    minHeight: 84,
    fontFamily: monoFont,
    fontSize: 11,
    textAlignVertical: 'top',
  },
  passphraseInput: {
    borderWidth: 1,
    borderRadius: 10,
    paddingHorizontal: 12,
    paddingVertical: 10,
    minHeight: 44,
    fontSize: 14,
  },
  inlineHint: { fontSize: 12, lineHeight: 16 },
  backupStatusBanner: {
    flexDirection: 'row',
    alignItems: 'flex-start',
    gap: 8,
    padding: 10,
    borderRadius: 10,
    borderWidth: 1,
  },
  backupStatusText: { flex: 1, fontSize: 12, lineHeight: 17 },
  collapseRow: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    minHeight: 44,
  },
  noticeBanner: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
    padding: 12,
    borderRadius: 12,
    borderWidth: 1,
  },
  noticeText: { flex: 1, fontSize: 13, lineHeight: 18 },
  resetBtn: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'center',
    gap: 8,
    minHeight: 50,
    borderRadius: 999,
    borderWidth: 1,
    marginTop: 12,
  },
  resetText: { fontSize: 15, fontWeight: '700' },
  disabled: { opacity: 0.55 },
})
