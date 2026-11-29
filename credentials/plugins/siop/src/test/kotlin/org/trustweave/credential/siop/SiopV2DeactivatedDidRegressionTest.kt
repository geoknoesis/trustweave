package org.trustweave.credential.siop

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.trustweave.did.identifiers.Did
import org.trustweave.did.resolver.DidResolutionResult
import org.trustweave.did.resolver.DidResolver
import org.trustweave.testkit.kms.InMemoryKeyManagementService
import java.net.URLEncoder
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * Regression tests ensuring that a deactivated verifier DID is rejected during SIOPv2
 * request-object verification.
 */
class SiopV2DeactivatedDidRegressionTest {
    private lateinit var mockWebServer: MockWebServer
    private lateinit var kms: InMemoryKeyManagementService

    @BeforeTest
    fun setUp() {
        mockWebServer = MockWebServer()
        mockWebServer.start()
        kms = InMemoryKeyManagementService()
    }

    @AfterTest
    fun tearDown() {
        mockWebServer.shutdown()
    }

    @Test
    fun `signed SIOPv2 request object from deactivated DID is rejected`() =
        runBlocking {
            val clientDid = Did("did:web:deactivated-siop.example")
            val kid = "${clientDid.value}#key-1"
            val ecKey = ECKeyGenerator(Curve.P_256).keyID(kid).generate()

            val claims =
                JWTClaimsSet
                    .Builder()
                    .issuer(clientDid.value)
                    .claim("client_id", clientDid.value)
                    .claim("response_type", "id_token")
                    .claim("scope", "openid")
                    .claim("redirect_uri", "https://verifier.example/cb")
                    .claim("nonce", "siop-deactivated-nonce")
                    .build()
            val jwt =
                SignedJWT(
                    JWSHeader.Builder(JWSAlgorithm.ES256).keyID(kid).build(),
                    claims,
                ).apply { sign(ECDSASigner(ecKey)) }.serialize()

            mockWebServer.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/oauth-authz-req+jwt")
                    .setBody(jwt),
            )

            val deactivatedResolver = DidResolver { did -> DidResolutionResult.Deactivated(did) }
            val service =
                SiopV2Service(
                    kms = kms,
                    config = SiopV2Config(),
                    httpClient = OkHttpClient(),
                    didResolver = deactivatedResolver,
                )

            val requestUri = mockWebServer.url("/request").toString()
            val authUrl =
                "siopv2://authorize?client_id=${URLEncoder.encode(clientDid.value, "UTF-8")}" +
                    "&request_uri=${URLEncoder.encode(requestUri, "UTF-8")}"

            assertFailsWith<SiopV2Exception> {
                service.parseAuthorizationRequest(authUrl)
            }
            Unit
        }
}
