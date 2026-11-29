import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { ActivityIndicator, Pressable, ScrollView, StyleSheet, Text, TouchableOpacity, View } from 'react-native'
import { useSafeAreaInsets } from 'react-native-safe-area-context'
import { useFocusEffect, useRouter } from 'expo-router'
import { Ionicons } from '@expo/vector-icons'
import { IssuerTrustSheet } from '@/components/IssuerTrustSheet'
import { OfferQrScanner, OfferQrScannerButton } from '@/components/OfferQrScanner'
import {
  bootstrap,
  getPreferences,
  signOid4VciProofJwt,
  storeFromClaim,
  UntrustedIssuerError,
  type StoredCredential,
  type WalletState,
} from '@/lib/wallet'
import {
  isOneTimeCredentialOffer,
  offerTargetUrl,
  parseIncomingCredentialQr,
  type WalletClaimResponse,
} from '@/lib/credentialOfferIngress'
import { extractClaimsForDisplay, type ClaimRow } from '@/lib/credentialClaims'
import { claimCredentialOffer, fetchBackendIssuers } from '@/lib/demoBackend'
import { isUserAbortError } from '@/lib/fetchWithTimeout'
import { haptics } from '@/lib/haptics'
import { isCredentialBoundToHolder } from '@/lib/holderBinding'
import { credentialSummary, monoFont, useWalletTheme } from '@/lib/credentialDisplay'
import { consumePendingOfferRaw, setPendingCredentialIdToShare } from '@/lib/pendingScanStore'
import { mapUserFriendlyError, type FriendlyError } from '@/lib/userFriendlyErrors'

type Status =
  | { kind: 'idle' }
  | { kind: 'requesting' }
  | {
      kind: 'confirmIssuer'
      issuerDid: string
      issuerName?: string
      issuerOrigin?: string
      issuerTransport?: 'https' | 'http'
      credentialTitle?: string
      claimsPreview: ClaimRow[]
      isOneTimeOffer: boolean
      claim: WalletClaimResponse
      backendIssuers: string[]
      holderDid: string
    }
  | { kind: 'success'; credential: StoredCredential; replaced: boolean }
  | { kind: 'error'; error: FriendlyError }

function buildClaimsPreview(claim: WalletClaimResponse, holderDid: string): ClaimRow[] {
  const synthetic: StoredCredential = {
    id: 'preview',
    format: claim.format,
    credential: claim.credential,
    receivedAt: new Date().toISOString(),
    issuerDid: claim.issuer,
    issuerName: claim.issuerName,
    type: claim.type ?? ['VerifiableCredential'],
    subjectDid: claim.subjectDid ?? holderDid,
    preview: claim.preview ?? { title: 'Credential' },
    selectivelyDisclosable: claim.selectivelyDisclosable ?? [],
  }
  return extractClaimsForDisplay(synthetic)
}

