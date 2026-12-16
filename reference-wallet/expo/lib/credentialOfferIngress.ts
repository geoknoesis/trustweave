import { b64uDecodeString } from './crypto'
import { extractSubjectSubtitle, humanizeCredentialTitle } from './credentialClaims'
import { buildCredentialClaimUrl, parseCredentialOfferQr, type CredentialOfferQrPayload } from './credentialOfferQr'
import { assertAllowedTransport, fetchWithTimeout, formatHttpError } from './fetchWithTimeout'
import {
  parseOid4VciCredentialOffer,
  parseOid4VciOfferObject,
  parseOid4VciOfferReference,
} from './oid4vciOffer'
import { networkErrorHint, resolveIssuerUrl } from './resolveIssuerUrl'
import { decodeSdJwtVc } from './sdjwt'

export type CredentialFormat = 'vc+jwt' | 'vc+sd-jwt' | 'vc-ld'

export type ProofJwtSigner = (nonce: string, audience: string) => Promise<string> | string

export interface WalletClaimResponse {
  format: CredentialFormat
  credential: string
  issuer: string
  issuerName?: string
  issuerOrigin?: string
  issuerTransport?: 'https' | 'http'
  subjectDid?: string
  type?: string[]
  selectivelyDisclosable?: string[]
  preview?: { title: string; subtitle?: string }
}

export type IncomingCredentialOffer =
  | { protocol: 'trustweave-direct'; offer: CredentialOfferQrPayload }
  | {
      protocol: 'oid4vci-pre-authorized'
      issuerBase: string
      preAuthorizedCode: string
      credentialConfigurationIds: string[]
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

const PRE_AUTHORIZED_CODE_GRANT = 'urn:ietf:params:oauth:grant-type:pre-authorized_code'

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

/** Return the remote URL targeted by an incoming offer (if any). */
export function offerTargetUrl(parsed: IncomingCredentialOffer): string | undefined {
  switch (parsed.protocol) {
    case 'trustweave-direct':
      return parsed.offer.issuerUrl
    case 'oid4vci-pre-authorized':
      return parsed.issuerBase
    case 'oid4vci-offer-uri':
      return parsed.offerUri
    case 'hosted-claim':
      return parsed.baseUrl
    case 'direct-credential':
      return undefined
  }
}

/** True when redeeming the offer typically consumes a single-use server code. */
export function isOneTimeCredentialOffer(parsed: IncomingCredentialOffer): boolean {
  return (
    parsed.protocol === 'oid4vci-pre-authorized' ||
    parsed.protocol === 'oid4vci-offer-uri' ||
    parsed.protocol === 'hosted-claim'
  )
}

/** Parse a TrustWeave SaaS hosted claim URL (`https://<host>/claim/<offerCode>`). */
export function parseHostedClaimUrl(raw: string): { baseUrl: string; offerCode: string } | null {
  const trimmed = raw.trim()
  if (!trimmed.startsWith('http://') && !trimmed.startsWith('https://')) return null
  try {
    const url = new URL(trimmed)
    const match = url.pathname.match(/^\/claim\/([^/]+)\/?$/)
    if (!match) return null
    const offerCode = decodeURIComponent(match[1]).trim()
    if (!offerCode) return null
    return {
      baseUrl: `${url.protocol}//${url.host}`,
      offerCode,
    }
  } catch {
    return null
  }
}

/**
 * Detect a raw VC-LD JSON, VC-JWT, or SD-JWT VC payload directly embedded in a QR code
 * (such as TrustWeave SaaS `CredentialQrCode`), so it routes through fail-closed import.
 */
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
        obj.type !== 'trustweave-holder' &&
        obj.type !== 'trustweave-credential-offer' &&
        obj.type !== 'trustweave-presentation-request' &&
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

  // Compact JWS / SD-JWT VC
  const jwtPart = trimmed.includes('~') ? trimmed.split('~')[0] : trimmed
  const parts = jwtPart.split('.')
  if (parts.length === 3 && parts.every((p) => /^[A-Za-z0-9_-]+$/.test(p))) {
    try {
      const payload = JSON.parse(b64uDecodeString(parts[1])) as Record<string, unknown>
      if (typeof payload.iss !== 'string' || !payload.iss) return null
      if (trimmed.includes('~') && typeof payload.vct === 'string' && payload.vct) {
        return trimmed
      }
      if (
        !trimmed.includes('~') &&
        payload.vc &&
        typeof payload.vc === 'object' &&
        !Array.isArray(payload.vc)
      ) {
        return trimmed
      }
    } catch {
      return null
    }
  }

  return null
}

