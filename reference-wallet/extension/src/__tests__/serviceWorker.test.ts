import { describe, expect, it } from 'vitest'
import { createWalletController } from '../background/serviceWorker'
import { canonicalDidKeyKid, generateEd25519KeyPair, publicKeyToDidKey } from '../lib/crypto'
import { issueSdJwtVc } from '../lib/sdjwt'
import { createMemoryStorageAdapter, STORAGE_KEYS } from '../lib/storage'

const NOW = 1_780_000_000
const TEST_ITERATIONS = 10_000

describe('background service worker wallet controller', () => {
  it('manages vault creation, locking, unlocking, settings, claim approval, share approval, issuer trust, and encrypted backup/restore', async () => {
    const storage = createMemoryStorageAdapter()
    const issuer = generateEd25519KeyPair()
    const issuerDid = publicKeyToDidKey(issuer.publicKey)
    const issuerKid = canonicalDidKeyKid(issuerDid)

    let autoLockScheduledMinutes: number | null = null
    let autoLockCleared = 0
    let approvalWindowOpened = 0
    let holderDidForIssuer = ''
    let submittedVpToken = ''
    let declinedCount = 0

    const mockFetch: typeof fetch = async (input, init) => {
      const url = typeof input === 'string' ? input : input.toString()
      if (url === 'https://issuer.demo.example/.well-known/openid-credential-issuer') {
        return new Response(
          JSON.stringify({
            credential_endpoint: 'https://issuer.demo.example/credential',
            display: [{ name: 'Demo Issuer' }],
          }),
          { status: 200 },
        )
      }
      if (url === 'https://issuer.demo.example/.well-known/oauth-authorization-server') {
        return new Response(
          JSON.stringify({ token_endpoint: 'https://issuer.demo.example/oauth/token' }),
          { status: 200 },
        )
      }
      if (url === 'https://issuer.demo.example/oauth/token') {
        return new Response(JSON.stringify({ access_token: 'acc-1', c_nonce: 'nonce-1' }), { status: 200 })
      }
      if (url === 'https://issuer.demo.example/credential') {
        const sdJwt = issueSdJwtVc({
          issuerDid,
          issuerPrivateKey: issuer.privateKey,
          issuerKid,
          holderDid: holderDidForIssuer,
          vct: 'EmployeeBadge',
          alwaysVisible: { employer: 'Demo Corp' },
          selectivelyDisclosable: [
            { name: 'fullName', value: 'Katherine Johnson' },
            { name: 'role', value: 'Orbital Analyst' },
          ],
          now: NOW,
        })
        return new Response(JSON.stringify({ credential: sdJwt }), { status: 200 })
      }
      if (url === 'https://verifier.demo.example/oid4vp/req/42') {
        return new Response(
          JSON.stringify({
            client_id: 'https://verifier.demo.example',
            response_mode: 'direct_post',
            response_uri: 'https://verifier.demo.example/oid4vp/response/42',
            nonce: 'share-nonce-42',
            state: 'share-state-42',
            presentation_definition: {
              id: 'pd-1',
              input_descriptors: [
                {
                  id: 'badge',
                  constraints: {
                    fields: [
                      { path: ['$.vct'], filter: { const: 'EmployeeBadge' } },
                      { path: ['$.fullName'] },
                    ],
                  },
                },
              ],
            },
          }),
          { status: 200 },
        )
      }
      if (url === 'https://verifier.demo.example/oid4vp/response/42') {
        const body = String(init?.body ?? '')
        if (body.includes('error=access_denied')) {
          declinedCount += 1
          return new Response(JSON.stringify({ status: 'declined' }), { status: 200 })
        }
        submittedVpToken = new URLSearchParams(body).get('vp_token') ?? ''
        return new Response(JSON.stringify({ status: 'accepted' }), { status: 200 })
      }
      return new Response('not found', { status: 404 })
    }

    const controller = createWalletController({
      storage,
      fetchImpl: mockFetch,
      pbkdf2Iterations: TEST_ITERATIONS,
      nowEpochSeconds: () => NOW,
      scheduleAutoLock: (m) => {
        autoLockScheduledMinutes = m
      },
      clearAutoLock: () => {
        autoLockCleared += 1
      },
      openApprovalWindow: () => {
        approvalWindowOpened += 1
      },
    })

    // 1. Initially uninitialized & locked
    const initState = await controller.handleMessage({ type: 'VAULT_GET_STATE' })
    expect(initState.ok).toBe(true)
    if (!initState.ok) throw new Error(initState.error)
    expect(initState.data.meta.initialized).toBe(false)
    expect(initState.data.unlocked).toBe(false)

    // 2. Create vault (reject short passphrase, accept valid passphrase)
    const shortRes = await controller.handleMessage({ type: 'VAULT_CREATE', passphrase: 'short' })
    expect(shortRes.ok).toBe(false)

    const createRes = await controller.handleMessage({
      type: 'VAULT_CREATE',
      passphrase: 'my-vault-passphrase',
    })
    expect(createRes.ok).toBe(true)
    if (!createRes.ok) throw new Error(createRes.error)
    expect(createRes.data.meta.initialized).toBe(true)
    expect(createRes.data.unlocked).toBe(true)
    expect(createRes.data.holderDid?.startsWith('did:key:z')).toBe(true)
    expect(JSON.stringify(createRes.data)).not.toContain('privateKey')
    expect(autoLockScheduledMinutes).toBe(15)
    holderDidForIssuer = createRes.data.holderDid!

    // Ensure local storage NEVER holds raw session DEK or plaintext holder DID
    const localDump = await storage.local.get([
      STORAGE_KEYS.VAULT_ENC,
      STORAGE_KEYS.VAULT_DEK,
      STORAGE_KEYS.SESSION_DEK,
    ])
    expect(localDump[STORAGE_KEYS.SESSION_DEK]).toBeUndefined()
    expect(JSON.stringify(localDump[STORAGE_KEYS.VAULT_ENC])).not.toContain(holderDidForIssuer)

    // 3. Lock & Unlock
    const lockRes = await controller.handleMessage({ type: 'VAULT_LOCK' })
    expect(lockRes.ok && !lockRes.data.unlocked).toBe(true)
    expect(autoLockCleared).toBe(1)

    const badUnlock = await controller.handleMessage({ type: 'VAULT_UNLOCK', passphrase: 'wrong-password' })
    expect(badUnlock.ok).toBe(false)

    const unlockRes = await controller.handleMessage({
      type: 'VAULT_UNLOCK',
      passphrase: 'my-vault-passphrase',
    })
    expect(unlockRes.ok && unlockRes.data.unlocked).toBe(true)

    // 4. Ingress OpenID4VCI credential offer -> Pending claim approval
    const offerObj = {
      credential_issuer: 'https://issuer.demo.example',
      credential_configuration_ids: ['EmployeeBadge'],
      grants: {
        'urn:ietf:params:oauth:grant-type:pre-authorized_code': {
          'pre-authorized_code': 'code-77',
        },
      },
    }
    const offerUri = `openid-credential-offer://?credential_offer=${encodeURIComponent(JSON.stringify(offerObj))}`
    const claimIngress = await controller.handleMessage({
      type: 'INGRESS_HANDLE_URI',
      uri: offerUri,
      tabOrigin: 'https://issuer.demo.example',
      openApprovalWindow: true,
    })
    expect(claimIngress.ok).toBe(true)
    if (!claimIngress.ok) throw new Error(claimIngress.error)
    expect(approvalWindowOpened).toBe(1)
    expect(claimIngress.data.pending.kind).toBe('claim')
    if (claimIngress.data.pending.kind !== 'claim') throw new Error('expected claim')
    expect(claimIngress.data.pending.signatureVerified).toBe(true)
    expect(claimIngress.data.pending.issuerAlreadyTrusted).toBe(false)

    // Approving WITHOUT trusting the new issuer fails closed
    const failUntrusted = await controller.handleMessage({
      type: 'APPROVAL_RESOLVE_CLAIM',
      approvalId: claimIngress.data.pending.id,
      approve: true,
      trustIssuer: false,
    })
    expect(failUntrusted.ok).toBe(false)

    // Approving WITH trustIssuer: true stores credential & adds issuer
    const okClaim = await controller.handleMessage({
      type: 'APPROVAL_RESOLVE_CLAIM',
      approvalId: claimIngress.data.pending.id,
      approve: true,
      trustIssuer: true,
    })
    expect(okClaim.ok).toBe(true)
    if (!okClaim.ok) throw new Error(okClaim.error)
    expect(okClaim.data.stored).toBe(true)
    const credId = okClaim.data.credential!.id

    // 5. Ingress OpenID4VP presentation request -> selective share approval
    const shareIngress = await controller.handleMessage({
      type: 'INGRESS_HANDLE_URI',
      uri: 'openid4vp://?request_uri=https%3A%2F%2Fverifier.demo.example%2Foid4vp%2Freq%2F42',
      tabOrigin: 'https://verifier.demo.example',
    })
    expect(shareIngress.ok).toBe(true)
    if (!shareIngress.ok) throw new Error(shareIngress.error)
    expect(shareIngress.data.pending.kind).toBe('share')
    if (shareIngress.data.pending.kind !== 'share') throw new Error('expected share')
    expect(shareIngress.data.pending.matchingCredentialIds).toEqual([credId])
    expect(shareIngress.data.pending.shareBlocked).toBe(false)

    const shareRes = await controller.handleMessage({
      type: 'APPROVAL_RESOLVE_SHARE',
      approvalId: shareIngress.data.pending.id,
      approve: true,
      credentialId: credId,
      disclosedClaims: ['fullName'],
    })
    expect(shareRes.ok).toBe(true)
    if (!shareRes.ok) throw new Error(shareRes.error)
    expect(shareRes.data.shared).toBe(true)
    expect(shareRes.data.verification?.valid).toBe(true)
    expect(submittedVpToken.length).toBeGreaterThan(20)

    // 6. Decline flow sends access_denied
    const shareIngress2 = await controller.handleMessage({
      type: 'INGRESS_HANDLE_URI',
      uri: 'openid4vp://?request_uri=https%3A%2F%2Fverifier.demo.example%2Foid4vp%2Freq%2F42',
    })
    expect(shareIngress2.ok).toBe(true)
    if (!shareIngress2.ok) throw new Error(shareIngress2.error)
    const cancelRes = await controller.handleMessage({
      type: 'APPROVAL_CANCEL',
      approvalId: shareIngress2.data.pending.id,
    })
    expect(cancelRes.ok && cancelRes.data.cancelled).toBe(true)
    expect(declinedCount).toBe(1)

    // 7. Encrypted backup export (no private keys) -> delete -> restore
    const exportRes = await controller.handleMessage({
      type: 'VAULT_EXPORT_BACKUP',
      passphrase: 'backup-secret-pass',
    })
    expect(exportRes.ok).toBe(true)
    if (!exportRes.ok) throw new Error(exportRes.error)
    expect(exportRes.data.credentialCount).toBe(1)
    expect(exportRes.data.backupJson).toContain('trustweave-backup-encrypted-v1')
    expect(exportRes.data.backupJson).not.toContain('privateKey')

    const delRes = await controller.handleMessage({
      type: 'VAULT_DELETE_CREDENTIAL',
      credentialId: credId,
    })
    expect(delRes.ok && delRes.data.credentials.length === 0).toBe(true)

    const restoreRes = await controller.handleMessage({
      type: 'VAULT_RESTORE_BACKUP',
      backupJson: exportRes.data.backupJson,
      passphrase: 'backup-secret-pass',
    })
    expect(restoreRes.ok).toBe(true)
    if (!restoreRes.ok) throw new Error(restoreRes.error)
    expect(restoreRes.data.restored).toBe(1)
    expect(restoreRes.data.skipped).toBe(0)

    // 8. Removing trusted issuer blocks sharing credentials from that issuer
    const removeIssuerRes = await controller.handleMessage({
      type: 'VAULT_REMOVE_TRUSTED_ISSUER',
      issuerDid,
    })
    expect(removeIssuerRes.ok && removeIssuerRes.data.acceptedIssuers.length === 0).toBe(true)

    const shareAfterRevoke = await controller.handleMessage({
      type: 'INGRESS_HANDLE_URI',
      uri: 'openid4vp://?request_uri=https%3A%2F%2Fverifier.demo.example%2Foid4vp%2Freq%2F42',
    })
    expect(shareAfterRevoke.ok).toBe(true)
    if (shareAfterRevoke.ok && shareAfterRevoke.data.pending.kind === 'share') {
      expect(shareAfterRevoke.data.pending.matchingCredentialIds).toEqual([])
    }

    // 9. Settings & Reset
    const settingsRes = await controller.handleMessage({
      type: 'VAULT_UPDATE_SETTINGS',
      autoLockMinutes: 5,
      developerMode: true,
    })
    expect(settingsRes.ok).toBe(true)
    if (settingsRes.ok) {
      expect(settingsRes.data.meta.autoLockMinutes).toBe(5)
      expect(settingsRes.data.meta.developerMode).toBe(true)
      expect(autoLockScheduledMinutes).toBe(5)
    }

    const resetRes = await controller.handleMessage({ type: 'VAULT_RESET' })
    expect(resetRes.ok && !resetRes.data.meta.initialized && !resetRes.data.unlocked).toBe(true)
  })
})
