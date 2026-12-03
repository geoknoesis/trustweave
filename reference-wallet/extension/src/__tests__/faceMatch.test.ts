import { existsSync, readdirSync, readFileSync, statSync } from 'node:fs'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { describe, expect, it } from 'vitest'
import {
  b64uEncodeString,
  generateEd25519KeyPair,
  publicKeyToDidKey,
  signJws,
} from '../lib/crypto'
import {
  BLINK_EAR_THRESHOLD,
  DEFAULT_FACE_MATCH_THRESHOLD,
  FACE_DESCRIPTOR_LENGTH,
  FACE_MATCH_PRIVACY_NOTE,
  TURN_LEFT_YAW_THRESHOLD,
  TURN_RIGHT_YAW_THRESHOLD,
  compareFaceDescriptors,
  computeEyeAspectRatio,
  computeYawRatio,
  createLocalFaceApiEngine,
  createLivenessTracker,
  distanceToConfidencePct,
  euclideanDistance,
  evaluateFaceMatch,
  type Point2D,
} from '../lib/faceMatch'
import {
  extractPortraitFromCredential,
  normalizePortraitSource,
} from '../lib/portraitExtract'
import { issueSdJwtVc } from '../lib/sdjwt'

const TEST_DIR = fileURLToPath(new URL('.', import.meta.url))
const EXTENSION_ROOT = resolve(TEST_DIR, '../..')
const PUBLIC_MODELS_DIR = resolve(EXTENSION_ROOT, 'public/models')

// Valid minimal base64 raster prefixes (lengths divisible by 4, >= 16 chars)
const SAMPLE_RAW_JPEG_B64 = '/9j/4AAQSkZJRgABAQAAAQABAAD/'
const SAMPLE_RAW_PNG_B64 = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAAB'
const SAMPLE_RAW_WEBP_B64 = 'UklGRh4AAABXRUJQVlA4TBEAAAAvAAAA'

function makeDescriptor(base: number, deltaIndex = 0, delta = 0): Float32Array {
  const vec = new Float32Array(FACE_DESCRIPTOR_LENGTH)
  vec.fill(base)
  vec[deltaIndex] += delta
  return vec
}

/**
 * Construct a synthetic 68-point facial landmark array for deterministic geometry tests.
 * - Left eye outer corner (36): `(100, 100)`, inner corner (39): `(130, 100)`
 * - Right eye inner corner (42): `(170, 100)`, outer corner (45): `(200, 100)`
 * - Eye span = 100 px, midpoint = `(150, 100)`
 * - Nose tip (30): `(150 + noseOffsetX, 130)` -> yawRatio = `noseOffsetX / 100`
 * - Each eye horizontal width = 30 px, vertical opening = `eyeHalfHeight * 2`
 *   -> EAR = `(2 * eyeHalfHeight + 2 * eyeHalfHeight) / (2 * 30) = eyeHalfHeight / 15`
 */
function make68Landmarks(opts?: {
  noseOffsetX?: number
  eyeHalfHeight?: number
  rollRadians?: number
}): Point2D[] {
  const noseOffsetX = opts?.noseOffsetX ?? 0
  const eyeHalfHeight = opts?.eyeHalfHeight ?? 4.5 // EAR = 0.30 (open)
  const roll = opts?.rollRadians ?? 0

  const pts: Point2D[] = Array.from({ length: 68 }, () => ({ x: 150, y: 120 }))

  // Nose tip (30)
  pts[30] = { x: 150 + noseOffsetX, y: 130 }

  // Left eye (36..41)
  pts[36] = { x: 100, y: 100 }
  pts[37] = { x: 110, y: 100 - eyeHalfHeight }
  pts[38] = { x: 120, y: 100 - eyeHalfHeight }
  pts[39] = { x: 130, y: 100 }
  pts[40] = { x: 120, y: 100 + eyeHalfHeight }
  pts[41] = { x: 110, y: 100 + eyeHalfHeight }

  // Right eye (42..47)
  pts[42] = { x: 170, y: 100 }
  pts[43] = { x: 180, y: 100 - eyeHalfHeight }
  pts[44] = { x: 190, y: 100 - eyeHalfHeight }
  pts[45] = { x: 200, y: 100 }
  pts[46] = { x: 190, y: 100 + eyeHalfHeight }
  pts[47] = { x: 180, y: 100 + eyeHalfHeight }

  if (roll !== 0) {
    const cx = 150
    const cy = 100
    const cos = Math.cos(roll)
    const sin = Math.sin(roll)
    return pts.map((p) => {
      const rx = p.x - cx
      const ry = p.y - cy
      return {
        x: cx + rx * cos - ry * sin,
        y: cy + rx * sin + ry * cos,
      }
    })
  }

  return pts
}

