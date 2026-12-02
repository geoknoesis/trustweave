import { afterEach, describe, expect, it, vi } from 'vitest'
import {
  BIOMETRIC_RESULT_MESSAGE_TYPE,
  DEFAULT_BIOMETRIC_BRIDGE_URL,
  generateBiometricSaltB64u,
  runBiometricBridge,
  validateBiometricBridgeUrl,
} from '../lib/biometricAuth'
import { b64uDecode } from '../lib/crypto'

interface FakePopup {
  closed: boolean
  close: ReturnType<typeof vi.fn>
}

function createFakeWindowHarness(openImpl?: (url: string, target?: string, features?: string) => FakePopup | null) {
  const listeners = new Set<(event: MessageEvent) => void>()
  const opened: Array<{ url: string; target?: string; features?: string }> = []
  let latestPopup: FakePopup | null = null

  const fakeWindow = {
    location: { origin: 'chrome-extension://abcdefghijklmnop' },
    addEventListener: vi.fn((type: string, listener: (event: MessageEvent) => void) => {
      if (type === 'message') listeners.add(listener)
    }),
    removeEventListener: vi.fn((type: string, listener: (event: MessageEvent) => void) => {
      if (type === 'message') listeners.delete(listener)
    }),
    open: vi.fn((url: string, target?: string, features?: string) => {
      opened.push({ url, target, features })
      if (openImpl) {
        latestPopup = openImpl(url, target, features)
        return latestPopup
      }
      latestPopup = {
        closed: false,
        close: vi.fn(() => {
          if (latestPopup) latestPopup.closed = true
        }),
      }
      return latestPopup
    }),
  }

  vi.stubGlobal('window', fakeWindow)

  return {
    fakeWindow,
    opened,
    get listenerCount() {
      return listeners.size
    },
    get latestPopup() {
      return latestPopup
    },
    dispatchMessage(origin: string, data: unknown) {
      const event = { origin, data } as MessageEvent
      for (const listener of [...listeners]) {
        listener(event)
      }
    },
  }
}

afterEach(() => {
  vi.unstubAllGlobals()
  vi.useRealTimers()
})

