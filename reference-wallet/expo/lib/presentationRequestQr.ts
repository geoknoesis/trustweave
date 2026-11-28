/** Mirrors reference-wallet/lib/presentation-request-qr.ts for Expo, with OpenID4VP direct_post support. */
export interface PresentationRequestQrPayload {
  v: 1
  type: 'trustweave-presentation-request'
  verifierUrl: string
  requestEndpoint?: string
  verifyEndpoint?: string
  presentationRequest?: PresentationRequestParams
}

export const DEFAULT_REQUEST_ENDPOINT = '/api/demo-verifier/request'
export const DEFAULT_VERIFY_ENDPOINT = '/api/demo-verifier/verify'

export interface PresentationRequestParams {
  verifier: string
  audience: string
  nonce: string
  acceptedTypes: string[]
  responseMode?: string
  responseUri?: string
  state?: string
  presentationDefinitionId?: string
  inputDescriptorIds?: string[]
  purpose?: string
}

interface PresentationExchangeField {
  path?: unknown
  filter?: {
    const?: unknown
    pattern?: unknown
    enum?: unknown
  }
}

interface PresentationExchangeDescriptor {
  id?: unknown
  name?: unknown
  purpose?: unknown
  constraints?: {
    fields?: PresentationExchangeField[]
  }
}

interface Oid4VpRequestObject {
  client_id?: unknown
  response_mode?: unknown
  response_uri?: unknown
  nonce?: unknown
  state?: unknown
  presentation_definition?: {
    id?: unknown
    input_descriptors?: PresentationExchangeDescriptor[]
  }
}

function isVerifierUrlPath(pathname: string): boolean {
  return pathname === '/verifier' || pathname.startsWith('/verifier/')
}

/**
 * Parse an `openid4vp://` authorization request URI into a presentation request payload
 * when it carries a `request_uri` or `response_uri`.
 */
