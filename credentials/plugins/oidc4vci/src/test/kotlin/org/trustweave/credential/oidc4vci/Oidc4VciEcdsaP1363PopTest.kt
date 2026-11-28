package org.trustweave.credential.oidc4vci

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jwt.SignedJWT
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.trustweave.core.identifiers.KeyId
import org.trustweave.kms.Algorithm
import org.trustweave.kms.KeyHandle
import org.trustweave.kms.KeyManagementService
import org.trustweave.kms.results.DeleteKeyResult
import org.trustweave.kms.results.GenerateKeyResult
import org.trustweave.kms.results.GetPublicKeyResult
import org.trustweave.kms.results.SignResult
import org.trustweave.kms.util.EcdsaSignatureCodec
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Oidc4VciEcdsaP1363PopTest {
    private lateinit var server: MockWebServer

    @BeforeTest
    fun setUp() {
        server = MockWebServer()
        server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
    }

    @AfterTest
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `proof of possession JWT transcodes ASN1 DER ECDSA signature to verifiable IEEE P1363`() =
        runBlocking {
            val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            val ecPub = kp.public as ECPublicKey
            val derKms =
                object : KeyManagementService {
                    override suspend fun getSupportedAlgorithms(): Set<Algorithm> = setOf(Algorithm.P256)

                    override suspend fun generateKey(
                        algorithm: Algorithm,
                        options: Map<String, Any?>,
                    ): GenerateKeyResult = throw UnsupportedOperationException()

                    override suspend fun getPublicKey(keyId: KeyId): GetPublicKeyResult =
                        GetPublicKeyResult.Success(KeyHandle(keyId, Algorithm.P256.name))

                    override suspend fun sign(
                        keyId: KeyId,
                        data: ByteArray,
                        algorithm: Algorithm?,
                    ): SignResult {
                        val sig = Signature.getInstance("SHA256withECDSA")
                        sig.initSign(kp.private)
                        sig.update(data)
                        val der = sig.sign()
                        assertTrue(EcdsaSignatureCodec.isDer(der))
                        return SignResult.Success(der)
                    }

                    override suspend fun deleteKey(keyId: KeyId): DeleteKeyResult = DeleteKeyResult.NotFound
                }

            val issuerUrl = "http://127.0.0.1:${server.port}"
            val issuerDid = "did:web:issuer.example"
            val holderDid = "did:key:zHolderP256"

            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """{"credential_issuer":"$issuerUrl","credential_endpoint":"$issuerUrl/credential","token_endpoint":"$issuerUrl/token","credentials_supported":[]}""",
                    ),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"access_token":"tok-1","token_type":"Bearer","c_nonce":"c-nonce-42"}"""),
            )
            // Return 400 after capturing the credential request so we don't need full issuer VC signing here
            server.enqueue(
                MockResponse()
                    .setResponseCode(400)
                    .setBody("""{"error":"captured_for_pop_verification"}"""),
            )

            val service =
                Oidc4VciService(
                    credentialIssuerUrl = issuerUrl,
                    kms = derKms,
                    httpClient = OkHttpClient(),
                )
            val offer =
                service.createCredentialOffer(
                    issuerDid = issuerDid,
                    credentialTypes = listOf("PersonCredential"),
                    credentialIssuer = issuerUrl,
                    grants =
                        mapOf(
                            Oidc4VciService.PRE_AUTHORIZED_CODE_GRANT_TYPE to mapOf("pre-authorized_code" to "code-1"),
                        ),
                )
            val request = service.createCredentialRequest(holderDid = holderDid, offerId = offer.offerId)
            runCatching { service.issueCredential(issuerDid, holderDid, request.requestId) }

            server.takeRequest() // metadata
            server.takeRequest() // token
            val credReq = server.takeRequest()
            val reqJson = Json.parseToJsonElement(credReq.body.readUtf8()).jsonObject
            val popJwtStr = reqJson["proof"]!!.jsonObject["jwt"]!!.jsonPrimitive.content

            val signedJwt = SignedJWT.parse(popJwtStr)
            assertEquals(JWSAlgorithm.ES256, signedJwt.header.algorithm)
            assertEquals("openid4vci-proof+jwt", signedJwt.header.type.type)
            assertEquals("c-nonce-42", signedJwt.jwtClaimsSet.getStringClaim("nonce"))
            assertEquals(64, signedJwt.signature.decode().size, "ES256 PoP JWT signature must be 64-byte IEEE P1363")
            val verifyKey = ECKey.Builder(Curve.P_256, ecPub).build()
            assertTrue(signedJwt.verify(ECDSAVerifier(verifyKey)), "PoP JWT signature must verify with Nimbus ECDSAVerifier")
        }
}