export default function ReceiveScreen() {
  const t = useWalletTheme()
  const router = useRouter()
  const insets = useSafeAreaInsets()
  const [state, setState] = useState<WalletState | null>(null)
  const [status, setStatus] = useState<Status>({ kind: 'idle' })
  const [scannerOpen, setScannerOpen] = useState(false)
  const [confirming, setConfirming] = useState(false)
  const [showErrorTech, setShowErrorTech] = useState(false)
  const abortRef = useRef<AbortController | null>(null)

  useEffect(() => {
    return () => {
      abortRef.current?.abort()
      abortRef.current = null
    }
  }, [])

  const cancelInFlight = useCallback(() => {
    abortRef.current?.abort()
    abortRef.current = null
    setStatus({ kind: 'idle' })
    if (router.canGoBack()) {
      router.back()
    }
  }, [router])

  const attemptStore = useCallback(
    async (
      claim: WalletClaimResponse,
      holderDid: string,
      backendIssuers: string[],
      confirmedIssuer: string | null,
    ) => {
      const { credential, replaced } = await storeFromClaim(
        {
          format: claim.format,
          credential: claim.credential,
          issuer: claim.issuer,
          issuerName: claim.issuerName,
          subjectDid: claim.subjectDid,
          type: claim.type,
          selectivelyDisclosable: claim.selectivelyDisclosable,
          preview: claim.preview,
        },
        {
          backendIssuers,
          confirmedIssuer,
          issuerName: claim.issuerName,
        },
      )
      if (!isCredentialBoundToHolder(credential, holderDid)) {
        throw new Error(
          'This credential was issued to a different wallet. Ask the issuer for a new QR code and scan it again.',
        )
      }
      haptics.success()
      setStatus({ kind: 'success', credential, replaced })
    },
    [],
  )

  const claimOffer = useCallback(
    async (raw: string) => {
      abortRef.current?.abort()
      const controller = typeof AbortController === 'function' ? new AbortController() : null
      abortRef.current = controller
      setStatus({ kind: 'requesting' })
      setShowErrorTech(false)
      setScannerOpen(false)
      try {
        const parsed = parseIncomingCredentialQr(raw)
        if (!parsed) throw new Error('This QR code is not a recognized credential offer.')
        const [wallet, prefs] = await Promise.all([bootstrap(), getPreferences()])
        setState(wallet)
        const targetUrl = offerTargetUrl(parsed)
        const [body, backendIssuers] = await Promise.all([
          claimCredentialOffer(parsed, wallet.holder.did, signOid4VciProofJwt, {
            developerMode: prefs.developerMode,
            signal: controller?.signal,
          }),
          fetchBackendIssuers(targetUrl),
        ])
        if (controller?.signal.aborted) return
        try {
          await attemptStore(body, wallet.holder.did, backendIssuers, null)
        } catch (err) {
          if (err instanceof UntrustedIssuerError) {
            haptics.warning()
            setStatus({
              kind: 'confirmIssuer',
              issuerDid: err.issuerDid,
              issuerName: body.issuerName,
              issuerOrigin: body.issuerOrigin,
              issuerTransport: body.issuerTransport,
              credentialTitle: err.credentialTitle ?? body.preview?.title,
              claimsPreview: buildClaimsPreview(body, wallet.holder.did),
              isOneTimeOffer: isOneTimeCredentialOffer(parsed),
              claim: body,
              backendIssuers,
              holderDid: wallet.holder.did,
            })
            return
          }
          throw err
        }
      } catch (e) {
        if (isUserAbortError(e) || controller?.signal.aborted) {
          return
        }
        haptics.error()
        setStatus({ kind: 'error', error: mapUserFriendlyError(e, 'Could not add credential') })
      } finally {
        if (abortRef.current === controller) {
          abortRef.current = null
        }
      }
    },
    [attemptStore],
  )

  useFocusEffect(
    useCallback(() => {
      bootstrap()
        .then((wallet) => {
          setState(wallet)
          const pending = consumePendingOfferRaw()
          if (pending) {
            void claimOffer(pending)
          }
        })
        .catch((e) => {
          haptics.error()
          setStatus({ kind: 'error', error: mapUserFriendlyError(e, 'Could not open wallet') })
        })
    }, [claimOffer]),
  )

  const handleConfirmIssuer = async () => {
    if (status.kind !== 'confirmIssuer') return
    setConfirming(true)
    try {
      await attemptStore(status.claim, status.holderDid, status.backendIssuers, status.issuerDid)
    } catch (e) {
      haptics.error()
      setStatus({ kind: 'error', error: mapUserFriendlyError(e, 'Could not add credential') })
    } finally {
      setConfirming(false)
    }
  }

  const successSummary = useMemo(
    () => (status.kind === 'success' ? credentialSummary(status.credential) : null),
    [status],
  )

  if (!state) {
    return (
      <View style={[s.center, s.flex, { backgroundColor: t.bg }]}>
        <ActivityIndicator color={t.primary} size="large" />
        <Text style={[s.muted, { color: t.textMuted }]}>Opening your wallet…</Text>
      </View>
    )
  }

  return (
    <>
      <ScrollView
        style={[s.flex, { backgroundColor: t.bg }]}
        contentContainerStyle={[s.container, { paddingBottom: Math.max(32, insets.bottom + 20) }]}
      >
        {status.kind === 'requesting' ? (
          <View style={[s.loadingCard, { backgroundColor: t.surface, borderColor: t.border }, t.shadow]}>
            <ActivityIndicator color={t.primary} size="large" />
            <Text style={[s.scanTitle, { color: t.text }]} accessibilityRole="header">
              Receiving your credential…
            </Text>
            <Text style={[s.muted, { color: t.textMuted }]}>
              Connecting to the issuer and checking the credential signature.
            </Text>
            <TouchableOpacity
              style={[s.cancelLoadingBtn, { borderColor: t.border }]}
              onPress={cancelInFlight}
              accessibilityRole="button"
              accessibilityLabel="Cancel receiving credential"
            >
              <Text style={[s.outlineBtnText, { color: t.textMuted }]}>Cancel</Text>
            </TouchableOpacity>
          </View>
        ) : status.kind === 'success' && successSummary ? (
          <View style={[s.outcomeCard, { backgroundColor: t.surface, borderColor: t.border }, t.shadow]}>
            <View style={[s.outcomeIcon, { backgroundColor: t.successBg }]}>
              <Ionicons name="checkmark-circle" size={44} color={t.success} />
            </View>
            <Text style={[s.outcomeTitle, { color: t.text }]} accessibilityRole="header">
              {status.replaced ? 'Credential updated' : 'Credential added'}
            </Text>
            <Text style={[s.outcomeSub, { color: t.textMuted }]}>
              {successSummary.title}
              {status.credential.preview.subtitle ? ` · ${status.credential.preview.subtitle}` : ''}
            </Text>
            <View style={s.actionCol}>
              <TouchableOpacity
                style={[s.primaryBtn, { backgroundColor: t.primary }]}
                onPress={() => {
                  setStatus({ kind: 'idle' })
                  if (router.canDismiss()) router.dismissAll()
                  router.replace('/')
                }}
                accessibilityRole="button"
              >
                <Text style={[s.primaryBtnText, { color: t.onPrimary }]}>View in wallet</Text>
              </TouchableOpacity>
              <TouchableOpacity
                style={[s.outlineBtn, { borderColor: t.primary }]}
                onPress={() => {
                  setPendingCredentialIdToShare(status.credential.id)
                  setStatus({ kind: 'idle' })
                  router.replace('/present')
                }}
                accessibilityRole="button"
              >
                <Text style={[s.outlineBtnText, { color: t.primary }]}>Share now</Text>
              </TouchableOpacity>
            </View>
          </View>
        ) : (
          <>
            <Text style={[s.heroSub, { color: t.textMuted, marginTop: 0 }]}>
              Scan the QR code from your issuer to verify and save your credential.
            </Text>

            <View style={[s.scanPanel, { backgroundColor: t.surface, borderColor: t.border }, t.shadow]}>
              <View style={[s.iconCircle, { backgroundColor: t.infoBg }]}>
                <Ionicons name="qr-code-outline" size={34} color={t.primary} />
              </View>
              <Text style={[s.scanTitle, { color: t.text }]} accessibilityRole="header">
                Scan issuer QR code
              </Text>
              <Text style={[s.muted, { color: t.textMuted }]}>
                Point your camera at the offer shown by the organization issuing your credential.
              </Text>
              <OfferQrScannerButton
                onPress={() => setScannerOpen(true)}
                loading={false}
              />
            </View>

            {status.kind === 'error' ? (
              <View
                style={[s.errorPanel, { backgroundColor: t.dangerBg, borderColor: t.danger }]}
                accessibilityRole="alert"
                accessibilityLiveRegion="polite"
              >
                <View style={s.errorHead}>
                  <Ionicons name="alert-circle-outline" size={20} color={t.danger} />
                  <Text style={[s.errorTitle, { color: t.danger }]}>{status.error.title}</Text>
                </View>
                <Text style={[s.errorBody, { color: t.text }]}>{status.error.message}</Text>
                <Text style={[s.errorHint, { color: t.textMuted }]}>{status.error.nextStep}</Text>
                {status.error.technicalDetail ? (
                  <View style={s.techWrap}>
                    <Pressable
                      style={s.techToggle}
                      hitSlop={6}
                      onPress={() => setShowErrorTech((v) => !v)}
                      accessibilityRole="button"
                      accessibilityState={{ expanded: showErrorTech }}
                    >
                      <Text style={[s.techToggleText, { color: t.danger }]}>
                        {showErrorTech ? 'Hide technical details' : 'Show technical details'}
                      </Text>
                      <Ionicons
                        name={showErrorTech ? 'chevron-up' : 'chevron-down'}
                        size={15}
                        color={t.danger}
                      />
                    </Pressable>
                    {showErrorTech ? (
                      <Text
                        style={[s.techMono, { color: t.text, backgroundColor: t.surface, borderColor: t.border }]}
                        selectable
                      >
                        {status.error.technicalDetail}
                      </Text>
                    ) : null}
                  </View>
                ) : null}
                <TouchableOpacity
                  style={[s.retryBtn, { borderColor: t.danger }]}
                  onPress={() => {
                    setStatus({ kind: 'idle' })
                    setShowErrorTech(false)
                    setScannerOpen(true)
                  }}
                  accessibilityRole="button"
                >
                  <Text style={[s.retryBtnText, { color: t.danger }]}>Scan again</Text>
                </TouchableOpacity>
              </View>
            ) : null}

            <View style={[s.stepsPanel, { backgroundColor: t.surface, borderColor: t.border }]}>
              <Step n={1} text="Open the offer QR from your school, employer, or issuer." t={t} />
              <Step n={2} text="Scan it here to verify the issuer signature." t={t} />
              <Step n={3} text="Your credential is saved privately on this device." t={t} last />
            </View>
          </>
        )}
      </ScrollView>

      <OfferQrScanner
        visible={scannerOpen}
        onClose={() => setScannerOpen(false)}
        onScan={claimOffer}
      />

      <IssuerTrustSheet
        visible={status.kind === 'confirmIssuer'}
        issuerDid={status.kind === 'confirmIssuer' ? status.issuerDid : ''}
        issuerName={status.kind === 'confirmIssuer' ? status.issuerName : undefined}
        issuerOrigin={status.kind === 'confirmIssuer' ? status.issuerOrigin : undefined}
        issuerTransport={status.kind === 'confirmIssuer' ? status.issuerTransport : undefined}
        credentialTitle={status.kind === 'confirmIssuer' ? status.credentialTitle : undefined}
        claimsPreview={status.kind === 'confirmIssuer' ? status.claimsPreview : undefined}
        isOneTimeOffer={status.kind === 'confirmIssuer' ? status.isOneTimeOffer : false}
        busy={confirming}
        onConfirm={handleConfirmIssuer}
        onCancel={() => {
          setStatus({ kind: 'idle' })
          if (router.canGoBack()) {
            router.back()
          } else {
            router.replace('/scan')
          }
        }}
      />
    </>
  )
}

