/**
 * Real-Chromium Manifest V3 Chrome Extension End-to-End Test.
 *
 * Loads the built `dist/` unpacked extension into a real Chromium browser
 * via Playwright (`launchPersistentContext`), spins up a real local mock
 * TrustWeave OpenID4VCI + `/claim/<code>` + OpenID4VP (`direct_post`) server,
 * and exercises:
 *   1. MV3 service worker boot (zero runtime errors)
 *   2. Vault creation, Lock, wrong passphrase rejection, Unlock, holder did:key
 *   3. HTTPS-only transport guard when Developer Mode is OFF
 *   4. Hosted `/claim/<code>` -> OpenID4VCI -> W3C VC 2.0 `eddsa-jcs-2022` claim
 *      with local cryptographic signature verification (`Verified locally (eddsa-jcs-2022)`)
 *   5. Direct `openid-credential-offer://` -> SD-JWT VC issuance & storage
 *   6. Active Tab `<canvas>` QR code decoding (`content.js` + `jsqr`) -> OpenID4VP
 *      selective disclosure (`Requested` claims disclosed, optional claim withheld)
 *      and verifier signature verification (`Verified`)
 *   7. OpenID4VP Decline (`error=access_denied`) + Encrypted Backup Export & Restore
 *   8. OS Biometric (WebAuthn PRF bridge) Enroll -> Lock -> Passwordless Biometric Unlock
 *      + Persisted Biometric Share Gate & On-Device Webcam Face-Match Settings
 */

import http from 'node:http'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { createRequire } from 'node:module'
import * as ed25519 from '@noble/ed25519'
import { sha256, sha512 } from '@noble/hashes/sha2.js'
import bs58 from 'bs58'

ed25519.hashes.sha512 = (...m) => sha512(ed25519.etc.concatBytes(...m))

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const extDir = path.resolve(__dirname, '..')
const distDir = path.join(extDir, 'dist')

const require = createRequire(import.meta.url)
const { chromium } = require(path.resolve(extDir, '../node_modules/@playwright/test'))
const QRCode = require(path.resolve(extDir, '../expo/node_modules/qrcode'))

// ---------------------------------------------------------------------------
// Minimal crypto helpers for the mock Issuer & Verifier
// ---------------------------------------------------------------------------

function b64uEncode(bytes) {
  return Buffer.from(bytes).toString('base64url')
}

function b64uDecode(s) {
  return new Uint8Array(Buffer.from(s, 'base64url'))
}

function b64uJson(obj) {
  return b64uEncode(Buffer.from(JSON.stringify(obj), 'utf8'))
}

function generateKeyPair() {
  const privateKey = ed25519.utils.randomSecretKey()
  const publicKey = ed25519.getPublicKey(privateKey)
  const prefixed = new Uint8Array(34)
  prefixed[0] = 0xed
  prefixed[1] = 0x01
  prefixed.set(publicKey, 2)
  const did = `did:key:z${bs58.encode(prefixed)}`
  const kid = `${did}#${did.slice('did:key:'.length)}`
  return { privateKey, publicKey, did, kid }
}

function didKeyToPublicKey(did) {
  const raw = bs58.decode(did.slice('did:key:z'.length))
  return raw.slice(2)
}

function canonicalizeJcs(value) {
  if (value === null) return 'null'
  if (typeof value === 'boolean') return value ? 'true' : 'false'
  if (typeof value === 'number') return Object.is(value, -0) ? '0' : String(value)
  if (typeof value === 'string') return JSON.stringify(value)
  if (Array.isArray(value)) return `[${value.map((v) => (v === undefined ? 'null' : canonicalizeJcs(v))).join(',')}]`
  const keys = Object.keys(value)
    .filter((k) => value[k] !== undefined)
    .sort((a, b) => (a < b ? -1 : a > b ? 1 : 0))
  return `{${keys.map((k) => `${JSON.stringify(k)}:${canonicalizeJcs(value[k])}`).join(',')}}`
}

function signEddsaJcsCredential(unsecuredDoc, issuerKeys) {
  const proofConfig = {
    type: 'DataIntegrityProof',
    cryptosuite: 'eddsa-jcs-2022',
    created: new Date().toISOString(),
    verificationMethod: issuerKeys.kid,
    proofPurpose: 'assertionMethod',
  }
  const proofHash = sha256(Buffer.from(canonicalizeJcs(proofConfig), 'utf8'))
  const docHash = sha256(Buffer.from(canonicalizeJcs(unsecuredDoc), 'utf8'))
  const signingInput = new Uint8Array(64)
  signingInput.set(proofHash, 0)
  signingInput.set(docHash, 32)
  const sig = ed25519.sign(signingInput, issuerKeys.privateKey)
  return {
    ...unsecuredDoc,
    proof: {
      ...proofConfig,
      proofValue: `z${bs58.encode(sig)}`,
    },
  }
}

