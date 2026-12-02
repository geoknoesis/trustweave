import { useCallback, useEffect, useRef, useState } from 'react'
import {
  createLivenessTracker,
  createLocalFaceApiEngine,
  DEFAULT_FACE_MATCH_THRESHOLD,
  evaluateFaceMatch,
  FACE_MATCH_PRIVACY_NOTE,
  pickRandomLivenessChallenge,
  type ActiveLivenessChallenge,
  type FaceMatchResult,
  type LivenessTrackerState,
  type LocalFaceApiEngine,
} from '../lib/faceMatch'

export interface FaceVerificationPanelProps {
  portraitSrc: string
  credentialTitle: string
  onVerified: (result: FaceMatchResult) => void
  onCancel?: () => void
}

type VerificationPhase = 'idle' | 'loading' | 'scanning' | 'verified' | 'mismatch'

const ANALYSIS_INTERVAL_MS = 250

function formatChallengeInstruction(challenge: ActiveLivenessChallenge): string {
  switch (challenge) {
    case 'turn_left':
      return 'Turn your head slightly left'
    case 'turn_right':
      return 'Turn your head slightly right'
    case 'blink':
      return 'Blink naturally'
  }
}

function formatCameraError(err: unknown): string {
  if (err && typeof err === 'object' && 'name' in err) {
    const name = String((err as { name: unknown }).name)
    if (name === 'NotAllowedError' || name === 'PermissionDeniedError') {
      return 'Camera permission was denied. Allow webcam access for this extension and try again.'
    }
    if (name === 'NotFoundError' || name === 'DevicesNotFoundError') {
      return 'No webcam was found on this device. Connect a camera and try again.'
    }
    if (name === 'NotReadableError' || name === 'TrackStartError') {
      return 'Your camera is currently in use by another application. Close it and try again.'
    }
    if (name === 'OverconstrainedError') {
      return 'Your camera could not satisfy the requested video settings.'
    }
  }
  if (err instanceof Error && err.message) {
    return err.message
  }
  return 'Could not start webcam facial verification.'
}

