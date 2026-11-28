import { b64uDecodeString } from './crypto'
import { buildCredentialClaimUrl, parseCredentialOfferQr, type CredentialOfferQrPayload } from './credentialOfferQr'
import { parseOid4VciCredentialOffer } from './oid4vciOffer'
import { networkErrorHint, resolveIssuerUrl } from './resolveIssuerUrl'
import { decodeSdJwtVc } from './sdjwt'

export type CredentialFormat = 'vc+jwt' | 'vc+sd-jwt' | 'vc-ld'

export type ProofJwtSigner = (nonce: string, audience: string) => Promise<string> | string

export interface WalletClaimResponse {
  format: CredentialFormat
  credential: string
  issuer: string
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
      protocol: 'hosted-claim'
      baseUrl: string
      offerCode: string
    }

const PRE_AUTHORIZED_CODE_GRANT = 'urn:ietf:params:oauth:grant-type:pre-authorized_code'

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

  const hosted = parseHostedClaimUrl(raw)
  if (hosted) {
    return {
      protocol: 'hosted-claim',
      baseUrl: hosted.baseUrl,
      offerCode: hosted.offerCode,
    }
  }

  return null
}

async function claimTrustWeaveDirect(
  offer: CredentialOfferQrPayload,
  holderDid: string,
  fallbackBaseUrl?: string,
): Promise<WalletClaimResponse> {
  const issuerUrl = resolveIssuerUrl(offer.issuerUrl, fallbackBaseUrl)
  const url = buildCredentialClaimUrl(offer, holderDid, issuerUrl)
  const res = await fetch(url)
  if (!res.ok) {
    const body = (await res.json().catch(() => ({}))) as { error?: string }
    throw new Error(body.error ?? `Issuer HTTP ${res.status}`)
  }
  return (await res.json()) as WalletClaimResponse
}

function splitOriginAndPath(issuerUrl: string): { origin: string; issuerPath: string } {
  const u = new URL(issuerUrl)
  const origin = `${u.protocol}//${u.host}`
  const trimmedPath = u.pathname.replace(/\/+$/, '')
  const issuerPath = trimmedPath && trimmedPath !== '/' ? trimmedPath : ''
  return { origin, issuerPath }
}

async function discoverEndpoint(
  metadataUrl: string,
  field: 'credential_endpoint' | 'token_endpoint',
  defaultUrl: string,
  fallbackBaseUrl?: string,
): Promise<string> {
  try {
    const res = await fetch(metadataUrl, { headers: { accept: 'application/json' } })
    if (!res.ok) return defaultUrl
    const data = (await res.json().catch(() => null)) as Record<string, unknown> | null
    const value = data?.[field]
    if (typeof value === 'string' && value.trim()) {
      return resolveIssuerUrl(value.trim(), fallbackBaseUrl)
    }
  } catch {
    // Non-fatal: fall back to standard default endpoint.
  }
  return defaultUrl
}

interface ClaimPreviewFallback {
  issuerName?: string
  credentialTypeName?: string
}

