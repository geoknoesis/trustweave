# TrustWeave Wallet — Chrome Extension

A self-custody Manifest V3 Chrome extension wallet for **W3C Verifiable Credentials 2.0**, **SD-JWT VC** selective disclosure, **VC-JWT**, **OpenID4VCI** credential claiming, and **OpenID4VP** credential presentation — with one-click desktop tab & QR scanning so you never need to pull out a phone while testing or verifying on desktop.

## Features

- **Self-Custody Identity (`did:key`)**: Generates an Ed25519 key pair locally inside the MV3 background service worker. Private keys never leave the extension or cross into UI pages.
- **Zero-Phone Desktop Scanning**: Click **Scan Active Tab** to detect `openid-credential-offer://`, `/claim/<code>`, and `openid4vp://` links, `<canvas>`/`<img>`/`<svg>` QR codes, or fall back to visible-tab QR screenshot decoding.
- **Selective Disclosure (SD-JWT)**: Toggle individual optional claims on or off with **Minimal** / **All** presets and **Requested** claim badges before presenting to a verifier.
- **Local Cryptographic Verification**: Verifies issuer Ed25519 signatures for `vc+sd-jwt`, `vc+jwt`, and W3C VC 2.0 Data Integrity (`eddsa-jcs-2022`) locally before storing.
- **Encrypted Credential Backups**: Export and restore AES-256-GCM passphrase-encrypted credential backups (`trustweave-backup-encrypted-v1`, without private keys) compatible with TrustWeave web and mobile wallets.

---

## Build & Test

Requires **Node.js >= 22**.

```bash
cd reference-wallet/extension
npm install
npm run typecheck
npm test
npm run build
```

Production assets are emitted to `reference-wallet/extension/dist/`.

---

## Load Unpacked in Chrome

1. Run `npm run build` to generate `dist/`.
2. Open `chrome://extensions` in Google Chrome (or any Chromium-based browser).
3. Toggle **Developer mode** on (top-right).
4. Click **Load unpacked** and select `reference-wallet/extension/dist`.
5. Pin **TrustWeave Wallet** to your toolbar and create your encrypted vault passphrase (8+ characters).

---

## Testing with TrustWeave SaaS (`/claim` and `/check`)

1. **Claim a Credential (`/claim/<code>`)**:
   - Open a TrustWeave credential claim page (e.g. `https://<your-trustweave-host>/claim/<code>`).
   - Click the TrustWeave extension icon → **Scan** → **Scan Active Tab** (or paste the `/claim/<code>` or `openid-credential-offer://` URI directly).
   - Review the issuer identity, local signature verification status, and claims in the dedicated approval window, then click **Trust & Save**.
2. **Verify / Present a Credential (`/check`)**:
   - Open a TrustWeave verification page (e.g. `https://<your-trustweave-host>/check`) displaying an OpenID4VP QR code.
   - Click **Scan Active Tab** in the extension popup.
   - Review the verifier destination, browser-verified tab origin, and selective disclosure switches in the approval window, then click **Share Selected**.
3. **Local Development (`http://localhost`)**:
   - By default, unencrypted `http://` links are blocked.
   - To test against a local TrustWeave server on `http://localhost` or `http://127.0.0.1`, enable **Developer Mode** in **Settings**. Turn it back off for production use.

---

## Architecture

| Component | Entry / Output | Responsibility |
| --- | --- | --- |
| **Background Service Worker** | `src/background/serviceWorker.ts` → `dist/background.js` | Exclusive owner of vault decryption, Ed25519 signing, OpenID4VCI/OpenID4VP protocol exchanges, and auto-lock alarms. |
| **Active Tab Scanner** | `src/content/contentScript.ts` → `dist/content.js` | Classic IIFE with zero top-level imports, injected on demand via `activeTab` + `chrome.scripting.executeScript`. |
| **Popup UI** | `popup.html` + `src/ui/PopupApp.tsx` | Vault setup/unlock, credential wallet & detail view, tab/QR scanner, settings, backups, and activity log. |
| **Approval Window** | `approve.html` + `src/ui/ApproveApp.tsx` | Dedicated trusted popup window (`420×660`) for reviewing credential claims and OpenID4VP presentation requests. |

---

## Security Model

- **Encrypted at Rest**: `chrome.storage.local` stores only AES-256-GCM vault ciphertext (`tw.vault.enc.v1`), a PBKDF2-HMAC-SHA256 (150,000 iterations) wrapped Data Encryption Key (`tw.vault.dek.v1`), and non-sensitive settings (`tw.vault.meta.v1`).
- **Ephemeral Session Key & Auto-Lock**: The unwrapped DEK lives only in memory (`chrome.storage.session`) and is cleared automatically on browser close, manual lock, or the configurable `chrome.alarms` auto-lock timeout.
- **Process Boundary**: Private key bytes never leave the background service worker; UI pages communicate exclusively through typed `chrome.runtime.sendMessage` requests and receive sanitized snapshots.
- **Fail-Closed Issuer Trust**: Credentials cannot be saved or shared unless their issuer DID is explicitly confirmed and present in your trusted issuers allow-list.
- **Verifier Spoofing Protection**: OpenID4VP requests are checked for `client_id` vs `response_uri` host mismatches, insecure `http://` transport, and mismatches against the Chrome-verified active tab origin. Mismatched or insecure requests are blocked unless Developer Mode is enabled for local testing.
- **Minimal Permissions**: Uses `storage`, `alarms`, `activeTab`, `scripting`, and optional host permissions requested on demand (`https://*/*`, `http://localhost/*`, `http://127.0.0.1/*`).
