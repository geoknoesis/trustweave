import { useEffect, useRef, useState } from 'react'
import { Image, Modal, Pressable, ScrollView, StyleSheet, Text, TouchableOpacity, View } from 'react-native'
import { SafeAreaView } from 'react-native-safe-area-context'
import { Ionicons } from '@expo/vector-icons'
import { copyText } from '@/lib/clipboard'
import { haptics } from '@/lib/haptics'
import type { StoredCredential } from '@/lib/storage'
import {
  credentialSummary,
  extractCredentialExpiryEpoch,
  extractCredentialIssuedEpoch,
  formatDateFromEpoch,
  formatReceivedDate,
  humanClaimName,
  monoFont,
  useWalletTheme,
  type TrustBadgeTone,
  type WalletTheme,
} from '@/lib/credentialDisplay'
import { extractClaimsForDisplay } from '@/lib/credentialClaims'
import { extractPortrait } from '@/lib/credentialImage'

interface Props {
  cred: StoredCredential | null
  visible: boolean
  onClose: () => void
  onDelete: () => void
  onShare?: (cred: StoredCredential) => void
}

function badgeColors(tone: TrustBadgeTone, t: WalletTheme): { bg: string; fg: string } {
  switch (tone) {
    case 'success':
      return { bg: t.successBg, fg: t.success }
    case 'info':
      return { bg: t.infoBg, fg: t.info }
    case 'warning':
      return { bg: t.warningBg, fg: t.warning }
    case 'danger':
      return { bg: t.dangerBg, fg: t.danger }
    default:
      return { bg: t.surfaceElevated, fg: t.textMuted }
  }
}

