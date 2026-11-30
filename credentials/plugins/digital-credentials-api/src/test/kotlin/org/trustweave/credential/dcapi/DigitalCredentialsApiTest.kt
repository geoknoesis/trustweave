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

    @Test
    fun `rejects plaintext vp_token downgrade when decryptionKey is provided`() {
        val expectedOrigins = listOf("https://verifier.example.com")
        val (_, ephemeralKey) =
            service.buildOpenId4VpGetRequest(
                dcqlQuery = buildJsonObject { put("credentials", buildJsonArray {}) },
                expectedOrigins = expectedOrigins,
                nonce = "nonce-enc-1",
                encrypted = true,
            )
        assertNotNull(ephemeralKey)

        val plaintextDowngrade =
            DigitalCredentialResponse(
                protocol = DcApiProtocols.OPENID4VP_V1_UNSIGNED,
                data =
                    buildJsonObject {
                        put("vp_token", "plaintext-token")
                        put("nonce", "nonce-enc-1")
                        put("origin", "https://verifier.example.com")
                    },
            )

        assertFailsWith<IllegalArgumentException> {
            service.verifyOpenId4VpResponse(
                response = plaintextDowngrade,
                expectedOrigins = expectedOrigins,
                expectedNonce = "nonce-enc-1",
                decryptionKey = ephemeralKey,
            )
        }
    }

    @Test
    fun `fails closed when origin is omitted and expectedOrigins is non-empty`() {
        val expectedOrigins = listOf("https://verifier.example.com")
        val (_, ephemeralKey) =
            service.buildOpenId4VpGetRequest(
                dcqlQuery = buildJsonObject { put("credentials", buildJsonArray {}) },
                expectedOrigins = expectedOrigins,
                nonce = "nonce-origin-1",
                encrypted = true,
            )
        assertNotNull(ephemeralKey)

        // Encrypted response missing origin
        val missingOriginEncrypted =
            service.encryptDcApiJwtResponse(
                buildJsonObject {
                    put("vp_token", "token")
                    put("nonce", "nonce-origin-1")
                },
                ephemeralKey.toPublicJWK(),
            )
        assertFailsWith<IllegalArgumentException> {
            service.verifyOpenId4VpResponse(
                response = missingOriginEncrypted,
                expectedOrigins = expectedOrigins,
                expectedNonce = "nonce-origin-1",
                decryptionKey = ephemeralKey,
            )
        }

        // Plaintext response (when decryptionKey is null) missing origin
        val missingOriginPlaintext =
            DigitalCredentialResponse(
                protocol = DcApiProtocols.OPENID4VP_V1_UNSIGNED,
                data =
                    buildJsonObject {
                        put("vp_token", "token")
                        put("nonce", "nonce-origin-1")
                    },
            )
        assertFailsWith<IllegalArgumentException> {
            service.verifyOpenId4VpResponse(
                response = missingOriginPlaintext,
                expectedOrigins = expectedOrigins,
                expectedNonce = "nonce-origin-1",
                decryptionKey = null,
            )
        }
    }

    @Test
    fun `fails closed when nonce is omitted or mismatched and expectedNonce is provided`() {
        val expectedOrigins = listOf("https://verifier.example.com")
        val (_, ephemeralKey) =
            service.buildOpenId4VpGetRequest(
                dcqlQuery = buildJsonObject { put("credentials", buildJsonArray {}) },
                expectedOrigins = expectedOrigins,
                nonce = "nonce-required-1",
                encrypted = true,
            )
        assertNotNull(ephemeralKey)

        // Missing nonce
        val missingNonceEncrypted =
            service.encryptDcApiJwtResponse(
                buildJsonObject {
                    put("vp_token", "token")
                    put("origin", "https://verifier.example.com")
                },
                ephemeralKey.toPublicJWK(),
            )
        assertFailsWith<IllegalArgumentException> {
            service.verifyOpenId4VpResponse(
                response = missingNonceEncrypted,
                expectedOrigins = expectedOrigins,
                expectedNonce = "nonce-required-1",
                decryptionKey = ephemeralKey,
            )
        }

        // Blank nonce
        val blankNonceEncrypted =
            service.encryptDcApiJwtResponse(
                buildJsonObject {
                    put("vp_token", "token")
                    put("origin", "https://verifier.example.com")
                    put("nonce", "   ")
                },
                ephemeralKey.toPublicJWK(),
            )
        assertFailsWith<IllegalArgumentException> {
            service.verifyOpenId4VpResponse(
                response = blankNonceEncrypted,
                expectedOrigins = expectedOrigins,
                expectedNonce = "nonce-required-1",
                decryptionKey = ephemeralKey,
            )
        }

        // Mismatched nonce
        val wrongNonceEncrypted =
            service.encryptDcApiJwtResponse(
                buildJsonObject {
                    put("vp_token", "token")
                    put("origin", "https://verifier.example.com")
                    put("nonce", "wrong-nonce")
                },
                ephemeralKey.toPublicJWK(),
            )
        assertFailsWith<IllegalArgumentException> {
            service.verifyOpenId4VpResponse(
                response = wrongNonceEncrypted,
                expectedOrigins = expectedOrigins,
                expectedNonce = "nonce-required-1",
                decryptionKey = ephemeralKey,
            )
        }

        // Valid plaintext response succeeds when decryptionKey == null and origin + nonce match
        val validPlaintext =
            DigitalCredentialResponse(
                protocol = DcApiProtocols.OPENID4VP_V1_UNSIGNED,
                data =
                    buildJsonObject {
                        put("vp_token", "plain-token")
                        put("origin", "https://verifier.example.com")
                        put("nonce", "nonce-required-1")
                    },
            )
        val verified =
            service.verifyOpenId4VpResponse(
                response = validPlaintext,
                expectedOrigins = expectedOrigins,
                expectedNonce = "nonce-required-1",
                decryptionKey = null,
            )
        assertEquals(JsonPrimitive("plain-token"), verified.vpToken)
        assertEquals("nonce-required-1", verified.nonce)
        assertEquals("https://verifier.example.com", verified.origin)
    }
}
