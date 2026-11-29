/** Mirrors reference-wallet/lib/public-verification-url.ts for Expo. */
export function parsePublicVerificationUrl(raw: string): string | null {
  const trimmed = raw.trim()
  if (!trimmed.startsWith('http://') && !trimmed.startsWith('https://')) return null
  try {
    const url = new URL(trimmed)
    if (!/^\/verify\/[^/]+\/?$/.test(url.pathname)) return null
    return trimmed
  } catch {
    return null
  }
}

export function explainPublicVerificationUrlMisscan(): string {
  return (
    'This is a public verification link meant for a web browser. ' +
    'To share a credential from your wallet, scan the verification request QR shown by the requester.'
  )
}
