# TrustWeave Reference Wallet — Expo (React Native)

The fourth reference wallet alongside [web](../README.md), [native Android](../android/README.md),
and [native iOS](../ios/README.md). Single TypeScript codebase for iOS + Android (+ web)
via Expo SDK 58.

**Best for:** quick on-device demos, customer evaluations where the partner's team is
already TypeScript-first, and anything where install-friction matters more than
hardware-bound holder keys.

**Not for:** wallets that require Secure Enclave / Android Keystore-bound Ed25519
signing. For that, the [native Android wallet](../android/) is the reference (and
its `HolderKey.Keystore` backend is the pattern to study).

## Quickstart — Expo Go (~2 min, no Xcode/Android Studio)

```bash
cd reference-wallet/expo
npm install
npx expo start
```

Press `i` for iOS simulator (requires Xcode), `a` for Android emulator (requires
Android Studio), or — the magic step — **scan the QR with the Expo Go app** on your
phone. The wallet runs on-device with hot reload, no platform IDE required.

### Configure the demo backend URL

Default in `app.json` → `expo.extra.demoBackendBaseUrl` is `http://10.0.2.2:3000`
(Android emulator alias). For Expo Go on a real phone, change it to your host
machine's LAN IP:

```bash
# Find your LAN IP (Windows PowerShell)
(Get-NetIPAddress -AddressFamily IPv4 |
  Where-Object { $_.InterfaceAlias -notmatch 'Loopback|vEthernet|WSL' -and $_.IPAddress -notmatch '^169\.' }
).IPAddress
```

Edit `app.json`:

```json
"extra": {
  "demoBackendBaseUrl": "http://192.168.1.42:3000"
}
```