function issueSdJwtVc(issuerKeys, holderDid, vct, claims) {
  const disclosures = []
  const hashes = []
  for (const [name, value] of Object.entries(claims)) {
    const salt = b64uEncode(ed25519.utils.randomSecretKey().slice(0, 16))
    const encoded = b64uJson([salt, name, value])
    disclosures.push(encoded)
    hashes.push(b64uEncode(sha256(Buffer.from(encoded, 'ascii'))))
  }
  const now = Math.floor(Date.now() / 1000)
  const header = { alg: 'EdDSA', typ: 'vc+sd-jwt', kid: issuerKeys.kid }
  const payload = {
    iss: issuerKeys.did,
    sub: holderDid,
    vct,
    iat: now,
    exp: now + 86400 * 30,
    cnf: { kid: holderDid },
    _sd_alg: 'sha-256',
    _sd: hashes,
  }
  const signingInput = `${b64uJson(header)}.${b64uJson(payload)}`
  const sig = ed25519.sign(Buffer.from(signingInput, 'utf8'), issuerKeys.privateKey)
  return `${signingInput}.${b64uEncode(sig)}~${disclosures.join('~')}~`
}

function verifyProofJwt(jwt, expectedNonce) {
  const parts = jwt.split('.')
  if (parts.length !== 3) throw new Error('Invalid proof JWT')
  const header = JSON.parse(Buffer.from(parts[0], 'base64url').toString('utf8'))
  const payload = JSON.parse(Buffer.from(parts[1], 'base64url').toString('utf8'))
  const kid = header.kid
  const holderDid = kid.split('#')[0]
  const pubKey = didKeyToPublicKey(holderDid)
  const ok = ed25519.verify(b64uDecode(parts[2]), Buffer.from(`${parts[0]}.${parts[1]}`, 'utf8'), pubKey)
  if (!ok) throw new Error('Invalid holder proof JWT signature')
  if (expectedNonce && payload.nonce !== expectedNonce) throw new Error('Proof JWT nonce mismatch')
  return holderDid
}

function verifySdJwtPresentation(vpToken, expectedNonce, issuerPublicKey) {
  const segments = vpToken.split('~')
  const issuerJwt = segments[0]
  const kbJwt = segments[segments.length - 1]
  const disclosures = segments.slice(1, -1).filter(Boolean)

  // Verify issuer JWT
  const [h, p, s] = issuerJwt.split('.')
  if (!ed25519.verify(b64uDecode(s), Buffer.from(`${h}.${p}`, 'utf8'), issuerPublicKey)) {
    throw new Error('Issuer SD-JWT signature invalid')
  }
  const issuerPayload = JSON.parse(Buffer.from(p, 'base64url').toString('utf8'))
  const holderDid = issuerPayload.sub
  const holderPub = didKeyToPublicKey(holderDid)

  // Verify kb+jwt
  const [kh, kp, ks] = kbJwt.split('.')
  if (!ed25519.verify(b64uDecode(ks), Buffer.from(`${kh}.${kp}`, 'utf8'), holderPub)) {
    throw new Error('Holder kb+jwt signature invalid')
  }
  const kbPayload = JSON.parse(Buffer.from(kp, 'base64url').toString('utf8'))
  if (kbPayload.nonce !== expectedNonce) {
    throw new Error(`kb+jwt nonce mismatch: expected ${expectedNonce}, got ${kbPayload.nonce}`)
  }

  // Decode disclosed claims
  const disclosedClaims = {}
  for (const d of disclosures) {
    const [, name, val] = JSON.parse(Buffer.from(d, 'base64url').toString('utf8'))
    disclosedClaims[name] = val
  }
  return { holderDid, disclosedClaims }
}

// ---------------------------------------------------------------------------
// Local Mock TrustWeave Issuer & Verifier Server
// ---------------------------------------------------------------------------