function Step({
  n,
  text,
  t,
  last,
}: {
  n: number
  text: string
  t: ReturnType<typeof useWalletTheme>
  last?: boolean
}) {
  return (
    <View style={[s.stepRow, !last && { borderBottomWidth: 1, borderBottomColor: t.border }]}>
      <View style={[s.stepNum, { backgroundColor: t.primary }]}>
        <Text style={[s.stepNumText, { color: t.onPrimary }]}>{n}</Text>
      </View>
      <Text style={[s.stepText, { color: t.textMuted }]}>{text}</Text>
    </View>
  )
}

const s = StyleSheet.create({
  flex: { flex: 1 },
  container: { padding: 16, gap: 16, paddingBottom: 32 },
  center: { flex: 1, alignItems: 'center', justifyContent: 'center', padding: 24, gap: 10 },
  heroTitle: { fontSize: 28, fontWeight: '800', letterSpacing: -0.3 },
  heroSub: { fontSize: 14, lineHeight: 20, marginTop: -8 },
  loadingCard: {
    borderRadius: 18,
    padding: 32,
    alignItems: 'center',
    gap: 12,
    borderWidth: 1,
    marginTop: 24,
  },
  cancelLoadingBtn: {
    minHeight: 44,
    paddingHorizontal: 24,
    borderRadius: 999,
    borderWidth: 1.5,
    alignItems: 'center',
    justifyContent: 'center',
    marginTop: 6,
  },
  scanPanel: {
    borderRadius: 16,
    padding: 22,
    alignItems: 'center',
    gap: 10,
    borderWidth: 1,
  },
  iconCircle: {
    width: 68,
    height: 68,
    borderRadius: 34,
    alignItems: 'center',
    justifyContent: 'center',
  },
  scanTitle: { fontSize: 17, fontWeight: '700', textAlign: 'center' },
  muted: { fontSize: 14, textAlign: 'center', lineHeight: 20 },
  stepsPanel: { borderRadius: 14, padding: 4, borderWidth: 1 },
  stepRow: { flexDirection: 'row', alignItems: 'center', gap: 12, padding: 12 },
  stepNum: {
    width: 26,
    height: 26,
    borderRadius: 13,
    alignItems: 'center',
    justifyContent: 'center',
  },
  stepNumText: { fontWeight: '700', fontSize: 13 },
  stepText: { flex: 1, fontSize: 14, lineHeight: 19 },
  outcomeCard: {
    borderRadius: 18,
    padding: 24,
    alignItems: 'center',
    gap: 10,
    borderWidth: 1,
    marginTop: 12,
  },
  outcomeIcon: {
    width: 76,
    height: 76,
    borderRadius: 38,
    alignItems: 'center',
    justifyContent: 'center',
  },
  outcomeTitle: { fontSize: 22, fontWeight: '800' },
  outcomeSub: { fontSize: 15, textAlign: 'center' },
  actionCol: { width: '100%', gap: 10, marginTop: 12 },
  primaryBtn: {
    minHeight: 50,
    borderRadius: 999,
    alignItems: 'center',
    justifyContent: 'center',
  },
  primaryBtnText: { fontSize: 15, fontWeight: '700' },
  outlineBtn: {
    minHeight: 48,
    borderRadius: 999,
    borderWidth: 1.5,
    alignItems: 'center',
    justifyContent: 'center',
  },
  outlineBtnText: { fontSize: 15, fontWeight: '700' },
  errorPanel: { borderRadius: 14, padding: 16, gap: 8, borderWidth: 1 },
  errorHead: { flexDirection: 'row', alignItems: 'center', gap: 8 },
  errorTitle: { fontWeight: '700', fontSize: 15 },
  errorBody: { fontSize: 14, lineHeight: 20 },
  errorHint: { fontSize: 13, lineHeight: 19 },
  techWrap: { gap: 6 },
  techToggle: { flexDirection: 'row', alignItems: 'center', gap: 4, minHeight: 44 },
  techToggleText: { fontSize: 13, fontWeight: '600' },
  techMono: {
    fontFamily: monoFont,
    fontSize: 11,
    padding: 10,
    borderRadius: 8,
    borderWidth: 1,
  },
  retryBtn: {
    alignSelf: 'flex-start',
    borderWidth: 1.5,
    borderRadius: 999,
    paddingHorizontal: 18,
    paddingVertical: 10,
    marginTop: 4,
    minHeight: 44,
    justifyContent: 'center',
  },
  retryBtnText: { fontSize: 14, fontWeight: '700' },
})