describe('portraitExtract', () => {
  it('extracts portrait from W3C VC 2.0 (vc-ld) across standard fields and image.id', () => {
    const vcPortrait = JSON.stringify({
      '@context': ['https://www.w3.org/ns/credentials/v2'],
      type: ['VerifiableCredential', 'DriverLicense'],
      credentialSubject: {
        id: 'did:key:zAlice',
        portrait: `data:image/jpeg;base64,${SAMPLE_RAW_JPEG_B64}`,
      },
    })
    expect(extractPortraitFromCredential(vcPortrait, 'vc-ld')).toBe(
      `data:image/jpeg;base64,${SAMPLE_RAW_JPEG_B64}`,
    )

    const vcImageObj = JSON.stringify({
      '@context': ['https://www.w3.org/ns/credentials/v2'],
      type: ['VerifiableCredential'],
      credentialSubject: {
        image: {
          id: 'https://issuer.example.org/portraits/alice.png',
          type: 'Image',
        },
      },
    })
    expect(extractPortraitFromCredential(vcImageObj, 'vc-ld')).toBe(
      'https://issuer.example.org/portraits/alice.png',
    )

    const vcArraySubject = JSON.stringify({
      credentialSubject: [
        { name: 'Alice' },
        { biometric_portrait: SAMPLE_RAW_PNG_B64 },
      ],
    })
    expect(extractPortraitFromCredential(vcArraySubject, 'vc-ld')).toBe(
      `data:image/png;base64,${SAMPLE_RAW_PNG_B64}`,
    )
  })

  it('extracts portrait from SD-JWT VC (vc+sd-jwt) disclosed and always-visible claims', () => {
    const issuerKeys = generateEd25519KeyPair()
    const holderKeys = generateEd25519KeyPair()
    const issuerDid = publicKeyToDidKey(issuerKeys.publicKey)
    const holderDid = publicKeyToDidKey(holderKeys.publicKey)

    const sdJwtDisclosed = issueSdJwtVc({
      issuerDid,
      issuerPrivateKey: issuerKeys.privateKey,
      issuerKid: `${issuerDid}#key-1`,
      holderDid,
      alwaysVisible: { given_name: 'Alice' },
      selectivelyDisclosable: [
        { name: 'portrait', value: SAMPLE_RAW_JPEG_B64 },
      ],
      vct: 'https://trustweave.example/vct/identity',
      now: 1700000000,
    })

    expect(extractPortraitFromCredential(sdJwtDisclosed, 'vc+sd-jwt')).toBe(
      `data:image/jpeg;base64,${SAMPLE_RAW_JPEG_B64}`,
    )

    const sdJwtAlwaysVisible = issueSdJwtVc({
      issuerDid,
      issuerPrivateKey: issuerKeys.privateKey,
      issuerKid: `${issuerDid}#key-1`,
      holderDid,
      alwaysVisible: {
        portrait_url: 'https://id.trustweave.example/faces/42.webp',
      },
      selectivelyDisclosable: [{ name: 'family_name', value: 'Smith' }],
      vct: 'https://trustweave.example/vct/identity',
      now: 1700000000,
    })

    expect(extractPortraitFromCredential(sdJwtAlwaysVisible, 'vc+sd-jwt')).toBe(
      'https://id.trustweave.example/faces/42.webp',
    )
  })

  it('extracts portrait from JWT VC (vc+jwt) in vc.credentialSubject and top-level claims', () => {
    const keys = generateEd25519KeyPair()
    const did = publicKeyToDidKey(keys.publicKey)

    const jwtVc = signJws(
      {
        iss: did,
        sub: did,
        vc: {
          type: ['VerifiableCredential'],
          credentialSubject: {
            photo: SAMPLE_RAW_PNG_B64,
          },
        },
      },
      keys.privateKey,
      `${did}#key-1`,
      'vc+jwt',
    )
    expect(extractPortraitFromCredential(jwtVc, 'vc+jwt')).toBe(
      `data:image/png;base64,${SAMPLE_RAW_PNG_B64}`,
    )

    const topLevelJwt = `${b64uEncodeString('{"alg":"EdDSA"}')}.${b64uEncodeString(
      JSON.stringify({ picture: 'https://cdn.example.com/user.jpg' }),
    )}.sig`
    expect(extractPortraitFromCredential(topLevelJwt, 'vc+jwt')).toBe(
      'https://cdn.example.com/user.jpg',
    )
  })

  it('normalizes raw base64 JPEG, PNG, and WebP strings and jpg data URLs', () => {
    expect(normalizePortraitSource(SAMPLE_RAW_JPEG_B64)).toBe(
      `data:image/jpeg;base64,${SAMPLE_RAW_JPEG_B64}`,
    )
    expect(normalizePortraitSource(SAMPLE_RAW_PNG_B64)).toBe(
      `data:image/png;base64,${SAMPLE_RAW_PNG_B64}`,
    )
    expect(normalizePortraitSource(SAMPLE_RAW_WEBP_B64)).toBe(
      `data:image/webp;base64,${SAMPLE_RAW_WEBP_B64}`,
    )
    expect(normalizePortraitSource(`data:image/jpg;base64,${SAMPLE_RAW_JPEG_B64}`)).toBe(
      `data:image/jpeg;base64,${SAMPLE_RAW_JPEG_B64}`,
    )
  })

  it('rejects javascript:, SVG data URLs, HTML data URLs, file:, and non-loopback http:// URLs', () => {
    const unsafeSamples = [
      'javascript:alert(1)',
      'JAVASCRIPT:fetch("https://evil.example")',
      'vbscript:msgbox(1)',
      'data:image/svg+xml;base64,PHN2ZyBvbmxvYWQ9YWxlcnQoMSk+PC9zdmc+',
      'data:image/svg+xml,<svg onload=alert(1)>',
      'data:text/html;base64,PHNjcmlwdD5hbGVydCgxKTwvc2NyaXB0Pg==',
      'file:///etc/passwd',
      'blob:https://example.com/1234',
      'http://evil.example.com/portrait.jpg',
      'https://user:pass@example.com/portrait.jpg',
      'not-a-url-or-base64',
    ]

    for (const sample of unsafeSamples) {
      expect(normalizePortraitSource(sample)).toBeNull()
      expect(normalizePortraitSource(sample, { allowHttp: true })).toBeNull()

      const vc = JSON.stringify({ credentialSubject: { portrait: sample } })
      expect(extractPortraitFromCredential(vc, 'vc-ld')).toBeNull()
      expect(extractPortraitFromCredential(vc, 'vc-ld', { allowHttp: true })).toBeNull()
    }

    // Loopback http:// rejected by default, allowed only with allowHttp: true
    expect(normalizePortraitSource('http://127.0.0.1:8080/alice.jpg')).toBeNull()
    expect(normalizePortraitSource('http://localhost:3000/alice.png')).toBeNull()
    expect(
      normalizePortraitSource('http://127.0.0.1:8080/alice.jpg', { allowHttp: true }),
    ).toBe('http://127.0.0.1:8080/alice.jpg')
    expect(
      normalizePortraitSource('http://localhost:3000/alice.png', { allowHttp: true }),
    ).toBe('http://localhost:3000/alice.png')
  })
})

