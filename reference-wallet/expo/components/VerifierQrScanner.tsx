import { useEffect, useState } from 'react'
import { ActivityIndicator, Linking, StyleSheet, Text, TouchableOpacity, View } from 'react-native'
import { Ionicons } from '@expo/vector-icons'
import {
  parsePresentationRequestQr,
  type PresentationRequestQrPayload,
} from '@/lib/presentationRequestQr'
import { parsePublicVerificationUrl } from '@/lib/publicVerificationUrl'
import { explainVerifierScanFailure } from '@/lib/qrScanFeedback'
import { useWalletTheme } from '@/lib/credentialDisplay'
import { haptics } from '@/lib/haptics'
import { QrScannerSheet } from './UnifiedScannerModal'

interface VerifierQrScannerProps {
  visible: boolean
  onClose: () => void
  onScan: (request: PresentationRequestQrPayload) => void
}

export function VerifierQrScanner({ visible, onClose, onScan }: VerifierQrScannerProps) {
  const t = useWalletTheme()
  const [pendingPublicVerifyUrl, setPendingPublicVerifyUrl] = useState<string | null>(null)

  useEffect(() => {
    if (!visible) {
      setPendingPublicVerifyUrl(null)
    }
  }, [visible])

  const handleClose = () => {
    setPendingPublicVerifyUrl(null)
    onClose()
  }

  return (
    <QrScannerSheet
      visible={visible}
      title="Scan verification QR"
      subtitle="Point at the QR shown by the organization verifying you."
      manualPlaceholder="Paste verification link or request payload"
      manualSubmitLabel="Continue"
      paused={pendingPublicVerifyUrl !== null}
      onClose={handleClose}
      confirmationBanner={
        pendingPublicVerifyUrl ? (
          <View
            style={[s.confirmSheet, { backgroundColor: t.surface, borderColor: t.border }]}
            accessibilityRole="alert"
            accessibilityLiveRegion="polite"
          >
            <View style={s.confirmHead}>
              <Ionicons name="open-outline" size={20} color={t.primary} />
              <Text style={[s.confirmTitle, { color: t.text }]}>Web verification link</Text>
            </View>
            <Text style={[s.confirmBody, { color: t.textMuted }]}>
              This link lets someone view verification details in a web browser. Open it now?
            </Text>
            <View style={s.confirmActions}>
              <TouchableOpacity
                style={[s.confirmCancelBtn, { borderColor: t.border }]}
                onPress={() => setPendingPublicVerifyUrl(null)}
                accessibilityRole="button"
                accessibilityLabel="Cancel opening web verification link"
              >
                <Text style={[s.confirmCancelText, { color: t.text }]}>Cancel</Text>
              </TouchableOpacity>
              <TouchableOpacity
                style={[s.confirmOpenBtn, { backgroundColor: t.primary }]}
                onPress={() => {
                  const target = pendingPublicVerifyUrl
                  setPendingPublicVerifyUrl(null)
                  onClose()
                  void Linking.openURL(target).catch(() => {})
                }}
                accessibilityRole="button"
                accessibilityLabel="Open verification link in web browser"
              >
                <Text style={[s.confirmOpenText, { color: t.onPrimary }]}>Open in browser</Text>
              </TouchableOpacity>
            </View>
          </View>
        ) : null
      }
      onValidateAndAccept={(raw) => {
        const publicVerifyUrl = parsePublicVerificationUrl(raw)
        if (publicVerifyUrl) {
          haptics.selection()
          setPendingPublicVerifyUrl(publicVerifyUrl)
          return { hold: true }
        }
        const request = parsePresentationRequestQr(raw)
        if (!request) return explainVerifierScanFailure(raw)
        onScan(request)
        return null
      }}
    />
  )
}

export function VerifierQrScannerButton({
  onPress,
  loading,
}: {
  onPress: () => void
  loading?: boolean
}) {
  const t = useWalletTheme()
  return (
    <TouchableOpacity
      style={[s.btn, { backgroundColor: t.primary }, loading && s.btnDisabled]}
      onPress={onPress}
      disabled={loading}
      accessibilityRole="button"
      accessibilityLabel="Scan verification QR code"
    >
      {loading ? (
        <ActivityIndicator color={t.onPrimary} />
      ) : (
        <>
          <Ionicons name="qr-code-outline" size={18} color={t.onPrimary} />
          <Text style={[s.btnText, { color: t.onPrimary }]}>Scan verification QR</Text>
        </>
      )}
    </TouchableOpacity>
  )
}

const s = StyleSheet.create({
  btn: {
    flexDirection: 'row',
    gap: 8,
    paddingVertical: 13,
    paddingHorizontal: 20,
    borderRadius: 999,
    alignItems: 'center',
    justifyContent: 'center',
    minHeight: 48,
    width: '100%',
  },
  btnDisabled: { opacity: 0.6 },
  btnText: { fontWeight: '700', fontSize: 15 },
  confirmSheet: {
    borderRadius: 14,
    padding: 14,
    gap: 8,
    borderWidth: 1,
  },
  confirmHead: { flexDirection: 'row', alignItems: 'center', gap: 8 },
  confirmTitle: { fontSize: 16, fontWeight: '700' },
  confirmBody: { fontSize: 13, lineHeight: 19 },
  confirmActions: { flexDirection: 'row', gap: 10, marginTop: 4 },
  confirmCancelBtn: {
    flex: 1,
    minHeight: 44,
    borderRadius: 999,
    borderWidth: 1.5,
    alignItems: 'center',
    justifyContent: 'center',
  },
  confirmCancelText: { fontSize: 14, fontWeight: '600' },
  confirmOpenBtn: {
    flex: 1.4,
    minHeight: 44,
    borderRadius: 999,
    alignItems: 'center',
    justifyContent: 'center',
  },
  confirmOpenText: { fontSize: 14, fontWeight: '700' },
})
