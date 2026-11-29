/**
 * Demo backend client. Same Next.js endpoints as the web/Android/iOS wallets.
 *
 * Base URL comes from `EXPO_PUBLIC_DEMO_BACKEND_URL` or app.json's
 * `expo.extra.demoBackendBaseUrl`. Defaults to empty (`""`) so production and
 * real-phone SaaS flows never stall trying to reach a developer's LAN IP.
 */
import Constants from 'expo-constants'
import {
  claimIncomingCredentialOffer,
  type IncomingCredentialOffer,
  type ProofJwtSigner,
  type WalletClaimResponse,
} from './credentialOfferIngress'
import { loadBackendIssuers } from './issuerTrust'
import { signOid4VciProofJwt } from './wallet'

const envBaseUrl =
  typeof process !== 'undefined' && typeof process.env?.EXPO_PUBLIC_DEMO_BACKEND_URL === 'string'
    ? process.env.EXPO_PUBLIC_DEMO_BACKEND_URL.trim()
    : ''
const extraBaseUrl =
  typeof Constants.expoConfig?.extra?.demoBackendBaseUrl === 'string'
    ? Constants.expoConfig.extra.demoBackendBaseUrl.trim()
    : ''

const baseUrl: string = (envBaseUrl || extraBaseUrl).replace(/\/$/, '')

export interface CredentialOffer {
  format: 'vc+jwt' | 'vc+sd-jwt'
  credential: string
  issuer: string
  trustDomainId?: string
  studentId?: string
  vct?: string
  selectivelyDisclosable?: string[]
}

export interface TrustDomainInfo {
  domainId: string
  name: string
  description: string
  country: string
  registrarContact: string
  defaultStudentId: string
}

export interface DegreeSummary {
  studentId: string
  name: string
  degree: string
  major: string
  vct: string
}

export interface TrustDomainDiscovery {
  issuerDid: string
  domain: TrustDomainInfo
  degrees: DegreeSummary[]
  acceptedCredentialTypes: string[]
}

export interface PresentationRequestParams {
  verifier: string
  audience: string
  nonce: string
  acceptedTypes: string[]
}

export interface VerificationCheck {
  step: string
  passed: boolean
  detail?: string
}

export interface VerifiedCredentialView {
  type: string[]
  issuer: string
  subject: string
  disclosedClaims: Record<string, unknown>
  withheldClaimNames?: string[]
}

export interface VerificationResponse {
  valid: boolean
  checks: VerificationCheck[]
  holder?: string
  credentials?: VerifiedCredentialView[]
}

export async function fetchTrustDomain(): Promise<TrustDomainDiscovery> {
  if (!baseUrl) throw new Error('No local demo backend is configured.')
  const res = await fetch(`${baseUrl}/api/demo-issuer/trust-domain`)
  if (!res.ok) throw new Error(`Trust domain HTTP ${res.status}`)
  return (await res.json()) as TrustDomainDiscovery
}

export async function receiveCredential(subjectDid: string, studentId?: string): Promise<CredentialOffer> {
  if (!baseUrl) throw new Error('No local demo backend is configured.')
  const params = new URLSearchParams({ subject: subjectDid })
  if (studentId) params.set('studentId', studentId)
  const res = await fetch(`${baseUrl}/api/demo-issuer/credential?${params}`)
  if (!res.ok) {
    const body = (await res.json().catch(() => ({}))) as { error?: string }
    throw new Error(body.error ?? `Issuer HTTP ${res.status}`)
  }
  return (await res.json()) as CredentialOffer
}

export async function claimCredentialOffer(
  parsed: IncomingCredentialOffer,
  holderDid: string,
  signProofJwt: ProofJwtSigner = signOid4VciProofJwt,
  options: { developerMode?: boolean; signal?: AbortSignal; timeoutMs?: number } = {},
): Promise<WalletClaimResponse> {
  return claimIncomingCredentialOffer(parsed, holderDid, baseUrl || undefined, signProofJwt, options)
}

export { parseIncomingCredentialQr, type IncomingCredentialOffer } from './credentialOfferIngress'

export async function fetchPresentationRequest(): Promise<PresentationRequestParams> {
  if (!baseUrl) throw new Error('No local demo backend is configured.')
  const res = await fetch(`${baseUrl}/api/demo-verifier/request`)
  if (!res.ok) throw new Error(`Verifier request HTTP ${res.status}`)
  return (await res.json()) as PresentationRequestParams
}

export async function verify(
  presentation: string,
  format: CredentialOffer['format'],
  expectedNonce: string,
): Promise<VerificationResponse> {
  if (!baseUrl) throw new Error('No local demo backend is configured.')
  const res = await fetch(`${baseUrl}/api/demo-verifier/verify`, {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ presentation, format, expectedNonce }),
  })
  return (await res.json()) as VerificationResponse
}

/** Exposed so the Settings screen / debug view can show what backend is in use. */
export const demoBackendBaseUrl = baseUrl

/**
 * Returns true only when a demo backend URL is configured AND the target URL
 * (when provided) belongs to that same origin (or localhost dev alias).
 * Prevents real phones talking to SaaS/external issuers from stalling on a dev LAN IP.
 */
export function shouldFetchBackendIssuers(targetUrl?: string, configuredBaseUrl: string = baseUrl): boolean {
  const cleanBase = configuredBaseUrl.trim()
  if (!cleanBase) return false
  if (!targetUrl?.trim()) return true
  try {
    const target = new URL(targetUrl.trim())
    const isLocalTarget =
      target.hostname === 'localhost' ||
      target.hostname === '127.0.0.1' ||
      target.hostname === '[::1]' ||
      target.hostname === '0.0.0.0'
    if (isLocalTarget) return true
    const backend = new URL(cleanBase)
    return target.origin === backend.origin
  } catch {
    return false
  }
}

/** Fetch the issuer DIDs belonging to the wallet's own configured backend (fails closed). */
export async function fetchBackendIssuers(targetUrl?: string): Promise<string[]> {
  if (!shouldFetchBackendIssuers(targetUrl, baseUrl)) return []
  return loadBackendIssuers(baseUrl)
}