describe('faceMatch descriptor math', () => {
  it('computes Euclidean distance accurately and validates 128-D vectors', () => {
    const a = makeDescriptor(0.1)
    const b = makeDescriptor(0.1)
    expect(euclideanDistance(a, b)).toBe(0)

    const c = makeDescriptor(0.1, 0, 0.3)
    const d = makeDescriptor(0.1, 1, 0.4)
    expect(euclideanDistance(c, d)).toBeCloseTo(0.5, 6)

    expect(() => euclideanDistance(new Float32Array(64), a)).toThrow(/128/)
    expect(() => euclideanDistance(a, new Float32Array(129))).toThrow(/128/)
    expect(() => euclideanDistance([1, 2, 3], [1, 2, 3])).toThrow(/128/)

    const bad = makeDescriptor(0.1)
    bad[5] = Number.NaN
    expect(() => euclideanDistance(a, bad)).toThrow(/non-finite/i)
  })

  it('maps distance to smooth monotonic confidence percentage', () => {
    const c0 = distanceToConfidencePct(0)
    const c20 = distanceToConfidencePct(0.2)
    const c40 = distanceToConfidencePct(0.4)
    const cThreshold = distanceToConfidencePct(DEFAULT_FACE_MATCH_THRESHOLD)
    const c70 = distanceToConfidencePct(0.7)
    const c120 = distanceToConfidencePct(1.2)

    expect(c0).toBe(100)
    expect(c20).toBeGreaterThan(c40)
    expect(c40).toBeGreaterThan(cThreshold)
    expect(cThreshold).toBe(50)
    expect(cThreshold).toBeGreaterThan(c70)
    expect(c70).toBeGreaterThan(c120)
    expect(c120).toBeGreaterThanOrEqual(0)
    expect(distanceToConfidencePct(Number.NaN)).toBe(0)
  })

  it('matches same person (< 0.55) and rejects different person (>= 0.55)', () => {
    const reference = makeDescriptor(0)
    const samePerson = makeDescriptor(0, 0, 0.32)
    const atBoundary = makeDescriptor(0, 0, DEFAULT_FACE_MATCH_THRESHOLD)
    const differentPerson = makeDescriptor(0, 0, 0.78)

    const matchRes = compareFaceDescriptors(reference, samePerson)
    expect(matchRes.matched).toBe(true)
    expect(matchRes.distance).toBeCloseTo(0.32, 5)
    expect(matchRes.confidencePct).toBeGreaterThan(80)

    const boundaryRes = compareFaceDescriptors(reference, atBoundary)
    expect(boundaryRes.matched).toBe(false)
    expect(boundaryRes.distance).toBeCloseTo(DEFAULT_FACE_MATCH_THRESHOLD, 5)
    expect(boundaryRes.confidencePct).toBe(50)

    const diffRes = compareFaceDescriptors(reference, differentPerson)
    expect(diffRes.matched).toBe(false)
    expect(diffRes.distance).toBeCloseTo(0.78, 5)
    expect(diffRes.confidencePct).toBeLessThan(20)
  })
})