Then `npx expo start` again. (iOS simulator can use `http://localhost:3000`
directly because it shares the host's network.)

### Start the demo backend

In another terminal:

```bash
cd reference-wallet
npm install
npm run dev -- -H 0.0.0.0   # bind to LAN, not just localhost
```

## Patched build dependencies

Two temporary local patches address high-severity advisories in Expo tooling.
See [vendor provenance and maintenance](vendor/README.md) for the exact fixes,
upstream references and removal criteria. Run `npm run test:security` and
`npm run test:vendor` when changing these dependencies. CI also enforces
`npm audit --audit-level=high`; no advisory exception is configured.

## What's in here

```
expo/
├── app/                          expo-router file-based screens
│   ├── _layout.tsx               Root Stack + privacy curtain + deep-link router
│   ├── (tabs)/
│   │   ├── _layout.tsx           3-tab navigation (Wallet / Scan / Activity)
│   │   ├── index.tsx             Wallet Home (Pass cards, expiry warnings, pull-to-refresh)
│   │   ├── scan.tsx              1-tap live QR camera + NFC tap + manual entry
│   │   └── activity.tsx          Private local activity timeline
│   ├── receive.tsx               Credential offer review + fail-closed issuer trust sheet
│   ├── present.tsx               Selective disclosure + biometric confirm + outcome screen
│   └── settings.tsx              Key custody details, Trusted Issuers, Backup/Restore, Dev Mode
├── components/                   Pass cards, detail sheet, issuer trust sheet, error boundary
├── lib/
│   ├── crypto.ts                 Ed25519 (@noble) + did:key + base64url + JWS
│   ├── sdjwt.ts                  SD-JWT VC encode/decode/present + expo-crypto random
│   ├── issuerTrust.ts            Fail-closed issuer trust policy & DID fingerprinting
│   ├── credentialVerification.ts Signature, holder-binding, expiry & disclosure verification
│   ├── qrRouter.ts               Unified QR / NFC / deep-link payload auto-router
│   ├── credentialDisplay.ts      Light & Dark WCAG AA tokens, human labels & portraits
│   ├── biometrics.ts             Optional expo-local-authentication adapter with confirmation fallback
│   ├── haptics.ts / clipboard.ts Optional native feedback/copy adapters
│   ├── storage.ts                expo-secure-store wrapper (credentials, trusted issuers, activity)
│   ├── wallet.ts                 Facade (fail-closed store, selective disclosure, key-free backup)
│   └── demoBackend.ts            fetch() client; URL from app.json extra
├── polyfills.ts                  imports react-native-get-random-values
├── app.json                      Expo config (camera/NFC permissions, OID4VC/VP URL schemes)
├── package.json
├── tsconfig.json
└── babel.config.js
```

### Optional native enhancements

Biometrics (`lib/biometrics.ts`), haptics (`lib/haptics.ts`), and clipboard (`lib/clipboard.ts`) load `expo-local-authentication`, `expo-haptics`, and `expo-clipboard` dynamically if present in a custom dev client or EAS build, and gracefully fall back to in-app confirmation / React Native `Share` when running without those native modules so the locked dependency set remains minimal.

## Tradeoff: the holder key

The reference wallet's design doc calls out a tier list for holder-key protection:

1. **Hardware-bound** — Secure Enclave / Android Keystore. Private key never enters
   userspace memory. The [native Android wallet](../android/) Phase 2.5b implements
   this with Keystore-bound Ed25519 on API 33+.
2. **Encrypted-at-rest** — software seed wrapped by a hardware-backed master key.
   This is where **the Expo wallet sits**: `expo-secure-store` uses Keychain on iOS
   and EncryptedSharedPreferences on Android, both Keystore/Secure Enclave-rooted,
   but the Ed25519 seed itself is loaded into JS for signing.
3. **Software-only** — the seed sits in plaintext storage. The Phase 1 web wallet
   uses `localStorage` for demo simplicity.

For most demo flows tier 2 is acceptable. For a production wallet handling PID or
QEAA (eIDAS qualified attestations), tier 1 is the bar — fork the native Android
wallet and write the equivalent Swift `HolderKey.Keystore` using CryptoKit + Secure
Enclave (P-256 only) or a custom Expo native module.

## EAS Build for standalone APK / IPA

```bash
npm install -g eas-cli
eas login
eas build:configure
eas build --platform android --profile preview   # installable APK
eas build --platform ios --profile preview       # IPA (requires Apple Developer Program for sign)
```

Expo's cloud build service does the heavy lifting — no local Android SDK or Xcode
needed for the build itself, though iOS distribution still needs an Apple Developer
account for code signing.

## Known places that may need attention

- **TextEncoder / TextDecoder in older RN.** Used in `lib/crypto.ts`. React Native
  0.74+ ships them; older RN needs `text-encoding-polyfill`. If you see runtime
  errors mentioning `TextEncoder is not defined`, add that polyfill to
  `polyfills.ts`.
- **`crypto.getRandomValues` on Hermes.** Polyfilled via `react-native-get-random-values`
  in `polyfills.ts` which loads first from `app/_layout.tsx`. If you skip the
  polyfill, `@noble/ed25519`'s `randomPrivateKey()` throws.
- **expo-secure-store 2KB limit on Android.** Single credentials are ~1.5KB which
  fits; we store one credential per item to stay under the limit even for very
  large ones.
- **Web target.** `expo start --web` runs in the browser but `expo-secure-store`
  doesn't work there. The web target is a stub for layout preview only — for an
  actual browser wallet use the [Next.js build](../) instead.

## Comparison to the other wallets

| Concern              | Web (Next.js) | Android (Compose)        | iOS (SwiftUI)         | **Expo (RN)**           |
| -------------------- | ------------- | ------------------------ | --------------------- | ----------------------- |
| Holder key           | IndexedDB CryptoKeys | Keystore (API 33+) or ES | Keychain (seed)       | expo-secure-store (seed)|
| Single codebase      | n/a           | Android only             | iOS only              | iOS + Android (+ web)   |
| Dev install friction | low           | medium (AGP + SDK)       | high (Xcode, Mac)     | **lowest** (Expo Go)    |
| Native UI feel       | n/a           | yes (Compose)            | yes (SwiftUI)         | RN approximation        |
| Hardware key story   | weakest       | **strongest**            | strong                | weak                    |
| OTA updates          | n/a           | no                       | no                    | yes (Expo Updates)      |

Pick the right one for the audience.

## Expo 58 dependency alignment

Use Jest 30 with the Expo 58 Jest preset (`jest-expo@~58.0.16`), and the SDK-recommended Reanimated 4.7.1.
The wallet intentionally retains `react-native-get-random-values` 2: its declared React Native
peer range is `>=0.81`, which includes this wallet's 0.88 runtime and preserves the RNG upgrade
already on main. It is excluded only from Expo's bundled-version recommendation check;
dependency auditing and security review still apply.


## License

See the repository [LICENSE](../../LICENSE) and [commercial license terms](../../LICENSE-COMMERCIAL.md).
