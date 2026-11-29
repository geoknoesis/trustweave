import { useCallback, useEffect, useMemo, useState } from 'react'
import {
  ActivityIndicator,
  Alert,
  Pressable,
  RefreshControl,
  ScrollView,
  StyleSheet,
  Text,
  TextInput,
  TouchableOpacity,
  View,
} from 'react-native'
import { useFocusEffect, useRouter } from 'expo-router'
import { Ionicons } from '@expo/vector-icons'
import { CredentialDetailModal } from '@/components/CredentialDetailModal'
import { CredentialLibraryCard } from '@/components/CredentialLibraryCard'
import { OnboardingOverlay } from '@/components/OnboardingOverlay'
import { haptics } from '@/lib/haptics'
import {
  bootstrap,
  deleteCredential,
  getPreferences,
  list,
  updatePreferences,
  type StoredCredential,
  type WalletPreferences,
  type WalletState,
} from '@/lib/wallet'
import {
  credentialTrustBadge,
  formatIssuerLabel,
  humanizeCredentialTitle,
  monoFont,
  useWalletTheme,
} from '@/lib/credentialDisplay'
import { notifyOnboardingComplete, setPendingCredentialIdToShare } from '@/lib/pendingScanStore'
import { mapUserFriendlyError, type FriendlyError } from '@/lib/userFriendlyErrors'