function parseOid4VciCredentialResponse(
  rawCredential: unknown,
  holderDid: string,
  resolvedIssuer: string,
  fallback?: ClaimPreviewFallback,
): WalletClaimResponse {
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
      const subtitleVal = disclosures.find((d) => ['name', 'fullName', 'degree', 'title'].includes(d.name))?.value
      const subtitle =
        typeof subtitleVal === 'string' && subtitleVal.trim()
          ? subtitleVal
          : fallback?.issuerName
      return {
        format: 'vc+sd-jwt',
        credential: trimmed,
        issuer,
        subjectDid,
        type: [vct],
        selectivelyDisclosable: disclosures.map((d) => d.name),
        preview: {
          title: fallback?.credentialTypeName ?? vct,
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
      const issuer =
        typeof payload.iss === 'string'
          ? payload.iss
          : typeof vcIssuer === 'string'
            ? vcIssuer
            : vcIssuer && typeof vcIssuer === 'object' && typeof (vcIssuer as { id?: unknown }).id === 'string'
              ? String((vcIssuer as { id: string }).id)
              : resolvedIssuer
      const subjectDid = typeof payload.sub === 'string' ? payload.sub : holderDid
      const t = vc?.type
      const types = Array.isArray(t) ? t.map(String) : typeof t === 'string' ? [t] : ['VerifiableCredential']
      const subject = (vc?.credentialSubject ?? {}) as Record<string, unknown>
      const title =
        fallback?.credentialTypeName ??
        types.find((x) => x !== 'VerifiableCredential') ??
        'Credential'
      const subtitle =
        String(subject.name ?? subject.fullName ?? subject.degree ?? subject.title ?? '') ||
        fallback?.issuerName ||
        undefined
      return {
        format: 'vc+jwt',
        credential: trimmed,
        issuer,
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
  const title =
    fallback?.credentialTypeName ??
    types.find((x) => x !== 'VerifiableCredential') ??
    'Credential'
  const subtitle =
    String(subject?.name ?? subject?.fullName ?? subject?.degree ?? subject?.title ?? '') ||
    fallback?.issuerName ||
    undefined
  return {
    format: 'vc-ld',
    credential: serialized,
    issuer,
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
): Promise<WalletClaimResponse> {
  if (!signProofJwt) {
    throw new Error('Wallet proof-of-possession signer is required to redeem OpenID4VCI credential offers.')
  }

  const resolvedIssuer = resolveIssuerUrl(offer.issuerBase, fallbackBaseUrl)
  const { origin, issuerPath } = splitOriginAndPath(resolvedIssuer)

  const [credentialEndpoint, tokenEndpoint] = await Promise.all([
    discoverEndpoint(
      `${origin}/.well-known/openid-credential-issuer${issuerPath}`,
      'credential_endpoint',
      `${origin}/credential`,
      fallbackBaseUrl,
    ),
    discoverEndpoint(
      `${origin}/.well-known/oauth-authorization-server${issuerPath}`,
      'token_endpoint',
      `${origin}/oauth/token`,
      fallbackBaseUrl,
    ),
  ])

  const tokenForm =
    `grant_type=${encodeURIComponent(PRE_AUTHORIZED_CODE_GRANT)}` +
    `&pre-authorized_code=${encodeURIComponent(offer.preAuthorizedCode)}`

  const tokenRes = await fetch(tokenEndpoint, {
    method: 'POST',
    headers: {
      'content-type': 'application/x-www-form-urlencoded',
      accept: 'application/json',
    },
    body: tokenForm,
  })
  const tokenBody = (await tokenRes.json().catch(() => ({}))) as {
    access_token?: string
    c_nonce?: string
    error?: string
    error_description?: string
  }
  if (!tokenRes.ok || !tokenBody.access_token || !tokenBody.c_nonce) {
    throw new Error(
      tokenBody.error_description ??
        tokenBody.error ??
        `Token exchange failed (HTTP ${tokenRes.status})`,
    )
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

  const credRes = await fetch(credentialEndpoint, {
    method: 'POST',
    headers: {
      authorization: `Bearer ${tokenBody.access_token}`,
      'content-type': 'application/json',
      accept: 'application/json',
    },
    body: JSON.stringify(credRequestBody),
  })
  const credBody = (await credRes.json().catch(() => ({}))) as {
    credential?: unknown
    error?: string
    error_description?: string
  }
  if (!credRes.ok) {
    throw new Error(
      credBody.error_description ??
        credBody.error ??
        `Credential issuance failed (HTTP ${credRes.status})`,
    )
  }

  return parseOid4VciCredentialResponse(credBody.credential, holderDid, resolvedIssuer, previewFallback)
}

async function claimHostedOffer(
  offer: Extract<IncomingCredentialOffer, { protocol: 'hosted-claim' }>,
  holderDid: string,
  fallbackBaseUrl?: string,
  signProofJwt?: ProofJwtSigner,
): Promise<WalletClaimResponse> {
  const resolvedBase = resolveIssuerUrl(offer.baseUrl, fallbackBaseUrl)
  const url = `${resolvedBase}/api/public/claim/${encodeURIComponent(offer.offerCode)}`
  const res = await fetch(url, { headers: { accept: 'application/json' } })
  const data = (await res.json().catch(() => ({}))) as {
    found?: boolean
    alreadyClaimed?: boolean
    offerUri?: string
    issuerName?: string
    credentialTypeName?: string
    error?: string
  }
  if (!res.ok) {
    throw new Error(data.error ?? `Issuer HTTP ${res.status}`)
  }
  if (!data.found) {
    throw new Error('This credential invitation is no longer valid or has expired.')
  }
  if (data.alreadyClaimed) {
    throw new Error('This credential invitation has already been claimed.')
  }
  const parsedOffer = data.offerUri ? parseOid4VciCredentialOffer(data.offerUri) : null
  if (!parsedOffer) {
    throw new Error(data.error ?? 'Could not read the credential offer from this invitation.')
  }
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
    {
      issuerName: data.issuerName,
      credentialTypeName: data.credentialTypeName,
    },
  )
}

export async function claimIncomingCredentialOffer(
  parsed: IncomingCredentialOffer,
  holderDid: string,
  fallbackBaseUrl?: string,
  signProofJwt?: ProofJwtSigner,
): Promise<WalletClaimResponse> {
  try {
    if (parsed.protocol === 'trustweave-direct') {
      return await claimTrustWeaveDirect(parsed.offer, holderDid, fallbackBaseUrl)
    }
    if (parsed.protocol === 'hosted-claim') {
      return await claimHostedOffer(parsed, holderDid, fallbackBaseUrl, signProofJwt)
    }
    return await claimOid4VciPreAuthorized(parsed, holderDid, fallbackBaseUrl, signProofJwt)
  } catch (e) {
    const msg = e instanceof Error ? e.message : String(e)
    if (msg.includes('Network request failed') || msg.includes('Failed to fetch')) {
      const target =
        parsed.protocol === 'trustweave-direct'
          ? resolveIssuerUrl(parsed.offer.issuerUrl, fallbackBaseUrl)
          : parsed.protocol === 'hosted-claim'
            ? resolveIssuerUrl(parsed.baseUrl, fallbackBaseUrl)
            : resolveIssuerUrl(parsed.issuerBase, fallbackBaseUrl)
      throw new Error(networkErrorHint(target, fallbackBaseUrl))
    }
    throw e
  }
}
