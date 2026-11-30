import { assertAllowedTransport, fetchWithTimeout, formatHttpError } from './fetchWithTimeout'
import {
  analyzeVerifierIdentity,
  evaluatePresentationShareGuard,
  normalizePresentationRequest,
  type PresentationRequestParams,
  type PresentationRequestQrPayload,
  requestUrl,
  verifyUrl,
} from './presentationRequestQr'
import { networkErrorHint, resolveIssuerUrl } from './resolveIssuerUrl'
import type { VerificationResponse } from './demoBackend'

function resolveVerifierUrl(verifierUrl: string, fallbackBaseUrl?: string): string {
  return resolveIssuerUrl(verifierUrl, fallbackBaseUrl)
}

export async function fetchPresentationRequestFromQr(
  qr: PresentationRequestQrPayload,
  fallbackBaseUrl?: string,
  options: { developerMode?: boolean; signal?: AbortSignal; timeoutMs?: number } = {},
): Promise<PresentationRequestParams> {
  const allowHttp = Boolean(options.developerMode)
  if (qr.presentationRequest) {
    if (qr.presentationRequest.responseUri) {
      assertAllowedTransport(qr.presentationRequest.responseUri, { allowHttp })
    }
    return qr.presentationRequest
  }
  const base = resolveVerifierUrl(qr.verifierUrl, fallbackBaseUrl)
  const url = requestUrl(qr, base)
  try {
    const res = await fetchWithTimeout(
      url,
      { headers: { accept: 'application/json' }, signal: options.signal, allowHttp },
      options.timeoutMs,
    )
    if (!res.ok) {
      const errBody = (await res.json().catch(() => ({}))) as { error?: string; error_description?: string }
      const detail = errBody.error_description ?? errBody.error
      throw new Error(formatHttpError(detail, res.status, 'Verifier request failed'))
    }
    const normalized = normalizePresentationRequest(await res.json(), base)
    if (normalized.responseUri) {
      normalized.responseUri = resolveVerifierUrl(normalized.responseUri, fallbackBaseUrl)
      assertAllowedTransport(normalized.responseUri, { allowHttp })
    }
    return normalized
  } catch (e) {
    const msg = e instanceof Error ? e.message : String(e)
    if (msg.includes('Network request failed') || msg.includes('Failed to fetch')) {
      throw new Error(networkErrorHint(base, fallbackBaseUrl, Boolean(options.developerMode)))
    }
    throw e
  }
}

function isDirectPostSubmission(
  qr: PresentationRequestQrPayload,
  requestParams?: PresentationRequestParams,
): boolean {
  if (requestParams?.responseMode === 'direct_post') return true
  if (requestParams?.responseUri) return true
  if (qr.verifyEndpoint?.includes('/oid4vp/response/')) return true
  return false
}

function buildPresentationSubmission(
  format: 'vc+jwt' | 'vc+sd-jwt' | 'vc-ld',
  requestParams?: PresentationRequestParams,
): string {
  const definitionId = requestParams?.presentationDefinitionId ?? requestParams?.state ?? 'default'
  const descriptorIds =
    requestParams?.inputDescriptorIds && requestParams.inputDescriptorIds.length > 0
      ? requestParams.inputDescriptorIds
      : requestParams?.acceptedTypes && requestParams.acceptedTypes.length > 0
        ? requestParams.acceptedTypes
        : ['AnyCredential']
  const descriptorFormat = format === 'vc-ld' ? 'ldp_vc' : format === 'vc+sd-jwt' ? 'vc+sd-jwt' : 'jwt_vc_json'
  const submission = {
    id: `submission-${Date.now()}`,
    definition_id: definitionId,
    descriptor_map: descriptorIds.map((id) => ({
      id,
      format: descriptorFormat,
      path: format === 'vc-ld' ? '$.verifiableCredential[0]' : '$',
    })),
  }
  return JSON.stringify(submission)
}

