/**
 * Portrait extraction and sanitization across TrustWeave Verifiable Credential formats
 * (`vc+sd-jwt`, `vc+jwt`, and `vc-ld` / W3C VC 2.0).
 *
 * Security invariants:
 * - Only safe raster image data URLs (`image/jpeg`, `image/jpg`, `image/png`, `image/webp`)
 *   and `https://` URLs (plus `http://127.0.0.1` / `http://localhost` when explicitly allowed)
 *   are accepted.
 * - Rejects `javascript:`, `vbscript:`, `data:image/svg+xml`, `data:text/html`, `file:`,
 *   `blob:`, and arbitrary `http://` URLs.
 */
import { b64uDecodeString } from './crypto'
import { decodeSdJwtVc } from './sdjwt'

export type PortraitCredentialFormat = 'vc+jwt' | 'vc+sd-jwt' | 'vc-ld'

export interface PortraitExtractOptions {
  /** Allow loopback `http://127.0.0.1` / `http://localhost` / `http://[::1]` URLs (local dev only). */
  allowHttp?: boolean
}

const PORTRAIT_FIELD_NAMES = [
  'portrait',
  'biometric_portrait',
  'face',
  'picture',
  'photo',
  'portraitUrl',
  'portrait_url',
  'image',
] as const

const IMAGE_OBJECT_URL_KEYS = ['id', 'url', 'contentUrl', 'dataUrl', 'src'] as const

const SAFE_RASTER_DATA_URL = /^data:image\/(jpeg|jpg|png|webp);base64,([A-Za-z0-9+/=\s]+)$/i
const CLEAN_BASE64 = /^[A-Za-z0-9+/]+={0,2}$/

const LOOPBACK_HOSTS = new Set(['127.0.0.1', 'localhost', '[::1]', '::1'])

function isRecord(value: unknown): value is Record<string, unknown> {
  return Boolean(value) && typeof value === 'object' && !Array.isArray(value)
}

/**
 * Validate and normalize a single candidate portrait value into a safe image source URL
 * (`data:image/<raster>;base64,...` or `https://...`, or loopback `http://` when `allowHttp` is true).
 * Returns `null` if the value is missing, unrecognized, or uses an unsafe scheme/MIME type.
 */
export function normalizePortraitSource(
  raw: unknown,
  options?: PortraitExtractOptions,
): string | null {
  if (typeof raw === 'string') {
    const trimmed = raw.trim()
    if (!trimmed) return null

    // 1. Existing raster data URL
    const dataMatch = SAFE_RASTER_DATA_URL.exec(trimmed)
    if (dataMatch) {
      const mimeSubtype = dataMatch[1].toLowerCase() === 'jpg' ? 'jpeg' : dataMatch[1].toLowerCase()
      const compactB64 = dataMatch[2].replace(/\s+/g, '')
      if (compactB64.length >= 4 && compactB64.length % 4 === 0 && CLEAN_BASE64.test(compactB64)) {
        return `data:image/${mimeSubtype};base64,${compactB64}`
      }
      return null
    }

    // Explicitly reject any other data: URI (e.g. data:image/svg+xml, data:text/html)
    if (/^data:/i.test(trimmed)) {
      return null
    }

    // 2. Raw base64-encoded raster bytes (JPEG `/9j/`, PNG `iVBOR`, WebP `UklGR`)
    const compactRaw = trimmed.replace(/\s+/g, '')
    if (
      compactRaw.length >= 16 &&
      compactRaw.length % 4 === 0 &&
      CLEAN_BASE64.test(compactRaw)
    ) {
      if (compactRaw.startsWith('/9j/')) {
        return `data:image/jpeg;base64,${compactRaw}`
      }
      if (compactRaw.startsWith('iVBOR')) {
        return `data:image/png;base64,${compactRaw}`
      }
      if (compactRaw.startsWith('UklGR')) {
        return `data:image/webp;base64,${compactRaw}`
      }
    }

    // 3. Safe HTTP(S) URL
    let parsed: URL
    try {
      parsed = new URL(trimmed)
    } catch {
      return null
    }

    if (parsed.username || parsed.password) {
      return null
    }

    if (parsed.protocol === 'https:') {
      return parsed.toString()
    }

    if (
      options?.allowHttp === true &&
      parsed.protocol === 'http:' &&
      LOOPBACK_HOSTS.has(parsed.hostname.toLowerCase())
    ) {
      return parsed.toString()
    }

    return null
  }

  // Handle schema.org / W3C VC ImageObject `{ id: "...", type: "Image" }` shapes
  if (isRecord(raw)) {
    for (const key of IMAGE_OBJECT_URL_KEYS) {
      if (Object.hasOwn(raw, key)) {
        const normalized = normalizePortraitSource(raw[key], options)
        if (normalized) return normalized
      }
    }
  }

  return null
}

