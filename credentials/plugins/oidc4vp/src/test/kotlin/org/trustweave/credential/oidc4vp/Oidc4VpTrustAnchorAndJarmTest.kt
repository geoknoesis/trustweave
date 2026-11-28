package org.trustweave.credential.oidc4vp

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDHDecrypter
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.crypto.RSADecrypter
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.trustweave.credential.identifiers.CredentialId
import org.trustweave.credential.model.CredentialType
import org.trustweave.credential.model.vc.CredentialSubject
import org.trustweave.credential.model.vc.Issuer
import org.trustweave.credential.model.vc.VerifiableCredential
import org.trustweave.credential.oidc4vp.exception.Oidc4VpException
import org.trustweave.credential.oidc4vp.models.ClientIdScheme
import org.trustweave.credential.oidc4vp.models.PresentableCredential
import org.trustweave.did.identifiers.Did
import org.trustweave.kms.Algorithm
import org.trustweave.kms.results.GenerateKeyResult
import org.trustweave.testkit.kms.InMemoryKeyManagementService
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import com.nimbusds.jose.util.Base64 as NimbusBase64

class Oidc4VpTrustAnchorAndJarmTest {
    private lateinit var mockWebServer: MockWebServer
    private lateinit var kms: InMemoryKeyManagementService
    private lateinit var holderKeyId: String
    private val holderDid = "did:key:z6MkpTHR8VNsBxYAAWHut2Geadd9jSwuias8sitwHwZbwfAX"

    @BeforeTest
    fun setUp() {
        mockWebServer = MockWebServer()
        mockWebServer.start()
        kms = InMemoryKeyManagementService()
        holderKeyId =
            runBlocking {
                (kms.generateKey(Algorithm.Ed25519) as GenerateKeyResult.Success).keyHandle.id.value
            }
    }

    @AfterTest
    fun tearDown() {
        mockWebServer.shutdown()
    }

    // =========================================================================
    // 1. PKIX x509_san_dns & x509_san_uri Tests
    // =========================================================================

    @Test
    fun `x509_san_dns with trusted CA and matching leaf SAN succeeds for explicit and prefixed client_id`(): Unit =
        runBlocking {
            val caKp = generateEcP256KeyPair()
            val caCert = TestX509Builder.buildCaCert("Test Verifier Root CA", caKp)
            val leafKp = generateEcP256KeyPair()
            val leafCert =
                TestX509Builder.buildLeafCert(
                    subjectCn = "verifier.example.com",
                    subjectPublicKey = leafKp.public,
                    issuerCn = "Test Verifier Root CA",
                    issuerPrivateKey = caKp.private,
                    dnsSans = listOf("verifier.example.com"),
                )
            val leafEcKey = ECKey.Builder(Curve.P_256, leafKp.public as ECPublicKey).privateKey(leafKp.private as ECPrivateKey).build()

            val service =
                Oidc4VpService(
                    kms = kms,
                    httpClient = OkHttpClient(),
                    haipMode = true,
                    trustedRootCertificates = listOf(caCert),
                )

            // Case 1: OID4VP 1.0 prefixed client_id `x509_san_dns:verifier.example.com`
            val prefixedClientId = "x509_san_dns:verifier.example.com"
            val jwt1 =
                signX509RequestObject(
                    signingKey = leafEcKey,
                    certChain = listOf(leafCert, caCert),
                    clientId = prefixedClientId,
                    clientIdScheme = null,
                )
            mockWebServer.enqueue(MockResponse().setResponseCode(200).setBody(jwt1))
            val reqUri1 = "http://127.0.0.1:${mockWebServer.port}/x509-prefixed"
            val pr1 =
                service.parseAuthorizationUrl(
                    "openid4vp://authorize?client_id=${URLEncoder.encode(prefixedClientId, "UTF-8")}&request_uri=$reqUri1",
                )
            assertEquals(prefixedClientId, pr1.authorizationRequest.clientId)
            assertEquals(ClientIdScheme.X509_SAN_DNS, pr1.authorizationRequest.clientIdScheme)

            // Case 2: Explicit client_id_scheme=x509_san_dns with leaf-only x5c chain
            val jwt2 =
                signX509RequestObject(
                    signingKey = leafEcKey,
                    certChain = listOf(leafCert),
                    clientId = "verifier.example.com",
                    clientIdScheme = "x509_san_dns",
                )
            mockWebServer.enqueue(MockResponse().setResponseCode(200).setBody(jwt2))
            val reqUri2 = "http://127.0.0.1:${mockWebServer.port}/x509-explicit"
            val pr2 =
                service.parseAuthorizationUrl(
                    "openid4vp://authorize?client_id=verifier.example.com&client_id_scheme=x509_san_dns&request_uri=$reqUri2",
                )
            assertEquals("verifier.example.com", pr2.authorizationRequest.clientId)
            assertEquals(ClientIdScheme.X509_SAN_DNS, pr2.authorizationRequest.clientIdScheme)
        }