async function startMockServer() {
  const issuerKeys = generateKeyPair()
  const tokens = new Map()
  const receivedPresentations = []
  const receivedDeclines = []
  const biometricCalls = []
  const vpNonce1 = 'nonce-vp-verify-001'
  const vpNonce2 = 'nonce-vp-decline-002'

  let baseUrl = ''

  const server = http.createServer(async (req, res) => {
    res.setHeader('Access-Control-Allow-Origin', '*')
    res.setHeader('Access-Control-Allow-Methods', 'GET, POST, OPTIONS')
    res.setHeader('Access-Control-Allow-Headers', 'Content-Type, Authorization')
    if (req.method === 'OPTIONS') {
      res.writeHead(204)
      res.end()
      return
    }

    const url = new URL(req.url, baseUrl)
    const readBody = async () => {
      const chunks = []
      for await (const c of req) chunks.push(c)
      return Buffer.concat(chunks).toString('utf8')
    }

    try {
      if (url.pathname === '/favicon.ico') {
        res.writeHead(204)
        res.end()
        return
      }

      // 1. Hosted Claim API for W3C VC 2.0 eddsa-jcs-2022
      if (url.pathname === '/api/public/claim/offer-eddsa') {
        const offerObj = {
          credential_issuer: `${baseUrl}/i/1`,
          credential_configuration_ids: ['EmploymentCredential'],
          grants: {
            'urn:ietf:params:oauth:grant-type:pre-authorized_code': {
              'pre-authorized_code': 'code-eddsa-1',
            },
          },
        }
        res.writeHead(200, { 'Content-Type': 'application/json' })
        res.end(
          JSON.stringify({
            found: true,
            issuerName: 'Acme Corp HR',
            credentialTypeName: 'Employment Credential',
            offerUri: `openid-credential-offer://?credential_offer=${encodeURIComponent(JSON.stringify(offerObj))}`,
            alreadyClaimed: false,
          }),
        )
        return
      }

      // 2. OpenID4VCI Issuer Metadata
      if (url.pathname === '/i/1/.well-known/openid-credential-issuer') {
        res.writeHead(200, { 'Content-Type': 'application/json' })
        res.end(
          JSON.stringify({
            credential_issuer: `${baseUrl}/i/1`,
            token_endpoint: `${baseUrl}/oauth/token`,
            credential_endpoint: `${baseUrl}/credential`,
            display: [{ name: 'Acme Corp HR' }],
            credential_configurations_supported: {
              EmploymentCredential: { format: 'ldp_vc', display: [{ name: 'Employment Credential' }] },
              WorkBadgeSdJwt: { format: 'vc+sd-jwt', vct: 'EmploymentBadge', display: [{ name: 'Employment Badge' }] },
            },
          }),
        )
        return
      }

      // 3. OpenID4VCI Token Endpoint
      if (url.pathname === '/oauth/token' && req.method === 'POST') {
        const params = new URLSearchParams(await readBody())
        const code = params.get('pre-authorized_code')
        const accessToken = `tok-${code}`
        const cNonce = `cnonce-${code}`
        tokens.set(accessToken, { code, cNonce })
        res.writeHead(200, { 'Content-Type': 'application/json' })
        res.end(JSON.stringify({ access_token: accessToken, token_type: 'Bearer', c_nonce: cNonce }))
        return
      }

      // 4. OpenID4VCI Credential Endpoint
      if (url.pathname === '/credential' && req.method === 'POST') {
        const auth = (req.headers.authorization || '').replace(/^Bearer\s+/i, '')
        const sess = tokens.get(auth)
        if (!sess) {
          res.writeHead(401, { 'Content-Type': 'application/json' })
          res.end(JSON.stringify({ error: 'invalid_token' }))
          return
        }
        const body = JSON.parse(await readBody())
        const holderDid = verifyProofJwt(body.proof?.jwt, sess.cNonce)

        if (sess.code === 'code-eddsa-1') {
          const unsecured = {
            '@context': ['https://www.w3.org/ns/credentials/v2'],
            id: 'urn:uuid:cred-eddsa-001',
            type: ['VerifiableCredential', 'EmploymentCredential'],
            issuer: { id: issuerKeys.did, name: 'Acme Corp HR' },
            validFrom: new Date(Date.now() - 5000).toISOString(),
            validUntil: new Date(Date.now() + 86400_000 * 365).toISOString(),
            credentialSubject: {
              id: holderDid,
              fullName: 'Jordan Lee',
              jobTitle: 'Staff Security Engineer',
              employerName: 'Acme Corp',
            },
          }
          const signedVc = signEddsaJcsCredential(unsecured, issuerKeys)
          res.writeHead(200, { 'Content-Type': 'application/json' })
          res.end(JSON.stringify({ format: 'ldp_vc', credential: signedVc }))
          return
        }

        if (sess.code === 'code-sdjwt-2') {
          const sdJwt = issueSdJwtVc(issuerKeys, holderDid, 'EmploymentBadge', {
            jobTitle: 'Staff Security Engineer',
            employerName: 'Acme Corp',
            salaryBand: 'L6-CONFIDENTIAL',
          })
          res.writeHead(200, { 'Content-Type': 'application/json' })
          res.end(JSON.stringify({ format: 'vc+sd-jwt', credential: sdJwt }))
          return
        }
      }

      // 5. OpenID4VP Verifier HTML Page with ONLY a <canvas> QR code (tests content.js + jsqr!)
      if (url.pathname === '/verify/qr-page') {
        const vpUri = `openid4vp://?request_uri=${encodeURIComponent(`${baseUrl}/oid4vp/request/req-1`)}`
        const qrDataUrl = await QRCode.toDataURL(vpUri, { width: 280, margin: 4 })
        res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' })
        res.end(`<!doctype html>
<html>
  <head><title>Acme Verifier QR</title></head>
  <body style="background:#fff;padding:24px;font-family:sans-serif">
    <h1>Verify your Employment Badge</h1>
    <canvas id="qr-canvas" width="280" height="280"></canvas>
    <script>
      const img = new Image();
      img.onload = () => {
        const ctx = document.getElementById('qr-canvas').getContext('2d');
        ctx.drawImage(img, 0, 0);
        document.body.dataset.qrReady = 'true';
      };
      img.src = ${JSON.stringify(qrDataUrl)};
    </script>
  </body>
</html>`)
        return
      }

      // 6. OpenID4VP Request Objects
      if (url.pathname === '/oid4vp/request/req-1' || url.pathname === '/oid4vp/request/req-decline') {
        const isDecline = url.pathname.endsWith('req-decline')
        const nonce = isDecline ? vpNonce2 : vpNonce1
        res.writeHead(200, { 'Content-Type': 'application/json' })
        res.end(
          JSON.stringify({
            client_id: baseUrl,
            response_type: 'vp_token',
            response_mode: 'direct_post',
            response_uri: `${baseUrl}/oid4vp/response/${isDecline ? 'req-decline' : 'req-1'}`,
            nonce,
            state: isDecline ? 'state-decline' : 'state-1',
            presentation_definition: {
              id: 'pd-emp-badge',
              purpose: 'Confirm your current job title and employer',
              input_descriptors: [
                {
                  id: 'employment-badge',
                  constraints: {
                    fields: [
                      { path: ['$.vct'], filter: { type: 'string', const: 'EmploymentBadge' } },
                      { path: ['$.jobTitle'] },
                      { path: ['$.employerName'] },
                    ],
                  },
                },
              ],
            },
          }),
        )
        return
      }

      // 7. OpenID4VP Direct Post Response Endpoint
      if (url.pathname.startsWith('/oid4vp/response/') && req.method === 'POST') {
        const raw = await readBody()
        const params = new URLSearchParams(raw)
        if (params.get('error')) {
          receivedDeclines.push({
            path: url.pathname,
            error: params.get('error'),
            state: params.get('state'),
          })
          res.writeHead(200, { 'Content-Type': 'application/json' })
          res.end(JSON.stringify({ acknowledged: true }))
          return
        }
        const vpToken = params.get('vp_token')
        const verified = verifySdJwtPresentation(vpToken, vpNonce1, issuerKeys.publicKey)
        receivedPresentations.push(verified)
        res.writeHead(200, { 'Content-Type': 'application/json' })
        res.end(
          JSON.stringify({
            valid: true,
            status: 'VERIFIED',
            checks: [
              { name: 'Issuer signature', passed: true },
              { name: 'Holder key binding (kb+jwt)', passed: true },
              { name: 'Requested claims present', passed: true },
            ],
          }),
        )
        return
      }

      // 8. Local WebAuthn PRF Biometric Bridge Mock (`/wallet-biometric`)
      if (url.pathname === '/wallet-biometric') {
        const mode = url.searchParams.get('mode') === 'authenticate' ? 'authenticate' : 'register'
        const requestId = url.searchParams.get('requestId') || ''
        const salt = url.searchParams.get('salt') || ''
        const credentialId = url.searchParams.get('credentialId') || 'mock-biometric-cred-001'
        const openerOrigin = url.searchParams.get('openerOrigin') || ''
        const prfKeyB64u = b64uEncode(sha256(Buffer.from(`mock-prf:${salt}`, 'utf8')))

        biometricCalls.push({ mode, requestId, credentialId, openerOrigin })

        const payload = {
          type: 'TRUSTWEAVE_BIOMETRIC_RESULT',
          requestId,
          mode,
          ok: true,
          credentialId,
          prfSupported: true,
          prfKeyB64u,
          uvVerified: true,
          rpId: '127.0.0.1',
          origin: baseUrl,
        }

        res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' })
        res.end(`<!doctype html>
<html>
  <head><title>Mock Biometric Bridge</title></head>
  <body>
    <p>Simulating WebAuthn PRF biometric verification…</p>
    <script>
      (function () {
        const targetOrigin = ${JSON.stringify(openerOrigin)};
        const payload = ${JSON.stringify(payload)};
        if (window.opener && targetOrigin) {
          window.opener.postMessage(payload, targetOrigin);
        }
      })();
    </script>
  </body>
</html>`)
        return
      }

      res.writeHead(404)
      res.end('Not found')
    } catch (err) {
      res.writeHead(500, { 'Content-Type': 'application/json' })
      res.end(JSON.stringify({ error: err instanceof Error ? err.message : String(err) }))
    }
  })

  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
  const addr = server.address()
  baseUrl = `http://127.0.0.1:${addr.port}`

  const sdJwtOfferUri = `openid-credential-offer://?credential_offer=${encodeURIComponent(
    JSON.stringify({
      credential_issuer: `${baseUrl}/i/1`,
      credential_configuration_ids: ['WorkBadgeSdJwt'],
      grants: {
        'urn:ietf:params:oauth:grant-type:pre-authorized_code': {
          'pre-authorized_code': 'code-sdjwt-2',
        },
      },
    }),
  )}`

  return {
    baseUrl,
    issuerKeys,
    sdJwtOfferUri,
    receivedPresentations,
    receivedDeclines,
    biometricCalls,
    close: () => new Promise((resolve) => server.close(resolve)),
  }
}