describe('biometricAuth', () => {
  describe('validateBiometricBridgeUrl', () => {
    it('accepts HTTPS URLs regardless of allowHttp', () => {
      const parsed = validateBiometricBridgeUrl(DEFAULT_BIOMETRIC_BRIDGE_URL, false)
      expect(parsed.origin).toBe('https://d1ed4xpcyzesiv.cloudfront.net')
      expect(parsed.pathname).toBe('/wallet-biometric')
    })

    it('rejects HTTP URLs when allowHttp is false', () => {
      expect(() =>
        validateBiometricBridgeUrl('http://localhost:3000/wallet-biometric', false),
      ).toThrow(/HTTPS/i)
      expect(() =>
        validateBiometricBridgeUrl('http://127.0.0.1:8080/wallet-biometric', false),
      ).toThrow(/HTTPS/i)
    })

    it('allows http://localhost and http://127.0.0.1 when allowHttp is true, but rejects other HTTP hosts', () => {
      const localhost = validateBiometricBridgeUrl('http://localhost:3000/wallet-biometric', true)
      expect(localhost.origin).toBe('http://localhost:3000')

      const loopback = validateBiometricBridgeUrl('http://127.0.0.1:8787/wallet-biometric', true)
      expect(loopback.origin).toBe('http://127.0.0.1:8787')

      expect(() =>
        validateBiometricBridgeUrl('http://evil.example.com/wallet-biometric', true),
      ).toThrow(/localhost or 127\.0\.0\.1/i)
    })

    it('rejects non-HTTP(S), malformed, or credential-bearing URLs', () => {
      expect(() => validateBiometricBridgeUrl('', true)).toThrow(/required/i)
      expect(() => validateBiometricBridgeUrl('not-a-url', true)).toThrow(/valid URL/i)
      expect(() => validateBiometricBridgeUrl('javascript:alert(1)', true)).toThrow(/HTTPS/i)
      expect(() =>
        validateBiometricBridgeUrl('https://user:pass@d1ed4xpcyzesiv.cloudfront.net/wallet-biometric', true),
      ).toThrow(/credentials/i)
    })
  })

  describe('generateBiometricSaltB64u', () => {
    it('generates unique 32-byte base64url salts', () => {
      const s1 = generateBiometricSaltB64u()
      const s2 = generateBiometricSaltB64u()
      expect(s1).not.toBe(s2)
      expect(b64uDecode(s1).length).toBe(32)
      expect(b64uDecode(s2).length).toBe(32)
      expect(s1).not.toMatch(/[+/=]/)
    })
  })

  describe('runBiometricBridge', () => {
    it('ignores messages with wrong origin, wrong type, or wrong requestId and resolves on valid result', async () => {
      const harness = createFakeWindowHarness()
      const saltB64u = generateBiometricSaltB64u()

      const promise = runBiometricBridge({
        mode: 'register',
        bridgeUrl: DEFAULT_BIOMETRIC_BRIDGE_URL,
        saltB64u,
        credentialId: 'cred-123',
      })

      expect(harness.opened).toHaveLength(1)
      expect(harness.opened[0].target).toBe('trustweave-biometric')
      expect(harness.opened[0].features).toBe('popup=yes,width=420,height=540')

      const openedUrl = new URL(harness.opened[0].url)
      expect(openedUrl.origin).toBe('https://d1ed4xpcyzesiv.cloudfront.net')
      expect(openedUrl.pathname).toBe('/wallet-biometric')
      expect(openedUrl.searchParams.get('mode')).toBe('register')
      expect(openedUrl.searchParams.get('salt')).toBe(saltB64u)
      expect(openedUrl.searchParams.get('credentialId')).toBe('cred-123')
      expect(openedUrl.searchParams.get('openerOrigin')).toBe('chrome-extension://abcdefghijklmnop')
      const requestId = openedUrl.searchParams.get('requestId')
      expect(requestId).toBeTruthy()
      expect(harness.listenerCount).toBe(1)

      // 1. Wrong origin must be ignored
      harness.dispatchMessage('https://attacker.example', {
        type: BIOMETRIC_RESULT_MESSAGE_TYPE,
        requestId,
        ok: true,
        prfSupported: true,
        prfKeyB64u: 'attacker-key',
      })
      expect(harness.listenerCount).toBe(1)

      // 2. Wrong message type must be ignored
      harness.dispatchMessage('https://d1ed4xpcyzesiv.cloudfront.net', {
        type: 'OTHER_MESSAGE',
        requestId,
        ok: true,
      })
      expect(harness.listenerCount).toBe(1)

      // 3. Wrong requestId must be ignored
      harness.dispatchMessage('https://d1ed4xpcyzesiv.cloudfront.net', {
        type: BIOMETRIC_RESULT_MESSAGE_TYPE,
        requestId: 'wrong-request-id',
        ok: true,
        prfKeyB64u: 'wrong-req-key',
      })
      expect(harness.listenerCount).toBe(1)

      // 4. Valid origin + type + requestId resolves and cleans up
      harness.dispatchMessage('https://d1ed4xpcyzesiv.cloudfront.net', {
        type: BIOMETRIC_RESULT_MESSAGE_TYPE,
        requestId,
        ok: true,
        mode: 'register',
        credentialId: 'cred-new-456',
        prfSupported: true,
        prfKeyB64u: 'real-prf-key-b64u',
        uvVerified: true,
        rpId: 'd1ed4xpcyzesiv.cloudfront.net',
      })

      const result = await promise
      expect(result).toEqual({
        ok: true,
        mode: 'register',
        credentialId: 'cred-new-456',
        prfSupported: true,
        prfKeyB64u: 'real-prf-key-b64u',
        uvVerified: true,
        rpId: 'd1ed4xpcyzesiv.cloudfront.net',
        origin: 'https://d1ed4xpcyzesiv.cloudfront.net',
      })
      expect(harness.listenerCount).toBe(0)
      expect(harness.latestPopup?.close).toHaveBeenCalledTimes(1)
    })

    it('handles popup blocked by browser (!win) cleanly', async () => {
      const harness = createFakeWindowHarness(() => null)
      const result = await runBiometricBridge({
        mode: 'authenticate',
        bridgeUrl: DEFAULT_BIOMETRIC_BRIDGE_URL,
        saltB64u: generateBiometricSaltB64u(),
      })
      expect(result.ok).toBe(false)
      expect(result.error).toMatch(/blocked/i)
      expect(harness.listenerCount).toBe(0)
    })

    it('handles popup closed prematurely by user', async () => {
      vi.useFakeTimers()
      const harness = createFakeWindowHarness()
      const promise = runBiometricBridge({
        mode: 'authenticate',
        bridgeUrl: DEFAULT_BIOMETRIC_BRIDGE_URL,
        saltB64u: generateBiometricSaltB64u(),
      })

      expect(harness.latestPopup).not.toBeNull()
      harness.latestPopup!.closed = true
      await vi.advanceTimersByTimeAsync(300)

      const result = await promise
      expect(result.ok).toBe(false)
      expect(result.error).toMatch(/closed/i)
      expect(harness.listenerCount).toBe(0)
    })

    it('times out cleanly and closes popup when no response arrives', async () => {
      vi.useFakeTimers()
      const harness = createFakeWindowHarness()
      const promise = runBiometricBridge({
        mode: 'authenticate',
        bridgeUrl: DEFAULT_BIOMETRIC_BRIDGE_URL,
        saltB64u: generateBiometricSaltB64u(),
        timeoutMs: 1_000,
      })

      await vi.advanceTimersByTimeAsync(1_100)
      const result = await promise
      expect(result.ok).toBe(false)
      expect(result.error).toMatch(/timed out/i)
      expect(harness.listenerCount).toBe(0)
      expect(harness.latestPopup?.close).toHaveBeenCalledTimes(1)
    })
  })
})