    @Test
    fun `x509_san_dns supports single-label RFC 6125 wildcard matching and rejects multi-label or apex`(): Unit =
        runBlocking {
            val caKp = generateEcP256KeyPair()
            val caCert = TestX509Builder.buildCaCert("Wildcard Root CA", caKp)
            val leafKp = generateEcP256KeyPair()
            val leafCert =
                TestX509Builder.buildLeafCert(
                    subjectCn = "*.example.com",
                    subjectPublicKey = leafKp.public,
                    issuerCn = "Wildcard Root CA",
                    issuerPrivateKey = caKp.private,
                    dnsSans = listOf("*.example.com"),
                )
            val leafEcKey = ECKey.Builder(Curve.P_256, leafKp.public as ECPublicKey).privateKey(leafKp.private as ECPrivateKey).build()
            val service =
                Oidc4VpService(
                    kms = kms,
                    httpClient = OkHttpClient(),
                    trustedRootCertificates = listOf(caCert),
                )

            // Single-label subdomain succeeds
            val okJwt = signX509RequestObject(leafEcKey, listOf(leafCert), "x509_san_dns:verifier.example.com", null)
            mockWebServer.enqueue(MockResponse().setResponseCode(200).setBody(okJwt))
            val pr = service.parseAuthorizationUrl("openid4vp://authorize?request_uri=http://127.0.0.1:${mockWebServer.port}/wc-ok")
            assertEquals("x509_san_dns:verifier.example.com", pr.authorizationRequest.clientId)

            // Multi-label subdomain fails closed
            val multiLabelJwt = signX509RequestObject(leafEcKey, listOf(leafCert), "x509_san_dns:a.b.example.com", null)
            mockWebServer.enqueue(MockResponse().setResponseCode(200).setBody(multiLabelJwt))
            val exMulti =
                assertFailsWith<Oidc4VpException.AuthorizationRequestFetchFailed> {
                    service.parseAuthorizationUrl("openid4vp://authorize?request_uri=http://127.0.0.1:${mockWebServer.port}/wc-multi")
                }
            assertTrue(exMulti.reason.contains("SAN", ignoreCase = true))

            // Apex domain fails closed
            val apexJwt = signX509RequestObject(leafEcKey, listOf(leafCert), "x509_san_dns:example.com", null)
            mockWebServer.enqueue(MockResponse().setResponseCode(200).setBody(apexJwt))
            assertFailsWith<Oidc4VpException.AuthorizationRequestFetchFailed> {
                service.parseAuthorizationUrl("openid4vp://authorize?request_uri=http://127.0.0.1:${mockWebServer.port}/wc-apex")
            }
        }