describe('faceMatch facial geometry helpers', () => {
  it('computes yaw ratio for centered, turned left, turned right, and rolled heads', () => {
    const centered = make68Landmarks({ noseOffsetX: 0 })
    const slightlyOff = make68Landmarks({ noseOffsetX: 6 })
    const turnedLeft = make68Landmarks({ noseOffsetX: -22 })
    const turnedRight = make68Landmarks({ noseOffsetX: 24 })

    expect(Math.abs(computeYawRatio(centered))).toBeLessThanOrEqual(0.12)
    expect(computeYawRatio(centered)).toBeCloseTo(0, 5)
    expect(Math.abs(computeYawRatio(slightlyOff))).toBeLessThanOrEqual(0.12)
    expect(computeYawRatio(turnedLeft)).toBeLessThan(TURN_LEFT_YAW_THRESHOLD)
    expect(computeYawRatio(turnedRight)).toBeGreaterThan(TURN_RIGHT_YAW_THRESHOLD)

    // Roll-invariant projection: 15 deg head tilt with centered nose still near 0
    const tiltedCentered = make68Landmarks({ noseOffsetX: 0, rollRadians: Math.PI / 12 })
    expect(Math.abs(computeYawRatio(tiltedCentered))).toBeLessThanOrEqual(0.12)

    expect(() => computeYawRatio(centered.slice(0, 40))).toThrow(/68/)
  })

  it('computes eye aspect ratio distinguishing open eyes vs blink', () => {
    const openEyes = make68Landmarks({ eyeHalfHeight: 4.5 }) // EAR = 0.30
    const blinkingEyes = make68Landmarks({ eyeHalfHeight: 2.1 }) // EAR = 0.14

    expect(computeEyeAspectRatio(openEyes)).toBeCloseTo(0.3, 4)
    expect(computeEyeAspectRatio(openEyes)).toBeGreaterThan(BLINK_EAR_THRESHOLD)
    expect(computeEyeAspectRatio(blinkingEyes)).toBeCloseTo(0.14, 4)
    expect(computeEyeAspectRatio(blinkingEyes)).toBeLessThan(BLINK_EAR_THRESHOLD)

    expect(() => computeEyeAspectRatio(openEyes.slice(0, 67))).toThrow(/68/)
  })
})

