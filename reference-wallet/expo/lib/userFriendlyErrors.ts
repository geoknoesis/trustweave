/**
 * Centralized plain-English error mapper for the Expo mobile wallet.
 *
 * Translates HTTP status codes, OpenID4VCI/OpenID4VP OAuth error codes,
 * network timeouts, and cryptographic/verification errors into calm,
 * actionable user copy while preserving the original technical message
 * for optional expandable inspection.
 */

export interface FriendlyError {
  title: string
  message: string
  nextStep: string
  technicalDetail?: string
}

function rawErrorMessage(err: unknown): string {
  if (err instanceof Error) return err.message || err.name
  if (typeof err === 'string') return err
  try {
    return JSON.stringify(err)
  } catch {
    return String(err)
  }
}

function extractHttpStatus(raw: string): number | null {
  const match = raw.match(/\bHTTP\s+(\d{3})\b/i) ?? raw.match(/\bstatus(?:\s+code)?\s*[:=]?\s*(\d{3})\b/i)
  if (!match) return null
  const code = Number(match[1])
  return Number.isFinite(code) && code >= 400 && code <= 599 ? code : null
}

/**
 * Convert any thrown error or raw error string into a calm user-facing error
 * with an actionable next step and optional collapsible technical detail.
 */
export function mapUserFriendlyError(err: unknown, fallbackTitle = 'Something went wrong'): FriendlyError {
  const raw = rawErrorMessage(err).trim()
  const lower = raw.toLowerCase()

  const withDetail = (title: string, message: string, nextStep: string): FriendlyError => ({
    title,
    message,
    nextStep,
    technicalDetail: raw && raw !== message ? raw : undefined,
  })

  // 1. OAuth / OpenID4VCI / OpenID4VP standard error codes
  if (lower.includes('invalid_grant') || lower.includes('already been claimed') || lower.includes('already claimed')) {
    return withDetail(
      'Invitation already used or expired',
      'This credential offer can no longer be redeemed. Most offers are single-use or expire quickly.',
      'Ask the issuer to send you a fresh QR code or claim link.',
    )
  }

  if (lower.includes('invalid_proof')) {
    return withDetail(
      'Could not verify wallet proof',
      'The issuer could not confirm the security proof from this phone. This can happen if your device clock is off or the session timed out.',
      'Check that your phone’s date and time are set automatically, then scan the QR code again.',
    )
  }

  if (lower.includes('invalid_credential_request')) {
    return withDetail(
      'Credential request rejected',
      'The issuer did not accept the credential request for this offer.',
      'Ask the issuer for a new QR code and try scanning again.',
    )
  }

  if (lower.includes('unsupported_credential_type') || lower.includes('unsupported_credential_format')) {
    return withDetail(
      'Unsupported credential type',
      'This wallet cannot import the credential format offered by this issuer.',
      'Check if an updated wallet version is available or ask the issuer for a supported format.',
    )
  }

  if (lower.includes('access_denied')) {
    return withDetail(
      'Access denied',
      'The organization did not authorize this request.',
      'Confirm with the organization that your invitation or verification session is still active.',
    )
  }

  if (
    lower.includes('verification request has expired') ||
    lower.includes('session has expired') ||
    lower.includes('session expired') ||
    lower.includes('request expired') ||
    lower.includes('request has expired') ||
    lower.includes('request has already been used') ||
    (lower.includes('verification') && lower.includes('already been used'))
  ) {
    return withDetail(
      'Verification link expired',
      'This verification request has expired or has already been used.',
      'Ask the verifier to generate a fresh QR code and scan it again.',
    )
  }

  if (
    lower.includes('expired_token') ||
    lower.includes('no longer valid or has expired') ||
    lower.includes('offer has expired') ||
    lower.includes('already been used')
  ) {
    return withDetail(
      'Link expired',
      'This invitation or verification link has expired or has already been used.',
      'Request a new QR code from the organization and scan it again.',
    )
  }

  // 2. Transport security, backup passphrase & TLS / SSL certificate errors
  if (lower.includes('unencrypted http://') || lower.includes('http:// links are blocked')) {
    return withDetail(
      'Unencrypted link blocked',
      'Unencrypted http:// links are blocked. Enable Developer Mode in Settings only for local testing.',
      'Ask the organization for an https:// link, or enable Developer Mode in Settings for local development.',
    )
  }

  if (lower.includes('wrong backup passphrase')) {
    return withDetail(
      'Incorrect passphrase',
      'The backup could not be decrypted. Check your passphrase and make sure the full backup text was pasted.',
      'Re-enter the passphrase you set when exporting this backup and try again.',
    )
  }

  if (lower.includes('backup passphrase must be at least')) {
    return withDetail(
      'Passphrase too short',
      raw,
      'Choose a passphrase with at least 8 characters to protect your backup.',
    )
  }

  if (lower.includes('this backup is encrypted') || lower.includes('enter your backup passphrase')) {
    return withDetail(
      'Passphrase required',
      'This backup is encrypted and requires your passphrase to decrypt.',
      'Enter the passphrase you used when exporting this backup.',
    )
  }

  if (lower.includes('client_id') && lower.includes('response_uri')) {
    return withDetail(
      'Verifier domain mismatch',
      raw,
      'Decline this request and confirm the link with the organization, or enable Developer Mode in Settings only for local testing.',
    )
  }

  if (
    lower.includes('certificate') ||
    lower.includes('err_cert') ||
    lower.includes('cert_') ||
    lower.includes('ssl') ||
    lower.includes('tls') ||
    lower.includes('self signed') ||
    lower.includes('self-signed') ||
    lower.includes('trust anchor') ||
    lower.includes('handshake') ||
    lower.includes('nsurlerrordomain -1202')
  ) {
    return withDetail(
      'Secure connection failed',
      'This server’s security certificate could not be verified, so the wallet refused to connect.',
      'Check your device’s date and time, avoid untrusted Wi‑Fi networks, or contact the organization.',
    )
  }

  // 3. Network & timeout errors
  if (
    lower.includes('network request failed') ||
    lower.includes('failed to fetch') ||
    lower.includes('could not connect to') ||
    lower.includes('aborterror') ||
    lower.includes('aborted') ||
    lower.includes('timed out') ||
    lower.includes('timeout') ||
    lower.includes('econnrefused') ||
    lower.includes('enotfound')
  ) {
    return withDetail(
      'Connection problem',
      'We could not reach the organization’s server right now.',
      'Check your Wi‑Fi or mobile data connection and try again.',
    )
  }

  // 3. HTTP status codes
  const status = extractHttpStatus(raw)
  if (status === 401 || status === 403) {
    return withDetail(
      'Authorization required',
      'The server rejected this request because the invitation or session is no longer authorized.',
      'Ask the organization for a fresh QR code and scan again.',
    )
  }
  if (status === 404) {
    return withDetail(
      'Link not found',
      'This credential offer or verification request could not be found. It may have expired or been removed.',
      'Ask the organization to generate a new QR code.',
    )
  }
  if (status === 410) {
    if (lower.includes('verifier') || lower.includes('verification') || lower.includes('session')) {
      return withDetail(
        'Verification link expired',
        'This verification request has expired or has already been used.',
        'Ask the verifier to generate a fresh QR code and scan it again.',
      )
    }
    return withDetail(
      'Invitation no longer available',
      'This offer has expired or has already been claimed.',
      'Request a new invitation from the issuer.',
    )
  }
  if (status === 429) {
    return withDetail(
      'Too many attempts',
      'The server is temporarily limiting requests.',
      'Wait a moment and try again.',
    )
  }
  if (status !== null && status >= 500) {
    return withDetail(
      'Service temporarily unavailable',
      'The organization’s server ran into a temporary problem.',
      'Wait a minute and try again.',
    )
  }

  // 4. Cryptographic, holder-binding, validity, and local wallet errors
  if (lower.includes('different wallet') || lower.includes('older wallet identity')) {
    return withDetail(
      'Issued to a different wallet',
      'This credential is tied to a different device or an earlier wallet key.',
      'Ask the issuer for a new QR code so it can be issued to this phone.',
    )
  }

  if (lower.includes('removed from your trusted issuers')) {
    return withDetail(
      'Issuer no longer trusted',
      'You previously removed this credential’s issuer from your trusted issuers list.',
      'Re-add the credential from the issuer if you want to trust and share it again.',
    )
  }

  if (lower.includes('credential has expired') || lower.includes('has expired')) {
    return withDetail(
      'Credential expired',
      'This credential has passed its expiration date and can no longer be used.',
      'Contact the issuer to request a renewed credential.',
    )
  }

  if (lower.includes('not valid yet') || lower.includes('issue time is in the future')) {
    return withDetail(
      'Credential not active yet',
      'This credential’s start date is in the future, or your phone’s clock is behind.',
      'Check your phone’s date and time settings and try again.',
    )
  }

  if (
    lower.includes('signature') ||
    lower.includes('compact jws') ||
    lower.includes('uniquely bound') ||
    lower.includes('holder key binding') ||
    lower.includes('digest') ||
    lower.includes('malformed') ||
    lower.includes('not valid json')
  ) {
    return withDetail(
      'Security check failed',
      'This credential could not be verified. The data may be corrupted or tampered with.',
      'Ask the issuer for a fresh QR code and scan it again.',
    )
  }

  if (lower.includes('wallet key data') || lower.includes('signing key is missing')) {
    return withDetail(
      'Wallet key unavailable',
      'Your device signing key could not be accessed.',
      'Open Settings to reset your wallet, then ask your issuers to reissue your credentials.',
    )
  }

  if (lower.includes('none of your stored credentials match') || lower.includes('no credentials in your wallet')) {
    return withDetail(
      'No matching credential',
      raw,
      'Add the requested credential from its issuer first, then scan this verification QR again.',
    )
  }

  const isJsEngineError =
    err instanceof SyntaxError ||
    err instanceof TypeError ||
    err instanceof ReferenceError ||
    err instanceof RangeError ||
    (err instanceof Error &&
      (err.name === 'SyntaxError' ||
        err.name === 'TypeError' ||
        err.name === 'ReferenceError' ||
        err.name === 'RangeError')) ||
    /\b(syntaxerror|typeerror|referenceerror|rangeerror)\b/i.test(raw) ||
    lower.includes('cannot read propert') ||
    lower.includes('unexpected token') ||
    lower.includes('json parse error') ||
    lower.includes('is not a function') ||
    lower.includes('is not defined')

  if (isJsEngineError) {
    const technical =
      err instanceof Error && err.name && !raw.startsWith(err.name) ? `${err.name}: ${raw}` : raw
    return {
      title: fallbackTitle,
      message: 'An unexpected technical error occurred while processing this request.',
      nextStep: 'Please try again. If the problem continues, ask the organization for a new QR code.',
      technicalDetail: technical || undefined,
    }
  }

  return withDetail(
    fallbackTitle,
    raw || 'An unexpected error occurred.',
    'Please try again. If the problem continues, ask the organization for a new QR code.',
  )
}