    @Test
    fun `x509_san_dns fails closed on mismatched SAN, untrusted CA, empty trust anchors, and expired cert`(): Unit =
        runBlocking {
            val trustedCaKp = generateEcP256KeyPair()
            val trustedCaCert = TestX509Builder.buildCaCert("Trusted Root CA", trustedCaKp)
            val untrustedCaKp = generateEcP256KeyPair()
            val untrustedCaCert = TestX509Builder.buildCaCert("Untrusted Root CA", untrustedCaKp)

            val leafKp = generateEcP256KeyPair()
            val leafCert =
                TestX509Builder.buildLeafCert(
                    subjectCn = "legit.example.com",
                    subjectPublicKey = leafKp.public,
                    issuerCn = "Trusted Root CA",
                    issuerPrivateKey = trustedCaKp.private,
                    dnsSans = listOf("legit.example.com"),
                )
            val leafEcKey = ECKey.Builder(Curve.P_256, leafKp.public as ECPublicKey).privateKey(leafKp.private as ECPrivateKey).build()

            val serviceWithTrust =
                Oidc4VpService(
                    kms = kms,
                    httpClient = OkHttpClient(),
                    trustedRootCertificates = listOf(trustedCaCert),
                )

            // 1. Mismatched SAN
            val mismatchJwt = signX509RequestObject(leafEcKey, listOf(leafCert), "x509_san_dns:spoofed.example.com", null)
            mockWebServer.enqueue(MockResponse().setResponseCode(200).setBody(mismatchJwt))
            val exSan =
                assertFailsWith<Oidc4VpException.AuthorizationRequestFetchFailed> {
                    serviceWithTrust.parseAuthorizationUrl(
                        "openid4vp://authorize?request_uri=http://127.0.0.1:${mockWebServer.port}/san-bad",
                    )
                }
            assertTrue(exSan.reason.contains("SAN", ignoreCase = true))

            // 2. Untrusted CA
            val untrustedLeafCert =
                TestX509Builder.buildLeafCert(
                    subjectCn = "verifier.example.com",
                    subjectPublicKey = leafKp.public,
                    issuerCn = "Untrusted Root CA",
                    issuerPrivateKey = untrustedCaKp.private,
                    dnsSans = listOf("verifier.example.com"),
                )
            val untrustedJwt =
                signX509RequestObject(
                    leafEcKey,
                    listOf(untrustedLeafCert, untrustedCaCert),
                    "x509_san_dns:verifier.example.com",
                    null,
                )
            mockWebServer.enqueue(MockResponse().setResponseCode(200).setBody(untrustedJwt))
            val exUntrusted =
                assertFailsWith<Oidc4VpException.AuthorizationRequestFetchFailed> {
                    serviceWithTrust.parseAuthorizationUrl(
                        "openid4vp://authorize?request_uri=http://127.0.0.1:${mockWebServer.port}/ca-bad",
                    )
                }
            assertTrue(exUntrusted.reason.contains("PKIX", ignoreCase = true))

            // 3. Empty trust anchors fails closed
            val serviceNoTrust = Oidc4VpService(kms = kms, httpClient = OkHttpClient())
            val validJwt = signX509RequestObject(leafEcKey, listOf(leafCert), "x509_san_dns:legit.example.com", null)
            mockWebServer.enqueue(MockResponse().setResponseCode(200).setBody(validJwt))
            val exEmpty =
                assertFailsWith<Oidc4VpException.AuthorizationRequestFetchFailed> {
                    serviceNoTrust.parseAuthorizationUrl(
                        "openid4vp://authorize?request_uri=http://127.0.0.1:${mockWebServer.port}/no-anchors",
                    )
                }
            assertTrue(exEmpty.reason.contains("trust anchors", ignoreCase = true))

            // 4. Expired leaf certificate fails closed
            val expiredLeafCert =
                TestX509Builder.buildLeafCert(
                    subjectCn = "legit.example.com",
                    subjectPublicKey = leafKp.public,
                    issuerCn = "Trusted Root CA",
                    issuerPrivateKey = trustedCaKp.private,
                    dnsSans = listOf("legit.example.com"),
                    notBefore = Instant.now().minusSeconds(7200),
                    notAfter = Instant.now().minusSeconds(3600),
                )
            val expiredJwt = signX509RequestObject(leafEcKey, listOf(expiredLeafCert), "x509_san_dns:legit.example.com", null)
            mockWebServer.enqueue(MockResponse().setResponseCode(200).setBody(expiredJwt))
            assertFailsWith<Oidc4VpException.AuthorizationRequestFetchFailed> {
                serviceWithTrust.parseAuthorizationUrl("openid4vp://authorize?request_uri=http://127.0.0.1:${mockWebServer.port}/expired")
            }
        }

    @Test
    fun `x509_san_uri validates URI SAN and rejects mismatch`(): Unit =
        runBlocking {
            val caKp = generateEcP256KeyPair()
            val caCert = TestX509Builder.buildCaCert("URI Root CA", caKp)
            val leafKp = generateEcP256KeyPair()
            val leafCert =
                TestX509Builder.buildLeafCert(
                    subjectCn = "verifier.example.com",
                    subjectPublicKey = leafKp.public,
                    issuerCn = "URI Root CA",
                    issuerPrivateKey = caKp.private,
                    uriSans = listOf("https://verifier.example.com/app"),
                )
            val leafEcKey = ECKey.Builder(Curve.P_256, leafKp.public as ECPublicKey).privateKey(leafKp.private as ECPrivateKey).build()
            val service =
                Oidc4VpService(
                    kms = kms,
                    httpClient = OkHttpClient(),
                    trustedRootCertificates = listOf(caCert),
                )

            val okJwt = signX509RequestObject(leafEcKey, listOf(leafCert), "x509_san_uri:https://verifier.example.com/app", null)
            mockWebServer.enqueue(MockResponse().setResponseCode(200).setBody(okJwt))
            val pr = service.parseAuthorizationUrl("openid4vp://authorize?request_uri=http://127.0.0.1:${mockWebServer.port}/uri-ok")
            assertEquals(ClientIdScheme.X509_SAN_URI, pr.authorizationRequest.clientIdScheme)

            val badJwt = signX509RequestObject(leafEcKey, listOf(leafCert), "x509_san_uri:https://other.example.com/app", null)
            mockWebServer.enqueue(MockResponse().setResponseCode(200).setBody(badJwt))
            assertFailsWith<Oidc4VpException.AuthorizationRequestFetchFailed> {
                service.parseAuthorizationUrl("openid4vp://authorize?request_uri=http://127.0.0.1:${mockWebServer.port}/uri-bad")
            }
        }

    // =========================================================================
    // 2. verifier_attestation Tests
    // =========================================================================

