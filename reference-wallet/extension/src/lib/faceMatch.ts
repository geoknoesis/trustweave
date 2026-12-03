/**
 * 100% On-Device Webcam Facial Recognition & Active Liveness Engine
 * for the TrustWeave Chrome Extension.
 *
 * Architecture:
 * - Pure geometry, descriptor math, and deterministic liveness state machine
 *   (zero DOM / GPU dependencies, 100% unit-testable in Node).
 * - Lazy-loaded `@vladmandic/face-api` browser runtime adapter (`await import(...)`)
 *   so TensorFlow.js & neural inference code is strictly code-split out of `popup.js`
 *   and `background.js` and loaded only when facial verification is started.
 * - Offline bundled quantized model weights loaded exclusively from local extension
 *   resources (`chrome.runtime.getURL('models')` or `'/models'`), preferring WebGL
 *   with pure-JS CPU fallback so strict MV3 CSP (`script-src 'self'; object-src 'self';`)
 *   is preserved without `'wasm-unsafe-eval'` or any remote network requests.
 */

export const DEFAULT_FACE_MATCH_THRESHOLD = 0.55
export const FACE_DESCRIPTOR_LENGTH = 128

export const FACE_MATCH_PRIVACY_NOTE =
  'Facial recognition runs 100% on-device. No camera frames or biometric templates ever leave your browser.'

export const CENTER_YAW_LIMIT = 0.18
export const TURN_LEFT_YAW_THRESHOLD = -0.14
export const TURN_RIGHT_YAW_THRESHOLD = 0.14
export const BLINK_EAR_THRESHOLD = 0.21
export const REQUIRED_CENTER_FRAMES = 2

export type LivenessChallenge = 'center' | 'turn_left' | 'turn_right' | 'blink'
export type ActiveLivenessChallenge = 'turn_left' | 'turn_right' | 'blink'

export interface Point2D {
  x: number
  y: number
}

export interface FaceObservation {
  detected: boolean
  faceCount: number
  descriptor?: Float32Array
  yawRatio?: number
  eyeAspectRatio?: number
  boxCoverage?: number
}

export interface FaceMatchResult {
  matched: boolean
  distance: number
  confidencePct: number
  threshold: number
  livenessPassed: boolean
  challengeCompleted: LivenessChallenge
  reason: string
}

export interface DescriptorComparison {
  matched: boolean
  distance: number
  confidencePct: number
}

export type LivenessPhase = 'awaiting_center' | 'awaiting_challenge' | 'passed'

export interface LivenessTrackerOptions {
  /** Consecutive centered single-face frames required before challenge starts (default: 2). */
  requiredCenterFrames?: number
  /** Maximum `|yawRatio|` accepted as a centered frontal pose (default: 0.18). */
  maxCenterYaw?: number
  /** Yaw threshold below which `turn_left` succeeds (default: -0.14). */
  turnLeftThreshold?: number
  /** Yaw threshold above which `turn_right` succeeds (default: +0.14). */
  turnRightThreshold?: number
  /** Eye Aspect Ratio below which `blink` succeeds (default: 0.21). */
  blinkEarThreshold?: number
}

export interface LivenessTrackerState {
  phase: LivenessPhase
  challenge: ActiveLivenessChallenge
  centerFrames: number
  requiredCenterFrames: number
  livenessPassed: boolean
  challengeCompleted: LivenessChallenge | null
  bestDescriptor: Float32Array | null
  bestFrontalYaw: number | null
  multipleFacesDetected: boolean
  statusMessage: string
}

export interface LivenessTracker {
  update(observation: FaceObservation): LivenessTrackerState
  getState(): LivenessTrackerState
  reset(): void
}

export interface LocalFaceApiEngine {
  readonly modelsUrl: string
  isLoaded(): boolean
  loadModels(): Promise<void>
  extractReferenceDescriptor(imageSrc: string): Promise<Float32Array>
  analyzeVideoFrame(video: HTMLVideoElement): Promise<FaceObservation>
}

// ---------------------------------------------------------------------------
// Pure Descriptor Math & Geometry Helpers
// ---------------------------------------------------------------------------

/**
 * Compute Euclidean distance between two 128-D face descriptors.
 * Validates that both vectors have exact length 128 and finite numeric values.
 */
