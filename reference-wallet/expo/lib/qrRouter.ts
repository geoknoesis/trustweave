/**
 * Unified QR / NFC / Deep-Link classifier for the Expo mobile wallet.
 *
 * Instead of forcing users to guess whether to open "Add" or "Share" before
 * scanning, this router inspects any incoming QR payload, NFC URI, pasted text,
 * or OS deep link (`trustweavewallet://`, `openid-credential-offer://`,
 * `openid4vp://`, HTTPS links) and routes it automatically.
 */
import { parseIncomingCredentialQr, type IncomingCredentialOffer } from './credentialOfferIngress'
import {
  parseOpenId4VpUri,
  parsePresentationRequestQr,
  type PresentationRequestQrPayload,
} from './presentationRequestQr'
import { parsePublicVerificationUrl } from './publicVerificationUrl'

export type RoutedScanPayload =
  | { kind: 'offer'; offer: IncomingCredentialOffer; raw: string }
  | { kind: 'presentation'; request: PresentationRequestQrPayload; raw: string }
  | { kind: 'public-verify'; url: string; raw: string }
  | { kind: 'holder-did'; did: string; raw: string }
  | { kind: 'unknown'; reason: string; raw: string }

/**
 * Case-insensitive pre-filter for incoming OS deep links so `app/_layout.tsx`
 * stays 100% aligned with `classifyIncomingPayload`.
 */
export function isSupportedDeepLinkUrl(url: string): boolean {
  const lower = url.trim().toLowerCase()
  if (!lower) return false
  return (
    lower.startsWith('trustweavewallet://') ||
    lower.startsWith('openid-credential-offer://') ||
    lower.startsWith('openid4vp://') ||
    lower.includes('/claim/') ||
    lower.includes('/verify/') ||
    lower.includes('credential_offer') ||
    lower.includes('data=') ||
    lower.includes('url=') ||
    lower.includes('offer=') ||
    lower.includes('request=')
  )
}

/**
 * Unwrap custom app deep links like `trustweavewallet://scan?data=...` or
 * `trustweavewallet://open?url=...` before standard payload classification.
 */
export function unwrapDeepLinkPayload(raw: string): string {
  const trimmed = raw.trim()
  if (/^trustweavewallet:\/\//i.test(trimmed)) {
    try {
      const url = new URL(trimmed)
      const embedded =
        url.searchParams.get('data') ??
        url.searchParams.get('url') ??
        url.searchParams.get('offer') ??
        url.searchParams.get('request')
      if (embedded && embedded.trim()) return embedded.trim()
    } catch {
      return trimmed
    }
  }
  return trimmed
}

/** Classify any scanned QR, NFC record, manual paste, or incoming OS link. */
export function classifyIncomingPayload(input: string): RoutedScanPayload {
  const raw = unwrapDeepLinkPayload(input)
  if (!raw) {
    return { kind: 'unknown', reason: 'No code or link was detected. Try scanning again.', raw }
  }

  // 1. Credential offer (TrustWeave direct, OpenID4VCI pre-authorized, or hosted /claim/<offerCode>)
  const offer = parseIncomingCredentialQr(raw)
  if (offer) {
    return { kind: 'offer', offer, raw }
  }

  // 2. Public verification link (intended for a browser, not holder presentation)
  const publicVerify = parsePublicVerificationUrl(raw)
  if (publicVerify) {
    return { kind: 'public-verify', url: publicVerify, raw }
  }

  // 3. Presentation request (TrustWeave JSON/URL or openid4vp://)
  const presentation = parsePresentationRequestQr(raw) ?? parseOpenId4VpUri(raw)
  if (presentation) {
    return { kind: 'presentation', request: presentation, raw }
  }

  // 4. Holder identity QR (inform user calmly instead of failing cryptically)
  try {
    const parsed = JSON.parse(raw) as { type?: string; did?: string }
    if (parsed.type === 'trustweave-holder' && typeof parsed.did === 'string') {
      return { kind: 'holder-did', did: parsed.did, raw }
    }
  } catch {
    // not JSON
  }

  if (raw.startsWith('did:')) {
    return { kind: 'holder-did', did: raw, raw }
  }

  return {
    kind: 'unknown',
    reason:
      'This QR code is not a supported credential offer or verification request. Check that you are scanning a credential QR from an issuer or verifier.',
    raw,
  }
}
