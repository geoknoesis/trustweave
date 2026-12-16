/**
 * OpenID4VP Presentation Request Parsing, Verifier Identity Guard, Presentation Builder,
 * and `direct_post` Submission / Decline for the TrustWeave Chrome Extension.
 *
 * Wire-format parity with TrustWeave SaaS (`CredentialVerifierService`) and Expo wallet.
 */
import {
  canonicalDidKeyKid,
  publicKeyToDidKey,
  signJws,
  type Ed25519KeyPair,
} from './crypto'
import type { CredentialFormat } from './credentialVerify'
import { assertAllowedTransport, fetchWithTimeout, formatHttpError, type FetchOptions } from './ingress'
import { buildSdJwtPresentation } from './sdjwt'
import type { StoredCredential } from './storage'

export interface ParsedPresentationRequestUri {
  verifierUrl: string
  requestUri?: string
  responseUri?: string
  inlineRequest?: PresentationRequestParams
}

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

export interface PresentationDefinition {
  id?: unknown
  input_descriptors?: PresentationExchangeDescriptor[]
}

const METADATA_JSONPATH_SEGMENTS = new Set([
  'type', 'vct', 'iss', 'issuer', 'sub', 'exp', 'iat', 'nbf', 'jti', 'cnf',
  '@context', 'proof', 'validfrom', 'validuntil', 'issuancedate', 'expirationdate',
  'credentialstatus', 'id',
])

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

  let idx = 0
  if (segments[idx]?.toLowerCase() === 'vc') idx += 1
  if (segments[idx]?.toLowerCase() === 'credentialsubject') idx += 1
  const remaining = segments.slice(idx)
  if (remaining.length === 0) return null

  if (METADATA_JSONPATH_SEGMENTS.has(remaining[0].toLowerCase())) return null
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

/**
 * Extract requested claim field names, accepted credential types, input descriptor IDs,
 * and verifier purpose from a DIF Presentation Exchange `presentation_definition`.
 */