export function FaceVerificationPanel({
  portraitSrc,
  credentialTitle,
  onVerified,
  onCancel,
}: FaceVerificationPanelProps) {
  const [phase, setPhase] = useState<VerificationPhase>('idle')
  const [loadingMessage, setLoadingMessage] = useState('Loading on-device face model…')
  const [error, setError] = useState<string | null>(null)
  const [trackerState, setTrackerState] = useState<LivenessTrackerState | null>(null)
  const [faceCount, setFaceCount] = useState(0)
  const [matchResult, setMatchResult] = useState<FaceMatchResult | null>(null)

  const videoRef = useRef<HTMLVideoElement | null>(null)
  const streamRef = useRef<MediaStream | null>(null)
  const rafRef = useRef<number | null>(null)
  const engineRef = useRef<LocalFaceApiEngine | null>(null)
  const refDescriptorRef = useRef<Float32Array | null>(null)
  const sessionIdRef = useRef(0)
  const mountedRef = useRef(true)
  const onVerifiedRef = useRef(onVerified)

  useEffect(() => {
    onVerifiedRef.current = onVerified
  }, [onVerified])

  const stopCamera = useCallback(() => {
    // Invalidate any in-flight async work (getUserMedia, model load, frame analysis)
    sessionIdRef.current += 1

    if (rafRef.current !== null) {
      cancelAnimationFrame(rafRef.current)
      rafRef.current = null
    }

    if (streamRef.current) {
      for (const track of streamRef.current.getTracks()) {
        try {
          track.stop()
        } catch {
          // Ignore track stop errors
        }
      }
      streamRef.current = null
    }

    if (videoRef.current) {
      try {
        videoRef.current.pause()
      } catch {
        // Ignore pause errors
      }
      videoRef.current.srcObject = null
    }
  }, [])

  // Guarantee zero camera light leak on unmount
  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
      stopCamera()
    }
  }, [stopCamera])

  // Reset verification state if the credential portrait changes
  useEffect(() => {
    stopCamera()
    refDescriptorRef.current = null
    setPhase('idle')
    setError(null)
    setTrackerState(null)
    setFaceCount(0)
    setMatchResult(null)
  }, [portraitSrc, stopCamera])

  // Start the throttled RAF analysis loop once scanning phase mounts the <video> element
  useEffect(() => {
    if (phase !== 'scanning') return
    const stream = streamRef.current
    const video = videoRef.current
    const engine = engineRef.current
    const refDescriptor = refDescriptorRef.current
    if (!stream || !video || !engine || !refDescriptor) return

    const activeSessionId = sessionIdRef.current
    const challenge = pickRandomLivenessChallenge()
    const tracker = createLivenessTracker(challenge)
    setTrackerState(tracker.getState())
    setFaceCount(0)

    let cancelled = false
    let inFlight = false
    let lastAnalyzedAt = 0

    video.srcObject = stream
    void video.play().catch(() => {
      // Autoplay play() may reject if stream stops immediately
    })

    const tick = (now: number) => {
      if (cancelled || !mountedRef.current || sessionIdRef.current !== activeSessionId) {
        return
      }

      if (!inFlight && now - lastAnalyzedAt >= ANALYSIS_INTERVAL_MS && video.readyState >= 2) {
        inFlight = true
        lastAnalyzedAt = now
        void engine
          .analyzeVideoFrame(video)
          .then((obs) => {
            if (cancelled || !mountedRef.current || sessionIdRef.current !== activeSessionId) {
              return
            }
            setFaceCount(obs.faceCount)
            const nextState = tracker.update(obs)
            setTrackerState(nextState)

            if (nextState.livenessPassed) {
              cancelled = true
              stopCamera()
              const result = evaluateFaceMatch(
                refDescriptor,
                nextState,
                DEFAULT_FACE_MATCH_THRESHOLD,
              )
              if (!mountedRef.current) return
              setMatchResult(result)
              if (result.matched) {
                setPhase('verified')
                onVerifiedRef.current(result)
              } else {
                setPhase('mismatch')
              }
            }
          })
          .catch((err) => {
            if (cancelled || !mountedRef.current || sessionIdRef.current !== activeSessionId) {
              return
            }
            cancelled = true
            stopCamera()
            setError(err instanceof Error ? err.message : 'Facial analysis failed.')
            setPhase('idle')
          })
          .finally(() => {
            inFlight = false
          })
      }

      if (!cancelled && mountedRef.current && sessionIdRef.current === activeSessionId) {
        rafRef.current = requestAnimationFrame(tick)
      }
    }

    rafRef.current = requestAnimationFrame(tick)

    return () => {
      cancelled = true
      if (rafRef.current !== null) {
        cancelAnimationFrame(rafRef.current)
        rafRef.current = null
      }
    }
  }, [phase, stopCamera])

  const startVerification = async () => {
    stopCamera()
    const currentSessionId = sessionIdRef.current
    setError(null)
    setMatchResult(null)
    setTrackerState(null)
    setFaceCount(0)
    setLoadingMessage('Requesting camera access…')
    setPhase('loading')

    let stream: MediaStream | null = null
    try {
      if (
        typeof navigator === 'undefined' ||
        !navigator.mediaDevices ||
        typeof navigator.mediaDevices.getUserMedia !== 'function'
      ) {
        throw new Error('Webcam access is unavailable in this browser context.')
      }

      stream = await navigator.mediaDevices.getUserMedia({
        video: {
          facingMode: 'user',
          width: { ideal: 480 },
          height: { ideal: 360 },
        },
        audio: false,
      })

      if (!mountedRef.current || sessionIdRef.current !== currentSessionId) {
        for (const track of stream.getTracks()) track.stop()
        return
      }

      streamRef.current = stream
      setLoadingMessage('Loading on-device face model…')

      if (!engineRef.current) {
        engineRef.current = createLocalFaceApiEngine()
      }
      await engineRef.current.loadModels()

      if (!mountedRef.current || sessionIdRef.current !== currentSessionId) {
        stopCamera()
        return
      }

      setLoadingMessage('Analyzing credential portrait…')
      const refDescriptor = await engineRef.current.extractReferenceDescriptor(portraitSrc)

      if (!mountedRef.current || sessionIdRef.current !== currentSessionId) {
        stopCamera()
        return
      }

      refDescriptorRef.current = refDescriptor
      setPhase('scanning')
    } catch (err) {
      if (stream) {
        for (const track of stream.getTracks()) {
          try {
            track.stop()
          } catch {
            // Ignore
          }
        }
      }
      stopCamera()
      if (!mountedRef.current) return
      setError(formatCameraError(err))
      setPhase('idle')
    }
  }

  const handleCancelClick = () => {
    stopCamera()
    setPhase('idle')
    setTrackerState(null)
    setFaceCount(0)
    if (onCancel) {
      onCancel()
    }
  }

  const isCenteredStepDone =
    trackerState?.phase === 'awaiting_challenge' || trackerState?.phase === 'passed'
  const isMultipleFaces = Boolean(trackerState?.multipleFacesDetected || faceCount > 1)

  const ovalClassName = [
    'tw-face-oval',
    isMultipleFaces
      ? 'tw-face-oval-warn'
      : isCenteredStepDone || (trackerState && trackerState.centerFrames > 0)
        ? 'tw-face-oval-centered'
        : '',
  ]
    .filter(Boolean)
    .join(' ')

  return (
    <section className="tw-card tw-face-panel tw-col" aria-label="On-device facial verification">
      {/* Compact side-by-side header */}
      <div className="tw-face-header">
        <img
          src={portraitSrc}
          alt={`${credentialTitle} portrait`}
          className="tw-portrait-thumb"
        />
        <div className="tw-col-sm" style={{ minWidth: 0, flex: 1 }}>
          <div className="tw-row-between" style={{ gap: 6 }}>
            <span className="tw-section-title" style={{ margin: 0 }}>
              Facial Verification
            </span>
            {phase === 'verified' && matchResult && (
              <span className="tw-badge tw-badge-success">
                Face verified ({Math.round(matchResult.confidencePct)}%)
              </span>
            )}
          </div>
          <div style={{ fontWeight: 700, fontSize: 13.5 }} className="tw-truncate">
            {credentialTitle}
          </div>
          <p className="tw-face-privacy">{FACE_MATCH_PRIVACY_NOTE}</p>
        </div>
      </div>

      {error && (
        <div className="tw-alert tw-alert-danger" role="alert">
          {error}
        </div>
      )}

      {/* Idle State */}
      {phase === 'idle' && (
        <div className="tw-row" style={{ gap: 8 }}>
          <button
            type="button"
            className="tw-btn tw-btn-primary tw-btn-flex"
            onClick={() => void startVerification()}
          >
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
              <path d="M23 19a2 2 0 0 1-2 2H3a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h4l2-3h6l2 3h4a2 2 0 0 1 2 2z" />
              <circle cx="12" cy="13" r="4" />
            </svg>
            Start Facial Verification
          </button>
          {onCancel && (
            <button
              type="button"
              className="tw-btn tw-btn-secondary"
              onClick={handleCancelClick}
            >
              Cancel
            </button>
          )}
        </div>
      )}

      {/* Loading Models / Portrait Descriptor */}
      {phase === 'loading' && (
        <div className="tw-card-muted tw-col" style={{ alignItems: 'center', padding: 18 }}>
          <div className="tw-row" style={{ justifyContent: 'center', color: 'var(--tw-text-secondary)' }}>
            <span className="tw-spinner" />
            <span style={{ fontWeight: 600 }}>{loadingMessage}</span>
          </div>
          <button
            type="button"
            className="tw-btn tw-btn-ghost tw-btn-sm"
            onClick={handleCancelClick}
          >
            Cancel
          </button>
        </div>
      )}

      {/* Live Camera Scanning + Active Liveness */}
      {phase === 'scanning' && (
        <div className="tw-col">
          <div className="tw-camera-frame">
            <video
              ref={videoRef}
              className="tw-camera-video"
              playsInline
              muted
              autoPlay
              aria-label="Live webcam preview"
            />
            <div className="tw-face-oval-overlay" aria-hidden="true">
              <div className={ovalClassName} />
            </div>
          </div>

          {isMultipleFaces && (
            <div className="tw-alert tw-alert-danger" role="alert">
              Only one face should be visible
            </div>
          )}

          <div className="tw-face-steps" aria-live="polite">
            <div
              className={`tw-face-step ${isCenteredStepDone ? 'tw-face-step-done' : 'tw-face-step-active'}`}
            >
              <span className="tw-face-step-num" aria-hidden="true">
                {isCenteredStepDone ? '✓' : '1'}
              </span>
              <span>Center your face inside the oval</span>
            </div>

            {trackerState && (
              <div
                className={`tw-face-step ${
                  trackerState.phase === 'passed'
                    ? 'tw-face-step-done'
                    : trackerState.phase === 'awaiting_challenge'
                      ? 'tw-face-step-active'
                      : 'tw-face-step-pending'
                }`}
              >
                <span className="tw-face-step-num" aria-hidden="true">
                  {trackerState.phase === 'passed' ? '✓' : '2'}
                </span>
                <span>{formatChallengeInstruction(trackerState.challenge)}</span>
              </div>
            )}
          </div>

          <button
            type="button"
            className="tw-btn tw-btn-secondary tw-btn-sm tw-btn-full"
            onClick={handleCancelClick}
          >
            Stop Camera
          </button>
        </div>
      )}

      {/* Verified Match Result */}
      {phase === 'verified' && matchResult && (
        <div className="tw-alert tw-alert-success" role="status">
          <div className="tw-alert-title">
            Face matched ({Math.round(matchResult.confidencePct)}% confidence)
          </div>
          <span>
            Live webcam and active liveness check matched the credential portrait on-device.
          </span>
        </div>
      )}

      {/* Mismatch Result */}
      {phase === 'mismatch' && matchResult && (
        <div className="tw-alert tw-alert-danger tw-col" role="alert">
          <div className="tw-alert-title">Face did not match credential portrait</div>
          <span>
            Ensure good lighting, remove obstructions, and look straight at the camera ({Math.round(matchResult.confidencePct)}% similarity).
          </span>
          <button
            type="button"
            className="tw-btn tw-btn-secondary tw-btn-sm"
            onClick={() => void startVerification()}
          >
            Try again
          </button>
        </div>
      )}
    </section>
  )
}