    @Test
    fun `verifier_attestation with trusted attester and valid cnf jwk succeeds`(): Unit =
        runBlocking {
            val attesterKey = ECKeyGenerator(Curve.P_256).keyID("attester-1").generate()
            val verifierKey = ECKeyGenerator(Curve.P_256).keyID("verifier-1").generate()
            val attesterIss = "https://attester.example.org"
            val verifierId = "https://verifier.example.com"

            val service =
                Oidc4VpService(
                    kms = kms,
                    httpClient = OkHttpClient(),
                    haipMode = true,
                    trustedAttesterKeys = mapOf(attesterIss to attesterKey.toPublicJWK().toJSONObject()),
                )

            val attestationJwt =
                buildAttestationJwt(
                    attesterKey = attesterKey,
                    iss = attesterIss,
                    sub = verifierId,
                    cnfJwk = verifierKey.toPublicJWK().toJSONObject(),
                    expSeconds = (System.currentTimeMillis() / 1000L) + 600L,
                )

            val outerJwt =
                buildVerifierAttestationRequestObject(
                    verifierKey = verifierKey,
                    attestationJwt = attestationJwt,
                    clientId = "verifier_attestation:$verifierId",
                    clientIdScheme = null,
                )

            mockWebServer.enqueue(MockResponse().setResponseCode(200).setBody(outerJwt))
            val reqUri = "http://127.0.0.1:${mockWebServer.port}/va-ok"
            val pr =
                service.parseAuthorizationUrl(
                    "openid4vp://authorize?client_id=${URLEncoder.encode("verifier_attestation:$verifierId", "UTF-8")}&request_uri=$reqUri",
                )
            assertEquals("verifier_attestation:$verifierId", pr.authorizationRequest.clientId)
            assertEquals(ClientIdScheme.VERIFIER_ATTESTATION, pr.authorizationRequest.clientIdScheme)
        }