describe('createLivenessTracker & evaluateFaceMatch', () => {
  it('rejects 0 faces and multiple faces, and requires >= 2 consecutive centered frames first', () => {
    const tracker = createLivenessTracker('turn_left')
    const d1 = makeDescriptor(0.1, 0, 0.05)
    const dBest = makeDescriptor(0.1, 0, 0.01)

    // No face
    let state = tracker.update({ detected: false, faceCount: 0 })
    expect(state.phase).toBe('awaiting_center')
    expect(state.livenessPassed).toBe(false)

    // Immediate turn_left without centering first must NOT pass
    state = tracker.update({
      detected: true,
      faceCount: 1,
      yawRatio: -0.25,
      descriptor: d1,
    })
    expect(state.phase).toBe('awaiting_center')
    expect(state.centerFrames).toBe(0)
    expect(state.livenessPassed).toBe(false)

    // 1 centered frame is not enough
    state = tracker.update({
      detected: true,
      faceCount: 1,
      yawRatio: 0.08,
      descriptor: d1,
    })
    expect(state.phase).toBe('awaiting_center')
    expect(state.centerFrames).toBe(1)

    // Interruption by 0 faces resets consecutive center frames
    state = tracker.update({ detected: false, faceCount: 0 })
    expect(state.centerFrames).toBe(0)

    // Two consecutive centered frames advance to awaiting_challenge
    state = tracker.update({
      detected: true,
      faceCount: 1,
      yawRatio: 0.07,
      descriptor: d1,
    })
    expect(state.phase).toBe('awaiting_center')
    state = tracker.update({
      detected: true,
      faceCount: 1,
      yawRatio: 0.01,
      descriptor: dBest,
    })
    expect(state.phase).toBe('awaiting_challenge')
    expect(state.livenessPassed).toBe(false)

    // Multiple faces mid-challenge resets tracker and flags multipleFacesDetected
    state = tracker.update({ detected: true, faceCount: 2 })
    expect(state.multipleFacesDetected).toBe(true)
    expect(state.phase).toBe('awaiting_center')
    expect(state.centerFrames).toBe(0)
    expect(state.bestDescriptor).toBeNull()

    // Re-center for 2 frames and complete turn_left
    tracker.update({ detected: true, faceCount: 1, yawRatio: 0.09, descriptor: d1 })
    tracker.update({ detected: true, faceCount: 1, yawRatio: 0.01, descriptor: dBest })
    state = tracker.update({ detected: true, faceCount: 1, yawRatio: -0.22, descriptor: d1 })

    expect(state.phase).toBe('passed')
    expect(state.livenessPassed).toBe(true)
    expect(state.challengeCompleted).toBe('turn_left')
    // Best descriptor should be the most frontal one (yaw 0.01), not yaw 0.09 or -0.22
    expect(state.bestDescriptor).not.toBeNull()
    expect(euclideanDistance(state.bestDescriptor!, dBest)).toBeCloseTo(0, 6)
  })

  it('completes turn_right challenge and evaluates FaceMatchResult cleanly', () => {
    const reference = makeDescriptor(0.25)
    const liveSame = makeDescriptor(0.25, 3, 0.2)
    const liveDifferent = makeDescriptor(0.25, 3, 0.9)

    const tracker = createLivenessTracker('turn_right')
    tracker.update({ detected: true, faceCount: 1, yawRatio: 0.03, descriptor: liveSame })
    const mid = tracker.update({
      detected: true,
      faceCount: 1,
      yawRatio: -0.02,
      descriptor: liveSame,
    })
    expect(mid.phase).toBe('awaiting_challenge')

    // Incomplete liveness must fail evaluateFaceMatch
    const incompleteResult = evaluateFaceMatch(reference, mid)
    expect(incompleteResult.matched).toBe(false)
    expect(incompleteResult.livenessPassed).toBe(false)

    const done = tracker.update({
      detected: true,
      faceCount: 1,
      yawRatio: 0.21,
      descriptor: liveDifferent,
    })
    expect(done.livenessPassed).toBe(true)
    expect(done.challengeCompleted).toBe('turn_right')

    const matchedRes = evaluateFaceMatch(reference, done)
    expect(matchedRes.matched).toBe(true)
    expect(matchedRes.livenessPassed).toBe(true)
    expect(matchedRes.challengeCompleted).toBe('turn_right')
    expect(matchedRes.distance).toBeCloseTo(0.2, 5)
    expect(matchedRes.confidencePct).toBeGreaterThan(90)

    const rejectedRes = evaluateFaceMatch(makeDescriptor(0.95), done)
    expect(rejectedRes.matched).toBe(false)
    expect(rejectedRes.livenessPassed).toBe(true)
  })

  it('completes blink challenge and blocks static closed-eye frames during centering', () => {
    const tracker = createLivenessTracker('blink')
    const desc = makeDescriptor(0.3)

    // Static closed-eye photo cannot advance past centering
    let state = tracker.update({
      detected: true,
      faceCount: 1,
      yawRatio: 0,
      eyeAspectRatio: 0.14,
      descriptor: desc,
    })
    expect(state.phase).toBe('awaiting_center')
    expect(state.centerFrames).toBe(0)

    // Two open-eye centered frames advance to awaiting_challenge
    tracker.update({
      detected: true,
      faceCount: 1,
      yawRatio: 0.02,
      eyeAspectRatio: 0.31,
      descriptor: desc,
    })
    state = tracker.update({
      detected: true,
      faceCount: 1,
      yawRatio: -0.01,
      eyeAspectRatio: 0.29,
      descriptor: desc,
    })
    expect(state.phase).toBe('awaiting_challenge')

    // Eyes still open -> not passed yet
    state = tracker.update({
      detected: true,
      faceCount: 1,
      yawRatio: 0,
      eyeAspectRatio: 0.28,
    })
    expect(state.livenessPassed).toBe(false)

    // Blink (< 0.21) -> passed!
    state = tracker.update({
      detected: true,
      faceCount: 1,
      yawRatio: 0,
      eyeAspectRatio: 0.15,
    })
    expect(state.phase).toBe('passed')
    expect(state.livenessPassed).toBe(true)
    expect(state.challengeCompleted).toBe('blink')
  })

  it('enforces offline local-only model URLs and exposes privacy note', () => {
    expect(FACE_MATCH_PRIVACY_NOTE).toMatch(/100% on-device/i)

    const defaultEngine = createLocalFaceApiEngine()
    expect(defaultEngine.modelsUrl).toBe('/models')
    expect(defaultEngine.isLoaded()).toBe(false)

    // chrome-extension:// URLs normalize to root-relative so face-api doesn't strip '//'
    const extEngine = createLocalFaceApiEngine('chrome-extension://aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/models/')
    expect(extEngine.modelsUrl).toBe('/models')

    expect(() => createLocalFaceApiEngine('https://cdn.example.com/models')).toThrow(/forbidden/i)
    expect(() => createLocalFaceApiEngine('http://evil.example.com/models')).toThrow(/forbidden/i)
  })
})