export function euclideanDistance(
  a: Float32Array | number[],
  b: Float32Array | number[],
): number {
  if (a.length !== FACE_DESCRIPTOR_LENGTH || b.length !== FACE_DESCRIPTOR_LENGTH) {
    throw new Error(
      `Face descriptors must both have length ${FACE_DESCRIPTOR_LENGTH} (got ${a.length} and ${b.length}).`,
    )
  }

  let sumSq = 0
  for (let i = 0; i < FACE_DESCRIPTOR_LENGTH; i++) {
    const av = a[i]
    const bv = b[i]
    if (!Number.isFinite(av) || !Number.isFinite(bv)) {
      throw new Error(`Face descriptor contains a non-finite value at index ${i}.`)
    }
    const diff = av - bv
    sumSq += diff * diff
  }
  return Math.sqrt(sumSq)
}

/**
 * Map a 128-D Euclidean face distance to a smooth human-readable confidence percentage in `[0, 100]`.
 *
 * Calibrated so:
 * - `distance <= 0` -> `100`
 * - `distance === threshold` -> `50`
 * - `distance < threshold` -> strictly `> 50` (approaching 100 as distance -> 0)
 * - `distance > threshold` -> strictly `< 50` (approaching 0 as distance grows)
 */
export function distanceToConfidencePct(
  distance: number,
  threshold: number = DEFAULT_FACE_MATCH_THRESHOLD,
): number {
  if (!Number.isFinite(distance)) return 0
  if (distance <= 0) return 100

  const safeThreshold = Number.isFinite(threshold) && threshold > 0 ? threshold : DEFAULT_FACE_MATCH_THRESHOLD
  const steepness = 6 / safeThreshold
  const raw = 100 / (1 + Math.exp(steepness * (distance - safeThreshold)))
  const clamped = Math.max(0, Math.min(100, raw))
  return Math.round(clamped * 10) / 10
}

/**
 * Compare a reference 128-D credential portrait descriptor against a live webcam descriptor.
 * Standard FaceNet / ResNet match criterion: `distance < threshold` (default `0.55`).
 */
export function compareFaceDescriptors(
  reference: Float32Array | number[],
  live: Float32Array | number[],
  threshold: number = DEFAULT_FACE_MATCH_THRESHOLD,
): DescriptorComparison {
  const distance = euclideanDistance(reference, live)
  const confidencePct = distanceToConfidencePct(distance, threshold)
  return {
    matched: distance < threshold,
    distance,
    confidencePct,
  }
}

function pointDistance(a: Point2D, b: Point2D): number {
  return Math.hypot(a.x - b.x, a.y - b.y)
}

function assert68Landmarks(landmarks: ReadonlyArray<Point2D>): void {
  if (landmarks.length < 68) {
    throw new Error(`Expected 68 facial landmarks, got ${landmarks.length}.`)
  }
}

/**
 * Compute horizontal yaw ratio from standard 68-point facial landmarks using the
 * nose tip (index 30) relative to the left eye outer corner (index 36) and
 * right eye outer corner (index 45), projected onto the inter-ocular axis for roll invariance.
 *
 * Sign & magnitude convention:
 * - `|yawRatio| <= 0.12`: face centered
 * - `yawRatio < -0.14`: turned left
 * - `yawRatio > +0.14`: turned right
 */
export function computeYawRatio(landmarks: ReadonlyArray<Point2D>): number {
  assert68Landmarks(landmarks)

  const leftEyeOuter = landmarks[36]
  const rightEyeOuter = landmarks[45]
  const noseTip = landmarks[30]

  const dx = rightEyeOuter.x - leftEyeOuter.x
  const dy = rightEyeOuter.y - leftEyeOuter.y
  const eyeSpan = Math.hypot(dx, dy)
  if (eyeSpan < 1e-6) {
    return 0
  }

  const eyeMidX = (leftEyeOuter.x + rightEyeOuter.x) / 2
  const eyeMidY = (leftEyeOuter.y + rightEyeOuter.y) / 2
  const ux = dx / eyeSpan
  const uy = dy / eyeSpan

  const projectedOffset = (noseTip.x - eyeMidX) * ux + (noseTip.y - eyeMidY) * uy
  return projectedOffset / eyeSpan
}