    @Test
    fun `verifier_attestation fails closed on unknown attester, sub mismatch, expired attestation, and wrong outer key`(): Unit =
        runBlocking {
            val trustedAttesterKey = ECKeyGenerator(Curve.P_256).keyID("attester-1").generate()
            val unknownAttesterKey = ECKeyGenerator(Curve.P_256).keyID("rogue-1").generate()
            val verifierKey = ECKeyGenerator(Curve.P_256).keyID("verifier-1").generate()
            val otherVerifierKey = ECKeyGenerator(Curve.P_256).keyID("verifier-1").generate()
            val attesterIss = "https://attester.example.org"
            val verifierId = "https://verifier.example.com"

            val service =
                Oidc4VpService(
                    kms = kms,
                    httpClient = OkHttpClient(),
                    trustedAttesterKeys = mapOf(attesterIss to trustedAttesterKey.toPublicJWK().toJSONObject()),
                )

            // 1. Unknown attester iss
            val unknownAtt =
                buildAttestationJwt(
                    attesterKey = unknownAttesterKey,
                    iss = "https://rogue.example.org",
                    sub = verifierId,
                    cnfJwk = verifierKey.toPublicJWK().toJSONObject(),
                    expSeconds = (System.currentTimeMillis() / 1000L) + 600L,
                )
            mockWebServer.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    buildVerifierAttestationRequestObject(verifierKey, unknownAtt, "verifier_attestation:$verifierId", null),
                ),
            )
            val exUnknown =
                assertFailsWith<Oidc4VpException.AuthorizationRequestFetchFailed> {
                    service.parseAuthorizationUrl("openid4vp://authorize?request_uri=http://127.0.0.1:${mockWebServer.port}/va-unknown")
                }
            assertTrue(exUnknown.reason.contains("untrusted", ignoreCase = true) || exUnknown.reason.contains("trustedAttesterKeys"))

            // 2. sub mismatch
            val mismatchAtt =
                buildAttestationJwt(
                    attesterKey = trustedAttesterKey,
                    iss = attesterIss,
                    sub = "https://different-verifier.example.com",
                    cnfJwk = verifierKey.toPublicJWK().toJSONObject(),
                    expSeconds = (System.currentTimeMillis() / 1000L) + 600L,
                )
            mockWebServer.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    buildVerifierAttestationRequestObject(verifierKey, mismatchAtt, "verifier_attestation:$verifierId", null),
                ),
            )
            val exSub =
                assertFailsWith<Oidc4VpException.AuthorizationRequestFetchFailed> {
                    service.parseAuthorizationUrl("openid4vp://authorize?request_uri=http://127.0.0.1:${mockWebServer.port}/va-sub")
                }
            assertTrue(exSub.reason.contains("sub", ignoreCase = true))

            // 3. Expired attestation
            val expiredAtt =
                buildAttestationJwt(
                    attesterKey = trustedAttesterKey,
                    iss = attesterIss,
                    sub = verifierId,
                    cnfJwk = verifierKey.toPublicJWK().toJSONObject(),
                    expSeconds = (System.currentTimeMillis() / 1000L) - 300L,
                )
            mockWebServer.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    buildVerifierAttestationRequestObject(verifierKey, expiredAtt, "verifier_attestation:$verifierId", null),
                ),
            )
            val exExp =
                assertFailsWith<Oidc4VpException.AuthorizationRequestFetchFailed> {
                    service.parseAuthorizationUrl("openid4vp://authorize?request_uri=http://127.0.0.1:${mockWebServer.port}/va-exp")
                }
            assertTrue(exExp.reason.contains("expired", ignoreCase = true))

            // 4. Outer JWS signed with key that does not match cnf.jwk
            val validAtt =
                buildAttestationJwt(
                    attesterKey = trustedAttesterKey,
                    iss = attesterIss,
                    sub = verifierId,
                    cnfJwk = verifierKey.toPublicJWK().toJSONObject(),
                    expSeconds = (System.currentTimeMillis() / 1000L) + 600L,
                )
            mockWebServer.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    buildVerifierAttestationRequestObject(otherVerifierKey, validAtt, "verifier_attestation:$verifierId", null),
                ),
            )
            assertFailsWith<Oidc4VpException.AuthorizationRequestFetchFailed> {
                service.parseAuthorizationUrl("openid4vp://authorize?request_uri=http://127.0.0.1:${mockWebServer.port}/va-bad-outer")
            }
        }

    // =========================================================================
    // 3. JARM direct_post.jwt JWE Round-Trip Tests
    // =========================================================================

    @Test
    fun `direct_post_jwt encrypts response with verifier RSA-OAEP-256 JWK and decrypts cleanly`(): Unit =
        runBlocking {
            val rsaEncKey = RSAKeyGenerator(2048).keyUse(KeyUse.ENCRYPTION).keyID("verifier-rsa-enc").generate()
            val service = Oidc4VpService(kms = kms, httpClient = OkHttpClient())
            val requestUri = "http://127.0.0.1:${mockWebServer.port}/req-jarm-rsa"
            val responseUri = "http://127.0.0.1:${mockWebServer.port}/resp-jarm-rsa"

            val jwksJson = Json.parseToJsonElement("""{"keys":[${rsaEncKey.toPublicJWK().toJSONString()}]}""").jsonObject
            val authReqJson =
                buildJsonObject {
                    put("client_id", "https://verifier.example.com")
                    put("response_uri", responseUri)
                    put("response_mode", "direct_post.jwt")
                    put("nonce", "nonce-rsa-jarm")
                    put("state", "state-rsa-jarm")
                    put(
                        "client_metadata",
                        buildJsonObject {
                            put("jwks", jwksJson)
                            put("authorization_encrypted_response_alg", "RSA-OAEP-256")
                            put("authorization_encrypted_response_enc", "A256GCM")
                        },
                    )
                }

            mockWebServer.enqueue(MockResponse().setResponseCode(200).setBody(authReqJson.toString()))
            mockWebServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"ok"}"""))

            val permissionRequest =
                service.parseAuthorizationUrl("openid4vp://authorize?request_uri=$requestUri")
            val permissionResponse =
                service.createPermissionResponse(
                    permissionRequest = permissionRequest,
                    selectedCredentials =
                        listOf(
                            PresentableCredential(
                                credentialId = "cred-1",
                                credential = createTestCredential(),
                                credentialType = "PersonCredential",
                            ),
                        ),
                    holderDid = holderDid,
                    keyId = holderKeyId,
                )

            service.submitPermissionResponse(permissionResponse)

            mockWebServer.takeRequest() // GET request_uri
            val postReq = mockWebServer.takeRequest()
            assertEquals("POST", postReq.method)
            assertTrue(postReq.getHeader("Content-Type")?.startsWith("application/x-www-form-urlencoded") == true)
            val formParams = parseFormBody(postReq.body.readUtf8())
            assertEquals(setOf("response"), formParams.keys, "direct_post.jwt must only submit 'response' form field")

            val compactJwe = formParams["response"]!!
            val jweObject = JWEObject.parse(compactJwe)
            assertEquals("RSA-OAEP-256", jweObject.header.algorithm.name)
            assertEquals("A256GCM", jweObject.header.encryptionMethod.name)
            assertEquals("verifier-rsa-enc", jweObject.header.keyID)

            jweObject.decrypt(RSADecrypter(rsaEncKey))
            val decrypted = Json.parseToJsonElement(jweObject.payload.toString()).jsonObject
            assertEquals(permissionResponse.vpToken, decrypted["vp_token"]?.jsonPrimitive?.content)
            assertEquals("state-rsa-jarm", decrypted["state"]?.jsonPrimitive?.content)
            assertEquals(holderDid, decrypted["iss"]?.jsonPrimitive?.content)
            assertEquals("https://verifier.example.com", decrypted["aud"]?.jsonPrimitive?.content)
            assertNotNull(decrypted["exp"]?.jsonPrimitive?.long)
        }

    @Test
    fun `direct_post_jwt encrypts response with verifier ECDH-ES JWK and decrypts cleanly`(): Unit =
        runBlocking {
            val ecEncKey = ECKeyGenerator(Curve.P_256).keyUse(KeyUse.ENCRYPTION).keyID("verifier-ec-enc").generate()
            val service = Oidc4VpService(kms = kms, httpClient = OkHttpClient())
            val requestUri = "http://127.0.0.1:${mockWebServer.port}/req-jarm-ecdh"
            val responseUri = "http://127.0.0.1:${mockWebServer.port}/resp-jarm-ecdh"

            val jwksJson = Json.parseToJsonElement("""{"keys":[${ecEncKey.toPublicJWK().toJSONString()}]}""").jsonObject
            val authReqJson =
                buildJsonObject {
                    put("client_id", "https://verifier.example.com")
                    put("response_uri", responseUri)
                    put("response_mode", "direct_post.jwt")
                    put("nonce", "nonce-ecdh-jarm")
                    put("state", "state-ecdh-jarm")
                    put(
                        "client_metadata",
                        buildJsonObject {
                            put("jwks", jwksJson)
                            put("authorization_encrypted_response_alg", "ECDH-ES")
                        },
                    )
                }

            mockWebServer.enqueue(MockResponse().setResponseCode(200).setBody(authReqJson.toString()))
            mockWebServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"ok"}"""))

            val permissionRequest =
                service.parseAuthorizationUrl("openid4vp://authorize?request_uri=$requestUri")
            val permissionResponse =
                service.createPermissionResponse(
                    permissionRequest = permissionRequest,
                    selectedCredentials =
                        listOf(
                            PresentableCredential(
                                credentialId = "cred-2",
                                credential = createTestCredential(),
                                credentialType = "PersonCredential",
                            ),
                        ),
                    holderDid = holderDid,
                    keyId = holderKeyId,
                )

            service.submitPermissionResponse(permissionResponse)

            mockWebServer.takeRequest()
            val postReq = mockWebServer.takeRequest()
            val formParams = parseFormBody(postReq.body.readUtf8())
            val jweObject = JWEObject.parse(formParams["response"]!!)
            assertEquals("ECDH-ES", jweObject.header.algorithm.name)
            assertEquals("A256GCM", jweObject.header.encryptionMethod.name)

            jweObject.decrypt(ECDHDecrypter(ecEncKey))
            val decrypted = Json.parseToJsonElement(jweObject.payload.toString()).jsonObject
            assertEquals(permissionResponse.vpToken, decrypted["vp_token"]?.jsonPrimitive?.content)
            assertEquals("state-ecdh-jarm", decrypted["state"]?.jsonPrimitive?.content)
        }

    @Test
    fun `direct_post_jwt fails closed when client_metadata jwks has only sig key`(): Unit =
        runBlocking {
            val sigOnlyKey = ECKeyGenerator(Curve.P_256).keyUse(KeyUse.SIGNATURE).keyID("sig-only").generate()
            val service = Oidc4VpService(kms = kms, httpClient = OkHttpClient())
            val requestUri = "http://127.0.0.1:${mockWebServer.port}/req-jarm-sig-only"
            val responseUri = "http://127.0.0.1:${mockWebServer.port}/resp-jarm-sig-only"

            val jwksJson = Json.parseToJsonElement("""{"keys":[${sigOnlyKey.toPublicJWK().toJSONString()}]}""").jsonObject
            val authReqJson =
                buildJsonObject {
                    put("client_id", "https://verifier.example.com")
                    put("response_uri", responseUri)
                    put("response_mode", "direct_post.jwt")
                    put("nonce", "nonce-sig-only")
                    put("client_metadata", buildJsonObject { put("jwks", jwksJson) })
                }

            mockWebServer.enqueue(MockResponse().setResponseCode(200).setBody(authReqJson.toString()))
            val pr = service.parseAuthorizationUrl("openid4vp://authorize?request_uri=$requestUri")
            val resp =
                service.createPermissionResponse(
                    permissionRequest = pr,
                    selectedCredentials =
                        listOf(PresentableCredential("c1", createTestCredential(), "PersonCredential")),
                    holderDid = holderDid,
                    keyId = holderKeyId,
                )

            val ex =
                assertFailsWith<Oidc4VpException.PresentationSubmissionFailed> {
                    service.submitPermissionResponse(resp)
                }
            assertTrue(ex.reason.contains("direct_post.jwt", ignoreCase = true))
            assertEquals(1, mockWebServer.requestCount)
        }

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun generateEcP256KeyPair(): KeyPair =
        KeyPairGenerator
            .getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()

    private fun signX509RequestObject(
        signingKey: ECKey,
        certChain: List<X509Certificate>,
        clientId: String,
        clientIdScheme: String?,
    ): String {
        val header =
            JWSHeader
                .Builder(JWSAlgorithm.ES256)
                .type(JOSEObjectType("oauth-authz-req+jwt"))
                .x509CertChain(certChain.map { NimbusBase64.encode(it.encoded) })
                .build()
        val claimsBuilder =
            JWTClaimsSet
                .Builder()
                .issuer(clientId)
                .claim("client_id", clientId)
                .claim("response_uri", "https://verifier.example.com/response")
                .claim("response_mode", "direct_post")
                .claim("nonce", "nonce-${UUID.randomUUID()}")
                .claim("presentation_definition", mapOf("id" to "pd-1", "input_descriptors" to emptyList<Any>()))
        if (clientIdScheme != null) {
            claimsBuilder.claim("client_id_scheme", clientIdScheme)
        }
        return SignedJWT(header, claimsBuilder.build())
            .apply { sign(ECDSASigner(signingKey)) }
            .serialize()
    }

    private fun buildAttestationJwt(
        attesterKey: ECKey,
        iss: String,
        sub: String,
        cnfJwk: Map<String, Any>,
        expSeconds: Long,
    ): String {
        val header =
            JWSHeader
                .Builder(JWSAlgorithm.ES256)
                .type(JOSEObjectType("verifier-attestation+jwt"))
                .keyID(attesterKey.keyID)
                .build()
        val claims =
            JWTClaimsSet
                .Builder()
                .issuer(iss)
                .subject(sub)
                .expirationTime(Date(expSeconds * 1000L))
                .claim("cnf", mapOf("jwk" to cnfJwk))
                .build()
        return SignedJWT(header, claims)
            .apply { sign(ECDSASigner(attesterKey)) }
            .serialize()
    }

    private fun buildVerifierAttestationRequestObject(
        verifierKey: ECKey,
        attestationJwt: String,
        clientId: String,
        clientIdScheme: String?,
    ): String {
        val header =
            JWSHeader
                .Builder(JWSAlgorithm.ES256)
                .type(JOSEObjectType("oauth-authz-req+jwt"))
                .keyID(verifierKey.keyID)
                .customParam("jwt", attestationJwt)
                .build()
        val claimsBuilder =
            JWTClaimsSet
                .Builder()
                .claim("client_id", clientId)
                .claim("response_uri", "https://verifier.example.com/response")
                .claim("response_mode", "direct_post")
                .claim("nonce", "nonce-${UUID.randomUUID()}")
                .claim("presentation_definition", mapOf("id" to "pd-va", "input_descriptors" to emptyList<Any>()))
        if (clientIdScheme != null) {
            claimsBuilder.claim("client_id_scheme", clientIdScheme)
        }
        return SignedJWT(header, claimsBuilder.build())
            .apply { sign(ECDSASigner(verifierKey)) }
            .serialize()
    }

    private fun parseFormBody(body: String): Map<String, String> =
        body.split("&").filter { it.isNotBlank() }.associate { param ->
            val parts = param.split("=", limit = 2)
            URLDecoder.decode(parts[0], "UTF-8") to
                (if (parts.size > 1) URLDecoder.decode(parts[1], "UTF-8") else "")
        }

    private fun createTestCredential(): VerifiableCredential =
        VerifiableCredential(
            id = CredentialId("https://example.com/credential/jarm-1"),
            type = listOf(CredentialType.VerifiableCredential, CredentialType.Person),
            issuer = Issuer.fromDid(Did("did:key:issuer")),
            issuanceDate = Clock.System.now(),
            credentialSubject =
                CredentialSubject.fromDid(
                    did = Did(holderDid),
                    claims = mapOf("name" to JsonPrimitive("Alice")),
                ),
        )

    /**
     * Minimal RFC 5280 DER X.509v3 certificate builder for unit tests (ECDSA SHA-256, pure JCA).
     */
    private object TestX509Builder {
        private val OID_ECDSA_SHA256 = derOid(byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02))
        private val OID_COMMON_NAME = derOid(byteArrayOf(0x55, 0x04, 0x03))
        private val OID_KEY_USAGE = derOid(byteArrayOf(0x55, 0x1D, 0x0F))
        private val OID_SAN = derOid(byteArrayOf(0x55, 0x1D, 0x11))
        private val OID_BASIC_CONSTRAINTS = derOid(byteArrayOf(0x55, 0x1D, 0x13))

        fun buildCaCert(
            cn: String,
            keyPair: KeyPair,
            notBefore: Instant = Instant.now().minusSeconds(60),
            notAfter: Instant = Instant.now().plusSeconds(86400),
        ): X509Certificate {
            val basicConstraints = derExtension(OID_BASIC_CONSTRAINTS, critical = true, derSequence(derBoolean(true)))
            // KeyUsage: keyCertSign (bit 5) + cRLSign (bit 6) => 0x06, 1 unused bit
            val keyUsage = derExtension(OID_KEY_USAGE, critical = true, derBitString(byteArrayOf(0x06), unusedBits = 1))
            return signCertificate(
                subjectCn = cn,
                subjectPublicKey = keyPair.public,
                issuerCn = cn,
                issuerPrivateKey = keyPair.private,
                notBefore = notBefore,
                notAfter = notAfter,
                extensions = listOf(basicConstraints, keyUsage),
            )
        }

        fun buildLeafCert(
            subjectCn: String,
            subjectPublicKey: PublicKey,
            issuerCn: String,
            issuerPrivateKey: PrivateKey,
            dnsSans: List<String> = emptyList(),
            uriSans: List<String> = emptyList(),
            notBefore: Instant = Instant.now().minusSeconds(60),
            notAfter: Instant = Instant.now().plusSeconds(86400),
        ): X509Certificate {
            val extensions = mutableListOf<ByteArray>()
            extensions += derExtension(OID_BASIC_CONSTRAINTS, critical = true, derSequence())
            // KeyUsage: digitalSignature (bit 0) => 0x80, 7 unused bits
            extensions += derExtension(OID_KEY_USAGE, critical = true, derBitString(byteArrayOf(0x80.toByte()), unusedBits = 7))
            val sanEntries =
                dnsSans.map { derTag(0x82, it.toByteArray(Charsets.US_ASCII)) } +
                    uriSans.map { derTag(0x86, it.toByteArray(Charsets.US_ASCII)) }
            if (sanEntries.isNotEmpty()) {
                extensions += derExtension(OID_SAN, critical = false, derSequence(*sanEntries.toTypedArray()))
            }
            return signCertificate(
                subjectCn = subjectCn,
                subjectPublicKey = subjectPublicKey,
                issuerCn = issuerCn,
                issuerPrivateKey = issuerPrivateKey,
                notBefore = notBefore,
                notAfter = notAfter,
                extensions = extensions,
            )
        }

        private fun signCertificate(
            subjectCn: String,
            subjectPublicKey: PublicKey,
            issuerCn: String,
            issuerPrivateKey: PrivateKey,
            notBefore: Instant,
            notAfter: Instant,
            extensions: List<ByteArray>,
        ): X509Certificate {
            val sigAlgId = derSequence(OID_ECDSA_SHA256)
            val serial = BigInteger(63, java.security.SecureRandom()).abs().add(BigInteger.ONE)
            val tbs =
                derSequence(
                    derTag(0xA0, derInteger(BigInteger.valueOf(2))), // v3
                    derInteger(serial),
                    sigAlgId,
                    derName(issuerCn),
                    derSequence(derTime(notBefore), derTime(notAfter)),
                    derName(subjectCn),
                    subjectPublicKey.encoded,
                    derTag(0xA3, derSequence(*extensions.toTypedArray())),
                )
            val sig =
                Signature
                    .getInstance("SHA256withECDSA")
                    .apply {
                        initSign(issuerPrivateKey)
                        update(tbs)
                    }.sign()
            val certDer = derSequence(tbs, sigAlgId, derBitString(sig, unusedBits = 0))
            return CertificateFactory
                .getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
        }

        private fun derName(cn: String): ByteArray {
            val rdn = derTag(0x31, derSequence(OID_COMMON_NAME, derTag(0x0C, cn.toByteArray(Charsets.UTF_8))))
            return derSequence(rdn)
        }

        private fun derTime(instant: Instant): ByteArray {
            val zdt = instant.atZone(ZoneOffset.UTC)
            return if (zdt.year in 1950..2049) {
                val formatted = DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'").format(zdt)
                derTag(0x17, formatted.toByteArray(Charsets.US_ASCII))
            } else {
                val formatted = DateTimeFormatter.ofPattern("yyyyMMddHHmmss'Z'").format(zdt)
                derTag(0x18, formatted.toByteArray(Charsets.US_ASCII))
            }
        }

        private fun derExtension(
            oid: ByteArray,
            critical: Boolean,
            value: ByteArray,
        ): ByteArray =
            if (critical) {
                derSequence(oid, derBoolean(true), derTag(0x04, value))
            } else {
                derSequence(oid, derTag(0x04, value))
            }

        private fun derOid(encodedBody: ByteArray): ByteArray = derTag(0x06, encodedBody)

        private fun derBoolean(v: Boolean): ByteArray = derTag(0x01, byteArrayOf(if (v) 0xFF.toByte() else 0x00))

        private fun derInteger(v: BigInteger): ByteArray = derTag(0x02, v.toByteArray())

        private fun derBitString(
            bytes: ByteArray,
            unusedBits: Int,
        ): ByteArray = derTag(0x03, byteArrayOf(unusedBits.toByte()) + bytes)

        private fun derSequence(vararg items: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            items.forEach { out.write(it) }
            return derTag(0x30, out.toByteArray())
        }

        private fun derTag(
            tag: Int,
            content: ByteArray,
        ): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(tag)
            val len = content.size
            when {
                len < 0x80 -> out.write(len)
                len < 0x100 -> {
                    out.write(0x81)
                    out.write(len)
                }
                else -> {
                    out.write(0x82)
                    out.write(len ushr 8)
                    out.write(len and 0xFF)
                }
            }
            out.write(content)
            return out.toByteArray()
        }
    }
}