export default function HomeScreen() {
  const t = useWalletTheme()
  const router = useRouter()
  const [state, setState] = useState<WalletState | null>(null)
  const [prefs, setPrefs] = useState<WalletPreferences | null>(null)
  const [error, setError] = useState<FriendlyError | null>(null)
  const [showErrorTech, setShowErrorTech] = useState(false)
  const [detailCred, setDetailCred] = useState<StoredCredential | null>(null)
  const [query, setQuery] = useState('')
  const [refreshing, setRefreshing] = useState(false)

  const refresh = useCallback(async () => {
    try {
      const [s, p] = await Promise.all([bootstrap(), getPreferences()])
      setState(s)
      setPrefs(p)
      setError(null)
      setShowErrorTech(false)
    } catch (e) {
      setError(mapUserFriendlyError(e, 'Could not open wallet'))
    }
  }, [])

  const onPullRefresh = useCallback(async () => {
    setRefreshing(true)
    try {
      await refresh()
    } finally {
      setRefreshing(false)
    }
  }, [refresh])

  useEffect(() => {
    refresh()
  }, [refresh])

  useFocusEffect(
    useCallback(() => {
      Promise.all([list(), getPreferences()])
        .then(([creds, p]) => {
          setPrefs(p)
          setState((prev) => (prev ? { ...prev, credentials: creds } : prev))
        })
        .catch((e) => setError(mapUserFriendlyError(e, 'Could not open wallet')))
    }, []),
  )

  const handleOnboardingComplete = async (biometricLockEnabled: boolean) => {
    const updated = await updatePreferences({
      onboardingComplete: true,
      biometricLockEnabled,
    })
    haptics.success()
    setPrefs(updated)
    notifyOnboardingComplete()
  }

  const onDelete = (cred: StoredCredential) =>
    Alert.alert(
      `Remove "${cred.preview.title}"?`,
      'This removes the credential from this device. You will need the issuer to reissue it if you want it back.',
      [
        { text: 'Cancel', style: 'cancel' },
        {
          text: 'Remove',
          style: 'destructive',
          onPress: async () => {
            await deleteCredential(cred.id)
            haptics.warning()
            setDetailCred(null)
            refresh()
          },
        },
      ],
    )

  const handleShareFromDetail = (cred: StoredCredential) => {
    setDetailCred(null)
    setPendingCredentialIdToShare(cred.id)
    router.push('/present')
  }

  const credentials = useMemo(() => {
    const raw = state?.credentials ?? []
    return [...raw].sort((a, b) => {
      const ta = Date.parse(a.receivedAt)
      const tb = Date.parse(b.receivedAt)
      if (Number.isFinite(ta) && Number.isFinite(tb) && ta !== tb) return tb - ta
      return 0
    })
  }, [state?.credentials])

  const filtered = useMemo(() => {
    const q = query.trim().toLowerCase()
    if (!q) return credentials
    return credentials.filter(
      (c) =>
        c.preview.title.toLowerCase().includes(q) ||
        humanizeCredentialTitle(c.preview.title).toLowerCase().includes(q) ||
        (c.preview.subtitle ?? '').toLowerCase().includes(q) ||
        (c.issuerName ?? '').toLowerCase().includes(q) ||
        formatIssuerLabel(c.issuerDid, c.issuerName).toLowerCase().includes(q) ||
        c.type.some((ty) => ty.toLowerCase().includes(q)),
    )
  }, [credentials, query])

  const attentionStats = useMemo(() => {
    let expired = 0
    let expiring = 0
    for (const c of credentials) {
      const b = credentialTrustBadge(c)
      if (b.label === 'Expired') expired += 1
      else if (b.label === 'Expiring soon') expiring += 1
    }
    return { expired, expiring }
  }, [credentials])

  if (error) {
    return (
      <View style={[s.center, s.flex, { backgroundColor: t.bg }]}>
        <Ionicons name="alert-circle-outline" size={44} color={t.danger} />
        <Text style={[s.errorTitle, { color: t.danger }]}>{error.title}</Text>
        <Text style={[s.errorBody, { color: t.text }]}>{error.message}</Text>
        <Text style={[s.errorBody, { color: t.textMuted }]}>{error.nextStep}</Text>
        {error.technicalDetail ? (
          <View style={s.techWrap}>
            <Pressable
              style={s.techBtn}
              hitSlop={6}
              onPress={() => setShowErrorTech((v) => !v)}
              accessibilityRole="button"
              accessibilityState={{ expanded: showErrorTech }}
            >
              <Text style={[s.techBtnText, { color: t.primary }]}>
                {showErrorTech ? 'Hide technical details' : 'Show technical details'}
              </Text>
              <Ionicons
                name={showErrorTech ? 'chevron-up' : 'chevron-down'}
                size={16}
                color={t.primary}
              />
            </Pressable>
            {showErrorTech ? (
              <Text style={[s.techMono, { color: t.textMuted, backgroundColor: t.surface, borderColor: t.border }]} selectable>
                {error.technicalDetail}
              </Text>
            ) : null}
          </View>
        ) : null}
        <View style={s.errorActions}>
          <TouchableOpacity
            style={[s.primaryBtn, { backgroundColor: t.primary, width: '100%' }]}
            onPress={() => void refresh()}
            accessibilityRole="button"
          >
            <Text style={[s.primaryBtnText, { color: t.onPrimary }]}>Try again</Text>
          </TouchableOpacity>
          <TouchableOpacity
            style={[s.outlineBtn, { borderColor: t.border, width: '100%' }]}
            onPress={() => router.push('/settings')}
            accessibilityRole="button"
          >
            <Text style={[s.outlineBtnText, { color: t.text }]}>Open Settings</Text>
          </TouchableOpacity>
        </View>
      </View>
    )
  }

  if (!state || !prefs) {
    return (
      <View style={[s.center, s.flex, { backgroundColor: t.bg }]}>
        <ActivityIndicator color={t.primary} size="large" />
        <Text style={[s.muted, { color: t.textMuted }]}>Opening your wallet…</Text>
      </View>
    )
  }

  const count = credentials.length

  return (
    <>
      <OnboardingOverlay visible={!prefs.onboardingComplete} onComplete={handleOnboardingComplete} />

      <View style={[s.flex, { backgroundColor: t.bg }]}>
        <ScrollView
          style={s.flex}
          contentContainerStyle={s.container}
          keyboardDismissMode="on-drag"
          keyboardShouldPersistTaps="handled"
          refreshControl={
            <RefreshControl
              refreshing={refreshing}
              onRefresh={onPullRefresh}
              tintColor={t.primary}
              colors={[t.primary]}
            />
          }
        >
          <View style={s.hero}>
            <Text style={[s.heroTitle, { color: t.text }]} accessibilityRole="header">
              My credentials
            </Text>
            <Text style={[s.heroSub, { color: t.textMuted }]}>
              {count === 0
                ? 'Private IDs, diplomas, and passes on this device.'
                : `${count} credential${count === 1 ? '' : 's'} ready to present.`}
            </Text>
          </View>

          {attentionStats.expired > 0 || attentionStats.expiring > 0 ? (
            <View
              style={[
                s.attentionBanner,
                {
                  backgroundColor: attentionStats.expired > 0 ? t.dangerBg : t.warningBg,
                  borderColor: attentionStats.expired > 0 ? t.danger : t.warning,
                },
              ]}
              accessibilityRole="alert"
              accessibilityLiveRegion="polite"
            >
              <Ionicons
                name={attentionStats.expired > 0 ? 'alert-circle-outline' : 'time-outline'}
                size={20}
                color={attentionStats.expired > 0 ? t.danger : t.warning}
              />
              <Text
                style={[
                  s.attentionText,
                  { color: attentionStats.expired > 0 ? t.danger : t.warning },
                ]}
              >
                {attentionStats.expired > 0
                  ? `${attentionStats.expired} credential${attentionStats.expired === 1 ? ' has' : 's have'} expired. Contact the issuer for a renewal.`
                  : `${attentionStats.expiring} credential${attentionStats.expiring === 1 ? ' is' : 's are'} expiring soon.`}
              </Text>
            </View>
          ) : null}

          {count >= 4 ? (
            <View style={[s.searchWrap, { backgroundColor: t.surface, borderColor: t.border }]}>
              <Ionicons name="search-outline" size={18} color={t.textMuted} />
              <TextInput
                style={[s.searchInput, { color: t.text }]}
                value={query}
                onChangeText={setQuery}
                placeholder="Search credentials…"
                placeholderTextColor={t.textMuted}
                accessibilityLabel="Search credentials"
              />
              {query.length > 0 ? (
                <Pressable
                  style={s.searchClearBtn}
                  hitSlop={6}
                  onPress={() => setQuery('')}
                  accessibilityRole="button"
                  accessibilityLabel="Clear search"
                >
                  <Ionicons name="close-circle" size={18} color={t.textMuted} />
                </Pressable>
              ) : null}
            </View>
          ) : null}

          {count === 0 ? (
            <View style={[s.emptyPanel, { backgroundColor: t.surface, borderColor: t.border }, t.shadow]}>
              <View style={[s.emptyIconWrap, { backgroundColor: t.infoBg }]}>
                <Ionicons name="wallet-outline" size={36} color={t.primary} />
              </View>
              <Text style={[s.emptyTitle, { color: t.text }]}>Your wallet is ready</Text>
              <Text style={[s.muted, { color: t.textMuted }]}>
                Keep your verified IDs, diplomas, and passes in one private place. Scan a QR code to add your
                first card.
              </Text>
              <TouchableOpacity
                style={[s.primaryBtn, { backgroundColor: t.primary, width: '100%' }]}
                onPress={() => router.navigate('/scan')}
                accessibilityRole="button"
                accessibilityLabel="Scan QR code or tap NFC"
              >
                <Ionicons name="qr-code-outline" size={18} color={t.onPrimary} />
                <Text style={[s.primaryBtnText, { color: t.onPrimary }]}>Scan QR or tap NFC</Text>
              </TouchableOpacity>
            </View>
          ) : filtered.length === 0 ? (
            <View style={[s.emptyPanel, { backgroundColor: t.surface, borderColor: t.border }]}>
              <Text style={[s.emptyTitle, { color: t.text }]}>No matching credentials</Text>
              <Text style={[s.muted, { color: t.textMuted }]}>
                Try a different search term or clear the filter.
              </Text>
              <TouchableOpacity
                style={[s.outlineBtn, { borderColor: t.primary, paddingHorizontal: 22 }]}
                onPress={() => setQuery('')}
                accessibilityRole="button"
              >
                <Text style={[s.outlineBtnText, { color: t.primary }]}>Clear search</Text>
              </TouchableOpacity>
            </View>
          ) : (
            filtered.map((c) => (
              <CredentialLibraryCard key={c.id} cred={c} onPress={() => setDetailCred(c)} />
            ))
          )}
        </ScrollView>
      </View>

      <CredentialDetailModal
        cred={detailCred}
        visible={detailCred !== null}
        onClose={() => setDetailCred(null)}
        onDelete={() => detailCred && onDelete(detailCred)}
        onShare={handleShareFromDetail}
      />
    </>
  )
}