describe('bundled offline neural model weights (public/models)', () => {
  it('bundles only the 3 lean quantized models with all referenced shards on disk', () => {
    expect(existsSync(PUBLIC_MODELS_DIR)).toBe(true)

    const requiredManifests = [
      'tiny_face_detector_model-weights_manifest.json',
      'face_landmark_68_tiny_model-weights_manifest.json',
      'face_recognition_model-weights_manifest.json',
    ]

    const expectedFiles = new Set<string>(requiredManifests)

    for (const manifestName of requiredManifests) {
      const manifestPath = resolve(PUBLIC_MODELS_DIR, manifestName)
      expect(existsSync(manifestPath)).toBe(true)

      const manifest = JSON.parse(readFileSync(manifestPath, 'utf8')) as Array<{
        paths: string[]
      }>
      expect(Array.isArray(manifest)).toBe(true)
      expect(manifest.length).toBeGreaterThan(0)

      for (const group of manifest) {
        for (const shard of group.paths) {
          expectedFiles.add(shard)
          const shardPath = resolve(PUBLIC_MODELS_DIR, shard)
          expect(existsSync(shardPath)).toBe(true)
          expect(statSync(shardPath).size).toBeGreaterThan(1024)
        }
      }
    }

    const actualFiles = readdirSync(PUBLIC_MODELS_DIR)
    expect(new Set(actualFiles)).toEqual(expectedFiles)

    // Verify lean total footprint (~6.4–6.8 MB, strictly under 8 MB)
    const totalBytes = actualFiles.reduce(
      (sum, name) => sum + statSync(resolve(PUBLIC_MODELS_DIR, name)).size,
      0,
    )
    expect(totalBytes).toBeGreaterThan(6_000_000)
    expect(totalBytes).toBeLessThan(8_000_000)
  })
})