function findPortraitInObject(
  obj: unknown,
  options?: PortraitExtractOptions,
): string | null {
  if (!isRecord(obj)) return null

  for (const field of PORTRAIT_FIELD_NAMES) {
    if (Object.hasOwn(obj, field)) {
      const normalized = normalizePortraitSource(obj[field], options)
      if (normalized) return normalized
    }
  }

  return null
}

function findPortraitInSubject(
  subject: unknown,
  options?: PortraitExtractOptions,
): string | null {
  if (Array.isArray(subject)) {
    for (const item of subject) {
      const found = findPortraitInObject(item, options)
      if (found) return found
    }
    return null
  }
  return findPortraitInObject(subject, options)
}

function extractFromVcDocument(
  doc: Record<string, unknown>,
  options?: PortraitExtractOptions,
): string | null {
  if (Object.hasOwn(doc, 'credentialSubject')) {
    const fromSubject = findPortraitInSubject(doc.credentialSubject, options)
    if (fromSubject) return fromSubject
  }
  return findPortraitInObject(doc, options)
}

function decodeJwtPayload(jwt: string): Record<string, unknown> | null {
  const parts = jwt.split('.')
  if (parts.length !== 3 || !parts[1]) return null
  try {
    const parsed: unknown = JSON.parse(b64uDecodeString(parts[1]))
    return isRecord(parsed) ? parsed : null
  } catch {
    return null
  }
}

/**
 * Extract a sanitized portrait image source (`data:image/...` or safe URL) from a
 * TrustWeave Verifiable Credential in `vc+sd-jwt`, `vc+jwt`, or `vc-ld` format.
 *
 * Returns `null` if the credential is malformed, contains no portrait claim, or
 * only contains unsafe/unsupported image URLs.
 */
export function extractPortraitFromCredential(
  credential: string,
  format: PortraitCredentialFormat,
  options?: PortraitExtractOptions,
): string | null {
  if (typeof credential !== 'string' || !credential.trim()) {
    return null
  }

  if (format === 'vc-ld') {
    let parsed: unknown
    try {
      parsed = JSON.parse(credential)
    } catch {
      return null
    }
    if (!isRecord(parsed)) return null
    return extractFromVcDocument(parsed, options)
  }

  if (format === 'vc+jwt') {
    const payload = decodeJwtPayload(credential.trim())
    if (!payload) return null

    if (isRecord(payload.vc)) {
      const fromVc = extractFromVcDocument(payload.vc, options)
      if (fromVc) return fromVc
    }
    return extractFromVcDocument(payload, options)
  }

  if (format === 'vc+sd-jwt') {
    let decoded: ReturnType<typeof decodeSdJwtVc>
    try {
      decoded = decodeSdJwtVc(credential.trim())
    } catch {
      return null
    }

    // 1. Check selectively disclosed claims (in priority order of standard portrait fields)
    const disclosedMap: Record<string, unknown> = {}
    for (const d of decoded.disclosures) {
      disclosedMap[d.name] = d.value
    }

    if (Object.hasOwn(disclosedMap, 'credentialSubject')) {
      const fromDisclosedSubject = findPortraitInSubject(disclosedMap.credentialSubject, options)
      if (fromDisclosedSubject) return fromDisclosedSubject
    }

    const fromDisclosed = findPortraitInObject(disclosedMap, options)
    if (fromDisclosed) return fromDisclosed

    // 2. Check always-visible claims in the issuer JWT payload
    if (isRecord(decoded.issuerPayload.vc)) {
      const fromVc = extractFromVcDocument(decoded.issuerPayload.vc, options)
      if (fromVc) return fromVc
    }
    return extractFromVcDocument(decoded.issuerPayload, options)
  }

  return null
}
