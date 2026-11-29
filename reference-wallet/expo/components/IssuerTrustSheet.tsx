import { useEffect, useState } from 'react'
import { Alert, Modal, Pressable, ScrollView, StyleSheet, Text, TouchableOpacity, View } from 'react-native'
import { SafeAreaView } from 'react-native-safe-area-context'
import { Ionicons } from '@expo/vector-icons'
import type { ClaimRow } from '@/lib/credentialClaims'
import { humanizeCredentialTitle, monoFont, useWalletTheme } from '@/lib/credentialDisplay'
import { buildIssuerTrustDisplay } from '@/lib/issuerTrust'

interface IssuerTrustSheetProps {
  visible: boolean
  issuerDid: string
  issuerName?: string
  issuerOrigin?: string
  issuerTransport?: 'https' | 'http'
  credentialTitle?: string
  claimsPreview?: ClaimRow[]
  isOneTimeOffer?: boolean
  busy?: boolean
  onConfirm: () => void
  onCancel: () => void
}

/**
 * Flow 4: Human-Readable Fail-Closed Issuer Trust Confirmation.
 *
 * Preserves the fail-closed invariant: unknown issuers are NEVER auto-trusted.
 * Displays human Issuer Name + HTTPS/HTTP transport domain + credential claims preview prominently,
 * with the DID fingerprint as a secondary security check and one-time offer cancel protection.
 */