function singleEyeAspectRatio(
  p1: Point2D,
  p2: Point2D,
  p3: Point2D,
  p4: Point2D,
  p5: Point2D,
  p6: Point2D,
): number {
  const horizontal = pointDistance(p1, p4)
  if (horizontal < 1e-6) return 0
  const verticalA = pointDistance(p2, p6)
  const verticalB = pointDistance(p3, p5)
  return (verticalA + verticalB) / (2 * horizontal)
}

/**
 * Compute average 6-point Eye Aspect Ratio (EAR) across left (36..41) and right (42..47)
 * eyes from standard 68-point facial landmarks.
 *
 * Typical open eyes: `~0.25–0.35`. Blink / closed eyes: `< 0.21`.
 */
export function computeEyeAspectRatio(landmarks: ReadonlyArray<Point2D>): number {
  assert68Landmarks(landmarks)

  const leftEar = singleEyeAspectRatio(
    landmarks[36],
    landmarks[37],
    landmarks[38],
    landmarks[39],
    landmarks[40],
    landmarks[41],
  )
  const rightEar = singleEyeAspectRatio(
    landmarks[42],
    landmarks[43],
    landmarks[44],
    landmarks[45],
    landmarks[46],
    landmarks[47],
  )

  return (leftEar + rightEar) / 2
}

// ---------------------------------------------------------------------------
// Deterministic Active Liveness State Machine
// ---------------------------------------------------------------------------

function challengePrompt(challenge: ActiveLivenessChallenge): string {
  switch (challenge) {
    case 'turn_left':
      return 'Slowly turn your head to the left.'
    case 'turn_right':
      return 'Slowly turn your head to the right.'
    case 'blink':
      return 'Blink both eyes clearly.'
  }
}

/**
 * Select a random active liveness challenge using Web Crypto CSPRNG when available.
 */
export function pickRandomLivenessChallenge(): ActiveLivenessChallenge {
  const choices: ActiveLivenessChallenge[] = ['turn_left', 'turn_right', 'blink']
  if (typeof globalThis.crypto !== 'undefined' && typeof globalThis.crypto.getRandomValues === 'function') {
    const buf = new Uint32Array(1)
    globalThis.crypto.getRandomValues(buf)
    return choices[buf[0] % choices.length]
  }
  return choices[Math.floor(Math.random() * choices.length)]
}

/**
 * Create a deterministic two-step active liveness tracker:
 *
 * 1. `awaiting_center`: Requires a single centered face (`faceCount === 1`, `|yawRatio| <= 0.18`)
 *    for at least `requiredCenterFrames` (default 2) consecutive frames. Rejects 0 faces and
 *    multiple faces, and captures the most frontal 128-D descriptor seen.
 * 2. `awaiting_challenge`: Requires the single face to complete the active challenge
 *    (`turn_left`, `turn_right`, or `blink`), then transitions to `passed` with
 *    `livenessPassed = true` and the best frontal 128-D descriptor.
 */
