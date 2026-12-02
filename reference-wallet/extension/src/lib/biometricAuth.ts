/**
 * Extension popup / window bridge client for OS Biometric (WebAuthn PRF) verification.
 *
 * Chrome MV3 extension pages (`chrome-extension://...`) cannot directly act as a stable
 * HTTPS WebAuthn Relying Party with cross-session PRF support, so the extension opens a
 * dedicated HTTPS bridge page (defaulting to the TrustWeave CloudFront bridge) in a small
 * popup window, binds the request with a single-use random `requestId`, and strictly validates
 * `event.origin`, message `type`, and `requestId` on the `postMessage` response.
 */
import { b64uEncode } from './crypto'

export const DEFAULT_BIOMETRIC_BRIDGE_URL =
  'https://d1ed4xpcyzesiv.cloudfront.net/wallet-biometric'

export const BIOMETRIC_RESULT_MESSAGE_TYPE = 'TRUSTWEAVE_BIOMETRIC_RESULT'

const DEFAULT_TIMEOUT_MS = 90_000
const CLOSE_POLL_INTERVAL_MS = 250
const SALT_BYTES = 32

export interface BiometricBridgeResult {
  ok: boolean
  mode?: 'register' | 'authenticate'
  credentialId?: string
  prfSupported?: boolean
  prfKeyB64u?: string
  uvVerified?: boolean
  rpId?: string
  origin?: string
  error?: string
}

export interface RunBiometricBridgeParams {
  mode: 'register' | 'authenticate'
  bridgeUrl: string
  saltB64u: string
  credentialId?: string
  allowHttp?: boolean
  timeoutMs?: number
}

/**
 * Validate the biometric bridge URL.
 * Requires `https:`, or `http://localhost` / `http://127.0.0.1` only when `allowHttp` is true.
 */
export function validateBiometricBridgeUrl(rawUrl: string, allowHttp: boolean): URL {
  const trimmed = typeof rawUrl === 'string' ? rawUrl.trim() : ''
  if (!trimmed) {
    throw new Error('Biometric bridge URL is required.')
  }
  let parsed: URL
  try {
    parsed = new URL(trimmed)
  } catch {
    throw new Error('Biometric bridge URL must be a valid URL.')
  }
  if (parsed.username || parsed.password) {
    throw new Error('Biometric bridge URL must not contain embedded credentials.')
  }
  if (parsed.protocol === 'https:') {
    return parsed
  }
  if (parsed.protocol === 'http:') {
    const isLocalhost =
      parsed.hostname === 'localhost' || parsed.hostname === '127.0.0.1'
    if (allowHttp && isLocalhost) {
      return parsed
    }
    if (!allowHttp) {
      throw new Error(
        'Biometric bridge URL must use HTTPS (enable Developer Mode to allow http://localhost or http://127.0.0.1).',
      )
    }
    throw new Error(
      'Insecure HTTP biometric bridge URLs are only allowed for localhost or 127.0.0.1.',
    )
  }
  throw new Error('Biometric bridge URL must use HTTPS.')
}

/** Generate a fresh 32-byte random base64url salt for WebAuthn PRF evaluation. */
export function generateBiometricSaltB64u(): string {
  const bytes = new Uint8Array(new ArrayBuffer(SALT_BYTES))
  globalThis.crypto.getRandomValues(bytes)
  return b64uEncode(bytes)
}

function generateRequestId(): string {
  if (typeof globalThis.crypto?.randomUUID === 'function') {
    return globalThis.crypto.randomUUID()
  }
  const bytes = new Uint8Array(new ArrayBuffer(16))
  globalThis.crypto.getRandomValues(bytes)
  return b64uEncode(bytes)
}

/**
 * Open the HTTPS biometric bridge popup, wait for its `TRUSTWEAVE_BIOMETRIC_RESULT`
 * postMessage response, and strictly verify `event.origin` and `requestId`.
 */