export function extractRequestedFields(
  presentationDefinition: PresentationDefinition | undefined,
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

  for (const descriptor of presentationDefinition?.input_descriptors ?? []) {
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
        if (typeof field.filter.const === 'string') addType(field.filter.const)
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
 * Parse an `openid4vp://` authorization request URI (supporting `request_uri`, inline
 * `response_uri` + `nonce` + `presentation_definition`, or TrustWeave JSON QR payloads).
 */
export function parsePresentationRequestUri(raw: string): ParsedPresentationRequestUri | null {
  const trimmed = raw.trim()
  if (trimmed.toLowerCase().startsWith('openid4vp://')) {
    try {
      const normalized = trimmed.replace(/^openid4vp:\/\//i, 'https://openid4vp.local/')
      const url = new URL(normalized)
      const requestUri = url.searchParams.get('request_uri')?.trim()
      if (requestUri && (requestUri.startsWith('http://') || requestUri.startsWith('https://'))) {
        const reqUrl = new URL(requestUri)
        return {
          verifierUrl: `${reqUrl.protocol}//${reqUrl.host}`,
          requestUri,
        }
      }
      const responseUri = url.searchParams.get('response_uri')?.trim()
      if (responseUri && (responseUri.startsWith('http://') || responseUri.startsWith('https://'))) {
        const resUrl = new URL(responseUri)
        const nonce = url.searchParams.get('nonce')?.trim()
        const clientId = url.searchParams.get('client_id')?.trim()
        const state = url.searchParams.get('state')?.trim() ?? undefined
        const responseMode = url.searchParams.get('response_mode')?.trim() ?? 'direct_post'
        const pdRaw = url.searchParams.get('presentation_definition')
        let inlineRequest: PresentationRequestParams | undefined
        if (nonce) {
          let pd: PresentationDefinition | undefined
          if (pdRaw) {
            try {
              pd = JSON.parse(pdRaw) as PresentationDefinition
            } catch {
              // ignore malformed inline PD
            }
          }
          inlineRequest = normalizePresentationRequest(
            {
              client_id: clientId || `${resUrl.protocol}//${resUrl.host}`,
              response_mode: responseMode,
              response_uri: responseUri,
              nonce,
              state,
              presentation_definition: pd,
            },
            `${resUrl.protocol}//${resUrl.host}`,
          )
        }
        return {
          verifierUrl: `${resUrl.protocol}//${resUrl.host}`,
          responseUri,
          inlineRequest,
        }
      }
    } catch {
      return null
    }
    return null
  }

  if (trimmed.startsWith('{') && trimmed.endsWith('}')) {
    try {
      const parsed = JSON.parse(trimmed) as {
        type?: unknown
        verifierUrl?: unknown
        requestEndpoint?: unknown
        verifyEndpoint?: unknown
        presentationRequest?: PresentationRequestParams
      }
      if (parsed.type === 'trustweave-presentation-request' && typeof parsed.verifierUrl === 'string') {
        const base = parsed.verifierUrl.replace(/\/+$/, '')
        const reqEp = typeof parsed.requestEndpoint === 'string' ? parsed.requestEndpoint : undefined
        const verEp = typeof parsed.verifyEndpoint === 'string' ? parsed.verifyEndpoint : undefined
        return {
          verifierUrl: base,
          requestUri: reqEp ? `${base}${reqEp.startsWith('/') ? reqEp : `/${reqEp}`}` : undefined,
          responseUri: verEp ? `${base}${verEp.startsWith('/') ? verEp : `/${verEp}`}` : undefined,
          inlineRequest: parsed.presentationRequest,
        }
      }
    } catch {
      return null
    }
  }

  return null
}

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
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) {
    throw new Error('Verifier returned an invalid presentation request.')
  }
  const obj = raw as Record<string, unknown>

  if (
    typeof obj.client_id === 'string' ||
    typeof obj.response_uri === 'string' ||
    obj.presentation_definition !== undefined ||
    obj.dcql_query !== undefined
  ) {
    const clientId =
      typeof obj.client_id === 'string' && obj.client_id.trim()
        ? obj.client_id.trim()
        : (fallbackVerifierUrl ?? 'Verifier')
    const nonce = typeof obj.nonce === 'string' ? obj.nonce : ''
    if (!nonce) {
      throw new Error('OpenID4VP request object is missing nonce.')
    }
    const pd = obj.presentation_definition as PresentationDefinition | undefined
    const fromPd = extractRequestedFields(pd)
    const fromDcql = extractFromDcqlQuery(obj.dcql_query)
    const acceptedTypes = [...new Set([...fromDcql.acceptedTypes, ...fromPd.acceptedTypes])]
    const requestedFields = [...new Set([...fromDcql.requestedFields, ...fromPd.requestedFields])]
    const inputDescriptorIds =
      fromPd.inputDescriptorIds.length > 0 ? fromPd.inputDescriptorIds : fromDcql.inputDescriptorIds
    return {
      verifier: clientId,
      audience: clientId,
      nonce,
      acceptedTypes,
      requestedFields: requestedFields.length > 0 ? requestedFields : undefined,
      responseMode: typeof obj.response_mode === 'string' ? obj.response_mode : undefined,
      responseUri: typeof obj.response_uri === 'string' ? obj.response_uri : undefined,
      state: typeof obj.state === 'string' ? obj.state : undefined,
      presentationDefinitionId: typeof pd?.id === 'string' ? pd.id : undefined,
      inputDescriptorIds: inputDescriptorIds.length > 0 ? inputDescriptorIds : undefined,
      purpose: fromPd.purpose,
    }
  }

  const verifier = typeof obj.verifier === 'string' ? obj.verifier : (fallbackVerifierUrl ?? 'Verifier')
  const audience = typeof obj.audience === 'string' ? obj.audience : verifier
  const nonce = typeof obj.nonce === 'string' ? obj.nonce : ''
  if (!nonce) {
    throw new Error('Presentation request is missing nonce.')
  }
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

/** Fetch and normalize an OpenID4VP presentation request from an `openid4vp://` URI. */
export async function fetchPresentationRequest(
  uri: string,
  options: { developerMode?: boolean; fetchImpl?: typeof fetch; timeoutMs?: number } = {},
): Promise<PresentationRequestParams> {
  const parsed = parsePresentationRequestUri(uri)
  if (!parsed) {
    throw new Error('Unsupported or invalid OpenID4VP presentation request URI.')
  }
  const allowHttp = Boolean(options.developerMode)
  if (parsed.inlineRequest) {
    if (parsed.inlineRequest.responseUri) {
      assertAllowedTransport(parsed.inlineRequest.responseUri, { allowHttp })
    }
    return parsed.inlineRequest
  }
  if (!parsed.requestUri) {
    throw new Error('Presentation request URI is missing request_uri and inline parameters.')
  }
  const fetchOpts: FetchOptions = {
    allowHttp,
    fetchImpl: options.fetchImpl,
    timeoutMs: options.timeoutMs,
  }
  const res = await fetchWithTimeout(parsed.requestUri, { headers: { accept: 'application/json' } }, fetchOpts)
  if (!res.ok) {
    const errBody = (await res.json().catch(() => ({}))) as { error?: string; error_description?: string }
    throw new Error(formatHttpError(errBody.error_description ?? errBody.error, res.status, 'Verifier request failed'))
  }
  const normalized = normalizePresentationRequest(await res.json(), parsed.verifierUrl)
  if (normalized.responseUri) {
    assertAllowedTransport(normalized.responseUri, { allowHttp })
  }
  return normalized
}

// ---------------------------------------------------------------------------
// Verifier Identity Analysis & Share Guard
// ---------------------------------------------------------------------------

export interface VerifierIdentityAssessment {
  destinationHost: string | null
  clientIdHost: string | null
  tabOriginHost: string | null
  /** True when `response_uri` host differs from `client_id` host. */
  hostMismatch: boolean
  /** True when Chrome-verified `tabOrigin` host differs from `response_uri` host. */
  tabOriginMismatch: boolean
  isSelfAsserted: boolean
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
 * Inspect verifier identity (`client_id`) against actual destination (`response_uri`)
 * AND against Chrome-verified active tab origin (`tabOrigin`) to detect spoofing / phishing.
 */
export function analyzeVerifierIdentity(
  req: PresentationRequestParams,
  tabOrigin?: string,
): VerifierIdentityAssessment {
  const destinationUrl = req.responseUri?.trim() || ''
  const destinationHost = extractHostFromUrlOrDidWeb(destinationUrl)
  const verifierRaw = req.verifier?.trim() || ''
  const clientIdHost = extractHostFromUrlOrDidWeb(verifierRaw)
  const tabOriginHost = extractHostFromUrlOrDidWeb(tabOrigin)

  const hostMismatch = Boolean(
    destinationHost &&
      clientIdHost &&
      destinationHost.toLowerCase() !== clientIdHost.toLowerCase(),
  )
  const tabOriginMismatch = Boolean(
    tabOriginHost &&
      destinationHost &&
      tabOriginHost.toLowerCase() !== destinationHost.toLowerCase(),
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
    tabOriginHost,
    hostMismatch,
    tabOriginMismatch,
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
 * Blocks sharing when `client_id` host does not match `response_uri` host, or when
 * destination is unencrypted `http://`, unless `developerMode === true`.
 */
export function evaluateShareGuard(
  identity: VerifierIdentityAssessment,
  developerMode = false,
): PresentationShareGuard {
  if (identity.hostMismatch && !developerMode) {
    return {
      blocked: true,
      reason: 'host_mismatch',
      message: `Verifier client_id (${identity.clientIdHost}) does not match response_uri (${identity.destinationHost}). Sharing is blocked unless Developer Mode is enabled for local testing.`,
    }
  }
  if (identity.isInsecureTransport && !developerMode) {
    return {
      blocked: true,
      reason: 'insecure_transport',
      message:
        'Unencrypted http:// links are blocked. Enable Developer Mode in Settings only for local testing.',
    }
  }
  return { blocked: false, reason: null, message: null }
}

export function credentialMatchesRequest(
  credentialTypes: string[],
  acceptedTypes: string[],
): boolean {
  if (acceptedTypes.length === 0) return true
  return credentialTypes.some((t) => acceptedTypes.includes(t))
}

// ---------------------------------------------------------------------------
// Presentation Building & Submission
// ---------------------------------------------------------------------------

/**
 * Build a holder-bound Verifiable Presentation matching TrustWeave SaaS `CredentialVerifierService`:
 *  - `vc+sd-jwt`: selective disclosure SD-JWT + `kb+jwt` (`aud`, `nonce`, `iat`, `sd_hash`)
 *  - `vc-ld`: W3C VP 2.0 JSON with `TrustWeaveSignedVp` Ed25519 JWS holder proof
 *  - `vc+jwt`: compact VP-JWT signed by the holder (`iss`, `sub`, `aud`, `nonce`, `vp`)
 */
export function buildPresentation(
  cred: Pick<StoredCredential, 'format' | 'credential' | 'subjectDid'>,
  holderKeyPair: Ed25519KeyPair,
  req: Pick<PresentationRequestParams, 'audience' | 'nonce'>,
  disclosedClaimNames: string[] = [],
  nowEpochSeconds: number = Math.floor(Date.now() / 1000),
): string {
  const holderDid = publicKeyToDidKey(holderKeyPair.publicKey)
  if (cred.subjectDid && cred.subjectDid !== holderDid) {
    throw new Error('This credential is bound to a different wallet identity.')
  }

  if (cred.format === 'vc+sd-jwt') {
    return buildSdJwtPresentation({
      sdJwtVc: cred.credential,
      selectDisclose: disclosedClaimNames,
      holderPrivateKey: holderKeyPair.privateKey,
      holderDid,
      audience: req.audience,
      nonce: req.nonce,
      now: nowEpochSeconds,
    })
  }

  const kid = canonicalDidKeyKid(holderDid)

  if (cred.format === 'vc-ld') {
    const vpBody = {
      '@context': ['https://www.w3.org/ns/credentials/v2'],
      type: ['VerifiablePresentation'],
      holder: holderDid,
      verifiableCredential: [JSON.parse(cred.credential) as Record<string, unknown>],
    }
    const proofJws = signJws(
      {
        iss: holderDid,
        sub: holderDid,
        aud: req.audience,
        domain: req.audience,
        nonce: req.nonce,
        challenge: req.nonce,
        iat: nowEpochSeconds,
        exp: nowEpochSeconds + 300,
        vp: vpBody,
      },
      holderKeyPair.privateKey,
      kid,
    )
    return JSON.stringify({
      ...vpBody,
      proof: {
        type: 'TrustWeaveSignedVp',
        verificationMethod: kid,
        jws: proofJws,
      },
    })
  }

  // `vc+jwt` -> VP-JWT
  const payload = {
    iss: holderDid,
    sub: holderDid,
    aud: req.audience,
    nonce: req.nonce,
    iat: nowEpochSeconds,
    exp: nowEpochSeconds + 300,
    vp: {
      '@context': ['https://www.w3.org/ns/credentials/v2'],
      type: ['VerifiablePresentation'],
      holder: holderDid,
      verifiableCredential: [cred.credential],
    },
  }
  return signJws(payload, holderKeyPair.privateKey, kid)
}

export interface VerificationCheckItem {
  step: string
  passed: boolean
  detail?: string
  evaluated?: boolean
}

export interface VerificationSubmissionResult {
  valid: boolean
  checks: VerificationCheckItem[]
}

/**
 * Normalize verifier check entries returned across TrustWeave SaaS (`{ name, passed, detail, evaluated }`),
 * demo verifiers (`{ step, passed, detail }`), and third-party OpenID4VP endpoints
 * (`{ label | check | title, passed, message | description }`) so the UI always displays a clear label
 * next to every check status.
 */
export function normalizeVerificationChecks(rawChecks: unknown): VerificationCheckItem[] {
  if (!Array.isArray(rawChecks)) return []
  const out: VerificationCheckItem[] = []
  for (const item of rawChecks) {
    if (!item || typeof item !== 'object' || Array.isArray(item)) continue
    const rec = item as Record<string, unknown>
    const labelCandidates = [rec.step, rec.name, rec.label, rec.check, rec.title]
    const rawLabel = labelCandidates.find(
      (v): v is string => typeof v === 'string' && v.trim().length > 0,
    )
    const detailCandidates = [rec.detail, rec.message, rec.description, rec.reason]
    const rawDetail = detailCandidates.find(
      (v): v is string => typeof v === 'string' && v.trim().length > 0,
    )
    const evaluated = typeof rec.evaluated === 'boolean' ? rec.evaluated : true
    out.push({
      step: rawLabel ? rawLabel.trim() : `Verification check ${out.length + 1}`,
      passed: Boolean(rec.passed),
      ...(rawDetail ? { detail: rawDetail.trim() } : {}),
      ...(evaluated ? {} : { evaluated: false }),
    })
  }
  return out
}

function buildPresentationSubmission(
  format: CredentialFormat,
  req: PresentationRequestParams,
): string {
  const definitionId = req.presentationDefinitionId ?? req.state ?? 'default'
  const descriptorIds =
    req.inputDescriptorIds && req.inputDescriptorIds.length > 0
      ? req.inputDescriptorIds
      : req.acceptedTypes.length > 0
        ? req.acceptedTypes
        : ['AnyCredential']
  const descriptorFormat =
    format === 'vc-ld' ? 'ldp_vc' : format === 'vc+sd-jwt' ? 'vc+sd-jwt' : 'jwt_vc_json'
  return JSON.stringify({
    id: `submission-${Date.now()}`,
    definition_id: definitionId,
    descriptor_map: descriptorIds.map((id) => ({
      id,
      format: descriptorFormat,
      path: format === 'vc-ld' ? '$.verifiableCredential[0]' : '$',
    })),
  })
}

/**
 * Submit a signed Verifiable Presentation to the verifier's `response_uri` using
 * OpenID4VP `direct_post` (`application/x-www-form-urlencoded`).
 */
export async function submitPresentation(
  req: PresentationRequestParams,
  vp: string,
  format: CredentialFormat,
  options: { developerMode?: boolean; fetchImpl?: typeof fetch; timeoutMs?: number; tabOrigin?: string } = {},
): Promise<VerificationSubmissionResult> {
  const url = req.responseUri?.trim()
  if (!url) {
    throw new Error('Presentation request is missing response_uri.')
  }
  const allowHttp = Boolean(options.developerMode)
  assertAllowedTransport(url, { allowHttp })

  const identity = analyzeVerifierIdentity(req, options.tabOrigin)
  const guard = evaluateShareGuard(identity, allowHttp)
  if (guard.blocked) {
    throw new Error(guard.message ?? 'Presentation submission blocked for security reasons.')
  }

  const formParts = [
    `vp_token=${encodeURIComponent(vp)}`,
    `presentation_submission=${encodeURIComponent(buildPresentationSubmission(format, req))}`,
  ]
  if (req.state) {
    formParts.push(`state=${encodeURIComponent(req.state)}`)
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
    },
    { allowHttp, fetchImpl: options.fetchImpl, timeoutMs: options.timeoutMs },
  )

  const body = (await res.json().catch(() => ({}))) as {
    status?: string
    valid?: boolean
    checks?: unknown
    error?: string
    error_description?: string
  }
  if (!res.ok) {
    const detail = body.error_description ?? body.error
    throw new Error(formatHttpError(detail, res.status, 'Verification submission failed'))
  }
  if (typeof body.valid === 'boolean') {
    return { valid: body.valid, checks: normalizeVerificationChecks(body.checks) }
  }
  const accepted = body.status === 'accepted'
  return {
    valid: accepted,
    checks: [
      {
        step: accepted
          ? 'Presentation verified and accepted (OpenID4VP direct_post)'
          : (body.error_description ?? body.error ?? 'Presentation was not accepted by the verifier'),
        passed: accepted,
      },
    ],
  }
}

/**
 * Best-effort OpenID4VP `direct_post` decline (`error=access_denied`) so the verifier
 * stops polling immediately. Never throws.
 */
export async function declinePresentation(
  req: Pick<PresentationRequestParams, 'responseUri' | 'state'>,
  options: { developerMode?: boolean; fetchImpl?: typeof fetch; timeoutMs?: number } = {},
): Promise<void> {
  const url = req.responseUri?.trim()
  if (!url) return
  try {
    assertAllowedTransport(url, { allowHttp: Boolean(options.developerMode) })
  } catch {
    return
  }
  const parts = ['error=access_denied']
  if (req.state) parts.push(`state=${encodeURIComponent(req.state)}`)
  try {
    await fetchWithTimeout(
      url,
      {
        method: 'POST',
        headers: {
          'content-type': 'application/x-www-form-urlencoded',
          accept: 'application/json',
        },
        body: parts.join('&'),
      },
      {
        allowHttp: Boolean(options.developerMode),
        fetchImpl: options.fetchImpl,
        timeoutMs: options.timeoutMs ?? 2000,
      },
    )
  } catch {
    // Best-effort fire-and-forget
  }
}
