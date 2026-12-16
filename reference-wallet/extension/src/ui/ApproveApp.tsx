import { useCallback, useEffect, useMemo, useRef, useState, type FormEvent } from 'react'
import { runBiometricBridge } from '../lib/biometricAuth'
import {
  extractDisplayClaims,
  humanClaimName,
  shortDidFingerprint,
  type CredentialFormat,
} from '../lib/credentialVerify'
import type { FaceMatchResult } from '../lib/faceMatch'
import {
  sendWalletMessage,
  type ApprovalResolveClaimResult,
  type ApprovalResolveShareResult,
  type WalletStateSnapshot,
} from '../lib/messages'
import { extractPortraitFromCredential } from '../lib/portraitExtract'
import { isClaimRequested } from '../lib/presentation'
import type {
  PendingApproval,
  PendingClaimApproval,
  PendingShareApproval,
  StoredCredential,
} from '../lib/storage'
import { FaceVerificationPanel } from './FaceVerificationPanel'

const INITIAL_CLAIM_PREVIEW_COUNT = 6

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

function formatVerificationProfile(format: CredentialFormat): string {
  if (format === 'vc+sd-jwt') return 'vc+sd-jwt'
  if (format === 'vc+jwt') return 'vc+jwt'
  return 'eddsa-jcs-2022'
}

function formatDestination(responseUri?: string, host?: string | null): string {
  if (responseUri) {
    try {
      const u = new URL(responseUri)
      return `${u.protocol}//${u.host}`
    } catch {
      return responseUri
    }
  }
  return host ? `https://${host}` : 'Unknown destination'
}

function defaultDisclosedClaims(
  cred: StoredCredential,
  requestedFields?: string[],
): string[] {
  if (cred.format !== 'vc+sd-jwt') return []
  const all = cred.selectivelyDisclosable
  if (!requestedFields || requestedFields.length === 0) {
    return [...all]
  }
  const requested = all.filter((name) => isClaimRequested(name, requestedFields))
  return requested.length > 0 ? requested : [...all]
}