/** Parse any supported credential-offer QR (issuer URL comes from the QR, not hardcoded). */
export function parseIncomingCredentialQr(raw: string): IncomingCredentialOffer | null {
  const trustweave = parseCredentialOfferQr(raw)
  if (trustweave) return { protocol: 'trustweave-direct', offer: trustweave }

  const oid4vci = parseOid4VciCredentialOffer(raw)
  if (oid4vci) {
    return {
      protocol: 'oid4vci-pre-authorized',
      issuerBase: oid4vci.issuerBase,
      preAuthorizedCode: oid4vci.preAuthorizedCode,
      credentialConfigurationIds: oid4vci.credentialConfigurationIds,
    }
  }

  const oid4vciRef = parseOid4VciOfferReference(raw)
  if (oid4vciRef) {
    return {
      protocol: 'oid4vci-offer-uri',
      offerUri: oid4vciRef.offerUri,
    }
  }

  const hosted = parseHostedClaimUrl(raw)
  if (hosted) {
    return {
      protocol: 'hosted-claim',
      baseUrl: hosted.baseUrl,
      offerCode: hosted.offerCode,
    }
  }

  const directCred = parseDirectCredentialPayload(raw)
  if (directCred) {
    return {
      protocol: 'direct-credential',
      rawCredential: directCred,
    }
  }

  return null
}

function extractTransport(url: string | undefined): 'https' | 'http' | undefined {
  if (!url) return undefined
  const lower = url.trim().toLowerCase()
  if (lower.startsWith('https://')) return 'https'
  if (lower.startsWith('http://')) return 'http'
  return undefined
}

interface FetchOpts {
  signal?: AbortSignal
  timeoutMs?: number
  allowHttp?: boolean
}

async function claimTrustWeaveDirect(
  offer: CredentialOfferQrPayload,
  holderDid: string,
  fallbackBaseUrl?: string,
  fetchOpts: FetchOpts = {},
): Promise<WalletClaimResponse> {
  const issuerUrl = resolveIssuerUrl(offer.issuerUrl, fallbackBaseUrl)
  const url = buildCredentialClaimUrl(offer, holderDid, issuerUrl)
  const res = await fetchWithTimeout(
    url,
    { signal: fetchOpts.signal, allowHttp: fetchOpts.allowHttp },
    fetchOpts.timeoutMs,
  )
  if (!res.ok) {
    const body = (await res.json().catch(() => ({}))) as { error?: string; error_description?: string }
    throw new Error(formatHttpError(body.error_description ?? body.error, res.status, 'Issuer request failed'))
  }
  const body = (await res.json()) as WalletClaimResponse
  return {
    ...body,
    issuerOrigin: body.issuerOrigin ?? extractOriginHost(issuerUrl),
    issuerTransport: body.issuerTransport ?? extractTransport(issuerUrl),
    preview: body.preview
      ? {
          title: humanizeCredentialTitle(body.preview.title),
          subtitle: body.preview.subtitle,
        }
      : undefined,
  }
}

function splitOriginAndPath(issuerUrl: string): { origin: string; issuerPath: string } {
  const u = new URL(issuerUrl)
  const origin = `${u.protocol}//${u.host}`
  const trimmedPath = u.pathname.replace(/\/+$/, '')
  const issuerPath = trimmedPath && trimmedPath !== '/' ? trimmedPath : ''
  return { origin, issuerPath }
}

interface DiscoveredIssuerMetadata {
  credentialEndpoint: string
  issuerName?: string
}

