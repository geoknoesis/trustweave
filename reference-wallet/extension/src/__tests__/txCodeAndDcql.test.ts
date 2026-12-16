import { describe, expect, it } from 'vitest'
import { parseOid4VciCredentialOffer } from '../lib/ingress'
import { normalizePresentationRequest } from '../lib/presentation'

describe('Chrome extension tx_code & DCQL support', () => {
  it('parses tx_code metadata from an OID4VCI credential offer URI', () => {
    const offerObj = {
      credential_issuer: 'https://issuer.example.test/i/42',
      credential_configuration_ids: ['EmployeeBadge'],
      grants: {
        'urn:ietf:params:oauth:grant-type:pre-authorized_code': {
          'pre-authorized_code': 'urn:uuid:ext-pin-1',
          tx_code: {
            input_mode: 'numeric',
            length: 6,
            description: 'Enter 6-digit PIN',
          },
        },
      },
    }
    const uri = `openid-credential-offer://?credential_offer=${encodeURIComponent(JSON.stringify(offerObj))}`
    const parsed = parseOid4VciCredentialOffer(uri)

    expect(parsed).not.toBeNull()
    expect(parsed?.preAuthorizedCode).toBe('urn:uuid:ext-pin-1')
    expect(parsed?.txCode).toEqual({
      inputMode: 'numeric',
      length: 6,
      description: 'Enter 6-digit PIN',
    })
  })

  it('normalizes an OpenID4VP 1.0 dcql_query request object', () => {
    const normalized = normalizePresentationRequest({
      client_id: 'https://verifier.example.test/v/42',
      response_type: 'vp_token',
      response_mode: 'direct_post',
      response_uri: 'https://verifier.example.test/oid4vp/response/sess-ext-1',
      nonce: 'nonce-ext-1',
      state: 'sess-ext-1',
      dcql_query: {
        credentials: [
          {
            id: 'EmployeeBadge_ldp_vc',
            format: 'ldp_vc',
            meta: { type_values: [['VerifiableCredential', 'EmployeeBadge']] },
            claims: [{ path: ['credentialSubject', 'department'] }],
          },
        ],
      },
    })

    expect(normalized.nonce).toBe('nonce-ext-1')
    expect(normalized.acceptedTypes).toEqual(['EmployeeBadge'])
    expect(normalized.requestedFields).toEqual(['department'])
    expect(normalized.inputDescriptorIds).toEqual(['EmployeeBadge_ldp_vc'])
  })
})
