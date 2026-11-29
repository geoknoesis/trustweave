/**
 * Decode a stored credential into human-displayable claim rows for the holder's
 * own detail view.
 *
 * Nested objects/arrays are flattened into an indented tree of rows (a group
 * header with indented sub-rows) rather than dumped as raw JSON, so the display
 * stays readable. Portrait/image claims and JWT/SD-JWT envelope fields are
 * omitted (the portrait is shown separately as a photo). Sync — the Expo demo
 * carries no JWE claims.
 */
import { decodeSdJwtVc } from './sdjwt'
import { b64uDecodeString } from './crypto'
import type { StoredCredential } from './storage'

export function humanClaimName(name: string): string {
  return name
    .replace(/([a-z0-9])([A-Z])/g, '$1 $2')
    .replace(/([A-Z]+)([A-Z][a-z])/g, '$1 $2')
    .replace(/[_-]+/g, ' ')
    .replace(/\s+/g, ' ')
    .trim()
    .replace(/\b\w/g, (c) => c.toUpperCase())
}

/**
 * Humanize a PascalCase / snake_case credential type identifier (e.g.
 * `EmploymentCredential` -> `Employment Credential`, `FAAAirspaceAuthorization`
 * -> `FAA Airspace Authorization`), while leaving already-spaced display titles intact.
 */
export function humanizeCredentialTitle(raw: string): string {
  const trimmed = raw.trim()
  if (!trimmed) return 'Credential'
  // If the string already contains spaces and isn't snake/kebab case, preserve it as-is.
  if (trimmed.includes(' ') && !trimmed.includes('_')) return trimmed
  return trimmed
    .replace(/([a-z0-9])([A-Z])/g, '$1 $2')
    .replace(/([A-Z]+)([A-Z][a-z])/g, '$1 $2')
    .replace(/[_-]+/g, ' ')
    .replace(/\s+/g, ' ')
    .trim()
    .replace(/(^|\s)([a-z])/g, (m, sp: string, ch: string) => `${sp}${ch.toUpperCase()}`)
}

function cleanSubtitleValue(val: unknown): string | undefined {
  if (typeof val !== 'string') return undefined
  const trimmed = val.trim()
  if (!trimmed || trimmed.toLowerCase().startsWith('did:')) return undefined
  return trimmed
}

/**
 * Extract a helpful cardholder/subject subtitle from credential claims across
 * common schemas (`name`, `fullName`, `employeeName`, `recipientName`,
 * `studentName`, `holderName`, `givenName` + `familyName`, `firstName` + `lastName`,
 * `degree`, `title`), filtering out raw `did:` identifiers.
 */
export function extractSubjectSubtitle(
  claims: Record<string, unknown> | undefined,
  fallback?: string,
): string | undefined {
  if (claims) {
    const directKeys = [
      'name',
      'fullName',
      'employeeName',
      'recipientName',
      'studentName',
      'holderName',
    ] as const
    for (const key of directKeys) {
      const clean = cleanSubtitleValue(claims[key])
      if (clean) return clean
    }
    const given = cleanSubtitleValue(claims.givenName) ?? ''
    const family = cleanSubtitleValue(claims.familyName) ?? ''
    if (given || family) {
      return [given, family].filter(Boolean).join(' ')
    }
    const first = cleanSubtitleValue(claims.firstName) ?? ''
    const last = cleanSubtitleValue(claims.lastName) ?? ''
    if (first || last) {
      return [first, last].filter(Boolean).join(' ')
    }
    for (const key of ['degree', 'title'] as const) {
      const clean = cleanSubtitleValue(claims[key])
      if (clean) return clean
    }
  }
  return cleanSubtitleValue(fallback)
}

const ISO_DATE_ONLY = /^\d{4}-\d{2}-\d{2}$/
const ISO_TIMESTAMP = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(?::\d{2}(?:\.\d+)?)?(?:Z|[+-]\d{2}:?\d{2})?$/
const COMPACT_JWE_PART = /^[A-Za-z0-9_-]*$/

export function isCompactJweString(value: string): boolean {
  const trimmed = value.trim()
  const parts = trimmed.split('.')
  if (parts.length !== 5) return false
  // Compact JWE: protected.encrypted_key.iv.ciphertext.tag (encrypted_key may be empty for dir)
  if (!parts[0] || !parts[2] || !parts[3] || !parts[4]) return false
  if (!parts.every((p) => COMPACT_JWE_PART.test(p))) return false
  try {
    const header = JSON.parse(b64uDecodeString(parts[0])) as Record<string, unknown>
    return Boolean(
      header &&
        typeof header === 'object' &&
        (typeof header.enc === 'string' || typeof header.alg === 'string'),
    )
  } catch {
    return false
  }
}

export function isJweClaimObject(value: unknown): boolean {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return false
  const obj = value as Record<string, unknown>
  return (
    typeof obj.protected === 'string' &&
    typeof obj.iv === 'string' &&
    typeof obj.ciphertext === 'string' &&
    typeof obj.tag === 'string'
  )
}