export function CredentialDetailModal({ cred, visible, onClose, onDelete, onShare }: Props) {
  const t = useWalletTheme()
  const [showTech, setShowTech] = useState(false)
  const [copiedField, setCopiedField] = useState<'issuer' | 'holder' | null>(null)
  const copiedTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null)

  // Always reset expanded technical details when opening or switching credentials.
  useEffect(() => {
    if (visible) {
      setShowTech(false)
      setCopiedField(null)
    }
    return () => {
      if (copiedTimerRef.current) {
        clearTimeout(copiedTimerRef.current)
        copiedTimerRef.current = null
      }
    }
  }, [visible, cred?.id])

  if (!cred) return null
  const summary = credentialSummary(cred)
  const isExpired = summary.badge.label === 'Expired'
  const portrait = extractPortrait(cred)
  const claims = extractClaimsForDisplay(cred)
  const pill = badgeColors(summary.badge.tone, t)
  const issuedEpoch = extractCredentialIssuedEpoch(cred)
  const expiryEpoch = extractCredentialExpiryEpoch(cred)

  const handleCopyDid = async (field: 'issuer' | 'holder', value: string, label: string) => {
    try {
      const outcome = await copyText(value, label)
      haptics.selection()
      if (outcome === 'copied') {
        setCopiedField(field)
        if (copiedTimerRef.current) clearTimeout(copiedTimerRef.current)
        copiedTimerRef.current = setTimeout(() => {
          copiedTimerRef.current = null
          setCopiedField(null)
        }, 2000)
      }
    } catch {
      // ignore user share dismiss
    }
  }

  return (
    <Modal visible={visible} animationType="slide" presentationStyle="pageSheet" onRequestClose={onClose}>
      <SafeAreaView style={[styles.safe, { backgroundColor: t.bg }]} edges={['top', 'bottom']}>
        <View style={[styles.header, { backgroundColor: t.surface, borderBottomColor: t.border }]}>
          <Pressable
            onPress={onClose}
            hitSlop={12}
            style={styles.headerAction}
            accessibilityRole="button"
            accessibilityLabel="Close credential details"
          >
            <Text style={[styles.close, { color: t.primary }]}>Close</Text>
          </Pressable>
          <Text style={[styles.headerTitle, { color: t.text }]} accessibilityRole="header">
            Credential
          </Text>
          <View style={styles.headerAction} />
        </View>

        <ScrollView contentContainerStyle={[styles.content, { backgroundColor: t.bg }]}>
          <View
            style={[
              styles.hero,
              {
                backgroundColor: t.surface,
                borderLeftColor: summary.accent,
                borderColor: t.border,
              },
              t.shadow,
            ]}
          >
            <View style={styles.heroRow}>
              {portrait ? (
                <Image
                  source={{ uri: portrait }}
                  style={[styles.portrait, { backgroundColor: t.bg, borderColor: t.border }]}
                  resizeMode="cover"
                  accessibilityLabel="Cardholder portrait"
                />
              ) : (
                <View style={[styles.heroIconBox, { backgroundColor: `${summary.accent}18` }]}>
                  <Ionicons name={summary.icon} size={32} color={summary.accent} />
                </View>
              )}
              <View style={styles.heroText}>
                <Text style={[styles.heroTitle, { color: t.text }]} accessibilityRole="header">
                  {summary.title}
                </Text>
                {summary.subtitle ? (
                  <Text style={[styles.heroSubtitle, { color: t.textMuted }]}>{summary.subtitle}</Text>
                ) : null}
                <View style={styles.badgeRow}>
                  <View style={[styles.badge, { backgroundColor: pill.bg }]}>
                    <Ionicons name={summary.badge.icon} size={12} color={pill.fg} />
                    <Text style={[styles.badgeText, { color: pill.fg }]}>{summary.badge.label}</Text>
                  </View>
                  <Text style={[styles.added, { color: t.textMuted }]}>
                    Added {formatReceivedDate(cred.receivedAt)}
                  </Text>
                </View>
              </View>
            </View>
          </View>

          {isExpired ? (
            <View
              style={[styles.expiredBanner, { backgroundColor: t.dangerBg, borderColor: t.danger }]}
              accessibilityRole="alert"
              accessibilityLiveRegion="polite"
            >
              <Ionicons name="alert-circle-outline" size={20} color={t.danger} />
              <View style={{ flex: 1, gap: 2 }}>
                <Text style={[styles.expiredTitle, { color: t.danger }]}>Credential expired</Text>
                <Text style={[styles.expiredBody, { color: t.text }]}>
                  This credential has passed its expiration date. Verifiers will likely reject it until the issuer reissues a fresh copy.
                </Text>
              </View>
            </View>
          ) : null}

          {onShare ? (
            <TouchableOpacity
              style={
                isExpired
                  ? [styles.shareBtnDemoted, { borderColor: t.border, backgroundColor: t.surface }]
                  : [styles.shareBtn, { backgroundColor: t.primary }]
              }
              onPress={() => onShare(cred)}
              accessibilityRole="button"
              accessibilityLabel={
                isExpired ? `Share expired ${summary.title} anyway` : `Share ${summary.title}`
              }
            >
              <Ionicons
                name="qr-code-outline"
                size={18}
                color={isExpired ? t.textMuted : t.onPrimary}
              />
              <Text style={[styles.shareBtnText, { color: isExpired ? t.textMuted : t.onPrimary }]}>
                {isExpired ? 'Share anyway (expired)' : 'Share this credential'}
              </Text>
            </TouchableOpacity>
          ) : null}

          <View style={[styles.section, { backgroundColor: t.surface, borderColor: t.border }]}>
            <Text style={[styles.sectionLabel, { color: t.textMuted }]}>Issued by</Text>
            <Text style={[styles.sectionValue, { color: t.text }]}>{summary.issuer}</Text>
            {issuedEpoch !== null || expiryEpoch !== null ? (
              <View style={[styles.datesGrid, { borderTopColor: t.border }]}>
                {issuedEpoch !== null ? (
                  <View style={styles.dateItem}>
                    <Text style={[styles.fieldName, { color: t.textMuted }]}>Issued</Text>
                    <Text style={[styles.dateValue, { color: t.text }]}>
                      {formatDateFromEpoch(issuedEpoch)}
                    </Text>
                  </View>
                ) : null}
                {expiryEpoch !== null ? (
                  <View style={styles.dateItem}>
                    <Text style={[styles.fieldName, { color: t.textMuted }]}>Expires</Text>
                    <Text
                      style={[
                        styles.dateValue,
                        { color: isExpired ? t.danger : t.text },
                      ]}
                    >
                      {formatDateFromEpoch(expiryEpoch)}
                    </Text>
                  </View>
                ) : null}
              </View>
            ) : null}
            <View style={[styles.statusNoteRow, { borderTopColor: t.border }]}>
              <Ionicons name="information-circle-outline" size={15} color={t.textMuted} />
              <Text style={[styles.statusNoteText, { color: t.textMuted }]}>
                Local status reflects expiration dates and your trusted issuer settings, not live revocation.
              </Text>
            </View>
          </View>

          {claims.length > 0 ? (
            <View style={[styles.section, { backgroundColor: t.surface, borderColor: t.border }]}>
              <Text style={[styles.sectionLabel, { color: t.textMuted }]}>Details</Text>
              {claims.map((r) => (
                <View
                  key={r.key}
                  style={[
                    styles.fieldRow,
                    r.depth > 0
                      ? { marginLeft: r.depth * 12, borderLeftWidth: 2, borderLeftColor: t.border, paddingLeft: 8 }
                      : null,
                  ]}
                >
                  <View style={styles.fieldHead}>
                    <Text style={[styles.fieldName, { color: t.textMuted }]}>{r.label}</Text>
                    {r.shareable ? (
                      <View style={[styles.fieldTagWrap, { backgroundColor: t.infoBg }]}>
                        <Text style={[styles.fieldTag, { color: t.info }]}>Selectable</Text>
                      </View>
                    ) : null}
                  </View>
                  {r.value !== null ? (
                    <Text style={[styles.fieldValue, { color: t.text }]} selectable>
                      {r.value}
                    </Text>
                  ) : null}
                </View>
              ))}
            </View>
          ) : cred.selectivelyDisclosable.length > 0 ? (
            <View style={[styles.section, { backgroundColor: t.surface, borderColor: t.border }]}>
              <Text style={[styles.sectionLabel, { color: t.textMuted }]}>
                Information you can choose to share
              </Text>
              {cred.selectivelyDisclosable.map((name) => (
                <View key={name} style={styles.claimRow}>
                  <Ionicons name="checkmark-circle-outline" size={16} color={t.primary} />
                  <Text style={[styles.claimName, { color: t.text }]}>{humanClaimName(name)}</Text>
                </View>
              ))}
            </View>
          ) : null}

          <View style={[styles.section, { backgroundColor: t.surface, borderColor: t.border }]}>
            <Pressable
              style={styles.techToggle}
              hitSlop={6}
              onPress={() => setShowTech((v) => !v)}
              accessibilityRole="button"
              accessibilityState={{ expanded: showTech }}
            >
              <Text style={[styles.sectionLabel, { color: t.textMuted }]}>Technical details</Text>
              <Ionicons
                name={showTech ? 'chevron-up' : 'chevron-down'}
                size={16}
                color={t.textMuted}
              />
            </Pressable>
            {showTech ? (
              <View style={styles.techBody}>
                <Text style={[styles.techKey, { color: t.textMuted }]}>Format</Text>
                <Text style={[styles.mono, { color: t.text }]}>{cred.format}</Text>
                {cred.signatureVerified === false || (cred.format === 'vc-ld' && cred.signatureVerified !== true) ? (
                  <>
                    <Text style={[styles.techKey, { color: t.textMuted }]}>Local signature check</Text>
                    <Text style={[styles.mono, { color: t.warning }]}>
                      Not verified locally (JSON-LD profile; issuer trust, holder binding, and validity dates checked)
                    </Text>
                  </>
                ) : cred.format === 'vc-ld' && cred.signatureVerified === true ? (
                  <>
                    <Text style={[styles.techKey, { color: t.textMuted }]}>Local signature check</Text>
                    <Text style={[styles.mono, { color: t.success }]}>
                      Verified locally (eddsa-jcs-2022 Data Integrity proof)
                    </Text>
                  </>
                ) : null}
                <View style={styles.techDidHeader}>
                  <Text style={[styles.techKey, { color: t.textMuted }]}>Issuer identifier</Text>
                  <Pressable
                    style={styles.copyDidBtn}
                    hitSlop={6}
                    onPress={() => void handleCopyDid('issuer', cred.issuerDid, 'Issuer identifier')}
                    accessibilityRole="button"
                    accessibilityLabel="Copy issuer identifier"
                  >
                    <Ionicons
                      name={copiedField === 'issuer' ? 'checkmark-outline' : 'copy-outline'}
                      size={14}
                      color={t.primary}
                    />
                    <Text style={[styles.copyDidText, { color: t.primary }]}>
                      {copiedField === 'issuer' ? 'Copied' : 'Copy'}
                    </Text>
                  </Pressable>
                </View>
                <Text style={[styles.mono, { color: t.text }]} selectable>
                  {cred.issuerDid}
                </Text>
                <View style={styles.techDidHeader}>
                  <Text style={[styles.techKey, { color: t.textMuted }]}>Holder identifier</Text>
                  <Pressable
                    style={styles.copyDidBtn}
                    hitSlop={6}
                    onPress={() => void handleCopyDid('holder', cred.subjectDid, 'Holder identifier')}
                    accessibilityRole="button"
                    accessibilityLabel="Copy holder identifier"
                  >
                    <Ionicons
                      name={copiedField === 'holder' ? 'checkmark-outline' : 'copy-outline'}
                      size={14}
                      color={t.primary}
                    />
                    <Text style={[styles.copyDidText, { color: t.primary }]}>
                      {copiedField === 'holder' ? 'Copied' : 'Copy'}
                    </Text>
                  </Pressable>
                </View>
                <Text style={[styles.mono, { color: t.text }]} selectable>
                  {cred.subjectDid}
                </Text>
              </View>
            ) : null}
          </View>

          <TouchableOpacity
            style={styles.deleteBtn}
            onPress={onDelete}
            accessibilityRole="button"
            accessibilityLabel={`Remove ${summary.title} from wallet`}
          >
            <Ionicons name="trash-outline" size={16} color={t.danger} />
            <Text style={[styles.deleteText, { color: t.danger }]}>Remove from wallet</Text>
          </TouchableOpacity>
        </ScrollView>
      </SafeAreaView>
    </Modal>
  )
}

