/**
 * Page & QR candidate extraction helpers for activeTab scanning in the TrustWeave Chrome Extension.
 */
import jsQR from 'jsqr'
import { classifyIncomingPayload } from './ingress'

export interface PageScanData {
  pageUrl: string
  pageOrigin?: string
  links: string[]
  textSnippets: string[]
  qrDataUrls?: string[]
}

export interface CandidateUri {
  uri: string
  kind: 'credential-offer' | 'presentation-request'
  source: 'page-url' | 'link' | 'text' | 'qr'
}

const URI_PATTERNS = [
  /openid-credential-offer:\/\/[^\s"'<>]+/gi,
  /openid4vp:\/\/[^\s"'<>]+/gi,
  /https?:\/\/[^\s"'<>]+\/claim\/[A-Za-z0-9._~%-]+/gi,
]

function stripTrailingPunctuation(raw: string): string {
  return raw.replace(/[.,;:!?)\]}]+$/, '').trim()
}

function tryClassifyCandidate(
  raw: string,
  source: CandidateUri['source'],
  seen: Set<string>,
  out: CandidateUri[],
): void {
  const cleaned = stripTrailingPunctuation(raw)
  if (!cleaned || seen.has(cleaned)) return
  const classified = classifyIncomingPayload(cleaned)
  if (classified.kind === 'credential-offer' || classified.kind === 'presentation-request') {
    seen.add(cleaned)
    out.push({ uri: cleaned, kind: classified.kind, source })
  }
}

/**
 * Extract, classify, and deduplicate all TrustWeave / OpenID4VCI / OpenID4VP candidate URIs
 * from scraped active-tab page data.
 */
export function extractCandidateUrisFromPageData(data: {
  pageUrl: string
  links: string[]
  textSnippets: string[]
}): CandidateUri[] {
  const seen = new Set<string>()
  const out: CandidateUri[] = []

  if (data.pageUrl) {
    tryClassifyCandidate(data.pageUrl, 'page-url', seen, out)
  }

  for (const link of data.links) {
    if (typeof link !== 'string') continue
    tryClassifyCandidate(link, 'link', seen, out)
  }

  for (const snippet of data.textSnippets) {
    if (typeof snippet !== 'string') continue
    tryClassifyCandidate(snippet, 'text', seen, out)
    for (const re of URI_PATTERNS) {
      re.lastIndex = 0
      let match: RegExpExecArray | null
      while ((match = re.exec(snippet)) !== null) {
        tryClassifyCandidate(match[0], 'text', seen, out)
      }
    }
  }

  return out
}

/**
 * Decode a QR code synchronously from raw RGBA pixel data using `jsqr`.
 */
export function decodeQrFromImageData(
  rgba: Uint8ClampedArray,
  width: number,
  height: number,
): string | null {
  if (width <= 0 || height <= 0 || rgba.length < width * height * 4) {
    return null
  }
  const result = jsQR(rgba, width, height, { inversionAttempts: 'attemptBoth' })
  return result?.data?.trim() || null
}

interface BarcodeDetectorLike {
  detect(source: ImageBitmapSource): Promise<Array<{ rawValue?: string }>>
}

/**
 * Decode a QR code from an image data URL in a browser/extension popup context.
 * Uses Chrome's native `BarcodeDetector` when available and falls back to `jsqr`.
 */
export async function decodeQrFromDataUrl(dataUrl: string): Promise<string | null> {
  if (typeof document === 'undefined' || !dataUrl.startsWith('data:image/')) {
    return null
  }
  const img = await new Promise<HTMLImageElement | null>((resolve) => {
    const el = new Image()
    el.onload = () => resolve(el)
    el.onerror = () => resolve(null)
    el.src = dataUrl
  })
  if (!img || img.naturalWidth === 0 || img.naturalHeight === 0) {
    return null
  }

  const BarcodeDetectorCtor = (
    globalThis as unknown as {
      BarcodeDetector?: new (opts: { formats: string[] }) => BarcodeDetectorLike
    }
  ).BarcodeDetector
  if (typeof BarcodeDetectorCtor === 'function') {
    try {
      const detector = new BarcodeDetectorCtor({ formats: ['qr_code'] })
      const hits = await detector.detect(img)
      const val = hits.find((h) => typeof h.rawValue === 'string' && h.rawValue.trim())?.rawValue?.trim()
      if (val) return val
    } catch {
      // Fall back to jsQR below
    }
  }

  const maxDim = 640
  const scale = Math.min(1, maxDim / Math.max(img.naturalWidth, img.naturalHeight))
  const width = Math.max(1, Math.round(img.naturalWidth * scale))
  const height = Math.max(1, Math.round(img.naturalHeight * scale))
  const canvas = document.createElement('canvas')
  canvas.width = width
  canvas.height = height
  const ctx = canvas.getContext('2d', { willReadFrequently: true })
  if (!ctx) return null
  ctx.fillStyle = '#ffffff'
  ctx.fillRect(0, 0, width, height)
  ctx.drawImage(img, 0, 0, width, height)
  const imageData = ctx.getImageData(0, 0, width, height)
  return decodeQrFromImageData(imageData.data, width, height)
}
