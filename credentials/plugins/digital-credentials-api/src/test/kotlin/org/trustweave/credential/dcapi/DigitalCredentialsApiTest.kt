package org.trustweave.credential.dcapi

import com.upokecenter.cbor.CBORObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DigitalCredentialsApiTest {
    private val service = DcApiService()

    @Test
    fun `builds dc_api_jwt request, encrypts wallet response, and verifies origin and nonce`() {
        val dcql =
            buildJsonObject {
                put(
                    "credentials",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("id", "pid")
                                put("format", "dc+sd-jwt")
                            },
                        )
                    },
                )
            }
        val expectedOrigins = listOf("https://verifier.example.com")
        val (request, ephemeralKey) =
            service.buildOpenId4VpGetRequest(
                dcqlQuery = dcql,
                expectedOrigins = expectedOrigins,
                nonce = "nonce-abc-123",
                encrypted = true,
            )

        assertNotNull(ephemeralKey)
        assertEquals(1, request.digital.requests.size)
        val item = request.digital.requests.single()
        assertEquals(DcApiProtocols.OPENID4VP_V1_UNSIGNED, item.protocol)
        assertEquals(DcApiResponseModes.DC_API_JWT, item.data["response_mode"]?.jsonPrimitive?.content)

        // Wallet encrypts response as JWE
        val walletPayload =
            buildJsonObject {
                put("vp_token", "eyJhbGciOiJFZERTQSJ9.payload.sig~disc~")
                put("nonce", "nonce-abc-123")
                put("origin", "https://verifier.example.com")
            }
        val encryptedResp = service.encryptDcApiJwtResponse(walletPayload, ephemeralKey.toPublicJWK())
        assertTrue(encryptedResp.data.containsKey("response"))

        val verified =
            service.verifyOpenId4VpResponse(
                response = encryptedResp,
                expectedOrigins = expectedOrigins,
                expectedNonce = "nonce-abc-123",
                decryptionKey = ephemeralKey,
            )
        assertEquals("https://verifier.example.com", verified.origin)
        assertEquals(JsonPrimitive("eyJhbGciOiJFZERTQSJ9.payload.sig~disc~"), verified.vpToken)

        // Origin mismatch must fail closed
        val badOriginPayload =
            buildJsonObject {
                put("vp_token", "token")
                put("nonce", "nonce-abc-123")
                put("origin", "https://evil.example.com")
            }
        val badResp = service.encryptDcApiJwtResponse(badOriginPayload, ephemeralKey.toPublicJWK())
        assertFailsWith<IllegalArgumentException> {
            service.verifyOpenId4VpResponse(badResp, expectedOrigins, "nonce-abc-123", ephemeralKey)
        }
    }

    @Test
    fun `builds navigator_credentials_create issuance request and ISO 18013-7 org-iso-mdoc SessionTranscript`() {
        val createReq =
            service.buildIssuanceCreateRequest(
                "openid-credential-offer://?credential_offer_uri=https%3A%2F%2Fissuer.example%2Foffer",
            )
        assertEquals(
            DcApiProtocols.OPENID4VCI,
            createReq.digital.requests
                .single()
                .protocol,
        )

        val (mdocReq, key) = service.buildIsoMdocGetRequest(byteArrayOf(0xA0.toByte()))
        assertEquals(
            DcApiProtocols.ORG_ISO_MDOC,
            mdocReq.digital.requests
                .single()
                .protocol,
        )
        assertNotNull(key)

        val transcriptBytes =
            service.buildBrowserOriginSessionTranscript(
                serializedOrigin = "https://rp.example.com",
                nonceOrEncryptionInfo =
                    mdocReq.digital.requests
                        .single()
                        .data["encryptionInfo"]!!
                        .jsonPrimitive.content,
            )
        val decoded = CBORObject.DecodeFromBytes(transcriptBytes)
        assertEquals(3, decoded.size())
        assertTrue(decoded[0].isNull)
        assertTrue(decoded[1].isNull)
        assertEquals("dcapi", decoded[2][0].AsString())
        assertEquals(32, decoded[2][1].GetByteString().size)
    }
}