export async function runBiometricBridge(
  params: RunBiometricBridgeParams,
): Promise<BiometricBridgeResult> {
  const parsedBridgeUrl = validateBiometricBridgeUrl(
    params.bridgeUrl,
    Boolean(params.allowHttp),
  )
  const expectedBridgeOrigin = parsedBridgeUrl.origin

  if (typeof window === 'undefined' || typeof window.open !== 'function') {
    return {
      ok: false,
      mode: params.mode,
      error: 'Browser window API is unavailable for biometric verification.',
    }
  }

  const requestId = generateRequestId()
  const openerOrigin = window.location?.origin ?? ''

  const targetUrl = new URL(parsedBridgeUrl.toString())
  targetUrl.searchParams.set('mode', params.mode)
  targetUrl.searchParams.set('requestId', requestId)
  targetUrl.searchParams.set('salt', params.saltB64u)
  if (params.credentialId) {
    targetUrl.searchParams.set('credentialId', params.credentialId)
  }
  targetUrl.searchParams.set('openerOrigin', openerOrigin)

  const timeoutMs =
    typeof params.timeoutMs === 'number' && Number.isFinite(params.timeoutMs) && params.timeoutMs > 0
      ? params.timeoutMs
      : DEFAULT_TIMEOUT_MS

  return new Promise<BiometricBridgeResult>((resolve) => {
    let settled = false
    let closeInterval: ReturnType<typeof setInterval> | null = null
    let timeoutHandle: ReturnType<typeof setTimeout> | null = null
    let popupWin: Window | null = null

    const cleanup = () => {
      window.removeEventListener('message', onMessage)
      if (closeInterval !== null) {
        clearInterval(closeInterval)
        closeInterval = null
      }
      if (timeoutHandle !== null) {
        clearTimeout(timeoutHandle)
        timeoutHandle = null
      }
    }

    const finish = (result: BiometricBridgeResult, closePopup: boolean) => {
      if (settled) return
      settled = true
      cleanup()
      if (closePopup && popupWin && !popupWin.closed) {
        try {
          popupWin.close()
        } catch {
          // Ignore cross-origin close restrictions
        }
      }
      resolve(result)
    }

    const onMessage = (event: MessageEvent) => {
      // Strictly validate sender origin, message type, and single-use requestId.
      if (event.origin !== expectedBridgeOrigin) {
        return
      }
      const data = event.data as Record<string, unknown> | null | undefined
      if (!data || typeof data !== 'object') {
        return
      }
      if (data.type !== BIOMETRIC_RESULT_MESSAGE_TYPE) {
        return
      }
      if (data.requestId !== requestId) {
        return
      }

      const mode =
        data.mode === 'register' || data.mode === 'authenticate'
          ? data.mode
          : params.mode

      const result: BiometricBridgeResult = {
        ok: Boolean(data.ok),
        mode,
        ...(typeof data.credentialId === 'string' && data.credentialId.length > 0
          ? { credentialId: data.credentialId }
          : {}),
        ...(typeof data.prfSupported === 'boolean'
          ? { prfSupported: data.prfSupported }
          : {}),
        ...(typeof data.prfKeyB64u === 'string' && data.prfKeyB64u.length > 0
          ? { prfKeyB64u: data.prfKeyB64u }
          : {}),
        ...(typeof data.uvVerified === 'boolean' ? { uvVerified: data.uvVerified } : {}),
        ...(typeof data.rpId === 'string' && data.rpId.length > 0 ? { rpId: data.rpId } : {}),
        origin:
          typeof data.origin === 'string' && data.origin.length > 0
            ? data.origin
            : event.origin,
        ...(typeof data.error === 'string' && data.error.length > 0
          ? { error: data.error }
          : {}),
      }

      finish(result, true)
    }

    window.addEventListener('message', onMessage)

    popupWin = window.open(
      targetUrl.toString(),
      'trustweave-biometric',
      'popup=yes,width=420,height=540',
    )

    if (!popupWin) {
      finish(
        {
          ok: false,
          mode: params.mode,
          error:
            'Biometric verification popup was blocked. Allow popups for the extension and try again.',
        },
        false,
      )
      return
    }

    // If a synchronous mock already settled inside window.open, skip timers.
    if (settled) return

    closeInterval = setInterval(() => {
      if (popupWin && popupWin.closed) {
        finish(
          {
            ok: false,
            mode: params.mode,
            error: 'Biometric verification window was closed before completing.',
          },
          false,
        )
      }
    }, CLOSE_POLL_INTERVAL_MS)

    timeoutHandle = setTimeout(() => {
      finish(
        {
          ok: false,
          mode: params.mode,
          error: 'Biometric verification timed out.',
        },
        true,
      )
    }, timeoutMs)
  })
}
