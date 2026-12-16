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
  requestedFields?: string[]
  responseMode?: string
  responseUri?: string
  state?: string
  presentationDefinitionId?: string
  inputDescriptorIds?: string[]
  purpose?: string
}

interface PresentationExchangeField {
  path?: unknown
  optional?: unknown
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

const METADATA_JSONPATH_SEGMENTS = new Set([
  'type',
  'vct',
  'iss',
  'issuer',
  'sub',
  'exp',
  'iat',
  'nbf',
  'jti',
  'cnf',
  '@context',
  'proof',
  'validfrom',
  'validuntil',
  'issuancedate',
  'expirationdate',
  'credentialstatus',
  'id',
])

/**
 * Extract a normalized claim name/path from a Presentation Exchange JSONPath
 * (e.g. `$.credentialSubject.role` -> `role`, `$.vc.credentialSubject.given_name` -> `given_name`,
 * `$.role` -> `role`, `$.credentialSubject.address.city` -> `address.city`).
 * Returns `null` for credential metadata/type/issuer/proof paths.
 */
export function extractClaimNameFromJsonPath(rawPath: string): string | null {
  const trimmed = rawPath.trim()
  if (!trimmed.startsWith('$')) return null

  const body = trimmed.slice(1)
  const segments: string[] = []
  const tokenRe = /\.([A-Za-z0-9_@-]+)|\[['"]([^'"]+)['"]\]|\[\s*(\*|\d+)\s*\]/g
  let match: RegExpExecArray | null
  while ((match = tokenRe.exec(body)) !== null) {
    const seg = match[1] ?? match[2]
    if (seg) segments.push(seg)
  }
  if (segments.length === 0) return null

  // Unwrap standard VC/JWT wrappers (`vc`, `credentialSubject`)
  let idx = 0
  if (segments[idx]?.toLowerCase() === 'vc') idx += 1
  if (segments[idx]?.toLowerCase() === 'credentialsubject') idx += 1
  const remaining = segments.slice(idx)
  if (remaining.length === 0) return null

  const firstLower = remaining[0].toLowerCase()
  if (METADATA_JSONPATH_SEGMENTS.has(firstLower)) return null

  return remaining.join('.')
}

export function isClaimRequested(claimName: string, requestedFields?: string[]): boolean {
  if (!requestedFields || requestedFields.length === 0) return false
  const target = claimName.trim().toLowerCase()
  if (!target) return false
  return requestedFields.some((field) => {
    const clean = field.trim().toLowerCase()
    if (!clean) return false
    if (clean === target) return true
    const parts = clean.split('.')
    return parts[0] === target || parts[parts.length - 1] === target
  })
}

function extractAcceptedTypesFromDefinition(
  descriptors: PresentationExchangeDescriptor[] | undefined,
): {
  acceptedTypes: string[]
  requestedFields: string[]
  inputDescriptorIds: string[]
  purpose?: string
} {
  const acceptedTypes: string[] = []
  const requestedFields: string[] = []
  const inputDescriptorIds: string[] = []
  let purpose: string | undefined

  const addType = (candidate: string) => {
    const cleaned = candidate.trim()
    if (!cleaned || cleaned === 'AnyCredential' || cleaned === 'VerifiableCredential') return
    if (!acceptedTypes.includes(cleaned)) acceptedTypes.push(cleaned)
  }

  const addRequestedField = (candidate: string) => {
    const cleaned = candidate.trim()
    if (!cleaned) return
    if (!requestedFields.some((existing) => existing.toLowerCase() === cleaned.toLowerCase())) {
      requestedFields.push(cleaned)
    }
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
      if (isTypeField) {
        if (!field.filter) continue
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
        continue
      }

      if (field.optional === true) continue
      for (const path of paths) {
        const claimName = extractClaimNameFromJsonPath(path)
        if (claimName) addRequestedField(claimName)
      }
    }
  }

  return { acceptedTypes, requestedFields, inputDescriptorIds, purpose }
}

/**
 * Normalize either a TrustWeave demo presentation request OR a standard OpenID4VP
 * request object (`{ client_id, response_mode, response_uri, nonce, state, presentation_definition }`)
 * into `PresentationRequestParams`.
 */
