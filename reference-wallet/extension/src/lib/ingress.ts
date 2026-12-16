/**
 * OpenID4VCI Credential Offer Ingress & Transport Security for the TrustWeave Chrome Extension.
 *
 * Wire-format parity with TrustWeave SaaS & Expo reference wallet:
 *  - `openid-credential-offer://?credential_offer=...` (pre-authorized code grant)
 *  - `openid-credential-offer://?credential_offer_uri=...` (by-reference offer)
 *  - Hosted claim URL `https://<host>/claim/<code>` -> `/api/public/claim/<code>`
 *  - Discovery via `/.well-known/openid-credential-issuer` & `/.well-known/oauth-authorization-server`
 *  - Proof-of-possession JWT (`typ: 'openid4vci-proof+jwt'`, `iss`, `aud`, `iat`, `nonce`)
 *  - Enforces HTTPS-only unless `developerMode === true`
 */
import {
  b64uDecodeString,
  publicKeyToDidKey,
  signOid4VciProofJwt,
  type Ed25519KeyPair,
} from './crypto'
import {
  extractCredentialSummary,
  type CredentialFormat,
} from './credentialVerify'
import { parsePresentationRequestUri, type ParsedPresentationRequestUri } from './presentation'

export const DEFAULT_FETCH_TIMEOUT_MS = 15_000
export const INSECURE_HTTP_ERROR_MESSAGE =
  'Unencrypted http:// links are blocked. Enable Developer Mode in Settings only for local testing.'

const PRE_AUTHORIZED_CODE_GRANT = 'urn:ietf:params:oauth:grant-type:pre-authorized_code'

export interface FetchOptions {
  timeoutMs?: number
  allowHttp?: boolean
  fetchImpl?: typeof fetch
  signal?: AbortSignal
  txCode?: string
}