export function createLivenessTracker(
  challenge: ActiveLivenessChallenge,
  options?: LivenessTrackerOptions,
): LivenessTracker {
  const requiredCenterFrames = Math.max(1, options?.requiredCenterFrames ?? REQUIRED_CENTER_FRAMES)
  const maxCenterYaw = options?.maxCenterYaw ?? CENTER_YAW_LIMIT
  const turnLeftThreshold = options?.turnLeftThreshold ?? TURN_LEFT_YAW_THRESHOLD
  const turnRightThreshold = options?.turnRightThreshold ?? TURN_RIGHT_YAW_THRESHOLD
  const blinkEarThreshold = options?.blinkEarThreshold ?? BLINK_EAR_THRESHOLD

  let phase: LivenessPhase = 'awaiting_center'
  let centerFrames = 0
  let livenessPassed = false
  let challengeCompleted: LivenessChallenge | null = null
  let bestDescriptor: Float32Array | null = null
  let bestFrontalYaw: number | null = null
  let multipleFacesDetected = false
  let statusMessage = 'Look straight at the camera and center your face.'

  function snapshot(): LivenessTrackerState {
    return {
      phase,
      challenge,
      centerFrames,
      requiredCenterFrames,
      livenessPassed,
      challengeCompleted,
      bestDescriptor: bestDescriptor ? new Float32Array(bestDescriptor) : null,
      bestFrontalYaw,
      multipleFacesDetected,
      statusMessage,
    }
  }

  function recordFrontalDescriptor(obs: FaceObservation): void {
    if (!obs.descriptor || obs.descriptor.length !== FACE_DESCRIPTOR_LENGTH) return
    const absYaw = obs.yawRatio !== undefined && Number.isFinite(obs.yawRatio)
      ? Math.abs(obs.yawRatio)
      : Number.POSITIVE_INFINITY

    if (absYaw <= maxCenterYaw) {
      if (bestFrontalYaw === null || absYaw < bestFrontalYaw) {
        bestDescriptor = new Float32Array(obs.descriptor)
        bestFrontalYaw = absYaw
      }
    } else if (bestDescriptor === null) {
      // Fallback if no frontal frame carried a descriptor yet
      bestDescriptor = new Float32Array(obs.descriptor)
      bestFrontalYaw = Number.isFinite(absYaw) ? absYaw : null
    }
  }

  function update(obs: FaceObservation): LivenessTrackerState {
    if (phase === 'passed') {
      return snapshot()
    }

    if (!obs.detected || obs.faceCount <= 0) {
      multipleFacesDetected = false
      if (phase === 'awaiting_center') {
        centerFrames = 0
      }
      statusMessage = 'No face detected. Position your face inside the frame.'
      return snapshot()
    }

    if (obs.faceCount > 1) {
      multipleFacesDetected = true
      // Reset progress when multiple faces appear to prevent hand-off / spoofing
      phase = 'awaiting_center'
      centerFrames = 0
      bestDescriptor = null
      bestFrontalYaw = null
      statusMessage = 'Multiple faces detected. Only one person may be in view.'
      return snapshot()
    }

    multipleFacesDetected = false
    recordFrontalDescriptor(obs)

    if (phase === 'awaiting_center') {
      const yaw = obs.yawRatio
      const isCentered = yaw !== undefined && Number.isFinite(yaw) && Math.abs(yaw) <= maxCenterYaw
      // For blink challenges, ensure eyes start open if EAR is reported (blocks static closed-eye photos)
      const eyesOpenForBlink =
        challenge !== 'blink' ||
        obs.eyeAspectRatio === undefined ||
        (Number.isFinite(obs.eyeAspectRatio) && obs.eyeAspectRatio >= blinkEarThreshold)

      if (!isCentered) {
        centerFrames = 0
        statusMessage = 'Center your face and look straight ahead.'
        return snapshot()
      }

      if (!eyesOpenForBlink) {
        centerFrames = 0
        statusMessage = 'Open your eyes and look straight ahead.'
        return snapshot()
      }

      centerFrames += 1
      if (centerFrames >= requiredCenterFrames) {
        phase = 'awaiting_challenge'
        statusMessage = challengePrompt(challenge)
      } else {
        statusMessage = 'Hold steady, looking straight ahead...'
      }
      return snapshot()
    }

    // phase === 'awaiting_challenge'
    let passed = false
    if (challenge === 'turn_left') {
      passed = obs.yawRatio !== undefined && Number.isFinite(obs.yawRatio) && obs.yawRatio < turnLeftThreshold
    } else if (challenge === 'turn_right') {
      passed = obs.yawRatio !== undefined && Number.isFinite(obs.yawRatio) && obs.yawRatio > turnRightThreshold
    } else if (challenge === 'blink') {
      passed =
        obs.eyeAspectRatio !== undefined &&
        Number.isFinite(obs.eyeAspectRatio) &&
        obs.eyeAspectRatio < blinkEarThreshold
    }

    if (passed) {
      phase = 'passed'
      livenessPassed = true
      challengeCompleted = challenge
      statusMessage = 'Liveness check passed.'
    } else {
      statusMessage = challengePrompt(challenge)
    }

    return snapshot()
  }

  function reset(): void {
    phase = 'awaiting_center'
    centerFrames = 0
    livenessPassed = false
    challengeCompleted = null
    bestDescriptor = null
    bestFrontalYaw = null
    multipleFacesDetected = false
    statusMessage = 'Look straight at the camera and center your face.'
  }

  return {
    update,
    getState: snapshot,
    reset,
  }
}

