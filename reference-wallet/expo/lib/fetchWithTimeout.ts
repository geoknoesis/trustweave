/**
 * Shared fetch timeout & HTTP error formatting helpers for the Expo mobile wallet.
 *
 * Ensures every remote issuer/verifier request aborts cleanly after `timeoutMs`
 * (default 15s) or when the user taps Cancel, and preserves HTTP status codes in
 * thrown error messages so `mapUserFriendlyError` can provide calm, specific guidance.
 */

export const DEFAULT_FETCH_TIMEOUT_MS = 15_000

export const INSECURE_HTTP_ERROR_MESSAGE =
  'Unencrypted http:// links are blocked. Enable Developer Mode in Settings only for local testing.'

export interface FetchWithTimeoutInit extends RequestInit {
  /** Allow cleartext `http://` URLs (only when Developer Mode is explicitly enabled for local testing). */
  allowHttp?: boolean
}

/**
 * Enforce HTTPS transport in JS unless cleartext HTTP has been explicitly opted into
 * (e.g. Developer Mode enabled in Settings for local LAN/dev testing).
 */
export function assertAllowedTransport(
  input: RequestInfo | URL,
  options: { allowHttp?: boolean } = {},
): void {
  const raw =
    typeof input === 'string'
      ? input
      : input instanceof URL
        ? input.toString()
        : input.url
  let parsed: URL
  try {
    parsed = new URL(raw)
  } catch {
    throw new Error('Invalid network request URL.')
  }
  if (parsed.protocol === 'https:') return
  if (parsed.protocol === 'http:') {
    if (options.allowHttp === true) return
    throw new Error(INSECURE_HTTP_ERROR_MESSAGE)
  }
  throw new Error('Only https:// URLs are supported for network requests.')
}

export function isUserAbortError(err: unknown): boolean {
  if (!err || typeof err !== 'object') return false
  const e = err as { name?: unknown; message?: unknown; isUserCancel?: unknown }
  return e.isUserCancel === true || (e.name === 'AbortError' && e.message === 'Request cancelled')
}

export function formatHttpError(
  detail: string | undefined,
  status: number,
  fallbackPrefix: string,
): string {
  const clean = detail?.trim()
  if (!clean) return `${fallbackPrefix} (HTTP ${status})`
  if (new RegExp(`\\bHTTP\\s+${status}\\b`, 'i').test(clean)) return clean
  return `${clean} (HTTP ${status})`
}

export async function fetchWithTimeout(
  input: RequestInfo | URL,
  init: FetchWithTimeoutInit = {},
  timeoutMs: number = DEFAULT_FETCH_TIMEOUT_MS,
): Promise<Response> {
  const { allowHttp, ...fetchInit } = init
  assertAllowedTransport(input, { allowHttp })

  if (typeof AbortController !== 'function') {
    return fetch(input, fetchInit)
  }

  const controller = new AbortController()
  let timedOut = false
  let callerAborted = false

  const externalSignal = fetchInit.signal
  const onExternalAbort = () => {
    callerAborted = true
    controller.abort()
  }

  if (externalSignal) {
    if (externalSignal.aborted) {
      callerAborted = true
      controller.abort()
    } else {
      externalSignal.addEventListener('abort', onExternalAbort, { once: true })
    }
  }

  const timer =
    timeoutMs > 0
      ? setTimeout(() => {
          timedOut = true
          controller.abort()
        }, timeoutMs)
      : undefined

  try {
    return await fetch(input, { ...fetchInit, signal: controller.signal })
  } catch (err) {
    if (timedOut) {
      throw new Error('Request timed out. The server took too long to respond.')
    }
    if (callerAborted) {
      const cancelErr = new Error('Request cancelled') as Error & { isUserCancel?: boolean }
      cancelErr.name = 'AbortError'
      cancelErr.isUserCancel = true
      throw cancelErr
    }
    throw err
  } finally {
    if (timer !== undefined) clearTimeout(timer)
    if (externalSignal) {
      externalSignal.removeEventListener('abort', onExternalAbort)
    }
  }
}