function findChromiumExecutable() {
  const defaultPath = chromium.executablePath()
  if (fs.existsSync(defaultPath)) return defaultPath
  const pwRoot = path.join(os.homedir(), 'AppData', 'Local', 'ms-playwright')
  if (fs.existsSync(pwRoot)) {
    const dirs = fs
      .readdirSync(pwRoot)
      .filter((d) => /^chromium-\d+$/.test(d))
      .sort((a, b) => Number(b.split('-')[1]) - Number(a.split('-')[1]))
    for (const d of dirs) {
      const candidate = path.join(pwRoot, d, 'chrome-win64', 'chrome.exe')
      if (fs.existsSync(candidate)) return candidate
    }
  }
  throw new Error('No Playwright Chromium binary found')
}

function assert(cond, msg) {
  if (!cond) throw new Error(`Assertion failed: ${msg}`)
}

async function run() {
  if (!fs.existsSync(path.join(distDir, 'manifest.json'))) {
    throw new Error(`dist/manifest.json missing at ${distDir}. Run npm run build first.`)
  }

  const mock = await startMockServer()
  const userDataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'tw-ext-e2e-'))
  const executablePath = findChromiumExecutable()
  console.log(`Using Chromium: ${executablePath}`)
  console.log(`Mock Issuer/Verifier: ${mock.baseUrl}`)

  const consoleErrors = []
  const pageErrors = []

  const context = await chromium.launchPersistentContext(userDataDir, {
    executablePath,
    headless: false,
    args: [
      '--headless=new',
      `--disable-extensions-except=${distDir}`,
      `--load-extension=${distDir}`,
      '--no-first-run',
      '--no-default-browser-check',
    ],
  })

  const attachErrorListeners = (page, label) => {
    page.on('pageerror', (err) => pageErrors.push(`[${label}] ${err.message}`))
    page.on('console', (msg) => {
      if (msg.type() === 'error') consoleErrors.push(`[${label}] ${msg.text()}`)
    })
  }

  try {
    // 1. Wait for MV3 Service Worker
    let [sw] = context.serviceWorkers()
    if (!sw) {
      sw = await context.waitForEvent('serviceworker', { timeout: 15_000 })
    }
    const extId = new URL(sw.url()).host
    assert(extId && extId.length > 10, `Expected valid extension ID, got ${extId}`)
    console.log(`✓ [1/8] MV3 Service Worker loaded (extensionId=${extId})`)

    // 2. Open Popup -> Create Vault -> Lock -> Wrong Passphrase -> Unlock
    const popup = await context.newPage()
    attachErrorListeners(popup, 'popup')
    await popup.goto(`chrome-extension://${extId}/popup.html`)

    await popup.getByLabel('Vault passphrase').fill('TrustWeaveTest123!')
    await popup.getByLabel('Confirm passphrase').fill('TrustWeaveTest123!')
    await popup.getByRole('button', { name: /create encrypted vault/i }).click()
    await popup.getByRole('tab', { name: /Wallet \(0\)/ }).waitFor({ timeout: 10_000 })

    // Lock -> wrong passphrase -> unlock
    await popup.getByRole('button', { name: /lock wallet/i }).click()
    await popup.getByLabel('Vault passphrase').fill('WrongPass123!')
    await popup.getByRole('button', { name: /unlock/i }).click()
    await popup.getByRole('alert').waitFor({ timeout: 5_000 })
    await popup.getByLabel('Vault passphrase').fill('TrustWeaveTest123!')
    await popup.getByRole('button', { name: /unlock/i }).click()
    await popup.getByRole('tab', { name: /Wallet \(0\)/ }).waitFor({ timeout: 10_000 })

    // Check holder DID in Settings
    await popup.getByRole('tab', { name: 'Settings' }).click()
    const didText = await popup.locator('.tw-mono').first().textContent()
    assert(didText?.trim().startsWith('did:key:z6Mk'), `Expected Ed25519 did:key, got: ${didText}`)
    console.log(`✓ [2/8] Vault create, lock/unlock, wrong-passphrase guard & holder DID (${didText.trim().slice(0, 26)}…)`)

    // 3. Verify HTTPS-only guard blocks http:// when Developer Mode is OFF
    await popup.getByRole('tab', { name: 'Scan' }).click()
    await popup.locator('#paste-uri').fill(`${mock.baseUrl}/claim/offer-eddsa`)
    await popup.getByRole('button', { name: 'Continue' }).click()
    const httpErr = await popup.getByRole('alert').textContent({ timeout: 5_000 })
    assert(/unencrypted|developer mode|https/i.test(httpErr || ''), `Expected HTTPS-only block error, got: ${httpErr}`)
    console.log(`✓ [3/8] HTTPS-only transport guard blocked http:// while Developer Mode is OFF`)

    // Enable Developer Mode for local 127.0.0.1 mock tests
    await popup.getByRole('tab', { name: 'Settings' }).click()
    await popup.getByRole('switch', { name: /developer mode/i }).click()
    await popup.getByText(/Developer Mode is active/i).waitFor({ timeout: 5_000 })

    // 4. Hosted `/claim/offer-eddsa` -> W3C VC 2.0 `eddsa-jcs-2022` claim + local verification
    await popup.getByRole('tab', { name: 'Scan' }).click()
    const approveClaimPromise = context.waitForEvent('page', { timeout: 15_000 })
    await popup.locator('#paste-uri').fill(`${mock.baseUrl}/claim/offer-eddsa`)
    await popup.getByRole('button', { name: 'Continue' }).click()

    const approveClaimPage = await approveClaimPromise
    attachErrorListeners(approveClaimPage, 'approve-claim-1')
    await approveClaimPage.waitForLoadState('domcontentloaded')
    assert(approveClaimPage.url().includes('approve.html'), `Expected approve.html, got ${approveClaimPage.url()}`)
    await approveClaimPage.getByText(/Verified locally \(eddsa-jcs-2022\)/i).waitFor({ timeout: 10_000 })
    await approveClaimPage.getByText('Staff Security Engineer').waitFor({ timeout: 5_000 })
    await approveClaimPage.getByRole('button', { name: /Trust & Save/i }).click()
    await approveClaimPage.getByText(/Credential saved to wallet/i).waitFor({ timeout: 10_000 })
    await approveClaimPage.close()

    // Confirm saved in Wallet tab with Verified badge + Detail view
    await popup.getByRole('tab', { name: /Wallet \(1\)/ }).click()
    await popup.getByRole('button', { name: /Employment Credential/i }).click()
    await popup.getByText(/Verified locally \(eddsa-jcs-2022\)/i).waitFor({ timeout: 5_000 })
    await popup.getByRole('button', { name: /Back to Wallet/i }).click()
    console.log(`✓ [4/8] Claimed W3C VC 2.0 eddsa-jcs-2022 via /claim/<code> & verified locally in extension`)

    // 5. Direct `openid-credential-offer://` -> SD-JWT VC claim
    await popup.getByRole('tab', { name: 'Scan' }).click()
    const approveSdJwtPromise = context.waitForEvent('page', { timeout: 15_000 })
    await popup.locator('#paste-uri').fill(mock.sdJwtOfferUri)
    await popup.getByRole('button', { name: 'Continue' }).click()

    const approveSdJwtPage = await approveSdJwtPromise
    attachErrorListeners(approveSdJwtPage, 'approve-claim-2')
    await approveSdJwtPage.waitForLoadState('domcontentloaded')
    await approveSdJwtPage.getByText(/Verified locally \(vc\+sd-jwt\)/i).waitFor({ timeout: 10_000 })
    await approveSdJwtPage.getByRole('button', { name: /Save/i }).click()
    await approveSdJwtPage.getByText(/Credential saved to wallet/i).waitFor({ timeout: 10_000 })
    await approveSdJwtPage.close()

    await popup.getByRole('tab', { name: /Wallet \(2\)/ }).waitFor({ timeout: 10_000 })
    console.log(`✓ [5/8] Claimed SD-JWT VC via openid-credential-offer:// (2 credentials in vault)`)

    // 6. Active Tab `<canvas>` QR decode (`content.js` + `jsqr`) -> OpenID4VP Selective Disclosure
    const verifierTab = await context.newPage()
    attachErrorListeners(verifierTab, 'verifier-tab')
    await verifierTab.goto(`${mock.baseUrl}/verify/qr-page`)
    await verifierTab.waitForFunction(() => document.body.dataset.qrReady === 'true', { timeout: 10_000 })

    // Run the actual compiled MV3 IIFE `dist/content.js` on verifierTab (simulating Chrome's activeTab injection)
    const contentJsSource = fs.readFileSync(path.join(distDir, 'content.js'), 'utf8')
    const scanData = await verifierTab.evaluate((src) => {
      // eslint-disable-next-line no-eval
      return (0, eval)(src)
    }, contentJsSource)
    assert(scanData?.qrDataUrls?.length >= 1, `Expected content.js to extract >=1 canvas QR data URL, got: ${JSON.stringify(scanData)}`)

    // Decode that extracted <canvas> QR image using jsQR (same decoder as tabScanner.ts)
    const jsQR = require(path.join(extDir, 'node_modules/jsqr'))
    const rgbaInfo = await popup.evaluate(async (dataUrl) => {
      const img = new Image()
      await new Promise((resolve, reject) => {
        img.onload = resolve
        img.onerror = reject
        img.src = dataUrl
      })
      const canvas = document.createElement('canvas')
      canvas.width = img.naturalWidth
      canvas.height = img.naturalHeight
      const ctx = canvas.getContext('2d')
      ctx.drawImage(img, 0, 0)
      const imgData = ctx.getImageData(0, 0, canvas.width, canvas.height)
      return { width: canvas.width, height: canvas.height, data: Array.from(imgData.data) }
    }, scanData.qrDataUrls[0])
    const qrHit = jsQR(new Uint8ClampedArray(rgbaInfo.data), rgbaInfo.width, rgbaInfo.height)
    assert(qrHit?.data?.startsWith('openid4vp://'), `Expected decoded openid4vp:// URI, got: ${qrHit?.data}`)

    // Submit the decoded QR URI + browser-verified tabOrigin to the real MV3 service worker
    const approveSharePromise = context.waitForEvent('page', { timeout: 15_000 })
    await popup.evaluate(async ({ uri, tabOrigin }) => {
      const res = await chrome.runtime.sendMessage({
        type: 'INGRESS_HANDLE_URI',
        uri,
        tabOrigin,
        openApprovalWindow: true,
      })
      if (!res?.ok) throw new Error(res?.error || 'INGRESS_HANDLE_URI failed')
    }, { uri: qrHit.data, tabOrigin: scanData.pageOrigin })

    const approveSharePage = await approveSharePromise
    attachErrorListeners(approveSharePage, 'approve-share')
    await approveSharePage.waitForLoadState('domcontentloaded')
    // Verify Requested badges appear and optional salaryBand is OFF by default
    await approveSharePage.getByText('Requested').first().waitFor({ timeout: 10_000 })
    const salarySwitch = approveSharePage.getByRole('switch', { name: /salary band/i })
    assert((await salarySwitch.getAttribute('aria-checked')) === 'false', 'Expected optional salaryBand OFF by default')
    await approveSharePage.getByRole('button', { name: /Share Selected/i }).click()
    await approveSharePage.getByText(/Verified|Shared successfully/i).waitFor({ timeout: 10_000 })
    // Verify human-readable check labels appear next to each verification checkmark
    await approveSharePage.getByText('Verification Checks (3/3)').waitFor({ timeout: 5_000 })
    await approveSharePage.getByText('Issuer signature').waitFor({ timeout: 5_000 })
    await approveSharePage.getByText('Holder key binding (kb+jwt)').waitFor({ timeout: 5_000 })
    await approveSharePage.getByText('Requested claims present').waitFor({ timeout: 5_000 })
    await approveSharePage.close()

    assert(mock.receivedPresentations.length === 1, 'Expected mock verifier to receive 1 presentation')
    const disclosed = mock.receivedPresentations[0].disclosedClaims
    assert(disclosed.jobTitle === 'Staff Security Engineer', `Missing jobTitle: ${JSON.stringify(disclosed)}`)
    assert(disclosed.employerName === 'Acme Corp', `Missing employerName: ${JSON.stringify(disclosed)}`)
    assert(!('salaryBand' in disclosed), `Optional salaryBand should NOT be disclosed: ${JSON.stringify(disclosed)}`)
    console.log(`✓ [6/8] Tab <canvas> QR decoded -> OpenID4VP selective disclosure verified (jobTitle + employerName disclosed, salaryBand withheld!)`)

    // 7. OpenID4VP Decline (`error=access_denied`) + Encrypted Backup Export & Restore
    const declineUri = `openid4vp://?request_uri=${encodeURIComponent(`${mock.baseUrl}/oid4vp/request/req-decline`)}`
    const approveDeclinePromise = context.waitForEvent('page', { timeout: 15_000 })
    await popup.getByRole('tab', { name: 'Scan' }).click()
    await popup.locator('#paste-uri').fill(declineUri)
    await popup.getByRole('button', { name: 'Continue' }).click()
    const approveDeclinePage = await approveDeclinePromise
    attachErrorListeners(approveDeclinePage, 'approve-decline')
    await approveDeclinePage.waitForLoadState('domcontentloaded')
    await approveDeclinePage.getByRole('button', { name: /^Decline$/i }).click()
    await approveDeclinePage.waitForEvent('close', { timeout: 10_000 }).catch(() => {})
    assert(mock.receivedDeclines.length === 1 && mock.receivedDeclines[0].error === 'access_denied', `Expected access_denied decline, got: ${JSON.stringify(mock.receivedDeclines)}`)

    // Encrypted Backup Export -> Delete creds & issuer -> Wrong passphrase fails -> Untrusted prompt -> Restore 2/2 -> Different key rejected
    const backupRes = await popup.evaluate(async () => {
      const exp = await chrome.runtime.sendMessage({
        type: 'VAULT_EXPORT_BACKUP',
        passphrase: 'BackupSecret99!',
      })
      if (!exp?.ok) throw new Error(exp?.error || 'Export failed')
      const parsed = JSON.parse(exp.data.backupJson)
      if (parsed.schema !== 'trustweave-backup-encrypted-v1') throw new Error('Backup not encrypted!')
      if (exp.data.backupJson.includes('Staff Security Engineer')) throw new Error('Backup leaked plaintext claim!')

      // Delete credentials & untrust issuer in the SAME wallet
      const before = await chrome.runtime.sendMessage({ type: 'VAULT_GET_STATE' })
      for (const c of before.data.credentials) {
        await chrome.runtime.sendMessage({ type: 'VAULT_DELETE_CREDENTIAL', credentialId: c.id })
      }
      for (const iss of before.data.acceptedIssuers) {
        await chrome.runtime.sendMessage({ type: 'VAULT_REMOVE_TRUSTED_ISSUER', issuerDid: iss })
      }
      const afterClear = await chrome.runtime.sendMessage({ type: 'VAULT_GET_STATE' })
      if (afterClear.data.credentials.length !== 0) throw new Error('Expected 0 credentials after clear')

      // Wrong passphrase rejected
      const badRestore = await chrome.runtime.sendMessage({
        type: 'VAULT_RESTORE_BACKUP',
        backupJson: exp.data.backupJson,
        passphrase: 'WrongBackupPassword!',
      })
      if (badRestore?.ok) throw new Error('Wrong backup passphrase should have failed')

      // First restore reports untrusted issuer
      const firstRestore = await chrome.runtime.sendMessage({
        type: 'VAULT_RESTORE_BACKUP',
        backupJson: exp.data.backupJson,
        passphrase: 'BackupSecret99!',
      })
      if (!firstRestore?.ok || firstRestore.data.untrustedIssuers.length === 0) {
        throw new Error(`Expected untrustedIssuers prompt, got: ${JSON.stringify(firstRestore)}`)
      }

      // Confirm untrusted issuer -> restores 2/2 credentials
      const goodRestore = await chrome.runtime.sendMessage({
        type: 'VAULT_RESTORE_BACKUP',
        backupJson: exp.data.backupJson,
        passphrase: 'BackupSecret99!',
        confirmUntrustedIssuers: true,
      })
      if (!goodRestore?.ok) throw new Error(goodRestore?.error || 'Restore failed')
      const afterRestore = await chrome.runtime.sendMessage({ type: 'VAULT_GET_STATE' })

      // Different wallet key must reject backup (holder binding)
      await chrome.runtime.sendMessage({ type: 'VAULT_RESET' })
      await chrome.runtime.sendMessage({ type: 'VAULT_CREATE', passphrase: 'NewVaultPass99!' })
      const wrongWalletRes = await chrome.runtime.sendMessage({
        type: 'VAULT_RESTORE_BACKUP',
        backupJson: exp.data.backupJson,
        passphrase: 'BackupSecret99!',
        confirmUntrustedIssuers: true,
      })
      if (wrongWalletRes?.ok || !/different wallet key/i.test(wrongWalletRes?.error || '')) {
        throw new Error(`Expected different-wallet-key rejection, got: ${JSON.stringify(wrongWalletRes)}`)
      }

      return {
        exportedCount: exp.data.credentialCount,
        restoredCount: afterRestore.data.credentials.length,
        badError: badRestore.error,
        wrongWalletError: wrongWalletRes.error,
      }
    })
    assert(backupRes.exportedCount === 2 && backupRes.restoredCount === 2, `Expected 2 restored creds, got ${JSON.stringify(backupRes)}`)
    console.log(`✓ [7/8] OpenID4VP Decline (error=access_denied) & AES-256-GCM Encrypted Backup Export/Restore + holder-key binding verified`)

    // 8. OS Biometric (WebAuthn PRF Bridge) Enroll -> Lock -> Biometric Unlock + Settings Toggles Persistence
    await popup.getByRole('tab', { name: 'Settings' }).click()
    // Check 7 reset & recreated the vault, so re-enable Developer Mode to allow local http://127.0.0.1 bridge
    const devSwitch = popup.getByRole('switch', { name: /developer mode/i })
    if ((await devSwitch.getAttribute('aria-checked')) !== 'true') {
      await devSwitch.click()
      await popup.getByText(/Developer Mode is active/i).waitFor({ timeout: 5_000 })
    }

    // Configure local biometric bridge URL via Advanced collapsible
    await popup.getByText('Advanced: Biometric bridge URL').click()
    await popup.locator('#biometric-bridge-url').fill(`${mock.baseUrl}/wallet-biometric`)
    await popup.getByRole('button', { name: /^Save$/i }).click()
    await popup.getByRole('button', { name: /Saved/i }).waitFor({ timeout: 5_000 })

    // Enroll Windows Hello / Touch ID via local mock PRF bridge
    await popup.getByRole('button', { name: /Enable Windows Hello \/ Touch ID/i }).click()
    await popup.getByText('Active (PRF unlock + approval)').waitFor({ timeout: 10_000 })

    // Lock vault -> Unlock with Windows Hello / Touch ID (no passphrase!)
    await popup.getByRole('button', { name: /lock wallet/i }).click()
    const bioUnlockBtn = popup.getByRole('button', { name: /Unlock with Windows Hello \/ Touch ID/i })
    await bioUnlockBtn.waitFor({ timeout: 5_000 })
    await bioUnlockBtn.click()
    await popup.getByRole('tab', { name: /Wallet \(0\)/ }).waitFor({ timeout: 10_000 })

    // Enable Require Windows Hello / Touch ID before sharing & Require webcam face match for portrait credentials
    await popup.getByRole('tab', { name: 'Settings' }).click()
    const reqBioShareSwitch = popup.getByRole('switch', {
      name: /Require Windows Hello \/ Touch ID before sharing/i,
    })
    const reqFaceMatchSwitch = popup.getByRole('switch', {
      name: /Require webcam face match for portrait credentials/i,
    })
    await reqBioShareSwitch.click()
    await popup
      .locator('[role="switch"][aria-labelledby="require-biometric-share-label"][aria-checked="true"]')
      .waitFor({ timeout: 5_000 })
    await reqFaceMatchSwitch.click()
    await popup
      .locator('[role="switch"][aria-labelledby="require-face-match-label"][aria-checked="true"]')
      .waitFor({ timeout: 5_000 })
    assert(
      (await reqBioShareSwitch.getAttribute('aria-checked')) === 'true',
      'Expected requireBiometricForShare switch to be true',
    )
    assert(
      (await reqFaceMatchSwitch.getAttribute('aria-checked')) === 'true',
      'Expected requireFaceMatchForPortrait switch to be true',
    )

    // Reload popup and verify both toggles + biometric enrollment persisted cleanly
    await popup.reload({ waitUntil: 'domcontentloaded' })
    await popup.getByRole('tab', { name: 'Settings' }).click()
    await popup.getByText('Active (PRF unlock + approval)').waitFor({ timeout: 5_000 })
    assert(
      (await popup
        .getByRole('switch', { name: /Require Windows Hello \/ Touch ID before sharing/i })
        .getAttribute('aria-checked')) === 'true',
      'Expected requireBiometricForShare to persist across reload',
    )
    assert(
      (await popup
        .getByRole('switch', { name: /Require webcam face match for portrait credentials/i })
        .getAttribute('aria-checked')) === 'true',
      'Expected requireFaceMatchForPortrait to persist across reload',
    )
    assert(
      mock.biometricCalls.some((c) => c.mode === 'register') &&
        mock.biometricCalls.some((c) => c.mode === 'authenticate'),
      `Expected both register & authenticate bridge calls, got: ${JSON.stringify(mock.biometricCalls)}`,
    )
    console.log(
      `✓ [8/8] OS Biometric WebAuthn PRF enroll -> lock -> passwordless unlock & persisted share/face-match settings verified`,
    )

    assert(pageErrors.length === 0, `Uncaught page errors:\n${pageErrors.join('\n')}`)
    assert(consoleErrors.length === 0, `Console errors:\n${consoleErrors.join('\n')}`)
    console.log('\nALL 8 REAL-CHROMIUM MV3 EXTENSION E2E CHECKS PASSED (0 console errors, 0 page errors)!')
  } finally {
    await context.close()
    await mock.close()
    fs.rmSync(userDataDir, { recursive: true, force: true })
  }
}

run().catch((err) => {
  console.error('\nEXTENSION E2E FAILED:', err)
  process.exit(1)
})