/**
 * Combine a completed liveness tracker state with a reference portrait descriptor into a
 * structured `FaceMatchResult`.
 */
export function evaluateFaceMatch(
  referenceDescriptor: Float32Array | number[],
  trackerState: LivenessTrackerState,
  threshold: number = DEFAULT_FACE_MATCH_THRESHOLD,
): FaceMatchResult {
  if (!trackerState.livenessPassed || !trackerState.challengeCompleted) {
    return {
      matched: false,
      distance: Number.POSITIVE_INFINITY,
      confidencePct: 0,
      threshold,
      livenessPassed: false,
      challengeCompleted: 'center',
      reason: 'Active liveness check has not been completed.',
    }
  }

  if (!trackerState.bestDescriptor) {
    return {
      matched: false,
      distance: Number.POSITIVE_INFINITY,
      confidencePct: 0,
      threshold,
      livenessPassed: true,
      challengeCompleted: trackerState.challengeCompleted,
      reason: 'No frontal face descriptor was captured during liveness check.',
    }
  }

  const comparison = compareFaceDescriptors(
    referenceDescriptor,
    trackerState.bestDescriptor,
    threshold,
  )

  return {
    matched: comparison.matched,
    distance: comparison.distance,
    confidencePct: comparison.confidencePct,
    threshold,
    livenessPassed: true,
    challengeCompleted: trackerState.challengeCompleted,
    reason: comparison.matched
      ? `Face matched credential portrait (${comparison.confidencePct}% confidence, distance ${comparison.distance.toFixed(3)} < ${threshold}).`
      : `Face did not match credential portrait (${comparison.confidencePct}% confidence, distance ${comparison.distance.toFixed(3)} >= ${threshold}).`,
  }
}

// ---------------------------------------------------------------------------
// Browser Runtime Adapter (Lazy-Loaded @vladmandic/face-api, 100% Offline)
// ---------------------------------------------------------------------------

/**
 * Resolve the local root-relative path for bundled face-api model weights.
 *
 * Uses `/models` rather than `chrome-extension://<id>/models` because
 * `@vladmandic/face-api`'s `getModelUris()` only strips/restores `http://` and
 * `https://` prefixes and collapses `chrome-extension://` into an invalid
 * single-slash `chrome-extension:/` URL. Root-relative `/models` resolves
 * natively on the extension page's own `chrome-extension://<id>` origin.
 */
export function resolveDefaultModelsUrl(): string {
  return '/models'
}

function assertLocalModelsUrl(url: string): string {
  const trimmed = url.trim().replace(/\/+$/, '')
  if (!trimmed) {
    throw new Error('Model URL cannot be empty.')
  }
  if (/^https?:\/\//i.test(trimmed)) {
    throw new Error(
      `Remote model URL "${trimmed}" is forbidden. Models must be loaded locally from extension assets.`,
    )
  }
  // Normalize `chrome-extension://<id>/models` to root-relative `/models` so
  // face-api's URI splitter does not strip the `//` scheme separator.
  if (/^chrome-extension:\/\/[^/]+\//i.test(trimmed)) {
    return new URL(trimmed).pathname.replace(/\/+$/, '') || '/models'
  }
  return trimmed
}

function loadHtmlImage(src: string): Promise<HTMLImageElement> {
  return new Promise((resolve, reject) => {
    const img = new Image()
    if (!src.startsWith('data:')) {
      img.crossOrigin = 'anonymous'
    }
    img.onload = () => {
      if (typeof img.decode === 'function') {
        img.decode().then(
          () => resolve(img),
          () => resolve(img),
        )
      } else {
        resolve(img)
      }
    }
    img.onerror = () => {
      reject(new Error('Failed to load credential portrait image for on-device face matching.'))
    }
    img.src = src
  })
}

type FaceApiModule = typeof import('@vladmandic/face-api')

interface TfRuntimeBackendApi {
  setBackend?: (backendName: string) => Promise<boolean>
  ready?: () => Promise<void>
}

/**
 * Create an on-device `@vladmandic/face-api` runtime engine.
 *
 * `@vladmandic/face-api` is imported dynamically on first `loadModels()` call so Vite
 * code-splits TensorFlow.js out of `popup.js` and `background.js`.
 */
