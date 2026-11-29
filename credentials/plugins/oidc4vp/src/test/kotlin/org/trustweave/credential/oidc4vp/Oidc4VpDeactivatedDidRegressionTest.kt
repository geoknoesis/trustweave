package org.trustweave.credential.oidc4vp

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
import org.trustweave.credential.oidc4vp.exception.Oidc4VpException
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
 * Regression tests ensuring that a deactivated verifier DID is rejected (never accepted)
 * during OID4VP request-object verification.
 */
class Oidc4VpDeactivatedDidRegressionTest {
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
    fun `signed request object from deactivated verifier DID is rejected`() =
        runBlocking {
            val clientDid = Did("did:web:deactivated-verifier.example")
            val kid = "${clientDid.value}#key-1"
            val ecKey = ECKeyGenerator(Curve.P_256).keyID(kid).generate()

            val claims =
                JWTClaimsSet
                    .Builder()
                    .issuer(clientDid.value)
                    .claim("client_id", clientDid.value)
                    .claim("client_id_scheme", "did")
                    .claim("response_type", "vp_token")
                    .claim("response_mode", "direct_post")
                    .claim("response_uri", "https://verifier.example/cb")
                    .claim("nonce", "deactivated-nonce")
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
                Oidc4VpService(
                    kms = kms,
                    httpClient = OkHttpClient(),
                    didResolver = deactivatedResolver,
                )

            val requestUri = mockWebServer.url("/request").toString()
            val authUrl =
                "openid4vp://?client_id=${URLEncoder.encode(clientDid.value, "UTF-8")}" +
                    "&request_uri=${URLEncoder.encode(requestUri, "UTF-8")}"

            assertFailsWith<Oidc4VpException> {
                service.parseAuthorizationUrl(authUrl)
            }
            Unit
        }
}