async function discoverIssuerMetadata(
  metadataUrl: string,
  defaultCredentialEndpoint: string,
  fallbackBaseUrl?: string,
  fetchOpts: FetchOpts = {},
): Promise<DiscoveredIssuerMetadata> {
  assertAllowedTransport(metadataUrl, { allowHttp: fetchOpts.allowHttp })
  try {
    const res = await fetchWithTimeout(
      metadataUrl,
      { headers: { accept: 'application/json' }, signal: fetchOpts.signal, allowHttp: fetchOpts.allowHttp },
      fetchOpts.timeoutMs,
    )
    if (!res.ok) return { credentialEndpoint: defaultCredentialEndpoint }
    const data = (await res.json().catch(() => null)) as Record<string, unknown> | null
    const rawEndpoint = data?.credential_endpoint
    const credentialEndpoint =
      typeof rawEndpoint === 'string' && rawEndpoint.trim()
        ? resolveIssuerUrl(rawEndpoint.trim(), fallbackBaseUrl)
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
  } catch (err) {
    if (fetchOpts.signal?.aborted) throw err
    return { credentialEndpoint: defaultCredentialEndpoint }
  }
}

async function discoverEndpoint(
  metadataUrl: string,
  field: 'credential_endpoint' | 'token_endpoint',
  defaultUrl: string,
  fallbackBaseUrl?: string,
  fetchOpts: FetchOpts = {},
): Promise<string> {
  assertAllowedTransport(metadataUrl, { allowHttp: fetchOpts.allowHttp })
  try {
    const res = await fetchWithTimeout(
      metadataUrl,
      { headers: { accept: 'application/json' }, signal: fetchOpts.signal, allowHttp: fetchOpts.allowHttp },
      fetchOpts.timeoutMs,
    )
    if (!res.ok) return defaultUrl
    const data = (await res.json().catch(() => null)) as Record<string, unknown> | null
    const value = data?.[field]
    if (typeof value === 'string' && value.trim()) {
      return resolveIssuerUrl(value.trim(), fallbackBaseUrl)
    }
  } catch (err) {
    if (fetchOpts.signal?.aborted) throw err
    // Non-fatal: fall back to standard default endpoint.
  }
  return defaultUrl
}

interface ClaimPreviewFallback {
  issuerName?: string
  issuerOrigin?: string
  issuerTransport?: 'https' | 'http'
  credentialTypeName?: string
}

