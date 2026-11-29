/**
 * Shared fetch timeout & HTTP error formatting helpers for the Expo mobile wallet.
 *
 * Ensures every remote issuer/verifier request aborts cleanly after `timeoutMs`
 * (default 15s) or when the user taps Cancel, and preserves HTTP status codes in
 * thrown error messages so `mapUserFriendlyError` can provide calm, specific guidance.
 */

export const DEFAULT_FETCH_TIMEOUT_MS = 15_000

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
  init: RequestInit = {},
  timeoutMs: number = DEFAULT_FETCH_TIMEOUT_MS,
): Promise<Response> {
  if (typeof AbortController !== 'function') {
    return fetch(input, init)
  }

  const controller = new AbortController()
  let timedOut = false
  let callerAborted = false

  const externalSignal = init.signal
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
    return await fetch(input, { ...init, signal: controller.signal })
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