export function IssuerTrustSheet({
  visible,
  issuerDid,
  issuerName,
  issuerOrigin,
  issuerTransport,
  credentialTitle,
  claimsPreview,
  isOneTimeOffer = false,
  busy = false,
  onConfirm,
  onCancel,
}: IssuerTrustSheetProps) {
  const t = useWalletTheme()
  const [showFullDid, setShowFullDid] = useState(false)
  const [showAllClaims, setShowAllClaims] = useState(false)

  useEffect(() => {
    if (visible) {
      setShowFullDid(false)
      setShowAllClaims(false)
    }
  }, [visible, issuerDid])

  const handleRequestCancel = () => {
    if (busy) return
    if (isOneTimeOffer) {
      Alert.alert(
        'Discard this one-time credential?',
        'You will need a new invitation if you cancel.',
        [
          { text: 'Keep reviewing', style: 'cancel' },
          { text: 'Discard', style: 'destructive', onPress: onCancel },
        ],
      )
      return
    }
    onCancel()
  }

  const displayTitle = credentialTitle ? humanizeCredentialTitle(credentialTitle) : undefined
  const totalValueClaims = (claimsPreview ?? []).filter((r) => r.value !== null).length
  const trustDisplay = buildIssuerTrustDisplay({
    issuerDid,
    issuerName,
    issuerOrigin,
    claimsPreview,
    maxClaims: showAllClaims ? Math.max(totalValueClaims, 6) : 6,
  })
  const resolvedTransport: 'https' | 'http' | null =
    issuerTransport ??
    (issuerOrigin?.trim().toLowerCase().startsWith('http://')
      ? 'http'
      : issuerOrigin?.trim().toLowerCase().startsWith('https://')
        ? 'https'
        : issuerOrigin || issuerDid.startsWith('did:web:')
          ? 'https'
          : null)
  const isUnencrypted = resolvedTransport === 'http'
  const originHostDisplay = (trustDisplay.originSubtitle ?? (issuerOrigin?.trim() || (issuerDid.startsWith('did:web:') ? trustDisplay.fingerprint : '')))
    .replace(/^https?:\/\//i, '')

  return (
    <Modal
      visible={visible}
      animationType="slide"
      presentationStyle="pageSheet"
      onRequestClose={handleRequestCancel}
    >
      <SafeAreaView style={[s.safe, { backgroundColor: t.bg }]} edges={['top', 'bottom']}>
        <ScrollView contentContainerStyle={s.container}>
          <View
            style={[s.warningBanner, { backgroundColor: t.warningBg, borderColor: t.warning }]}
            accessibilityRole="alert"
            accessibilityLiveRegion="polite"
          >
            <Ionicons name="shield-outline" size={26} color={t.warning} />
            <View style={s.bannerText}>
              <Text style={[s.bannerTitle, { color: t.warning }]} accessibilityRole="header">
                Confirm new issuer
              </Text>
              <Text style={[s.bannerBody, { color: t.text }]}>
                This wallet hasn’t trusted this organization yet. Review the details below before adding.
              </Text>
            </View>
          </View>

          {isUnencrypted ? (
            <View
              style={[s.warningBanner, { backgroundColor: t.dangerBg, borderColor: t.danger }]}
              accessibilityRole="alert"
              accessibilityLiveRegion="polite"
            >
              <Ionicons name="warning-outline" size={24} color={t.danger} />
              <View style={s.bannerText}>
                <Text style={[s.bannerTitle, { color: t.danger }]}>Unencrypted connection (HTTP)</Text>
                <Text style={[s.bannerBody, { color: t.text }]}>
                  This offer was fetched over plain HTTP instead of HTTPS. Only continue on a trusted local network.
                </Text>
              </View>
            </View>
          ) : null}

          <View style={[s.card, { backgroundColor: t.surface, borderColor: t.border }]}>
            <View style={s.row}>
              <Text style={[s.label, { color: t.textMuted }]}>ISSUER</Text>
              <Text style={[s.issuerHeading, { color: t.text }]}>{trustDisplay.heading}</Text>
              {resolvedTransport && originHostDisplay ? (
                <View style={s.originRow}>
                  <Ionicons
                    name={isUnencrypted ? 'lock-open-outline' : 'lock-closed-outline'}
                    size={14}
                    color={isUnencrypted ? t.danger : t.success}
                  />
                  <Text style={[s.originText, { color: isUnencrypted ? t.danger : t.primary }]}>
                    {resolvedTransport}://{originHostDisplay}
                    {isUnencrypted ? ' (unencrypted)' : ''}
                  </Text>
                </View>
              ) : trustDisplay.originSubtitle ? (
                <View style={s.originRow}>
                  <Ionicons name="globe-outline" size={14} color={t.primary} />
                  <Text style={[s.originText, { color: t.primary }]}>{trustDisplay.originSubtitle}</Text>
                </View>
              ) : null}
            </View>

            {displayTitle ? (
              <View style={[s.row, s.sectionDivider, { borderTopColor: t.border }]}>
                <Text style={[s.label, { color: t.textMuted }]}>CREDENTIAL</Text>
                <Text style={[s.value, { color: t.text }]}>{displayTitle}</Text>
              </View>
            ) : null}

            {trustDisplay.previewRows.length > 0 ? (
              <View style={[s.row, s.sectionDivider, { borderTopColor: t.border }]}>
                <Text style={[s.label, { color: t.textMuted }]}>DETAILS INCLUDED</Text>
                <View style={s.claimsList}>
                  {trustDisplay.previewRows.map((row) => (
                    <View key={row.key} style={s.claimItem}>
                      <Text style={[s.claimKey, { color: t.textMuted }]}>{row.label}</Text>
                      <Text style={[s.claimVal, { color: t.text }]} numberOfLines={2}>
                        {row.value}
                      </Text>
                    </View>
                  ))}
                  {totalValueClaims > 6 ? (
                    <Pressable
                      style={s.claimsToggleRow}
                      hitSlop={6}
                      onPress={() => setShowAllClaims((v) => !v)}
                      accessibilityRole="button"
                      accessibilityState={{ expanded: showAllClaims }}
                    >
                      <Text style={[s.moreClaimsText, { color: t.primary }]}>
                        {showAllClaims ? 'Show fewer' : `Show all ${totalValueClaims} details`}
                      </Text>
                      <Ionicons
                        name={showAllClaims ? 'chevron-up' : 'chevron-down'}
                        size={15}
                        color={t.primary}
                      />
                    </Pressable>
                  ) : null}
                </View>
              </View>
            ) : null}

            {trustDisplay.showFingerprintRow ? (
              <View style={[s.row, s.sectionDivider, { borderTopColor: t.border }]}>
                <Text style={[s.label, { color: t.textMuted }]}>SECURITY CHECK (DID FINGERPRINT)</Text>
                <Text style={[s.fingerprint, { color: t.textMuted }]}>{trustDisplay.fingerprint}</Text>
              </View>
            ) : null}

            <Pressable
              style={s.expandRow}
              hitSlop={6}
              onPress={() => setShowFullDid((v) => !v)}
              accessibilityRole="button"
              accessibilityState={{ expanded: showFullDid }}
            >
              <Text style={[s.expandText, { color: t.primary }]}>
                {showFullDid ? 'Hide full cryptographic ID (DID)' : 'Inspect full cryptographic ID (DID)'}
              </Text>
              <Ionicons
                name={showFullDid ? 'chevron-up' : 'chevron-down'}
                size={16}
                color={t.primary}
              />
            </Pressable>

            {showFullDid ? (
              <View style={[s.didBox, { backgroundColor: t.surfaceElevated, borderColor: t.border }]}>
                <Text style={[s.mono, { color: t.text }]} selectable>
                  {issuerDid}
                </Text>
              </View>
            ) : null}
          </View>

          <View style={[s.noteBox, { backgroundColor: t.surface, borderColor: t.border }]}>
            <Ionicons name="information-circle-outline" size={20} color={t.primary} />
            <Text style={[s.noteText, { color: t.textMuted }]}>
              Only continue if you are expecting this credential from this organization. You can remove
              trusted issuers anytime in Settings.
            </Text>
          </View>
        </ScrollView>

        <View style={[s.footer, { backgroundColor: t.surface, borderTopColor: t.border }]}>
          <TouchableOpacity
            style={[s.cancelBtn, { borderColor: t.border }]}
            onPress={handleRequestCancel}
            disabled={busy}
            accessibilityRole="button"
            accessibilityLabel="Cancel adding credential"
          >
            <Text style={[s.cancelText, { color: t.text }]} numberOfLines={2}>
              Cancel
            </Text>
          </TouchableOpacity>
          <TouchableOpacity
            style={[s.confirmBtn, { backgroundColor: t.primary }, busy && s.disabled]}
            onPress={onConfirm}
            disabled={busy}
            accessibilityRole="button"
            accessibilityLabel="Trust issuer and add credential"
          >
            <Text style={[s.confirmText, { color: t.onPrimary }]} numberOfLines={2}>
              {busy ? 'Verifying…' : 'Trust issuer & add'}
            </Text>
          </TouchableOpacity>
        </View>
      </SafeAreaView>
    </Modal>
  )
}

const s = StyleSheet.create({
  safe: { flex: 1 },
  container: { padding: 20, gap: 16 },
  warningBanner: {
    flexDirection: 'row',
    gap: 12,
    padding: 16,
    borderRadius: 14,
    borderWidth: 1,
    alignItems: 'flex-start',
  },
  bannerText: { flex: 1, gap: 4 },
  bannerTitle: { fontSize: 17, fontWeight: '700' },
  bannerBody: { fontSize: 14, lineHeight: 20 },
  card: {
    borderRadius: 14,
    padding: 16,
    gap: 12,
    borderWidth: 1,
  },
  row: { gap: 4 },
  sectionDivider: { paddingTop: 12, borderTopWidth: 1 },
  label: { fontSize: 11, fontWeight: '700', letterSpacing: 0.6 },
  issuerHeading: { fontSize: 19, fontWeight: '800' },
  originRow: { flexDirection: 'row', alignItems: 'center', gap: 6, marginTop: 2 },
  originText: { fontSize: 13, fontWeight: '600' },
  value: { fontSize: 16, fontWeight: '600' },
  claimsList: { gap: 8, marginTop: 4 },
  claimItem: { gap: 1 },
  claimKey: { fontSize: 11, fontWeight: '600', textTransform: 'uppercase', letterSpacing: 0.4 },
  claimVal: { fontSize: 14, fontWeight: '500' },
  claimsToggleRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 6,
    minHeight: 44,
    alignSelf: 'flex-start',
  },
  moreClaimsText: { fontSize: 13, fontWeight: '700' },
  fingerprint: { fontFamily: monoFont, fontSize: 14, fontWeight: '600', letterSpacing: 0.3 },
  expandRow: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    paddingVertical: 8,
    minHeight: 44,
  },
  expandText: { fontSize: 14, fontWeight: '600' },
  didBox: {
    padding: 12,
    borderRadius: 10,
    borderWidth: 1,
  },
  mono: { fontFamily: monoFont, fontSize: 11, lineHeight: 16 },
  noteBox: {
    flexDirection: 'row',
    gap: 10,
    padding: 14,
    borderRadius: 12,
    borderWidth: 1,
    alignItems: 'flex-start',
  },
  noteText: { flex: 1, fontSize: 13, lineHeight: 19 },
  footer: {
    flexDirection: 'row',
    gap: 12,
    padding: 16,
    borderTopWidth: 1,
  },
  cancelBtn: {
    flex: 1,
    minHeight: 48,
    paddingHorizontal: 10,
    paddingVertical: 10,
    borderRadius: 999,
    borderWidth: 1.5,
    alignItems: 'center',
    justifyContent: 'center',
  },
  cancelText: { fontSize: 15, fontWeight: '600', textAlign: 'center' },
  confirmBtn: {
    flex: 1.4,
    minHeight: 48,
    paddingHorizontal: 12,
    paddingVertical: 10,
    borderRadius: 999,
    alignItems: 'center',
    justifyContent: 'center',
  },
  confirmText: { fontSize: 15, fontWeight: '700', textAlign: 'center' },
  disabled: { opacity: 0.6 },
})