function parseOid4VciCredentialResponse(
  rawCredential: unknown,
  holderDid: string,
  resolvedIssuer: string,
  fallback?: ClaimPreviewFallback,
): WalletClaimResponse {
  const originHost = fallback?.issuerOrigin ?? extractOriginHost(resolvedIssuer)
  const issuerTransport = fallback?.issuerTransport ?? extractTransport(resolvedIssuer)

  if (typeof rawCredential === 'string') {
    const trimmed = rawCredential.trim()
    if (trimmed.startsWith('{')) {
      try {
        const parsed = JSON.parse(trimmed) as Record<string, unknown>
        return buildVcLdClaimResponse(parsed, trimmed, holderDid, resolvedIssuer, fallback)
      } catch {
        throw new Error('Issuer returned malformed JSON credential.')
      }
    }

    if (trimmed.includes('~')) {
      const decoded = decodeSdJwtVc(trimmed)
      const issuer = String(decoded.issuerPayload.iss ?? resolvedIssuer)
      const subjectDid = String(decoded.issuerPayload.sub ?? holderDid)
      const vct = String(decoded.issuerPayload.vct ?? fallback?.credentialTypeName ?? 'Credential')
      const disclosures = decoded.disclosures
      const claimMap: Record<string, unknown> = {}
      for (const d of disclosures) claimMap[d.name] = d.value
      const subtitle = extractSubjectSubtitle(claimMap, fallback?.issuerName)
      const title = humanizeCredentialTitle(fallback?.credentialTypeName ?? vct)
      return {
        format: 'vc+sd-jwt',
        credential: trimmed,
        issuer,
        issuerName: fallback?.issuerName,
        issuerOrigin: originHost ?? extractOriginHost(issuer),
        issuerTransport,
        subjectDid,
        type: [vct],
        selectivelyDisclosable: disclosures.map((d) => d.name),
        preview: {
          title,
          subtitle,
        },
      }
    }

    const parts = trimmed.split('.')
    if (parts.length === 3) {
      let payload: Record<string, unknown> = {}
      try {
        payload = JSON.parse(b64uDecodeString(parts[1])) as Record<string, unknown>
      } catch {
        // fallback to defaults below
      }
      const vc = payload.vc as Record<string, unknown> | undefined
      const vcIssuer = vc?.issuer
      const vcIssuerName =
        vcIssuer && typeof vcIssuer === 'object' && typeof (vcIssuer as { name?: unknown }).name === 'string'
          ? String((vcIssuer as { name: string }).name).trim() || undefined
          : undefined
      const issuer =
        typeof payload.iss === 'string'
          ? payload.iss
          : typeof vcIssuer === 'string'
            ? vcIssuer
            : vcIssuer && typeof vcIssuer === 'object' && typeof (vcIssuer as { id?: unknown }).id === 'string'
              ? String((vcIssuer as { id: string }).id)
              : resolvedIssuer
      const issuerName = vcIssuerName ?? fallback?.issuerName
      const subjectDid = typeof payload.sub === 'string' ? payload.sub : holderDid
      const t = vc?.type
      const types = Array.isArray(t) ? t.map(String) : typeof t === 'string' ? [t] : ['VerifiableCredential']
      const subject = (vc?.credentialSubject ?? {}) as Record<string, unknown>
      const rawTitle =
        fallback?.credentialTypeName ??
        types.find((x) => x !== 'VerifiableCredential') ??
        'Credential'
      const title = humanizeCredentialTitle(rawTitle)
      const subtitle = extractSubjectSubtitle(subject, issuerName)
      return {
        format: 'vc+jwt',
        credential: trimmed,
        issuer,
        issuerName,
        issuerOrigin: originHost ?? extractOriginHost(issuer),
        issuerTransport,
        subjectDid,
        type: types,
        selectivelyDisclosable: [],
        preview: { title, subtitle },
      }
    }

    throw new Error('Issuer returned an unsupported credential string format.')
  }

  if (rawCredential && typeof rawCredential === 'object' && !Array.isArray(rawCredential)) {
    const obj = rawCredential as Record<string, unknown>
    return buildVcLdClaimResponse(obj, JSON.stringify(obj), holderDid, resolvedIssuer, fallback)
  }

  throw new Error('Issuer response did not contain a valid credential.')
}

function buildVcLdClaimResponse(
  obj: Record<string, unknown>,
  serialized: string,
  holderDid: string,
  resolvedIssuer: string,
  fallback?: ClaimPreviewFallback,
): WalletClaimResponse {
  const rawIssuer = obj.issuer
  const issuer =
    typeof rawIssuer === 'string'
      ? rawIssuer
      : rawIssuer && typeof rawIssuer === 'object' && typeof (rawIssuer as { id?: unknown }).id === 'string'
        ? String((rawIssuer as { id: string }).id)
        : resolvedIssuer
  const vcIssuerName =
    rawIssuer && typeof rawIssuer === 'object' && typeof (rawIssuer as { name?: unknown }).name === 'string'
      ? String((rawIssuer as { name: string }).name).trim() || undefined
      : undefined
  const issuerName = vcIssuerName ?? fallback?.issuerName
  const issuerOrigin = fallback?.issuerOrigin ?? extractOriginHost(resolvedIssuer) ?? extractOriginHost(issuer)
  const issuerTransport = fallback?.issuerTransport ?? extractTransport(resolvedIssuer)
  const t = obj.type
  const types = Array.isArray(t)
    ? t.map(String)
    : typeof t === 'string'
      ? [t]
      : ['VerifiableCredential']
  const subject =
    obj.credentialSubject && typeof obj.credentialSubject === 'object' && !Array.isArray(obj.credentialSubject)
      ? (obj.credentialSubject as Record<string, unknown>)
      : undefined
  const subjectDid = typeof subject?.id === 'string' && subject.id.trim() ? subject.id : holderDid
  const rawTitle =
    fallback?.credentialTypeName ??
    types.find((x) => x !== 'VerifiableCredential') ??
    'Credential'
  const title = humanizeCredentialTitle(rawTitle)
  const subtitle = extractSubjectSubtitle(subject, issuerName)
  return {
    format: 'vc-ld',
    credential: serialized,
    issuer,
    issuerName,
    issuerOrigin,
    issuerTransport,
    subjectDid,
    type: types,
    selectivelyDisclosable: [],
    preview: { title, subtitle },
  }
}