export function createLocalFaceApiEngine(modelsUrl?: string): LocalFaceApiEngine {
  const resolvedModelsUrl = assertLocalModelsUrl(modelsUrl ?? resolveDefaultModelsUrl())

  let faceapiRef: FaceApiModule | null = null
  let loadPromise: Promise<void> | null = null
  let loaded = false

  async function ensureLoaded(): Promise<FaceApiModule> {
    if (loaded && faceapiRef) {
      return faceapiRef
    }
    if (!loadPromise) {
      loadPromise = (async () => {
        const faceapi = await import('@vladmandic/face-api')
        const tfRuntime = faceapi.tf as unknown as TfRuntimeBackendApi

        // Prefer WebGL GPU acceleration, fall back to pure-JS CPU.
        // Deliberately avoids the WASM backend so strict MV3 CSP (`script-src 'self'`)
        // works without `'wasm-unsafe-eval'` and without any external CDN requests.
        if (typeof tfRuntime.setBackend === 'function') {
          try {
            const webglOk = await tfRuntime.setBackend('webgl')
            if (!webglOk) {
              await tfRuntime.setBackend('cpu')
            }
          } catch {
            await tfRuntime.setBackend('cpu')
          }
        }
        if (typeof tfRuntime.ready === 'function') {
          await tfRuntime.ready()
        }

        await Promise.all([
          faceapi.nets.tinyFaceDetector.loadFromUri(resolvedModelsUrl),
          faceapi.nets.faceLandmark68TinyNet.loadFromUri(resolvedModelsUrl),
          faceapi.nets.faceRecognitionNet.loadFromUri(resolvedModelsUrl),
        ])

        faceapiRef = faceapi
        loaded = true
      })().catch((err) => {
        loadPromise = null
        loaded = false
        throw err
      })
    }

    await loadPromise
    return faceapiRef!
  }

  async function extractReferenceDescriptor(imageSrc: string): Promise<Float32Array> {
    const faceapi = await ensureLoaded()
    const img = await loadHtmlImage(imageSrc)

    const options = new faceapi.TinyFaceDetectorOptions({
      inputSize: 320,
      scoreThreshold: 0.45,
    })

    const results = await faceapi
      .detectAllFaces(img, options)
      .withFaceLandmarks(true)
      .withFaceDescriptors()

    if (results.length === 0) {
      throw new Error('No face detected in the credential portrait.')
    }
    if (results.length > 1) {
      throw new Error(
        `Multiple faces (${results.length}) detected in the credential portrait; a single face is required.`,
      )
    }

    return new Float32Array(results[0].descriptor)
  }

  async function analyzeVideoFrame(video: HTMLVideoElement): Promise<FaceObservation> {
    const faceapi = await ensureLoaded()

    if (video.readyState < 2 || video.videoWidth <= 0 || video.videoHeight <= 0) {
      return { detected: false, faceCount: 0 }
    }

    const options = new faceapi.TinyFaceDetectorOptions({
      inputSize: 224,
      scoreThreshold: 0.5,
    })

    const results = await faceapi
      .detectAllFaces(video, options)
      .withFaceLandmarks(true)
      .withFaceDescriptors()

    if (results.length === 0) {
      return { detected: false, faceCount: 0 }
    }

    if (results.length > 1) {
      return {
        detected: true,
        faceCount: results.length,
      }
    }

    const det = results[0]
    const positions = det.landmarks.positions
    const yawRatio = computeYawRatio(positions)
    const eyeAspectRatio = computeEyeAspectRatio(positions)
    const box = det.detection.box
    const frameArea = video.videoWidth * video.videoHeight
    const boxCoverage =
      frameArea > 0 ? Math.max(0, Math.min(1, (box.width * box.height) / frameArea)) : 0

    return {
      detected: true,
      faceCount: 1,
      descriptor: new Float32Array(det.descriptor),
      yawRatio,
      eyeAspectRatio,
      boxCoverage,
    }
  }

  return {
    modelsUrl: resolvedModelsUrl,
    isLoaded: () => loaded,
    loadModels: async () => {
      await ensureLoaded()
    },
    extractReferenceDescriptor,
    analyzeVideoFrame,
  }
}