export async function submitPresentationToVerifier(
  qr: PresentationRequestQrPayload,
  presentation: string,
  format: 'vc+jwt' | 'vc+sd-jwt' | 'vc-ld',
  expectedNonce: string,
  fallbackBaseUrl?: string,
  requestParams?: PresentationRequestParams,
  options: { developerMode?: boolean; signal?: AbortSignal; timeoutMs?: number } = {},
): Promise<VerificationResponse> {
  const allowHttp = Boolean(options.developerMode)
  const base = resolveVerifierUrl(qr.verifierUrl, fallbackBaseUrl)
  const directPost = isDirectPostSubmission(qr, requestParams)
  const url = directPost && requestParams?.responseUri
    ? resolveVerifierUrl(requestParams.responseUri, fallbackBaseUrl)
    : verifyUrl(qr, base)

  assertAllowedTransport(url, { allowHttp })
  if (requestParams) {
    const identity = analyzeVerifierIdentity(
      { ...qr, verifierUrl: base },
      { ...requestParams, responseUri: directPost ? url : requestParams.responseUri },
    )
    const guard = evaluatePresentationShareGuard(identity, { developerMode: allowHttp })
    if (guard.blocked) {
      throw new Error(guard.message ?? 'Presentation submission blocked for security reasons.')
    }
  }

  try {
    if (directPost) {
      const formParts = [
        `vp_token=${encodeURIComponent(presentation)}`,
        `presentation_submission=${encodeURIComponent(buildPresentationSubmission(format, requestParams))}`,
      ]
      if (requestParams?.state) {
        formParts.push(`state=${encodeURIComponent(requestParams.state)}`)
      }
      const res = await fetchWithTimeout(
        url,
        {
          method: 'POST',
          headers: {
            'content-type': 'application/x-www-form-urlencoded',
            accept: 'application/json',
          },
          body: formParts.join('&'),
          signal: options.signal,
          allowHttp,
        },
        options.timeoutMs,
      )
      const body = (await res.json().catch(() => ({}))) as {
        status?: string
        valid?: boolean
        checks?: VerificationResponse['checks']
        error?: string
        error_description?: string
      }
      if (!res.ok) {
        const detail = body.error_description ?? body.error
        throw new Error(formatHttpError(detail, res.status, 'Verification submission failed'))
      }
      if (typeof body.valid === 'boolean') {
        return {
          valid: body.valid,
          checks: body.checks ?? [],
        }
      }
      const accepted = body.status === 'accepted'
      return {
        valid: accepted,
        checks: [
          {
            step: accepted
              ? 'Presentation verified and accepted (OpenID4VP direct_post)'
              : body.error_description ?? body.error ?? 'Presentation was not accepted by the verifier',
            passed: accepted,
          },
        ],
      }
    }

    const res = await fetchWithTimeout(
      url,
      {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ presentation, format, expectedNonce }),
        signal: options.signal,
        allowHttp,
      },
      options.timeoutMs,
    )
    if (!res.ok) {
      const body = (await res.json().catch(() => ({}))) as { error?: string; error_description?: string }
      const detail = body.error_description ?? body.error
      throw new Error(formatHttpError(detail, res.status, 'Verification failed'))
    }
    return (await res.json()) as VerificationResponse
  } catch (e) {
    const msg = e instanceof Error ? e.message : String(e)
    if (msg.includes('Network request failed') || msg.includes('Failed to fetch')) {
      throw new Error(networkErrorHint(base, fallbackBaseUrl, Boolean(options.developerMode)))
    }
    throw e
  }
}

/**
 * Best-effort OpenID4VP `direct_post` decline notification (`error=access_denied`)
 * so the verifier stops polling immediately. Never throws and aborts after `timeoutMs`.
 */
export async function notifyDirectPostDeclined(
  responseUri: string,
  state?: string,
  timeoutMs = 2000,
  options: { allowHttp?: boolean } = {},
): Promise<void> {
  if (!responseUri.trim()) return
  try {
    assertAllowedTransport(responseUri, { allowHttp: options.allowHttp })
  } catch {
    return
  }
  const parts = ['error=access_denied']
  if (state) {
    parts.push(`state=${encodeURIComponent(state)}`)
  }
  const controller = typeof AbortController === 'function' ? new AbortController() : undefined
  const timer =
    controller && timeoutMs > 0
      ? setTimeout(() => {
          controller.abort()
        }, timeoutMs)
      : undefined
  try {
    await fetch(responseUri, {
      method: 'POST',
      headers: {
        'content-type': 'application/x-www-form-urlencoded',
        accept: 'application/json',
      },
      body: parts.join('&'),
      signal: controller?.signal,
    })
  } catch {
    // Best-effort fire-and-forget: swallow network/timeout errors.
  } finally {
    if (timer !== undefined) clearTimeout(timer)
  }
}