const s = StyleSheet.create({
  flex: { flex: 1 },
  container: { padding: 16, paddingBottom: 32 },
  center: { flex: 1, alignItems: 'center', justifyContent: 'center', padding: 24, gap: 10 },
  hero: { marginBottom: 16, paddingTop: 4 },
  heroTitle: { fontSize: 28, fontWeight: '800', letterSpacing: -0.3 },
  heroSub: { fontSize: 14, marginTop: 4 },
  searchWrap: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
    paddingLeft: 14,
    paddingRight: 6,
    minHeight: 46,
    borderRadius: 12,
    borderWidth: 1,
    marginBottom: 14,
  },
  searchInput: { flex: 1, fontSize: 15, paddingVertical: 8 },
  searchClearBtn: {
    width: 40,
    height: 40,
    alignItems: 'center',
    justifyContent: 'center',
  },
  emptyPanel: {
    borderRadius: 16,
    padding: 28,
    alignItems: 'center',
    gap: 12,
    borderWidth: 1,
  },
  emptyIconWrap: {
    width: 72,
    height: 72,
    borderRadius: 36,
    alignItems: 'center',
    justifyContent: 'center',
  },
  emptyTitle: { fontSize: 19, fontWeight: '700' },
  muted: { fontSize: 14, textAlign: 'center', lineHeight: 20 },
  primaryBtn: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'center',
    gap: 8,
    paddingHorizontal: 22,
    minHeight: 50,
    borderRadius: 999,
    marginTop: 6,
  },
  primaryBtnText: { fontWeight: '700', fontSize: 15 },
  outlineBtn: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'center',
    minHeight: 48,
    borderRadius: 999,
    borderWidth: 1.5,
  },
  outlineBtnText: { fontWeight: '700', fontSize: 15 },
  errorTitle: { fontWeight: '700', fontSize: 18, textAlign: 'center' },
  errorBody: { textAlign: 'center', lineHeight: 20, fontSize: 14 },
  errorActions: { width: '100%', gap: 10, marginTop: 10 },
  techWrap: { width: '100%', alignItems: 'center', gap: 6 },
  techBtn: { flexDirection: 'row', alignItems: 'center', gap: 4, minHeight: 44, paddingHorizontal: 8 },
  techBtnText: { fontSize: 13, fontWeight: '600' },
  techMono: {
    width: '100%',
    fontFamily: monoFont,
    fontSize: 11,
    padding: 10,
    borderRadius: 10,
    borderWidth: 1,
  },
  attentionBanner: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 10,
    padding: 12,
    borderRadius: 12,
    borderWidth: 1,
    marginBottom: 14,
  },
  attentionText: { flex: 1, fontSize: 13, fontWeight: '600', lineHeight: 18 },
})