export function parseOpenId4VpUri(raw: string): PresentationRequestQrPayload | null {
  const trimmed = raw.trim()
  if (!trimmed.toLowerCase().startsWith('openid4vp://')) return null
  try {
    const normalized = trimmed.replace(/^openid4vp:\/\//i, 'https://openid4vp.local/')
    const url = new URL(normalized)
    const requestUri = url.searchParams.get('request_uri')
    if (requestUri && (requestUri.startsWith('http://') || requestUri.startsWith('https://'))) {
      const reqUrl = new URL(requestUri)
      return {
        v: 1,
        type: 'trustweave-presentation-request',
        verifierUrl: `${reqUrl.protocol}//${reqUrl.host}`,
        requestEndpoint: `${reqUrl.pathname}${reqUrl.search}`,
      }
    }
    const responseUri = url.searchParams.get('response_uri')
    if (responseUri && (responseUri.startsWith('http://') || responseUri.startsWith('https://'))) {
      const resUrl = new URL(responseUri)
      return {
        v: 1,
        type: 'trustweave-presentation-request',
        verifierUrl: `${resUrl.protocol}//${resUrl.host}`,
        verifyEndpoint: `${resUrl.pathname}${resUrl.search}`,
      }
    }
  } catch {
    return null
  }
  return null
}

function extractAcceptedTypesFromDefinition(
  descriptors: PresentationExchangeDescriptor[] | undefined,
): { acceptedTypes: string[]; inputDescriptorIds: string[]; purpose?: string } {
  const acceptedTypes: string[] = []
  const inputDescriptorIds: string[] = []
  let purpose: string | undefined

  const addType = (candidate: string) => {
    const cleaned = candidate.trim()
    if (!cleaned || cleaned === 'AnyCredential' || cleaned === 'VerifiableCredential') return
    if (!acceptedTypes.includes(cleaned)) acceptedTypes.push(cleaned)
  }

  for (const descriptor of descriptors ?? []) {
    if (typeof descriptor.id === 'string' && descriptor.id.trim()) {
      inputDescriptorIds.push(descriptor.id.trim())
    }
    if (!purpose && typeof descriptor.purpose === 'string' && descriptor.purpose.trim()) {
      purpose = descriptor.purpose.trim()
    }
    const fields = descriptor.constraints?.fields
    if (!Array.isArray(fields)) continue
    for (const field of fields) {
      const paths = Array.isArray(field.path)
        ? field.path.filter((p): p is string => typeof p === 'string')
        : []
      const isTypeField = paths.some((p) => /(?:^|\.)(?:type|vct)(?:\[|$|\.)/i.test(p))
      if (!isTypeField || !field.filter) continue
      if (typeof field.filter.const === 'string') {
        addType(field.filter.const)
      }
      if (typeof field.filter.pattern === 'string') {
        const stripped = field.filter.pattern.replace(/^\^/, '').replace(/\$$/, '')
        for (const part of stripped.split('|')) {
          const clean = part.replace(/^\(/, '').replace(/\)$/, '').trim()
          if (clean && !/[\\*+?[\]{}]/.test(clean)) addType(clean)
        }
      }
      if (Array.isArray(field.filter.enum)) {
        for (const item of field.filter.enum) {
          if (typeof item === 'string') addType(item)
        }
      }
    }
  }

  return { acceptedTypes, inputDescriptorIds, purpose }
}

/**
 * Normalize either a TrustWeave demo presentation request OR a standard OpenID4VP
 * request object (`{ client_id, response_mode, response_uri, nonce, state, presentation_definition }`)
 * into `PresentationRequestParams`.
 */
export function normalizePresentationRequest(
  raw: unknown,
  fallbackVerifierUrl?: string,
): PresentationRequestParams {
  if (!raw || typeof raw !== 'object') {
    throw new Error('Verifier returned an invalid presentation request.')
  }
  const obj = raw as Record<string, unknown> & Oid4VpRequestObject

  if (
    typeof obj.client_id === 'string' ||
    typeof obj.response_uri === 'string' ||
    obj.presentation_definition !== undefined
  ) {
    const clientId = typeof obj.client_id === 'string' && obj.client_id.trim()
      ? obj.client_id.trim()
      : (fallbackVerifierUrl ?? 'Verifier')
    const nonce = typeof obj.nonce === 'string' ? obj.nonce : ''
    if (!nonce) {
      throw new Error('OpenID4VP request object is missing nonce.')
    }
    const pd = obj.presentation_definition
    const { acceptedTypes, inputDescriptorIds, purpose } = extractAcceptedTypesFromDefinition(
      pd?.input_descriptors,
    )
    const responseMode = typeof obj.response_mode === 'string' ? obj.response_mode : undefined
    const responseUri = typeof obj.response_uri === 'string' ? obj.response_uri : undefined
    const state = typeof obj.state === 'string' ? obj.state : undefined
    const presentationDefinitionId = typeof pd?.id === 'string' ? pd.id : undefined

    return {
      verifier: clientId,
      audience: clientId,
      nonce,
      acceptedTypes,
      responseMode,
      responseUri,
      state,
      presentationDefinitionId,
      inputDescriptorIds: inputDescriptorIds.length > 0 ? inputDescriptorIds : undefined,
      purpose,
    }
  }

  const verifier = typeof obj.verifier === 'string' ? obj.verifier : (fallbackVerifierUrl ?? 'Verifier')
  const audience = typeof obj.audience === 'string' ? obj.audience : verifier
  const nonce = typeof obj.nonce === 'string' ? obj.nonce : ''
  const acceptedTypes = Array.isArray(obj.acceptedTypes)
    ? obj.acceptedTypes.filter((t): t is string => typeof t === 'string')
    : []
  return {
    verifier,
    audience,
    nonce,
    acceptedTypes,
    responseMode: typeof obj.responseMode === 'string' ? obj.responseMode : undefined,
    responseUri: typeof obj.responseUri === 'string' ? obj.responseUri : undefined,
    state: typeof obj.state === 'string' ? obj.state : undefined,
    presentationDefinitionId:
      typeof obj.presentationDefinitionId === 'string' ? obj.presentationDefinitionId : undefined,
    inputDescriptorIds: Array.isArray(obj.inputDescriptorIds)
      ? obj.inputDescriptorIds.filter((id): id is string => typeof id === 'string')
      : undefined,
    purpose: typeof obj.purpose === 'string' ? obj.purpose : undefined,
  }
}

export function parsePresentationRequestQr(raw: string): PresentationRequestQrPayload | null {
  const trimmed = raw.trim()

  const oid4vp = parseOpenId4VpUri(trimmed)
  if (oid4vp) return oid4vp

  if (trimmed.startsWith('http://') || trimmed.startsWith('https://')) {
    try {
      const url = new URL(trimmed)
      if (!isVerifierUrlPath(url.pathname)) return null
      return {
        v: 1,
        type: 'trustweave-presentation-request',
        verifierUrl: `${url.protocol}//${url.host}`,
      }
    } catch {
      return null
    }
  }

  try {
    const parsed = JSON.parse(trimmed) as Partial<PresentationRequestQrPayload>
    if (parsed.type !== 'trustweave-presentation-request' || typeof parsed.verifierUrl !== 'string') {
      return null
    }
    return {
      v: 1,
      type: 'trustweave-presentation-request',
      verifierUrl: parsed.verifierUrl.replace(/\/$/, ''),
      requestEndpoint: parsed.requestEndpoint,
      verifyEndpoint: parsed.verifyEndpoint,
      presentationRequest: parsed.presentationRequest,
    }
  } catch {
    return null
  }
}

export function requestUrl(qr: PresentationRequestQrPayload, verifierBase: string): string {
  const endpoint = qr.requestEndpoint ?? DEFAULT_REQUEST_ENDPOINT
  const base = verifierBase.replace(/\/$/, '')
  const path = endpoint.startsWith('/') ? endpoint : `/${endpoint}`
  return `${base}${path}`
}

export function verifyUrl(qr: PresentationRequestQrPayload, verifierBase: string): string {
  const endpoint = qr.verifyEndpoint ?? DEFAULT_VERIFY_ENDPOINT
  const base = verifierBase.replace(/\/$/, '')
  const path = endpoint.startsWith('/') ? endpoint : `/${endpoint}`
  return `${base}${path}`
}

export function credentialMatchesRequest(
  credentialTypes: string[],
  acceptedTypes: string[],
): boolean {
  if (acceptedTypes.length === 0) return true
  return credentialTypes.some((t) => acceptedTypes.includes(t))
}