function extractFromDcqlQuery(dcql: unknown): {
  acceptedTypes: string[]
  requestedFields: string[]
  inputDescriptorIds: string[]
} {
  const acceptedTypes: string[] = []
  const requestedFields: string[] = []
  const inputDescriptorIds: string[] = []
  if (!dcql || typeof dcql !== 'object') return { acceptedTypes, requestedFields, inputDescriptorIds }
  const creds = (dcql as { credentials?: unknown }).credentials
  if (!Array.isArray(creds)) return { acceptedTypes, requestedFields, inputDescriptorIds }

  const addType = (t: string) => {
    const clean = t.trim()
    if (!clean || clean === 'VerifiableCredential' || clean === 'AnyCredential') return
    if (!acceptedTypes.includes(clean)) acceptedTypes.push(clean)
  }
  const addField = (f: string) => {
    const clean = f.trim()
    if (!clean) return
    if (!requestedFields.some((e) => e.toLowerCase() === clean.toLowerCase())) requestedFields.push(clean)
  }

  for (const item of creds) {
    if (!item || typeof item !== 'object') continue
    const cred = item as {
      id?: unknown
      format?: unknown
      meta?: { vct_values?: unknown; doctype_value?: unknown; type_values?: unknown }
      claims?: Array<{ path?: unknown }>
    }
    if (typeof cred.id === 'string' && cred.id.trim()) inputDescriptorIds.push(cred.id.trim())

    const meta = cred.meta
    if (meta && typeof meta === 'object') {
      if (Array.isArray(meta.vct_values)) {
        for (const v of meta.vct_values) if (typeof v === 'string') addType(v)
      }
      if (typeof meta.doctype_value === 'string') addType(meta.doctype_value)
      if (Array.isArray(meta.type_values)) {
        for (const arr of meta.type_values) {
          if (Array.isArray(arr)) {
            for (const v of arr) if (typeof v === 'string') addType(v)
          }
        }
      }
    }

    if (Array.isArray(cred.claims)) {
      for (const c of cred.claims) {
        if (!c || !Array.isArray(c.path)) continue
        const segs = c.path.filter((s): s is string => typeof s === 'string' && s.trim().length > 0)
        if (segs.length === 0) continue
        let start = 0
        if (segs[0] === 'credentialSubject' || (typeof meta?.doctype_value === 'string' && segs[0] === meta.doctype_value)) {
          start = 1
        }
        const field = segs.slice(start).join('.')
        if (field) addField(field)
      }
    }
  }
  return { acceptedTypes, requestedFields, inputDescriptorIds }
}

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
    obj.presentation_definition !== undefined ||
    obj.dcql_query !== undefined
  ) {
    const clientId = typeof obj.client_id === 'string' && obj.client_id.trim()
      ? obj.client_id.trim()
      : (fallbackVerifierUrl ?? 'Verifier')
    const nonce = typeof obj.nonce === 'string' ? obj.nonce : ''
    if (!nonce) {
      throw new Error('OpenID4VP request object is missing nonce.')
    }
    const pd = obj.presentation_definition
    const fromPd = extractAcceptedTypesFromDefinition(pd?.input_descriptors)
    const fromDcql = extractFromDcqlQuery(obj.dcql_query)
    const acceptedTypes = [...new Set([...fromDcql.acceptedTypes, ...fromPd.acceptedTypes])]
    const requestedFields = [...new Set([...fromDcql.requestedFields, ...fromPd.requestedFields])]
    const inputDescriptorIds =
      fromPd.inputDescriptorIds.length > 0 ? fromPd.inputDescriptorIds : fromDcql.inputDescriptorIds
    const purpose = fromPd.purpose
    const responseMode = typeof obj.response_mode === 'string' ? obj.response_mode : undefined
    const responseUri = typeof obj.response_uri === 'string' ? obj.response_uri : undefined
    const state = typeof obj.state === 'string' ? obj.state : undefined
    const presentationDefinitionId = typeof pd?.id === 'string' ? pd.id : undefined

    return {
      verifier: clientId,
      audience: clientId,
      nonce,
      acceptedTypes,
      requestedFields: requestedFields.length > 0 ? requestedFields : undefined,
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
  const requestedFields = Array.isArray(obj.requestedFields)
    ? obj.requestedFields.filter((f): f is string => typeof f === 'string' && f.trim().length > 0)
    : []
  return {
    verifier,
    audience,
    nonce,
    acceptedTypes,
    requestedFields: requestedFields.length > 0 ? requestedFields : undefined,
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

export interface VerifierIdentityAssessment {
  /** Hostname (with port if non-default) where the presentation will actually be sent. */
  destinationHost: string | null
  /** Hostname claimed in `client_id` / `verifier` (for HTTPS/HTTP URLs or `did:web:`). */
  clientIdHost: string | null
  /** True when `response_uri` host differs from `client_id` host. */
  hostMismatch: boolean
  /** True when `client_id` is `did:key:` or a non-web self-asserted identifier. */
  isSelfAsserted: boolean
  /** True when the submission destination uses unencrypted `http://`. */
  isInsecureTransport: boolean
}

function extractHostFromUrlOrDidWeb(value: string | undefined): string | null {
  if (!value) return null
  const trimmed = value.trim()
  if (trimmed.startsWith('http://') || trimmed.startsWith('https://')) {
    try {
      return new URL(trimmed).host || null
    } catch {
      return null
    }
  }
  if (trimmed.startsWith('did:web:')) {
    const rawHost = trimmed.slice('did:web:'.length).split(':')[0] ?? ''
    if (!rawHost) return null
    try {
      return decodeURIComponent(rawHost)
    } catch {
      return rawHost
    }
  }
  return null
}

/**
 * Inspect the verifier's claimed identity (`client_id`) against the actual submission
 * destination (`response_uri` or verifier URL) for consent integrity warnings.
 */
export function analyzeVerifierIdentity(
  qr: PresentationRequestQrPayload | null,
  req: PresentationRequestParams | null,
): VerifierIdentityAssessment {
  const destinationUrl = req?.responseUri?.trim() || qr?.verifierUrl?.trim() || ''
  const destinationHost = extractHostFromUrlOrDidWeb(destinationUrl)
  const verifierRaw = req?.verifier?.trim() || ''
  const clientIdHost = extractHostFromUrlOrDidWeb(verifierRaw)
  const hostMismatch = Boolean(
    destinationHost &&
      clientIdHost &&
      destinationHost.toLowerCase() !== clientIdHost.toLowerCase(),
  )
  const isSelfAsserted = Boolean(
    verifierRaw &&
      (verifierRaw.startsWith('did:key:') ||
        (!verifierRaw.startsWith('https://') &&
          !verifierRaw.startsWith('http://') &&
          !verifierRaw.startsWith('did:web:'))),
  )
  const isInsecureTransport = destinationUrl.toLowerCase().startsWith('http://')
  return {
    destinationHost,
    clientIdHost,
    hostMismatch,
    isSelfAsserted,
    isInsecureTransport,
  }
}

export interface PresentationShareGuard {
  blocked: boolean
  reason: 'host_mismatch' | 'insecure_transport' | null
  message: string | null
}

/**
 * Determine whether sharing a presentation must be blocked for security reasons.
 * Blocks OpenID4VP `client_id` vs `response_uri` host mismatch and unencrypted `http://`
 * destinations unless `developerMode` is explicitly enabled for local testing.
 */
export function evaluatePresentationShareGuard(
  identity: VerifierIdentityAssessment,
  options: { developerMode?: boolean } = {},
): PresentationShareGuard {
  if (identity.hostMismatch && !options.developerMode) {
    return {
      blocked: true,
      reason: 'host_mismatch',
      message: `Verifier client_id (${identity.clientIdHost}) does not match response_uri (${identity.destinationHost}). Sharing is blocked unless Developer Mode is enabled for local testing.`,
    }
  }
  if (identity.isInsecureTransport && !options.developerMode) {
    return {
      blocked: true,
      reason: 'insecure_transport',
      message:
        'Unencrypted http:// links are blocked. Enable Developer Mode in Settings only for local testing.',
    }
  }
  return { blocked: false, reason: null, message: null }
}
