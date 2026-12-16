/**
 * Parse OpenID4VCI credential offers (by-value `credential_offer` AND by-reference
 * `credential_offer_uri`) for wallet redemption.
 * Supports the SaaS demo offer shape and standard pre-authorized_code grants.
 */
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

export interface Oid4VciOfferUriReference {
  offerUri: string
}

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
      // skip malformed query parameter
    }
  }
  return params
}

function extractPreAuthorizedGrant(offer: Record<string, unknown>): {
  code: string
  txCode?: Oid4VciTxCodeSpec
} | null {
  const grants = offer.grants as Record<string, unknown> | undefined
  if (!grants) return null
  const preAuth = grants['urn:ietf:params:oauth:grant-type:pre-authorized_code'] as
    | {
        'pre-authorized_code'?: string
        tx_code?: { input_mode?: unknown; length?: unknown; description?: unknown }
      }
    | undefined
  const code = preAuth?.['pre-authorized_code']
  if (typeof code !== 'string' || !code.trim()) return null

  let txCode: Oid4VciTxCodeSpec | undefined
  if (preAuth?.tx_code && typeof preAuth.tx_code === 'object') {
    txCode = {
      inputMode: typeof preAuth.tx_code.input_mode === 'string' ? preAuth.tx_code.input_mode : undefined,
      length: typeof preAuth.tx_code.length === 'number' ? preAuth.tx_code.length : undefined,
      description: typeof preAuth.tx_code.description === 'string' ? preAuth.tx_code.description : undefined,
    }
  }
  return { code: code.trim(), txCode }
}

export function parseOid4VciOfferObject(raw: unknown): Oid4VciPreAuthorizedOffer | null {
  if (!raw || typeof raw !== 'object') return null
  const offer = raw as Record<string, unknown>
  const issuerBase = typeof offer.credential_issuer === 'string' ? offer.credential_issuer.trim() : ''
  const grant = extractPreAuthorizedGrant(offer)
  if (!issuerBase || !grant) return null
  const configIds = Array.isArray(offer.credential_configuration_ids)
    ? offer.credential_configuration_ids.filter((v): v is string => typeof v === 'string')
    : []
  return {
    issuerBase,
    preAuthorizedCode: grant.code,
    credentialConfigurationIds: configIds,
    ...(grant.txCode ? { txCode: grant.txCode } : {}),
  }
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

/**
 * Parse a by-reference OpenID4VCI credential offer URI (`credential_offer_uri=...`),
 * e.g. `openid-credential-offer://?credential_offer_uri=https%3A%2F%2F...`
 * or `https://issuer.example/offer?credential_offer_uri=https%3A%2F%2F...`.
 */
export function parseOid4VciOfferReference(raw: string): Oid4VciOfferUriReference | null {
  const trimmed = raw.trim()

  if (trimmed.toLowerCase().startsWith('openid-credential-offer://')) {
    const query = trimmed.includes('?') ? trimmed.slice(trimmed.indexOf('?') + 1) : ''
    const params = parseQueryString(query)
    const uri = params.get('credential_offer_uri')?.trim()
    if (uri && isHttpUrl(uri)) {
      return { offerUri: uri }
    }
    return null
  }

  if (trimmed.startsWith('http://') || trimmed.startsWith('https://')) {
    try {
      const url = new URL(trimmed)
      const uri = url.searchParams.get('credential_offer_uri')?.trim()
      if (uri && isHttpUrl(uri)) {
        return { offerUri: uri }
      }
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
    const params = parseQueryString(query)
    const encoded = params.get('credential_offer')
    if (encoded) {
      try {
        return parseOid4VciOfferObject(JSON.parse(encoded) as Record<string, unknown>)
      } catch {
        return null
      }
    }
  }

  if (trimmed.startsWith('http://') || trimmed.startsWith('https://')) {
    try {
      const url = new URL(trimmed)
      const encoded = url.searchParams.get('credential_offer')
      if (encoded) {
        return parseOid4VciOfferObject(JSON.parse(encoded) as Record<string, unknown>)
      }
    } catch {
      return null
    }
  }

  try {
    const parsed = JSON.parse(trimmed) as Record<string, unknown>
    if (parsed.credential_issuer || parsed.grants) {
      return parseOid4VciOfferObject(parsed)
    }
  } catch {
    return null
  }

  return null
}