async function claimOid4VciPreAuthorized(
  offer: Extract<IncomingCredentialOffer, { protocol: 'oid4vci-pre-authorized' }>,
  holderDid: string,
  fallbackBaseUrl?: string,
  signProofJwt?: ProofJwtSigner,
  previewFallback?: ClaimPreviewFallback,
  fetchOpts: FetchOpts = {},
): Promise<WalletClaimResponse> {
  if (!signProofJwt) {
    throw new Error('Wallet proof-of-possession signer is required to redeem OpenID4VCI credential offers.')
  }

  const resolvedIssuer = resolveIssuerUrl(offer.issuerBase, fallbackBaseUrl)
  assertAllowedTransport(resolvedIssuer, { allowHttp: fetchOpts.allowHttp })
  const { origin, issuerPath } = splitOriginAndPath(resolvedIssuer)

  const [issuerMeta, tokenEndpoint] = await Promise.all([
    discoverIssuerMetadata(
      `${origin}/.well-known/openid-credential-issuer${issuerPath}`,
      `${origin}/credential`,
      fallbackBaseUrl,
      fetchOpts,
    ),
    discoverEndpoint(
      `${origin}/.well-known/oauth-authorization-server${issuerPath}`,
      'token_endpoint',
      `${origin}/oauth/token`,
      fallbackBaseUrl,
      fetchOpts,
    ),
  ])

  const providedTxCode = (fetchOpts as { txCode?: string }).txCode?.trim()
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
      signal: fetchOpts.signal,
      allowHttp: fetchOpts.allowHttp,
    },
    fetchOpts.timeoutMs,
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

  const proofJwt = await signProofJwt(tokenBody.c_nonce, resolvedIssuer)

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
      signal: fetchOpts.signal,
      allowHttp: fetchOpts.allowHttp,
    },
    fetchOpts.timeoutMs,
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

  return parseOid4VciCredentialResponse(credBody.credential, holderDid, resolvedIssuer, {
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
  offer: Extract<IncomingCredentialOffer, { protocol: 'oid4vci-offer-uri' }>,
  holderDid: string,
  fallbackBaseUrl?: string,
  signProofJwt?: ProofJwtSigner,
  previewFallback?: ClaimPreviewFallback,
  fetchOpts: FetchOpts = {},
): Promise<WalletClaimResponse> {
  const resolvedOfferUri = resolveIssuerUrl(offer.offerUri, fallbackBaseUrl)
  const res = await fetchWithTimeout(
    resolvedOfferUri,
    { headers: { accept: 'application/json' }, signal: fetchOpts.signal, allowHttp: fetchOpts.allowHttp },
    fetchOpts.timeoutMs,
  )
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
    {
      protocol: 'oid4vci-pre-authorized',
      issuerBase: parsed.issuerBase,
      preAuthorizedCode: parsed.preAuthorizedCode,
      credentialConfigurationIds: parsed.credentialConfigurationIds,
    },
    holderDid,
    fallbackBaseUrl,
    signProofJwt,
    {
      issuerName: previewFallback?.issuerName,
      issuerOrigin: previewFallback?.issuerOrigin ?? extractOriginHost(parsed.issuerBase) ?? extractOriginHost(resolvedOfferUri),
      issuerTransport: previewFallback?.issuerTransport ?? extractTransport(parsed.issuerBase) ?? extractTransport(resolvedOfferUri),
      credentialTypeName: previewFallback?.credentialTypeName,
    },
    fetchOpts,
  )
}