export function ApproveApp() {
  const [state, setState] = useState<WalletStateSnapshot | null>(null)
  const [pending, setPending] = useState<PendingApproval | null>(null)
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState<string | null>(null)

  // Unlock inline state
  const [passphrase, setPassphrase] = useState('')
  const [unlockBusy, setUnlockBusy] = useState(false)
  const [biometricUnlockBusy, setBiometricUnlockBusy] = useState(false)
  const [unlockError, setUnlockError] = useState<string | null>(null)
  const unlockInputRef = useRef<HTMLInputElement | null>(null)

  // Claim approval state
  const [showAllClaims, setShowAllClaims] = useState(false)
  const [trustIssuerChecked, setTrustIssuerChecked] = useState(true)
  const [copiedDid, setCopiedDid] = useState(false)
  const [claimResult, setClaimResult] = useState<ApprovalResolveClaimResult | null>(null)

  // Share approval state
  const [selectedCredentialId, setSelectedCredentialId] = useState<string | null>(null)
  const [selectedClaims, setSelectedClaims] = useState<string[]>([])
  const [shareResult, setShareResult] = useState<ApprovalResolveShareResult | null>(null)
  const [faceMatchResult, setFaceMatchResult] = useState<FaceMatchResult | null>(null)
  const [biometricConfirming, setBiometricConfirming] = useState(false)

  const [submitting, setSubmitting] = useState(false)
  const [cancelled, setCancelled] = useState(false)

  const loadApprovalState = useCallback(async () => {
    try {
      const [walletState, pendingRes] = await Promise.all([
        sendWalletMessage({ type: 'VAULT_GET_STATE' }),
        sendWalletMessage({ type: 'APPROVAL_GET_PENDING' }),
      ])
      setState(walletState)
      setPending(pendingRes.pending)
      setError(null)
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Unable to load approval request.')
    } finally {
      setLoading(false)
    }
  }, [])

  useEffect(() => {
    void loadApprovalState()
  }, [loadApprovalState])

  useEffect(() => {
    if (state?.meta.initialized && !state.unlocked) {
      unlockInputRef.current?.focus()
    }
  }, [state?.meta.initialized, state?.unlocked])

  // Initialize claim defaults when pending claim loads
  useEffect(() => {
    if (pending?.kind === 'claim') {
      setTrustIssuerChecked(true)
      setShowAllClaims(false)
    }
  }, [pending?.id, pending?.kind])

  // Compute matching credentials for share approval
  const matchingCredentials = useMemo(() => {
    if (!state || pending?.kind !== 'share') return []
    const allowed = new Set(pending.matchingCredentialIds)
    return state.credentials.filter((c) => allowed.has(c.id))
  }, [state, pending])

  // Select default matching credential
  useEffect(() => {
    if (pending?.kind !== 'share') {
      setSelectedCredentialId(null)
      setSelectedClaims([])
      return
    }
    if (matchingCredentials.length === 0) {
      setSelectedCredentialId(null)
      setSelectedClaims([])
      return
    }
    setSelectedCredentialId((prev) => {
      if (prev && matchingCredentials.some((c) => c.id === prev)) return prev
      return matchingCredentials[0].id
    })
  }, [pending?.id, pending?.kind, matchingCredentials])

  const selectedCredential = useMemo(
    () => matchingCredentials.find((c) => c.id === selectedCredentialId) ?? null,
    [matchingCredentials, selectedCredentialId],
  )

  // Reset selective disclosure and face match state whenever selected credential changes
  useEffect(() => {
    setFaceMatchResult(null)
    if (pending?.kind === 'share' && selectedCredential) {
      setSelectedClaims(
        defaultDisclosedClaims(selectedCredential, pending.request.requestedFields),
      )
    }
  }, [pending?.id, pending?.kind, pending, selectedCredential])

  const selectedPortrait = useMemo(() => {
    if (pending?.kind !== 'share' || !selectedCredential) return null
    return extractPortraitFromCredential(
      selectedCredential.credential,
      selectedCredential.format,
      { allowHttp: state?.meta.developerMode },
    )
  }, [pending?.kind, selectedCredential, state?.meta.developerMode])

  const handleUnlock = async (e: FormEvent) => {
    e.preventDefault()
    setUnlockError(null)
    if (!passphrase) {
      setUnlockError('Enter your vault passphrase to unlock.')
      return
    }
    setUnlockBusy(true)
    try {
      await sendWalletMessage({ type: 'VAULT_UNLOCK', passphrase })
      setPassphrase('')
      await loadApprovalState()
    } catch (err) {
      setUnlockError(err instanceof Error ? err.message : 'Incorrect passphrase.')
    } finally {
      setUnlockBusy(false)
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
    setUnlockError(null)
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
        setUnlockError(res.error || 'Biometric unlock was cancelled or failed.')
        return
      }
      if (!res.prfKeyB64u) {
        setUnlockError(
          'Your authenticator did not return a PRF unlock key. Use your passphrase to unlock.',
        )
        return
      }
      await sendWalletMessage({
        type: 'VAULT_UNLOCK_BIOMETRIC',
        prfKeyB64u: res.prfKeyB64u,
      })
      setPassphrase('')
      await loadApprovalState()
    } catch (err) {
      setUnlockError(err instanceof Error ? err.message : 'Biometric unlock failed.')
    } finally {
      setBiometricUnlockBusy(false)
    }
  }

  const copyIssuerDid = async (did: string) => {
    try {
      await navigator.clipboard.writeText(did)
      setCopiedDid(true)
      window.setTimeout(() => setCopiedDid(false), 1800)
    } catch {
      // Ignore clipboard failure
    }
  }

  const handleResolveClaim = async (claim: PendingClaimApproval, approve: boolean) => {
    setError(null)
    setSubmitting(true)
    try {
      const res = await sendWalletMessage({
        type: 'APPROVAL_RESOLVE_CLAIM',
        approvalId: claim.id,
        approve,
        trustIssuer: claim.issuerAlreadyTrusted ? true : trustIssuerChecked,
      })
      if (!approve) {
        setCancelled(true)
        window.close()
        return
      }
      setClaimResult(res)
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Could not complete credential claim.')
    } finally {
      setSubmitting(false)
    }
  }

  const handleResolveShare = async (share: PendingShareApproval, approve: boolean) => {
    setError(null)

    if (approve && state?.meta.biometricEnabled && state.meta.requireBiometricForShare) {
      if (!state.meta.biometricCredentialId || !state.meta.biometricSaltB64u) {
        setError(
          'Biometric confirmation is enabled, but biometric credentials are missing. Re-enroll Windows Hello / Touch ID in Settings.',
        )
        return
      }
      setBiometricConfirming(true)
      try {
        const bioRes = await runBiometricBridge({
          mode: 'authenticate',
          bridgeUrl: state.meta.biometricBridgeUrl,
          saltB64u: state.meta.biometricSaltB64u,
          credentialId: state.meta.biometricCredentialId,
          allowHttp: state.meta.developerMode,
        })
        if (!bioRes.ok || !bioRes.uvVerified) {
          setError(
            bioRes.error ||
              'Windows Hello / Touch ID verification was not confirmed. Credential was not shared.',
          )
          return
        }
      } catch (err) {
        setError(
          err instanceof Error
            ? err.message
            : 'Windows Hello / Touch ID verification failed. Credential was not shared.',
        )
        return
      } finally {
        setBiometricConfirming(false)
      }
    }

    setSubmitting(true)
    try {
      const res = await sendWalletMessage({
        type: 'APPROVAL_RESOLVE_SHARE',
        approvalId: share.id,
        approve,
        credentialId: approve ? selectedCredential?.id : undefined,
        disclosedClaims:
          approve && selectedCredential?.format === 'vc+sd-jwt' ? selectedClaims : undefined,
      })
      if (!approve) {
        setShareResult(res)
        window.close()
        return
      }
      setShareResult(res)
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Could not submit verification.')
    } finally {
      setSubmitting(false)
    }
  }

  // ---------------------------------------------------------------------------
  // Loading Screen
  // ---------------------------------------------------------------------------

  if (loading) {
    return (
      <div className="tw-approve-center" aria-busy="true">
        <div className="tw-row" style={{ justifyContent: 'center', color: 'var(--tw-text-muted)' }}>
          <span className="tw-spinner" />
          <span>Loading request…</span>
        </div>
      </div>
    )
  }

  // ---------------------------------------------------------------------------
  // Inline Unlock Gate
  // ---------------------------------------------------------------------------

  if (state && !state.unlocked) {
    const canBiometricUnlock = Boolean(
      state.meta.initialized &&
        state.meta.biometricEnabled &&
        state.meta.biometricPrfSupported &&
        state.meta.biometricCredentialId &&
        state.meta.biometricSaltB64u,
    )

    return (
      <main className="tw-approve-center">
        <div className="tw-col" style={{ alignItems: 'center', textAlign: 'center' }}>
          <img src="./icons/icon-48.png" alt="TrustWeave logo" width={48} height={48} style={{ borderRadius: 12 }} />
          <div>
            <h1 className="tw-heading">Unlock TrustWeave</h1>
            <p className="tw-subheading">Unlock your vault to review this request</p>
          </div>
        </div>

        <div className="tw-card tw-col">
          {unlockError && (
            <div className="tw-alert tw-alert-danger" role="alert">
              {unlockError}
            </div>
          )}

          {!state.meta.initialized ? (
            <div className="tw-alert tw-alert-info">
              Open the TrustWeave extension popup first to initialize your wallet.
            </div>
          ) : (
            <>
              {canBiometricUnlock && (
                <>
                  <button
                    type="button"
                    className="tw-btn tw-btn-primary tw-btn-full tw-biometric-btn"
                    onClick={() => void handleBiometricUnlock()}
                    disabled={biometricUnlockBusy || unlockBusy}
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

              <form className="tw-col" onSubmit={handleUnlock}>
                <div className="tw-field">
                  <label className="tw-label" htmlFor="approve-unlock-pass">
                    Vault passphrase
                  </label>
                  <input
                    ref={unlockInputRef}
                    id="approve-unlock-pass"
                    type="password"
                    className="tw-input"
                    autoComplete="current-password"
                    placeholder="Enter passphrase"
                    value={passphrase}
                    onChange={(e) => setPassphrase(e.target.value)}
                    autoFocus={!canBiometricUnlock}
                    disabled={unlockBusy || biometricUnlockBusy}
                  />
                </div>
                <button
                  type="submit"
                  className={`tw-btn ${canBiometricUnlock ? 'tw-btn-secondary' : 'tw-btn-primary'} tw-btn-full`}
                  disabled={unlockBusy || biometricUnlockBusy}
                >
                  {unlockBusy ? (
                    <>
                      <span className="tw-spinner" />
                      Unlocking…
                    </>
                  ) : (
                    'Unlock & Review'
                  )}
                </button>
              </form>
            </>
          )}
        </div>
      </main>
    )
  }

  // ---------------------------------------------------------------------------
  // Claim Success Screen
  // ---------------------------------------------------------------------------

  if (claimResult?.stored) {
    return (
      <main className="tw-approve-center">
        <div className="tw-card tw-col" style={{ alignItems: 'center', textAlign: 'center', padding: 24 }}>
          <div
            style={{
              width: 48,
              height: 48,
              borderRadius: '50%',
              background: 'var(--tw-success-bg)',
              color: 'var(--tw-success-text)',
              border: '1px solid var(--tw-success-border)',
              display: 'flex',
              alignItems: 'center',
              justifyContent: 'center',
              fontSize: 22,
              fontWeight: 700,
            }}
            aria-hidden="true"
          >
            ✓
          </div>
          <div>
            <h1 className="tw-heading">
              {claimResult.replaced
                ? 'Credential updated in wallet'
                : 'Credential saved to wallet'}
            </h1>
            {claimResult.credential && (
              <p className="tw-subheading">{claimResult.credential.preview.title}</p>
            )}
          </div>
          <button
            type="button"
            className="tw-btn tw-btn-primary tw-btn-full"
            onClick={() => window.close()}
            style={{ marginTop: 8 }}
          >
            Close
          </button>
        </div>
      </main>
    )
  }

  // ---------------------------------------------------------------------------
  // Share Result Screen (Verified / Failed / Declined)
  // ---------------------------------------------------------------------------

  if (shareResult) {
    const verified = Boolean(shareResult.verification?.valid)
    const checks = shareResult.verification?.checks ?? []
    return (
      <main className="tw-approve-center">
        <div className="tw-card tw-col" style={{ padding: 20 }}>
          {shareResult.declined ? (
            <div style={{ textAlign: 'center' }}>
              <h1 className="tw-heading">Request Declined</h1>
              <p className="tw-subheading">
                No credential data was shared. The verifier has been notified.
              </p>
            </div>
          ) : (
            <>
              <div className="tw-col" style={{ alignItems: 'center', textAlign: 'center' }}>
                <div
                  style={{
                    width: 48,
                    height: 48,
                    borderRadius: '50%',
                    background: verified ? 'var(--tw-success-bg)' : 'var(--tw-danger-bg)',
                    color: verified ? 'var(--tw-success-text)' : 'var(--tw-danger-text)',
                    border: `1px solid ${verified ? 'var(--tw-success-border)' : 'var(--tw-danger-border)'}`,
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'center',
                    fontSize: 22,
                    fontWeight: 700,
                  }}
                  aria-hidden="true"
                >
                  {verified ? '✓' : '!'}
                </div>
                <div>
                  <h1 className="tw-heading">
                    {verified ? 'Verified ✓' : 'Verification Not Accepted'}
                  </h1>
                  <p className="tw-subheading">
                    {verified
                      ? 'The verifier cryptographically verified your presentation.'
                      : 'The verifier reported one or more failed checks.'}
                  </p>
                </div>
              </div>

              {checks.length > 0 && (
                <div className="tw-col-sm" style={{ marginTop: 6 }}>
                  <div className="tw-section-title" style={{ marginBottom: 4 }}>
                    Verification Checks ({checks.filter((c) => c.passed).length}/{checks.length})
                  </div>
                  {checks.map((c, idx) => {
                    const notEvaluated = c.evaluated === false
                    const label = c.step?.trim() || `Verification check ${idx + 1}`
                    return (
                      <div
                        key={`${label}-${idx}`}
                        className={`tw-check-item ${
                          notEvaluated
                            ? 'tw-check-item-neutral'
                            : c.passed
                              ? 'tw-check-item-pass'
                              : 'tw-check-item-fail'
                        }`}
                      >
                        <span
                          className="tw-check-icon"
                          aria-label={notEvaluated ? 'Not evaluated' : c.passed ? 'Passed' : 'Failed'}
                        >
                          {notEvaluated ? '–' : c.passed ? '✓' : '✕'}
                        </span>
                        <div className="tw-check-body">
                          <div className="tw-check-label">{label}</div>
                          {c.detail && <div className="tw-check-detail">{c.detail}</div>}
                        </div>
                        <span
                          className={`tw-badge ${
                            notEvaluated
                              ? 'tw-badge-neutral'
                              : c.passed
                                ? 'tw-badge-success'
                                : 'tw-badge-danger'
                          }`}
                        >
                          {notEvaluated ? 'Skipped' : c.passed ? 'Passed' : 'Failed'}
                        </span>
                      </div>
                    )
                  })}
                </div>
              )}
            </>
          )}

          <button
            type="button"
            className="tw-btn tw-btn-primary tw-btn-full"
            onClick={() => window.close()}
            style={{ marginTop: 8 }}
          >
            Done
          </button>
        </div>
      </main>
    )
  }

  // ---------------------------------------------------------------------------
  // Cancelled or Empty Pending Approval
  // ---------------------------------------------------------------------------

  if (cancelled || !pending) {
    return (
      <main className="tw-approve-center">
        <div className="tw-card tw-col" style={{ textAlign: 'center', padding: 24 }}>
          <h1 className="tw-heading">
            {cancelled ? 'Request Cancelled' : 'No Pending Approval'}
          </h1>
          <p className="tw-subheading">
            {cancelled
              ? 'Nothing was saved or shared.'
              : 'There is no active credential claim or verification request waiting for approval.'}
          </p>
          {error && (
            <div className="tw-alert tw-alert-danger" role="alert" style={{ textAlign: 'left' }}>
              {error}
            </div>
          )}
          <button
            type="button"
            className="tw-btn tw-btn-secondary tw-btn-full"
            onClick={() => window.close()}
          >
            Close
          </button>
        </div>
      </main>
    )
  }

  // ---------------------------------------------------------------------------
  // CLAIM APPROVAL VIEW
  // ---------------------------------------------------------------------------

  if (pending.kind === 'claim') {
    const visibleClaims = showAllClaims
      ? pending.claims
      : pending.claims.slice(0, INITIAL_CLAIM_PREVIEW_COUNT)
    const hasMoreClaims = pending.claims.length > INITIAL_CLAIM_PREVIEW_COUNT
    const canSave = pending.issuerAlreadyTrusted || trustIssuerChecked

    return (
      <div className="tw-approve-shell">
        <header className="tw-header">
          <div className="tw-brand">
            <img src="./icons/icon-32.png" alt="" className="tw-brand-logo" />
            <h1 className="tw-brand-name">Save Credential</h1>
          </div>
          <span className="tw-badge tw-badge-indigo">Credential Offer</span>
        </header>

        <main className="tw-scroll-body">
          {error && (
            <div className="tw-alert tw-alert-danger" role="alert">
              {error}
            </div>
          )}

          {/* Issuer Verification Card */}
          <section className="tw-card tw-col">
            <div className="tw-row-between" style={{ alignItems: 'flex-start' }}>
              <div style={{ minWidth: 0 }}>
                <div className="tw-section-title" style={{ marginBottom: 2 }}>
                  Issuer
                </div>
                <div style={{ fontWeight: 700, fontSize: 15 }}>
                  {pending.issuerName || pending.issuerOrigin || 'Issuer'}
                </div>
                {pending.issuerOrigin && (
                  <div style={{ fontSize: 12.5, color: 'var(--tw-text-muted)' }}>
                    {pending.issuerOrigin}
                  </div>
                )}
              </div>
              {pending.issuerTransport === 'http' ? (
                <span className="tw-badge tw-badge-warning">http:// (unencrypted)</span>
              ) : pending.issuerTransport === 'https' ? (
                <span className="tw-badge tw-badge-success">https://</span>
              ) : null}
            </div>

            <div className="tw-row-between tw-card-muted" style={{ padding: '7px 10px' }}>
              <div style={{ minWidth: 0 }}>
                <div style={{ fontSize: 11, color: 'var(--tw-text-muted)' }}>Issuer DID</div>
                <div className="tw-mono" title={pending.issuerDid}>
                  {shortDidFingerprint(pending.issuerDid)}
                </div>
              </div>
              <button
                type="button"
                className="tw-btn tw-btn-secondary tw-btn-sm"
                onClick={() => void copyIssuerDid(pending.issuerDid)}
              >
                {copiedDid ? 'Copied ✓' : 'Copy DID'}
              </button>
            </div>

            {pending.signatureVerified ? (
              <div className="tw-alert tw-alert-success">
                <strong>
                  Verified locally ({formatVerificationProfile(pending.format)})
                </strong>
                <span>Cryptographic issuer signature and holder binding verified.</span>
              </div>
            ) : (
              <div className="tw-alert tw-alert-warning">
                <strong>Unverified legacy VC-LD</strong>
                <span>
                  Cryptographic signature could not be checked locally. Only save if you trust the
                  issuer above.
                </span>
              </div>
            )}
          </section>

          {/* Credential Preview & Claims */}
          <section className="tw-card tw-col">
            <div>
              <h2 className="tw-heading">{pending.preview.title}</h2>
              {pending.preview.subtitle && (
                <p className="tw-subheading">{pending.preview.subtitle}</p>
              )}
              {pending.validUntil && (
                <p className="tw-hint" style={{ marginTop: 4 }}>
                  Valid until {formatDate(pending.validUntil)}
                </p>
              )}
            </div>

            <hr className="tw-divider" />

            <div>
              <div className="tw-section-title">Credential Details</div>
              {visibleClaims.length === 0 ? (
                <p className="tw-hint">No additional claim fields to display.</p>
              ) : (
                <div className="tw-claims-list">
                  {visibleClaims.map((row) => (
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

              {hasMoreClaims && (
                <button
                  type="button"
                  className="tw-btn tw-btn-ghost tw-btn-sm tw-btn-full"
                  style={{ marginTop: 8 }}
                  onClick={() => setShowAllClaims((v) => !v)}
                >
                  {showAllClaims
                    ? 'Show fewer details'
                    : `Show all ${pending.claims.length} details`}
                </button>
              )}
            </div>
          </section>

          {/* Issuer Trust Checkbox */}
          {pending.issuerAlreadyTrusted ? (
            <div className="tw-alert tw-alert-info">
              This issuer is already in your trusted issuers list.
            </div>
          ) : (
            <div className="tw-col-sm">
              <label className="tw-checkbox-row">
                <input
                  type="checkbox"
                  checked={trustIssuerChecked}
                  onChange={(e) => setTrustIssuerChecked(e.target.checked)}
                  disabled={submitting}
                />
                <span style={{ fontSize: 12.5, fontWeight: 500 }}>
                  Remember and trust this issuer for future credentials
                </span>
              </label>
              {!trustIssuerChecked && (
                <p className="tw-hint" style={{ color: 'var(--tw-danger-text)' }}>
                  You must trust this issuer to save their credential to your wallet.
                </p>
              )}
            </div>
          )}
        </main>

        <footer className="tw-sticky-footer">
          <button
            type="button"
            className="tw-btn tw-btn-secondary tw-btn-flex"
            onClick={() => void handleResolveClaim(pending, false)}
            disabled={submitting}
          >
            Cancel
          </button>
          <button
            type="button"
            className="tw-btn tw-btn-primary tw-btn-flex"
            onClick={() => void handleResolveClaim(pending, true)}
            disabled={submitting || !canSave}
          >
            {submitting ? (
              <>
                <span className="tw-spinner" />
                Saving…
              </>
            ) : pending.issuerAlreadyTrusted ? (
              'Save to Wallet'
            ) : (
              'Trust & Save'
            )}
          </button>
        </footer>
      </div>
    )
  }

  // ---------------------------------------------------------------------------
  // SHARE / PRESENTATION APPROVAL VIEW
  // ---------------------------------------------------------------------------

  const identity = pending.verifierIdentity
  const showSecurityAlert =
    identity.hostMismatch || identity.tabOriginMismatch || pending.shareBlocked
  const destinationLabel = formatDestination(
    pending.request.responseUri,
    identity.destinationHost,
  )

  const selectedCredClaims = selectedCredential
    ? extractDisplayClaims(
        selectedCredential.credential,
        selectedCredential.format,
        selectedCredential.selectivelyDisclosable,
      )
    : []

  const claimRowByName = new Map(selectedCredClaims.map((r) => [r.claimName, r]))
  const isSdJwt =
    selectedCredential?.format === 'vc+sd-jwt' &&
    selectedCredential.selectivelyDisclosable.length > 0

  const disclosableNames = selectedCredential?.selectivelyDisclosable ?? []
  const requestedDisclosable = disclosableNames.filter((name) =>
    isClaimRequested(name, pending.request.requestedFields),
  )
  const minimalSet = requestedDisclosable
  const isMinimalActive =
    isSdJwt &&
    selectedClaims.length === minimalSet.length &&
    minimalSet.every((n) => selectedClaims.includes(n))
  const isAllActive =
    isSdJwt &&
    selectedClaims.length === disclosableNames.length &&
    disclosableNames.every((n) => selectedClaims.includes(n))
  const missingRequestedClaims = requestedDisclosable.filter(
    (name) => !selectedClaims.includes(name),
  )

  const requiresFaceMatch = Boolean(
    selectedPortrait && state?.meta.requireFaceMatchForPortrait,
  )
  const faceMatchSatisfied = !requiresFaceMatch || Boolean(faceMatchResult?.matched)

  const toggleClaim = (claimName: string) => {
    setSelectedClaims((prev) =>
      prev.includes(claimName) ? prev.filter((c) => c !== claimName) : [...prev, claimName],
    )
  }

  return (
    <div className="tw-approve-shell">
      <header className="tw-header">
        <div className="tw-brand">
          <img src="./icons/icon-32.png" alt="" className="tw-brand-logo" />
          <h1 className="tw-brand-name">Share Credential</h1>
        </div>
        <span className="tw-badge tw-badge-indigo">OpenID4VP</span>
      </header>

      <main className="tw-scroll-body">
        {error && (
          <div className="tw-alert tw-alert-danger" role="alert">
            {error}
          </div>
        )}

        {/* Prominent Security Alert Banner */}
        {showSecurityAlert && (
          <div className="tw-alert tw-alert-danger" role="alert">
            <div className="tw-alert-title">Security Warning — Verify Requester Carefully</div>
            {identity.hostMismatch && (
              <div>
                Requester identity (<strong>{identity.clientIdHost}</strong>) does not match the
                submission destination (<strong>{identity.destinationHost}</strong>).
              </div>
            )}
            {identity.tabOriginMismatch && (
              <div>
                The active browser tab (<strong>{identity.tabOriginHost}</strong>) does not match
                the destination receiving your credential (
                <strong>{identity.destinationHost}</strong>).
              </div>
            )}
            {pending.shareBlocked && pending.shareBlockedMessage && (
              <div style={{ fontWeight: 600 }}>{pending.shareBlockedMessage}</div>
            )}
          </div>
        )}

        {/* Requester Identity Card */}
        <section className="tw-card tw-col-sm">
          <div className="tw-row-between">
            <span className="tw-section-title" style={{ margin: 0 }}>
              Requester
            </span>
            <div className="tw-row">
              {identity.isSelfAsserted && (
                <span className="tw-badge tw-badge-warning">Self-asserted</span>
              )}
              {identity.isInsecureTransport ? (
                <span className="tw-badge tw-badge-warning">http:// (unencrypted)</span>
              ) : (
                <span className="tw-badge tw-badge-success">https://</span>
              )}
            </div>
          </div>

          <div style={{ fontWeight: 700, fontSize: 14.5, wordBreak: 'break-word' }}>
            {pending.request.verifier}
          </div>

          <div className="tw-card-muted tw-col-sm" style={{ marginTop: 4 }}>
            <div style={{ fontSize: 12 }}>
              <span style={{ color: 'var(--tw-text-muted)' }}>Sends to: </span>
              <strong style={{ wordBreak: 'break-all' }}>{destinationLabel}</strong>
            </div>
            {pending.tabOrigin && (
              <div style={{ fontSize: 12 }}>
                <span style={{ color: 'var(--tw-text-muted)' }}>Verified tab origin: </span>
                <strong style={{ wordBreak: 'break-all' }}>{pending.tabOrigin}</strong>
              </div>
            )}
          </div>

          {pending.request.purpose && (
            <p className="tw-hint" style={{ marginTop: 4 }}>
              Purpose: {pending.request.purpose}
            </p>
          )}
        </section>

        {/* Matching Credential Selector */}
        <section className="tw-col">
          <div className="tw-section-title" style={{ margin: 0 }}>
            {matchingCredentials.length > 1 ? 'Choose Credential' : 'Credential'}
          </div>

          {matchingCredentials.length === 0 ? (
            <div className="tw-empty">
              <div style={{ fontWeight: 700, fontSize: 14 }}>
                No matching credential in wallet
              </div>
              <p className="tw-hint">
                {pending.request.acceptedTypes.length > 0
                  ? `Requested type: ${pending.request.acceptedTypes.join(', ')}. `
                  : ''}
                Only credentials from trusted issuers can be shared.
              </p>
            </div>
          ) : (
            <div className="tw-col" role="radiogroup" aria-label="Matching credentials">
              {matchingCredentials.map((cred) => {
                const selected = cred.id === selectedCredential?.id
                const credPortrait = selected ? selectedPortrait : null
                return (
                  <button
                    key={cred.id}
                    type="button"
                    role="radio"
                    aria-checked={selected}
                    className={`tw-card-interactive ${selected ? 'tw-card-selected' : ''}`}
                    onClick={() => setSelectedCredentialId(cred.id)}
                  >
                    <div className="tw-row" style={{ width: '100%', alignItems: 'center', gap: 10 }}>
                      {credPortrait && (
                        <img
                          src={credPortrait}
                          alt={`${cred.preview.title} portrait`}
                          className="tw-portrait-thumb-sm"
                        />
                      )}
                      <div className="tw-col-sm" style={{ flex: 1, minWidth: 0 }}>
                        <div className="tw-row-between" style={{ width: '100%' }}>
                          <span style={{ fontWeight: 700, fontSize: 13.5 }} className="tw-truncate">
                            {cred.preview.title}
                          </span>
                          <div className="tw-row" style={{ gap: 4, flexShrink: 0 }}>
                            {selected && faceMatchResult?.matched && (
                              <span className="tw-badge tw-badge-success">
                                Face verified ({Math.round(faceMatchResult.confidencePct)}%)
                              </span>
                            )}
                            <span className="tw-badge tw-badge-neutral">
                              {cred.format === 'vc+sd-jwt'
                                ? 'SD-JWT'
                                : cred.format === 'vc+jwt'
                                  ? 'VC-JWT'
                                  : 'VC-LD'}
                            </span>
                          </div>
                        </div>
                        {cred.preview.subtitle && (
                          <div style={{ fontSize: 12, color: 'var(--tw-text-secondary)' }}>
                            {cred.preview.subtitle}
                          </div>
                        )}
                        <div style={{ fontSize: 11.5, color: 'var(--tw-text-muted)' }}>
                          Issuer:{' '}
                          {cred.issuerName || cred.issuerOrigin || shortDidFingerprint(cred.issuerDid)}
                        </div>
                      </div>
                    </div>
                  </button>
                )
              })}
            </div>
          )}
        </section>

        {/* On-Device Webcam Facial Recognition & Active Liveness */}
        {selectedCredential && selectedPortrait && requiresFaceMatch && (
          <FaceVerificationPanel
            portraitSrc={selectedPortrait}
            credentialTitle={selectedCredential.preview.title}
            onVerified={(result) => setFaceMatchResult(result)}
          />
        )}

        {/* Selective Disclosure (SD-JWT) */}
        {selectedCredential && isSdJwt && (
          <section className="tw-card tw-col">
            <div className="tw-row-between">
              <h2 className="tw-section-title" style={{ margin: 0 }}>
                Details to Share ({selectedClaims.length}/{disclosableNames.length})
              </h2>
              <div className="tw-seg-group" role="group" aria-label="Disclosure presets">
                <button
                  type="button"
                  className="tw-seg-btn"
                  aria-pressed={isMinimalActive}
                  onClick={() => setSelectedClaims([...minimalSet])}
                >
                  Minimal
                </button>
                <button
                  type="button"
                  className="tw-seg-btn"
                  aria-pressed={isAllActive}
                  onClick={() => setSelectedClaims([...disclosableNames])}
                >
                  All
                </button>
              </div>
            </div>

            {missingRequestedClaims.length > 0 && (
              <div className="tw-alert tw-alert-warning" role="status">
                You turned off {missingRequestedClaims.length} requested detail
                {missingRequestedClaims.length === 1 ? '' : 's'}. The verifier may reject this
                presentation.
              </div>
            )}

            {selectedClaims.length === 0 && (
              <div className="tw-alert tw-alert-warning" role="status">
                No optional details are selected. Only the credential envelope and holder proof will
                be shared.
              </div>
            )}

            <div className="tw-col-sm">
              {disclosableNames.map((claimName) => {
                const row = claimRowByName.get(claimName)
                const label = row?.label ?? humanClaimName(claimName)
                const value = row?.value ?? null
                const requested = isClaimRequested(claimName, pending.request.requestedFields)
                const checked = selectedClaims.includes(claimName)
                return (
                  <div key={claimName} className="tw-disclosure-row">
                    <div className="tw-disclosure-info">
                      <div className="tw-row" style={{ flexWrap: 'wrap', gap: 5 }}>
                        <span style={{ fontSize: 12.5, fontWeight: 600 }}>{label}</span>
                        {requested && <span className="tw-badge tw-badge-indigo">Requested</span>}
                      </div>
                      {value && (
                        <span
                          style={{
                            fontSize: 12,
                            color: 'var(--tw-text-muted)',
                            wordBreak: 'break-word',
                          }}
                        >
                          {value}
                        </span>
                      )}
                    </div>
                    <button
                      type="button"
                      role="switch"
                      aria-checked={checked}
                      aria-label={`Share ${label}`}
                      className="tw-switch"
                      disabled={submitting}
                      onClick={() => toggleClaim(claimName)}
                    >
                      <span className="tw-switch-thumb" />
                    </button>
                  </div>
                )
              })}
            </div>
          </section>
        )}

        {/* Full Disclosure Preview for VC-JWT / VC-LD */}
        {selectedCredential && !isSdJwt && (
          <section className="tw-card tw-col">
            <div>
              <h2 className="tw-section-title" style={{ margin: 0 }}>
                Details Included
              </h2>
              <p className="tw-hint" style={{ marginTop: 3 }}>
                This credential format shares all credential fields with the verifier.
              </p>
            </div>
            {selectedCredClaims.length > 0 && (
              <div className="tw-claims-list">
                {selectedCredClaims.slice(0, 8).map((row) => (
                  <div key={row.key} className="tw-claim-row">
                    <span className="tw-claim-label">{row.label}</span>
                    {row.value !== null && <span className="tw-claim-value">{row.value}</span>}
                  </div>
                ))}
              </div>
            )}
          </section>
        )}
      </main>

      <footer className="tw-sticky-footer">
        <button
          type="button"
          className="tw-btn tw-btn-secondary tw-btn-flex"
          onClick={() => void handleResolveShare(pending, false)}
          disabled={submitting || biometricConfirming}
        >
          Decline
        </button>
        <button
          type="button"
          className="tw-btn tw-btn-primary tw-btn-flex"
          onClick={() => void handleResolveShare(pending, true)}
          disabled={
            submitting ||
            biometricConfirming ||
            pending.shareBlocked ||
            !selectedCredential ||
            !faceMatchSatisfied
          }
        >
          {biometricConfirming ? (
            <>
              <span className="tw-spinner" />
              Confirming Windows Hello / Touch ID…
            </>
          ) : submitting ? (
            <>
              <span className="tw-spinner" />
              Sharing…
            </>
          ) : (
            'Share Selected'
          )}
        </button>
      </footer>
    </div>
  )
}