export function assertAllowedTransport(
  input: string | URL,
  options: { allowHttp?: boolean } = {},
): void {
  const raw = typeof input === 'string' ? input : input.toString()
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
  url: string,
  init: RequestInit = {},
  options: FetchOptions = {},
): Promise<Response> {
  const timeoutMs = options.timeoutMs ?? DEFAULT_FETCH_TIMEOUT_MS
  const fetchFn = options.fetchImpl ?? globalThis.fetch
  assertAllowedTransport(url, { allowHttp: options.allowHttp })

  const controller = new AbortController()
  let timedOut = false

  const extSignal = options.signal ?? init.signal
  const onExtAbort = () => controller.abort()
  if (extSignal) {
    if (extSignal.aborted) {
      controller.abort()
    } else {
      extSignal.addEventListener('abort', onExtAbort, { once: true })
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
    return await fetchFn(url, { ...init, signal: controller.signal })
  } catch (err) {
    if (timedOut) {
      throw new Error('Request timed out. The server took too long to respond.')
    }
    throw err
  } finally {
    if (timer !== undefined) clearTimeout(timer)
    if (extSignal) extSignal.removeEventListener('abort', onExtAbort)
  }
}

// ---------------------------------------------------------------------------
// Offer & Payload Classification
// ---------------------------------------------------------------------------

export interface Oid4VciTxCodeSpec {
  inputMode?: string
  length?: number
  description?: string
}

export interface Oid4VciPreAuthorizedOffer {
  issuerBase: string
  preAuthorizedCode: string
  credentialConfigurationIds: string[]
  txCode?: Oid4VciTxCodeSpec
}

export type IncomingCredentialOffer =
  | {
      protocol: 'oid4vci-pre-authorized'
      issuerBase: string
      preAuthorizedCode: string
      credentialConfigurationIds: string[]
      txCode?: Oid4VciTxCodeSpec
    }
  | {
      protocol: 'oid4vci-offer-uri'
      offerUri: string
    }
  | {
      protocol: 'hosted-claim'
      baseUrl: string
      offerCode: string
    }
  | {
      protocol: 'direct-credential'
      rawCredential: string
    }

export type ClassifiedIncomingPayload =
  | { kind: 'credential-offer'; raw: string; offer: IncomingCredentialOffer }
  | { kind: 'presentation-request'; raw: string; request: ParsedPresentationRequestUri }
  | { kind: 'unknown'; raw: string }

function parseQueryString(query: string): Map<string, string> {
  const params = new Map<string, string>()
  if (!query) return params
  for (const part of query.split('&')) {
    const eqIdx = part.indexOf('=')
    const rawKey = eqIdx >= 0 ? part.slice(0, eqIdx) : part
    const rawVal = eqIdx >= 0 ? part.slice(eqIdx + 1) : ''
    try {
      const key = decodeURIComponent(rawKey.replace(/\+/g, ' '))
      const val = decodeURIComponent(rawVal.replace(/\+/g, ' '))
      params.set(key, val)
    } catch {
      // skip malformed pair
    }
  }
  return params
}

function isHttpUrl(value: string): boolean {
  const trimmed = value.trim()
  if (!trimmed.startsWith('http://') && !trimmed.startsWith('https://')) return false
  try {
    const u = new URL(trimmed)
    return u.protocol === 'http:' || u.protocol === 'https:'
  } catch {
    return false
  }
}

export function parseOid4VciOfferObject(raw: unknown): Oid4VciPreAuthorizedOffer | null {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return null
  const offer = raw as Record<string, unknown>
  const issuerBase = typeof offer.credential_issuer === 'string' ? offer.credential_issuer.trim() : ''
  const grants = offer.grants as Record<string, unknown> | undefined
  const preAuth = grants?.[PRE_AUTHORIZED_CODE_GRANT] as
    | {
        'pre-authorized_code'?: unknown
        tx_code?: { input_mode?: unknown; length?: unknown; description?: unknown }
      }
    | undefined
  const code = typeof preAuth?.['pre-authorized_code'] === 'string' ? preAuth['pre-authorized_code'].trim() : ''
  if (!issuerBase || !code) return null
  const configIds = Array.isArray(offer.credential_configuration_ids)
    ? offer.credential_configuration_ids.filter((v): v is string => typeof v === 'string')
    : []
  let txCode: Oid4VciTxCodeSpec | undefined
  if (preAuth?.tx_code && typeof preAuth.tx_code === 'object') {
    txCode = {
      inputMode: typeof preAuth.tx_code.input_mode === 'string' ? preAuth.tx_code.input_mode : undefined,
      length: typeof preAuth.tx_code.length === 'number' ? preAuth.tx_code.length : undefined,
      description: typeof preAuth.tx_code.description === 'string' ? preAuth.tx_code.description : undefined,
    }
  }
  return {
    issuerBase,
    preAuthorizedCode: code,
    credentialConfigurationIds: configIds,
    ...(txCode ? { txCode } : {}),
  }
}

export function parseOid4VciOfferReference(raw: string): { offerUri: string } | null {
  const trimmed = raw.trim()
  if (trimmed.toLowerCase().startsWith('openid-credential-offer://')) {
    const query = trimmed.includes('?') ? trimmed.slice(trimmed.indexOf('?') + 1) : ''
    const uri = parseQueryString(query).get('credential_offer_uri')?.trim()
    return uri && isHttpUrl(uri) ? { offerUri: uri } : null
  }
  if (isHttpUrl(trimmed)) {
    try {
      const uri = new URL(trimmed).searchParams.get('credential_offer_uri')?.trim()
      return uri && isHttpUrl(uri) ? { offerUri: uri } : null
    } catch {
      return null
    }
  }
  return null
}

export function parseOid4VciCredentialOffer(raw: string): Oid4VciPreAuthorizedOffer | null {
  const trimmed = raw.trim()
  if (trimmed.toLowerCase().startsWith('openid-credential-offer://')) {
    const query = trimmed.includes('?') ? trimmed.slice(trimmed.indexOf('?') + 1) : ''
    const encoded = parseQueryString(query).get('credential_offer')
    if (encoded) {
      try {
        return parseOid4VciOfferObject(JSON.parse(encoded))
      } catch {
        return null
      }
    }
  }
  if (isHttpUrl(trimmed)) {
    try {
      const encoded = new URL(trimmed).searchParams.get('credential_offer')
      if (encoded) return parseOid4VciOfferObject(JSON.parse(encoded))
    } catch {
      return null
    }
  }
  if (trimmed.startsWith('{') && trimmed.endsWith('}')) {
    try {
      const obj = JSON.parse(trimmed) as Record<string, unknown>
      if (obj.credential_issuer || obj.grants) {
        return parseOid4VciOfferObject(obj)
      }
    } catch {
      return null
    }
  }
  return null
}

export function parseHostedClaimUrl(raw: string): { baseUrl: string; offerCode: string } | null {
  const trimmed = raw.trim()
  if (!isHttpUrl(trimmed)) return null
  try {
    const url = new URL(trimmed)
    const match = url.pathname.match(/^\/claim\/([^/]+)\/?$/)
    if (!match) return null
    const offerCode = decodeURIComponent(match[1]).trim()
    if (!offerCode) return null
    return { baseUrl: `${url.protocol}//${url.host}`, offerCode }
  } catch {
    return null
  }
}

export function parseDirectCredentialPayload(raw: string): string | null {
  const trimmed = raw.trim()
  if (!trimmed) return null
  if (trimmed.startsWith('{') && trimmed.endsWith('}')) {
    try {
      const obj = JSON.parse(trimmed) as Record<string, unknown>
      if (
        obj &&
        typeof obj === 'object' &&
        !Array.isArray(obj) &&
        !obj.credential_issuer &&
        !obj.grants &&
        obj.credentialSubject &&
        typeof obj.credentialSubject === 'object' &&
        !Array.isArray(obj.credentialSubject) &&
        (typeof obj.issuer === 'string' ||
          (obj.issuer && typeof obj.issuer === 'object' && typeof (obj.issuer as { id?: unknown }).id === 'string')) &&
        (Array.isArray(obj.type) || typeof obj.type === 'string')
      ) {
        return trimmed
      }
    } catch {
      return null
    }
    return null
  }
  const jwtPart = trimmed.includes('~') ? trimmed.split('~')[0] : trimmed
  const parts = jwtPart.split('.')
  if (parts.length === 3 && parts.every((p) => /^[A-Za-z0-9_-]+$/.test(p))) {
    try {
      const payload = JSON.parse(b64uDecodeString(parts[1])) as Record<string, unknown>
      if (typeof payload.iss !== 'string' || !payload.iss) return null
      if (trimmed.includes('~') && typeof payload.vct === 'string' && payload.vct) return trimmed
      if (!trimmed.includes('~') && payload.vc && typeof payload.vc === 'object' && !Array.isArray(payload.vc)) {
        return trimmed
      }
    } catch {
      return null
    }
  }
  return null
}

/** Classify any incoming URI, link, QR string, or pasted payload. */
export function classifyIncomingPayload(raw: string): ClassifiedIncomingPayload {
  const trimmed = raw.trim()
  if (!trimmed) return { kind: 'unknown', raw: trimmed }

  const oid4vci = parseOid4VciCredentialOffer(trimmed)
  if (oid4vci) {
    return {
      kind: 'credential-offer',
      raw: trimmed,
      offer: {
        protocol: 'oid4vci-pre-authorized',
        ...oid4vci,
      },
    }
  }

  const oid4vciRef = parseOid4VciOfferReference(trimmed)
  if (oid4vciRef) {
    return {
      kind: 'credential-offer',
      raw: trimmed,
      offer: {
        protocol: 'oid4vci-offer-uri',
        offerUri: oid4vciRef.offerUri,
      },
    }
  }

  const hosted = parseHostedClaimUrl(trimmed)
  if (hosted) {
    return {
      kind: 'credential-offer',
      raw: trimmed,
      offer: {
        protocol: 'hosted-claim',
        baseUrl: hosted.baseUrl,
        offerCode: hosted.offerCode,
      },
    }
  }

  const presReq = parsePresentationRequestUri(trimmed)
  if (presReq) {
    return {
      kind: 'presentation-request',
      raw: trimmed,
      request: presReq,
    }
  }

  const direct = parseDirectCredentialPayload(trimmed)
  if (direct) {
    return {
      kind: 'credential-offer',
      raw: trimmed,
      offer: {
        protocol: 'direct-credential',
        rawCredential: direct,
      },
    }
  }

  return { kind: 'unknown', raw: trimmed }
}

// ---------------------------------------------------------------------------
// OpenID4VCI Claim Execution
// ---------------------------------------------------------------------------

export interface ClaimedCredentialResult {
  format: CredentialFormat
  credential: string
  issuer: string
  issuerName?: string
  issuerOrigin?: string
  issuerTransport?: 'https' | 'http'
  subjectDid: string
  type: string[]
  selectivelyDisclosable: string[]
  preview: { title: string; subtitle?: string }
  validFrom?: string
  validUntil?: string
}

function extractOriginHost(urlOrDid: string | undefined): string | undefined {
  if (!urlOrDid) return undefined
  const trimmed = urlOrDid.trim()
  if (trimmed.startsWith('http://') || trimmed.startsWith('https://')) {
    try {
      return new URL(trimmed).host || undefined
    } catch {
      return undefined
    }
  }
  if (trimmed.startsWith('did:web:')) {
    const rawHost = trimmed.slice('did:web:'.length).split(':')[0] ?? ''
    if (!rawHost) return undefined
    try {
      return decodeURIComponent(rawHost)
    } catch {
      return rawHost
    }
  }
  return undefined
}

function extractTransport(url: string | undefined): 'https' | 'http' | undefined {
  if (!url) return undefined
  const lower = url.trim().toLowerCase()
  if (lower.startsWith('https://')) return 'https'
  if (lower.startsWith('http://')) return 'http'
  return undefined
}

function splitOriginAndPath(issuerUrl: string): { origin: string; issuerPath: string } {
  const u = new URL(issuerUrl)
  const origin = `${u.protocol}//${u.host}`
  const trimmedPath = u.pathname.replace(/\/+$/, '')
  const issuerPath = trimmedPath && trimmedPath !== '/' ? trimmedPath : ''
  return { origin, issuerPath }
}

interface PreviewFallback {
  issuerName?: string
  issuerOrigin?: string
  issuerTransport?: 'https' | 'http'
  credentialTypeName?: string
}

function parseCredentialResponse(
  rawCredential: unknown,
  holderDid: string,
  resolvedIssuer: string,
  fallback?: PreviewFallback,
): ClaimedCredentialResult {
  const issuerOrigin = fallback?.issuerOrigin ?? extractOriginHost(resolvedIssuer)
  const issuerTransport = fallback?.issuerTransport ?? extractTransport(resolvedIssuer)

  let format: CredentialFormat
  let serialized: string

  if (typeof rawCredential === 'string') {
    const trimmed = rawCredential.trim()
    if (trimmed.startsWith('{')) {
      format = 'vc-ld'
      serialized = trimmed
    } else if (trimmed.includes('~')) {
      format = 'vc+sd-jwt'
      serialized = trimmed
    } else if (trimmed.split('.').length === 3) {
      format = 'vc+jwt'
      serialized = trimmed
    } else {
      throw new Error('Issuer returned an unsupported credential string format.')
    }
  } else if (rawCredential && typeof rawCredential === 'object' && !Array.isArray(rawCredential)) {
    format = 'vc-ld'
    serialized = JSON.stringify(rawCredential)
  } else {
    throw new Error('Issuer response did not contain a valid credential.')
  }

  const summary = extractCredentialSummary(serialized, format, {
    issuerDid: resolvedIssuer,
    issuerName: fallback?.issuerName,
    title: fallback?.credentialTypeName,
    subjectDid: holderDid,
  })

  return {
    format,
    credential: serialized,
    issuer: summary.issuerDid || resolvedIssuer,
    issuerName: summary.issuerName ?? fallback?.issuerName,
    issuerOrigin: issuerOrigin ?? extractOriginHost(summary.issuerDid),
    issuerTransport,
    subjectDid: summary.subjectDid ?? holderDid,
    type: summary.types,
    selectivelyDisclosable: summary.selectivelyDisclosable,
    preview: { title: summary.title, subtitle: summary.subtitle },
    validFrom: summary.validFrom,
    validUntil: summary.validUntil,
  }
}

async function discoverIssuerMetadata(
  metadataUrl: string,
  defaultCredentialEndpoint: string,
  fetchOpts: FetchOptions,
): Promise<{ credentialEndpoint: string; issuerName?: string }> {
  assertAllowedTransport(metadataUrl, { allowHttp: fetchOpts.allowHttp })
  try {
    const res = await fetchWithTimeout(metadataUrl, { headers: { accept: 'application/json' } }, fetchOpts)
    if (!res.ok) return { credentialEndpoint: defaultCredentialEndpoint }
    const data = (await res.json().catch(() => null)) as Record<string, unknown> | null
    const rawEndpoint = data?.credential_endpoint
    const credentialEndpoint =
      typeof rawEndpoint === 'string' && rawEndpoint.trim()
        ? rawEndpoint.trim()
        : defaultCredentialEndpoint
    let issuerName: string | undefined
    if (Array.isArray(data?.display)) {
      const first = data.display.find(
        (entry): entry is { name?: unknown } => Boolean(entry && typeof entry === 'object'),
      )
      if (typeof first?.name === 'string' && first.name.trim()) {
        issuerName = first.name.trim()
      }
    }
    return { credentialEndpoint, issuerName }
  } catch {
    return { credentialEndpoint: defaultCredentialEndpoint }
  }
}

async function discoverTokenEndpoint(
  metadataUrl: string,
  defaultUrl: string,
  fetchOpts: FetchOptions,
): Promise<string> {
  assertAllowedTransport(metadataUrl, { allowHttp: fetchOpts.allowHttp })
  try {
    const res = await fetchWithTimeout(metadataUrl, { headers: { accept: 'application/json' } }, fetchOpts)
    if (!res.ok) return defaultUrl
    const data = (await res.json().catch(() => null)) as Record<string, unknown> | null
    const value = data?.token_endpoint
    if (typeof value === 'string' && value.trim()) return value.trim()
  } catch {
    // Non-fatal fallback
  }
  return defaultUrl
}

async function claimOid4VciPreAuthorized(
  offer: Oid4VciPreAuthorizedOffer,
  holderKeyPair: Ed25519KeyPair,
  previewFallback: PreviewFallback | undefined,
  fetchOpts: FetchOptions,
): Promise<ClaimedCredentialResult> {
  const holderDid = publicKeyToDidKey(holderKeyPair.publicKey)
  const resolvedIssuer = offer.issuerBase.replace(/\/+$/, '')
  assertAllowedTransport(resolvedIssuer, { allowHttp: fetchOpts.allowHttp })
  const { origin, issuerPath } = splitOriginAndPath(resolvedIssuer)

  const [issuerMeta, tokenEndpoint] = await Promise.all([
    discoverIssuerMetadata(
      `${origin}/.well-known/openid-credential-issuer${issuerPath}`,
      `${origin}/credential`,
      fetchOpts,
    ),
    discoverTokenEndpoint(
      `${origin}/.well-known/oauth-authorization-server${issuerPath}`,
      `${origin}/oauth/token`,
      fetchOpts,
    ),
  ])

  const providedTxCode = fetchOpts.txCode?.trim()
  if (offer.txCode && !providedTxCode) {
    throw new Error(
      offer.txCode.description?.trim() ||
        'This credential offer requires a verification code (PIN).',
    )
  }

  const tokenForm =
    `grant_type=${encodeURIComponent(PRE_AUTHORIZED_CODE_GRANT)}` +
    `&pre-authorized_code=${encodeURIComponent(offer.preAuthorizedCode)}` +
    (providedTxCode ? `&tx_code=${encodeURIComponent(providedTxCode)}` : '')

  const tokenRes = await fetchWithTimeout(
    tokenEndpoint,
    {
      method: 'POST',
      headers: {
        'content-type': 'application/x-www-form-urlencoded',
        accept: 'application/json',
      },
      body: tokenForm,
    },
    fetchOpts,
  )
  const tokenBody = (await tokenRes.json().catch(() => ({}))) as {
    access_token?: string
    c_nonce?: string
    error?: string
    error_description?: string
  }
  if (!tokenRes.ok || !tokenBody.access_token || !tokenBody.c_nonce) {
    const detail = tokenBody.error_description ?? tokenBody.error
    throw new Error(formatHttpError(detail, tokenRes.status, 'Token exchange failed'))
  }

  const proofJwt = signOid4VciProofJwt(holderDid, holderKeyPair.privateKey, tokenBody.c_nonce, resolvedIssuer)

  const credRequestBody: Record<string, unknown> = {
    proof: {
      proof_type: 'jwt',
      jwt: proofJwt,
    },
  }
  const firstConfigId = offer.credentialConfigurationIds.find((id) => id.trim().length > 0)?.trim()
  if (firstConfigId) {
    credRequestBody.credential_configuration_id = firstConfigId
  }

  const credRes = await fetchWithTimeout(
    issuerMeta.credentialEndpoint,
    {
      method: 'POST',
      headers: {
        authorization: `Bearer ${tokenBody.access_token}`,
        'content-type': 'application/json',
        accept: 'application/json',
      },
      body: JSON.stringify(credRequestBody),
    },
    fetchOpts,
  )
  const credBody = (await credRes.json().catch(() => ({}))) as {
    credential?: unknown
    error?: string
    error_description?: string
  }
  if (!credRes.ok) {
    const detail = credBody.error_description ?? credBody.error
    throw new Error(formatHttpError(detail, credRes.status, 'Credential issuance failed'))
  }

  return parseCredentialResponse(credBody.credential, holderDid, resolvedIssuer, {
    issuerName: previewFallback?.issuerName ?? issuerMeta.issuerName,
    issuerOrigin: previewFallback?.issuerOrigin ?? extractOriginHost(resolvedIssuer),
    issuerTransport:
      previewFallback?.issuerTransport ??
      extractTransport(issuerMeta.credentialEndpoint) ??
      extractTransport(resolvedIssuer),
    credentialTypeName: previewFallback?.credentialTypeName,
  })
}

async function claimOid4VciOfferUri(
  offerUri: string,
  holderKeyPair: Ed25519KeyPair,
  previewFallback: PreviewFallback | undefined,
  fetchOpts: FetchOptions,
): Promise<ClaimedCredentialResult> {
  const res = await fetchWithTimeout(offerUri, { headers: { accept: 'application/json' } }, fetchOpts)
  const data = (await res.json().catch(() => null)) as Record<string, unknown> | null
  if (!res.ok) {
    const detail =
      (typeof data?.error_description === 'string' && data.error_description) ||
      (typeof data?.error === 'string' && data.error) ||
      undefined
    throw new Error(formatHttpError(detail, res.status, 'Offer fetch failed'))
  }
  const parsed = parseOid4VciOfferObject(data)
  if (!parsed) {
    throw new Error('Could not read a valid OpenID4VCI credential offer from the offer link.')
  }
  return claimOid4VciPreAuthorized(
    parsed,
    holderKeyPair,
    {
      issuerName: previewFallback?.issuerName,
      issuerOrigin: previewFallback?.issuerOrigin ?? extractOriginHost(parsed.issuerBase) ?? extractOriginHost(offerUri),
      issuerTransport: previewFallback?.issuerTransport ?? extractTransport(parsed.issuerBase) ?? extractTransport(offerUri),
      credentialTypeName: previewFallback?.credentialTypeName,
    },
    fetchOpts,
  )
}

async function claimHostedOffer(
  baseUrl: string,
  offerCode: string,
  holderKeyPair: Ed25519KeyPair,
  fetchOpts: FetchOptions,
): Promise<ClaimedCredentialResult> {
  const cleanBase = baseUrl.replace(/\/+$/, '')
  const url = `${cleanBase}/api/public/claim/${encodeURIComponent(offerCode)}`
  const res = await fetchWithTimeout(url, { headers: { accept: 'application/json' } }, fetchOpts)
  const data = (await res.json().catch(() => ({}))) as {
    found?: boolean
    alreadyClaimed?: boolean
    offerUri?: string
    issuerName?: string
    credentialTypeName?: string
    error?: string
    error_description?: string
  }
  if (!res.ok) {
    throw new Error(formatHttpError(data.error_description ?? data.error, res.status, 'Issuer request failed'))
  }
  if (!data.found) {
    throw new Error('This credential invitation is no longer valid or has expired.')
  }
  if (data.alreadyClaimed) {
    throw new Error('This credential invitation has already been claimed.')
  }
  const fallback: PreviewFallback = {
    issuerName: data.issuerName,
    issuerOrigin: extractOriginHost(cleanBase),
    issuerTransport: extractTransport(cleanBase),
    credentialTypeName: data.credentialTypeName,
  }
  const parsedOffer = data.offerUri ? parseOid4VciCredentialOffer(data.offerUri) : null
  if (parsedOffer) {
    return claimOid4VciPreAuthorized(parsedOffer, holderKeyPair, fallback, fetchOpts)
  }
  const parsedRef = data.offerUri ? parseOid4VciOfferReference(data.offerUri) : null
  if (parsedRef) {
    return claimOid4VciOfferUri(parsedRef.offerUri, holderKeyPair, fallback, fetchOpts)
  }
  throw new Error(data.error ?? 'Could not read the credential offer from this invitation.')
}

/**
 * Claim a credential from any supported URI (`openid-credential-offer://`, hosted `/claim/<code>`,
 * or direct credential payload), enforcing HTTPS unless `developerMode === true`.
 */
export async function claimCredentialFromUri(
  uri: string,
  holderKeyPair: Ed25519KeyPair,
  options: { developerMode?: boolean; fetchImpl?: typeof fetch; timeoutMs?: number } = {},
): Promise<ClaimedCredentialResult> {
  const classified = classifyIncomingPayload(uri)
  if (classified.kind !== 'credential-offer') {
    throw new Error('Unsupported or invalid credential offer URI.')
  }
  const fetchOpts: FetchOptions = {
    allowHttp: Boolean(options.developerMode),
    fetchImpl: options.fetchImpl,
    timeoutMs: options.timeoutMs,
  }
  const { offer } = classified
  if (offer.protocol === 'direct-credential') {
    return parseCredentialResponse(offer.rawCredential, publicKeyToDidKey(holderKeyPair.publicKey), '')
  }
  if (offer.protocol === 'hosted-claim') {
    return claimHostedOffer(offer.baseUrl, offer.offerCode, holderKeyPair, fetchOpts)
  }
  if (offer.protocol === 'oid4vci-offer-uri') {
    return claimOid4VciOfferUri(offer.offerUri, holderKeyPair, undefined, fetchOpts)
  }
  return claimOid4VciPreAuthorized(offer, holderKeyPair, undefined, fetchOpts)
}