/** Format primitive claim values cleanly for humans (`Yes`/`No` for booleans, formatted dates for ISO strings, encrypted badge for compact JWE). */
export function formatClaimValue(value: string | number | boolean): string {
  if (typeof value === 'boolean') return value ? 'Yes' : 'No'
  if (typeof value === 'string') {
    const trimmed = value.trim()
    if (isCompactJweString(trimmed)) return 'Protected (encrypted)'
    if (ISO_DATE_ONLY.test(trimmed)) {
      const [y, m, d] = trimmed.split('-').map(Number)
      const dt = new Date(Date.UTC(y, m - 1, d))
      if (!Number.isNaN(dt.getTime())) {
        return dt.toLocaleDateString(undefined, {
          day: 'numeric',
          month: 'short',
          year: 'numeric',
          timeZone: 'UTC',
        })
      }
    } else if (ISO_TIMESTAMP.test(trimmed)) {
      const ms = Date.parse(trimmed)
      if (Number.isFinite(ms)) {
        return new Date(ms).toLocaleDateString(undefined, {
          day: 'numeric',
          month: 'short',
          year: 'numeric',
        })
      }
    }
    return value
  }
  return String(value)
}

export interface ClaimRow {
  /** Stable React key. */
  key: string
  /** Humanised label. */
  label: string
  /** Primitive value as text, or `null` for a group header (object/array). */
  value: string | null
  /** Indentation level (0 = top-level claim). */
  depth: number
  /** True when this top-level claim is selectively disclosable. */
  shareable: boolean
}

const ENVELOPE_KEYS = new Set([
  'iss', 'sub', 'aud', 'iat', 'exp', 'nbf', 'jti', 'cnf',
  'vct', 'vc', 'type', '@context', 'id', '_sd', '_sd_alg', 'status', 'proof',
])

const IMAGE_KEY = /portrait|photo|image|picture|avatar/i
const MAX_DEPTH = 4

function isImageish(name: string, value: unknown): boolean {
  if (IMAGE_KEY.test(name)) return true
  if (typeof value === 'string' && value.startsWith('data:image/')) return true
  return false
}

function isPrimitive(v: unknown): v is string | number | boolean {
  return typeof v === 'string' || typeof v === 'number' || typeof v === 'boolean'
}

/** Recursively turn one claim into one or more rows. */
function flatten(rawName: string, value: unknown, depth: number, shareable: boolean, keyPath: string, out: ClaimRow[]): void {
  if (value === null || value === undefined) return
  if (isImageish(rawName, value)) return

  const label = humanClaimName(rawName)

  if (isPrimitive(value)) {
    const text = formatClaimValue(value)
    if (text === '') return
    out.push({ key: keyPath, label, value: text, depth, shareable })
    return
  }

  if (Array.isArray(value)) {
    if (value.length === 0) return
    if (value.every(isPrimitive)) {
      out.push({ key: keyPath, label, value: value.map(formatClaimValue).join(', '), depth, shareable })
      return
    }
    out.push({ key: keyPath, label, value: null, depth, shareable })
    if (depth >= MAX_DEPTH) return
    value.forEach((item, i) => flatten(`${rawName} ${i + 1}`, item, depth + 1, false, `${keyPath}.${i}`, out))
    return
  }

  if (isJweClaimObject(value)) {
    out.push({ key: keyPath, label, value: 'Protected (encrypted)', depth, shareable })
    return
  }

  const entries = Object.entries(value as Record<string, unknown>)
  const shown = entries.filter(([k, v]) => !isImageish(k, v) && v !== null && v !== undefined)
  if (shown.length === 0) return
  out.push({ key: keyPath, label, value: null, depth, shareable })
  if (depth >= MAX_DEPTH) return
  for (const [k, v] of shown) flatten(k, v, depth + 1, false, `${keyPath}.${k}`, out)
}

function rawClaimsFor(cred: StoredCredential): Record<string, unknown> {
  const claims: Record<string, unknown> = {}
  if (cred.format === 'vc+sd-jwt') {
    const decoded = decodeSdJwtVc(cred.credential)
    for (const [k, v] of Object.entries(decoded.issuerPayload)) claims[k] = v
    for (const d of decoded.disclosures) claims[d.name] = d.value
  } else if (cred.format === 'vc-ld') {
    const parsed = JSON.parse(cred.credential) as Record<string, unknown>
    const subject = (parsed.credentialSubject ?? {}) as Record<string, unknown>
    for (const [k, v] of Object.entries(subject)) claims[k] = v
  } else {
    const parts = cred.credential.split('.')
    if (parts.length === 3) {
      const payload = JSON.parse(b64uDecodeString(parts[1])) as Record<string, unknown>
      const vc = (payload.vc ?? {}) as Record<string, unknown>
      const subject = (vc.credentialSubject ?? {}) as Record<string, unknown>
      for (const [k, v] of Object.entries(subject)) claims[k] = v
    }
  }
  return claims
}

/** Decode the credential into a flat, indentation-aware list of display rows.
 *  Never throws — returns `[]` on a malformed credential. */
export function extractClaimsForDisplay(cred: StoredCredential): ClaimRow[] {
  let raw: Record<string, unknown>
  try {
    raw = rawClaimsFor(cred)
  } catch {
    return []
  }

  const shareable = new Set(cred.selectivelyDisclosable)
  const rows: ClaimRow[] = []
  for (const [name, value] of Object.entries(raw)) {
    if (ENVELOPE_KEYS.has(name)) continue
    if (isImageish(name, value)) continue
    flatten(name, value, 0, shareable.has(name), name, rows)
  }
  return rows
}