async function claimHostedOffer(
  offer: Extract<IncomingCredentialOffer, { protocol: 'hosted-claim' }>,
  holderDid: string,
  fallbackBaseUrl?: string,
  signProofJwt?: ProofJwtSigner,
  fetchOpts: FetchOpts = {},
): Promise<WalletClaimResponse> {
  const resolvedBase = resolveIssuerUrl(offer.baseUrl, fallbackBaseUrl)
  const url = `${resolvedBase}/api/public/claim/${encodeURIComponent(offer.offerCode)}`
  const res = await fetchWithTimeout(
    url,
    { headers: { accept: 'application/json' }, signal: fetchOpts.signal, allowHttp: fetchOpts.allowHttp },
    fetchOpts.timeoutMs,
  )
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
  const fallback: ClaimPreviewFallback = {
    issuerName: data.issuerName,
    issuerOrigin: extractOriginHost(resolvedBase),
    issuerTransport: extractTransport(resolvedBase),
    credentialTypeName: data.credentialTypeName,
  }
  const parsedOffer = data.offerUri ? parseOid4VciCredentialOffer(data.offerUri) : null
  if (parsedOffer) {
    return claimOid4VciPreAuthorized(
      {
        protocol: 'oid4vci-pre-authorized',
        issuerBase: parsedOffer.issuerBase,
        preAuthorizedCode: parsedOffer.preAuthorizedCode,
        credentialConfigurationIds: parsedOffer.credentialConfigurationIds,
      },
      holderDid,
      fallbackBaseUrl,
      signProofJwt,
      fallback,
      fetchOpts,
    )
  }
  const parsedRef = data.offerUri ? parseOid4VciOfferReference(data.offerUri) : null
  if (parsedRef) {
    return claimOid4VciOfferUri(
      { protocol: 'oid4vci-offer-uri', offerUri: parsedRef.offerUri },
      holderDid,
      fallbackBaseUrl,
      signProofJwt,
      fallback,
      fetchOpts,
    )
  }
  throw new Error(data.error ?? 'Could not read the credential offer from this invitation.')
}

export async function claimIncomingCredentialOffer(
  parsed: IncomingCredentialOffer,
  holderDid: string,
  fallbackBaseUrl?: string,
  signProofJwt?: ProofJwtSigner,
  options: { developerMode?: boolean; signal?: AbortSignal; timeoutMs?: number } = {},
): Promise<WalletClaimResponse> {
  const fetchOpts: FetchOpts = {
    signal: options.signal,
    timeoutMs: options.timeoutMs,
    allowHttp: Boolean(options.developerMode),
  }
  try {
    if (parsed.protocol === 'direct-credential') {
      return parseOid4VciCredentialResponse(parsed.rawCredential, holderDid, '')
    }
    if (parsed.protocol === 'trustweave-direct') {
      return await claimTrustWeaveDirect(parsed.offer, holderDid, fallbackBaseUrl, fetchOpts)
    }
    if (parsed.protocol === 'hosted-claim') {
      return await claimHostedOffer(parsed, holderDid, fallbackBaseUrl, signProofJwt, fetchOpts)
    }
    if (parsed.protocol === 'oid4vci-offer-uri') {
      return await claimOid4VciOfferUri(parsed, holderDid, fallbackBaseUrl, signProofJwt, undefined, fetchOpts)
    }
    return await claimOid4VciPreAuthorized(parsed, holderDid, fallbackBaseUrl, signProofJwt, undefined, fetchOpts)
  } catch (e) {
    const msg = e instanceof Error ? e.message : String(e)
    if (msg.includes('Network request failed') || msg.includes('Failed to fetch')) {
      const targetRaw = offerTargetUrl(parsed) ?? ''
      const target = targetRaw ? resolveIssuerUrl(targetRaw, fallbackBaseUrl) : ''
      throw new Error(networkErrorHint(target || 'the issuer', fallbackBaseUrl, Boolean(options.developerMode)))
    }
    throw e
  }
}
