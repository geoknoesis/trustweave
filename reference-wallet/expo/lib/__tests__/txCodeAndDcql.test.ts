import { describe, expect, it } from 'vitest'
import { parseOid4VciCredentialOffer } from '../oid4vciOffer'
import { normalizePresentationRequest } from '../presentationRequestQr'

describe('Expo wallet tx_code & DCQL support', () => {
  it('parses tx_code metadata from an OID4VCI credential offer URI', () => {
    const offerObj = {
      credential_issuer: 'https://issuer.example.test/i/42',
      credential_configuration_ids: ['EmployeeBadge'],
      grants: {
        'urn:ietf:params:oauth:grant-type:pre-authorized_code': {
          'pre-authorized_code': 'urn:uuid:offer-pin-1',
          tx_code: {
            input_mode: 'numeric',
            length: 6,
            description: 'Enter the 6-digit verification code sent to you',
          },
        },
      },
    }
    const uri = `openid-credential-offer://?credential_offer=${encodeURIComponent(JSON.stringify(offerObj))}`
    const parsed = parseOid4VciCredentialOffer(uri)

    expect(parsed).not.toBeNull()
    expect(parsed?.preAuthorizedCode).toBe('urn:uuid:offer-pin-1')
    expect(parsed?.txCode).toEqual({
      inputMode: 'numeric',
      length: 6,
      description: 'Enter the 6-digit verification code sent to you',
    })
  })

  it('normalizes an OpenID4VP 1.0 dcql_query request object for SD-JWT-VC and mDoc', () => {
    const normalized = normalizePresentationRequest({
      client_id: 'https://verifier.example.test/v/42',
      response_type: 'vp_token',
      response_mode: 'direct_post',
      response_uri: 'https://verifier.example.test/oid4vp/response/sess-1',
      nonce: 'nonce-dcql-1',
      state: 'sess-1',
      dcql_query: {
        credentials: [
          {
            id: 'EmployeeBadge_dc_sd_jwt',
            format: 'dc+sd-jwt',
            meta: { vct_values: ['EmployeeBadge'] },
            claims: [{ path: ['employeeName'] }, { path: ['department'] }],
          },
        ],
      },
    })

    expect(normalized.nonce).toBe('nonce-dcql-1')
    expect(normalized.acceptedTypes).toEqual(['EmployeeBadge'])
    expect(normalized.requestedFields).toEqual(['employeeName', 'department'])
    expect(normalized.inputDescriptorIds).toEqual(['EmployeeBadge_dc_sd_jwt'])
  })
})