const styles = StyleSheet.create({
  safe: { flex: 1 },
  header: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    paddingHorizontal: 16,
    paddingVertical: 14,
    borderBottomWidth: 1,
    minHeight: 52,
  },
  headerAction: { minWidth: 56, minHeight: 44, justifyContent: 'center' },
  close: { fontSize: 16, fontWeight: '600' },
  headerTitle: { fontSize: 17, fontWeight: '700' },
  content: { padding: 16, gap: 14, paddingBottom: 32 },
  hero: {
    borderRadius: 14,
    padding: 16,
    borderWidth: 1,
    borderLeftWidth: 5,
  },
  heroRow: { flexDirection: 'row', alignItems: 'center', gap: 14 },
  heroIconBox: {
    width: 60,
    height: 60,
    borderRadius: 14,
    alignItems: 'center',
    justifyContent: 'center',
  },
  heroText: { flex: 1, gap: 4 },
  portrait: {
    width: 68,
    height: 86,
    borderRadius: 10,
    borderWidth: 1,
  },
  heroTitle: { fontSize: 20, fontWeight: '700' },
  heroSubtitle: { fontSize: 15 },
  badgeRow: { flexDirection: 'row', alignItems: 'center', flexWrap: 'wrap', gap: 8, marginTop: 6 },
  badge: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 4,
    paddingHorizontal: 10,
    paddingVertical: 4,
    borderRadius: 999,
  },
  badgeText: { fontSize: 11, fontWeight: '700' },
  added: { fontSize: 12 },
  shareBtn: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'center',
    gap: 8,
    paddingVertical: 14,
    borderRadius: 999,
    minHeight: 48,
  },
  shareBtnDemoted: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'center',
    gap: 8,
    paddingVertical: 14,
    borderRadius: 999,
    borderWidth: 1.5,
    minHeight: 48,
  },
  shareBtnText: { fontSize: 15, fontWeight: '700' },
  expiredBanner: {
    flexDirection: 'row',
    alignItems: 'flex-start',
    gap: 10,
    padding: 14,
    borderRadius: 12,
    borderWidth: 1,
  },
  expiredTitle: { fontSize: 14, fontWeight: '700' },
  expiredBody: { fontSize: 13, lineHeight: 18 },
  statusNoteRow: {
    flexDirection: 'row',
    alignItems: 'flex-start',
    gap: 6,
    paddingTop: 10,
    marginTop: 2,
    borderTopWidth: 1,
  },
  statusNoteText: { flex: 1, fontSize: 12, lineHeight: 17 },
  section: {
    borderRadius: 14,
    padding: 16,
    gap: 10,
    borderWidth: 1,
  },
  sectionLabel: {
    fontSize: 11,
    fontWeight: '700',
    textTransform: 'uppercase',
    letterSpacing: 0.6,
  },
  sectionValue: { fontSize: 15, fontWeight: '500' },
  datesGrid: {
    flexDirection: 'row',
    flexWrap: 'wrap',
    gap: 16,
    paddingTop: 10,
    marginTop: 2,
    borderTopWidth: 1,
  },
  dateItem: { minWidth: 110, gap: 2 },
  dateValue: { fontSize: 14, fontWeight: '600' },
  claimRow: { flexDirection: 'row', alignItems: 'center', gap: 8 },
  claimName: { fontSize: 15 },
  fieldRow: { gap: 2, paddingVertical: 2 },
  fieldHead: { flexDirection: 'row', alignItems: 'center', gap: 8 },
  fieldName: { fontSize: 11, fontWeight: '600', textTransform: 'uppercase', letterSpacing: 0.4 },
  fieldTagWrap: { paddingHorizontal: 7, paddingVertical: 2, borderRadius: 999 },
  fieldTag: { fontSize: 10, fontWeight: '700' },
  fieldValue: { fontSize: 15, fontWeight: '500' },
  techToggle: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    minHeight: 44,
  },
  techBody: { gap: 4, marginTop: 4 },
  techKey: { fontSize: 11, fontWeight: '600', marginTop: 4 },
  techDidHeader: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    marginTop: 4,
  },
  copyDidBtn: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 4,
    minHeight: 44,
    paddingHorizontal: 6,
  },
  copyDidText: { fontSize: 12, fontWeight: '700' },
  mono: { fontFamily: monoFont, fontSize: 11 },
  deleteBtn: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'center',
    gap: 6,
    alignSelf: 'center',
    paddingVertical: 12,
    paddingHorizontal: 20,
    minHeight: 48,
    marginTop: 4,
  },
  deleteText: { fontSize: 15, fontWeight: '600' },
})
