package org.trustweave.credential.oidc4vp

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.trustweave.core.identifiers.KeyId
import org.trustweave.core.util.encodeBase58
import org.trustweave.credential.identifiers.CredentialId
import org.trustweave.credential.model.CredentialType
import org.trustweave.credential.model.vc.CredentialProof
import org.trustweave.credential.model.vc.CredentialSubject
import org.trustweave.credential.model.vc.Issuer
import org.trustweave.credential.model.vc.VerifiableCredential
import org.trustweave.credential.oidc4vp.exception.Oidc4VpException
import org.trustweave.credential.oidc4vp.models.AuthorizationRequest
import org.trustweave.credential.oidc4vp.models.ClientIdScheme
import org.trustweave.credential.oidc4vp.models.PermissionRequest
import org.trustweave.credential.oidc4vp.models.PresentableCredential
import org.trustweave.did.identifiers.Did
import org.trustweave.did.model.DidDocument
import org.trustweave.did.model.VerificationMethod
import org.trustweave.did.resolver.DidResolutionResult
import org.trustweave.did.resolver.DidResolver
import org.trustweave.kms.Algorithm
import org.trustweave.kms.KeyHandle
import org.trustweave.kms.KeyManagementService
import org.trustweave.kms.results.DeleteKeyResult
import org.trustweave.kms.results.GenerateKeyResult
import org.trustweave.kms.results.GetPublicKeyResult
import org.trustweave.kms.results.SignResult
import org.trustweave.kms.util.EcdsaSignatureCodec
import org.trustweave.testkit.kms.InMemoryKeyManagementService
import java.net.URLEncoder
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Clock

class Oidc4Vp10AndEcdsaJwsTest {
    private lateinit var mockWebServer: MockWebServer
    private val clientDid = Did("did:web:verifier.example")
    private val vmId = clientDid + "key-1"

    @BeforeTest
    fun setUp() {
        mockWebServer = MockWebServer()
        mockWebServer.start()
    }

    @AfterTest
    fun tearDown() {
        mockWebServer.shutdown()
    }

    private fun resolverFor(doc: DidDocument) =
        DidResolver { did ->
            if (did == doc.id) DidResolutionResult.Success(doc) else DidResolutionResult.Failure.NotFound(did)
        }

    private fun didDoc(vm: VerificationMethod) =
        DidDocument(id = clientDid, verificationMethod = listOf(vm), authentication = listOf(vm.id))

    private fun toUnsigned32(v: java.math.BigInteger): ByteArray {
        val raw = v.toByteArray()
        val start = if (raw.size > 1 && raw[0] == 0.toByte()) 1 else 0
        val len = raw.size - start
        val out = ByteArray(32)
        System.arraycopy(raw, start, out, 32 - len, len)
        return out
    }

    @Test
    fun `decentralized_identifier prefixed DID signed JAR verifies cleanly under HAIP mode`() =
        runBlocking {
            val ecKey = ECKeyGenerator(Curve.P_256).keyID(vmId.value).generate()
            val doc =
                didDoc(
                    VerificationMethod(
                        id = vmId,
                        type = "JsonWebKey2020",
                        controller = clientDid,
                        publicKeyJwk = ecKey.toPublicJWK().toJSONObject(),
                    ),
                )
            val service =
                Oidc4VpService(
                    kms = InMemoryKeyManagementService(),
                    httpClient = OkHttpClient(),
                    haipMode = true,
                    didResolver = resolverFor(doc),
                )
            val prefixedClientId = "decentralized_identifier:${clientDid.value}"
            val claims =
                JWTClaimsSet
                    .Builder()
                    .issuer(prefixedClientId)
                    .claim("client_id", prefixedClientId)
                    .claim("response_uri", "https://verifier.example/response")
                    .claim("response_mode", "direct_post")
                    .claim("nonce", "haip-nonce-1")
                    .claim("presentation_definition", mapOf("id" to "pd-1", "input_descriptors" to emptyList<Any>()))
                    .build()
            val jwt =
                SignedJWT(
                    JWSHeader
                        .Builder(JWSAlgorithm.ES256)
                        .type(JOSEObjectType("oauth-authz-req+jwt"))
                        .keyID(vmId.value)
                        .build(),
                    claims,
                ).apply { sign(ECDSASigner(ecKey)) }
                    .serialize()

            mockWebServer.enqueue(MockResponse().setResponseCode(200).setBody(jwt))
            val reqUri = "http://127.0.0.1:${mockWebServer.port}/jar"
            val encodedClientId = URLEncoder.encode(prefixedClientId, "UTF-8")
            val pr = service.parseAuthorizationUrl("openid4vp://authorize?client_id=$encodedClientId&request_uri=$reqUri")

            assertEquals(prefixedClientId, pr.authorizationRequest.clientId)
            assertEquals(ClientIdScheme.DECENTRALIZED_IDENTIFIER, pr.authorizationRequest.clientIdScheme)
        }

    @Test
    fun `haipMode rejects signed JAR missing typ header and rejects urlClientId mismatch`() =
        runBlocking<Unit> {
            val ecKey = ECKeyGenerator(Curve.P_256).keyID(vmId.value).generate()
            val doc =
                didDoc(
                    VerificationMethod(
                        id = vmId,
                        type = "JsonWebKey2020",
                        controller = clientDid,
                        publicKeyJwk = ecKey.toPublicJWK().toJSONObject(),
                    ),
                )
            val haipService =
                Oidc4VpService(
                    kms = InMemoryKeyManagementService(),
                    httpClient = OkHttpClient(),
                    haipMode = true,
                    didResolver = resolverFor(doc),
                )

            // Missing typ under HAIP mode
            val missingTypJwt =
                SignedJWT(
                    JWSHeader.Builder(JWSAlgorithm.ES256).keyID(vmId.value).build(),
                    JWTClaimsSet
                        .Builder()
                        .claim("client_id", clientDid.value)
                        .claim("response_uri", "https://verifier.example/response")
                        .claim("response_mode", "direct_post")
                        .claim("nonce", "n1")
                        .build(),
                ).apply { sign(ECDSASigner(ecKey)) }
                    .serialize()
            mockWebServer.enqueue(MockResponse().setResponseCode(200).setBody(missingTypJwt))
            val reqUri1 = "http://127.0.0.1:${mockWebServer.port}/jar-no-typ"
            val ex1 =
                assertFailsWith<Oidc4VpException.AuthorizationRequestFetchFailed> {
                    haipService.parseAuthorizationUrl("openid4vp://authorize?client_id=${clientDid.value}&request_uri=$reqUri1")
                }
            assertTrue(ex1.reason.contains("typ", ignoreCase = true))

            // Mismatched urlClientId vs claimClientId
            val validTypJwt =
                SignedJWT(
                    JWSHeader
                        .Builder(JWSAlgorithm.ES256)
                        .type(JOSEObjectType("oauth-authz-req+jwt"))
                        .keyID(vmId.value)
                        .build(),
                    JWTClaimsSet
                        .Builder()
                        .claim("client_id", clientDid.value)
                        .claim("response_uri", "https://verifier.example/response")
                        .claim("response_mode", "direct_post")
                        .claim("nonce", "n1")
                        .build(),
                ).apply { sign(ECDSASigner(ecKey)) }
                    .serialize()
            mockWebServer.enqueue(MockResponse().setResponseCode(200).setBody(validTypJwt))
            val reqUri2 = "http://127.0.0.1:${mockWebServer.port}/jar-mismatch"
            val ex2 =
                assertFailsWith<Oidc4VpException.AuthorizationRequestFetchFailed> {
                    haipService.parseAuthorizationUrl("openid4vp://authorize?client_id=did:web:other.example&request_uri=$reqUri2")
                }
            assertTrue(ex2.reason.contains("does not match URL", ignoreCase = true))
        }

    @Test
    fun `DID request object verification supports ES384, ES512, RS256, and P-256 publicKeyMultibase`() =
        runBlocking {
            val es384Key = ECKeyGenerator(Curve.P_384).keyID(vmId.value).generate()
            val es512Key = ECKeyGenerator(Curve.P_521).keyID(vmId.value).generate()
            val rsaKey = RSAKeyGenerator(2048).keyID(vmId.value).generate()
            val p256Key = ECKeyGenerator(Curve.P_256).keyID(vmId.value).generate()

            // Build multicodec p256-pub (0x80 0x24) + 33-byte SEC1 compressed point
            val ecPub = p256Key.toECPublicKey()
            val xBytes = toUnsigned32(ecPub.w.affineX)
            val prefix: Byte = if (ecPub.w.affineY.testBit(0)) 0x03 else 0x02
            val multicodec = byteArrayOf(0x80.toByte(), 0x24.toByte(), prefix) + xBytes
            val multibase = "z" + multicodec.encodeBase58()

            val cases =
                listOf(
                    Pair(
                        VerificationMethod(vmId, "JsonWebKey2020", clientDid, publicKeyJwk = es384Key.toPublicJWK().toJSONObject()),
                        SignedJWT(
                            JWSHeader
                                .Builder(JWSAlgorithm.ES384)
                                .type(JOSEObjectType("oauth-authz-req+jwt"))
                                .keyID(vmId.value)
                                .build(),
                            JWTClaimsSet
                                .Builder()
                                .claim(
                                    "client_id",
                                    clientDid.value,
                                ).claim("response_uri", "https://v.example/cb")
                                .claim("nonce", "n384")
                                .build(),
                        ).apply { sign(ECDSASigner(es384Key)) }.serialize(),
                    ),
                    Pair(
                        VerificationMethod(vmId, "JsonWebKey2020", clientDid, publicKeyJwk = es512Key.toPublicJWK().toJSONObject()),
                        SignedJWT(
                            JWSHeader
                                .Builder(JWSAlgorithm.ES512)
                                .type(JOSEObjectType("oauth-authz-req+jwt"))
                                .keyID(vmId.value)
                                .build(),
                            JWTClaimsSet
                                .Builder()
                                .claim(
                                    "client_id",
                                    clientDid.value,
                                ).claim("response_uri", "https://v.example/cb")
                                .claim("nonce", "n512")
                                .build(),
                        ).apply { sign(ECDSASigner(es512Key)) }.serialize(),
                    ),
                    Pair(
                        VerificationMethod(vmId, "JsonWebKey2020", clientDid, publicKeyJwk = rsaKey.toPublicJWK().toJSONObject()),
                        SignedJWT(
                            JWSHeader
                                .Builder(JWSAlgorithm.RS256)
                                .type(JOSEObjectType("oauth-authz-req+jwt"))
                                .keyID(vmId.value)
                                .build(),
                            JWTClaimsSet
                                .Builder()
                                .claim(
                                    "client_id",
                                    clientDid.value,
                                ).claim("response_uri", "https://v.example/cb")
                                .claim("nonce", "nrsa")
                                .build(),
                        ).apply { sign(RSASSASigner(rsaKey)) }.serialize(),
                    ),
                    Pair(
                        VerificationMethod(vmId, "Multikey", clientDid, publicKeyMultibase = multibase),
                        SignedJWT(
                            JWSHeader
                                .Builder(JWSAlgorithm.ES256)
                                .type(JOSEObjectType("oauth-authz-req+jwt"))
                                .keyID(vmId.value)
                                .build(),
                            JWTClaimsSet
                                .Builder()
                                .claim(
                                    "client_id",
                                    clientDid.value,
                                ).claim("response_uri", "https://v.example/cb")
                                .claim("nonce", "np256mb")
                                .build(),
                        ).apply { sign(ECDSASigner(p256Key)) }.serialize(),
                    ),
                )

            for ((vm, jwt) in cases) {
                val svc =
                    Oidc4VpService(
                        kms = InMemoryKeyManagementService(),
                        httpClient = OkHttpClient(),
                        didResolver = resolverFor(didDoc(vm)),
                    )
                mockWebServer.enqueue(MockResponse().setResponseCode(200).setBody(jwt))
                val reqUri = "http://127.0.0.1:${mockWebServer.port}/jar-${UUID.randomUUID()}"
                val pr = svc.parseAuthorizationUrl("openid4vp://authorize?client_id=${clientDid.value}&request_uri=$reqUri")
                assertEquals(clientDid.value, pr.authorizationRequest.clientId)
            }
        }

    @Test
    fun `fetchVerifierMetadata enforces HTTPS or loopback HTTP and ClientIdScheme rejects unknown values`() =
        runBlocking<Unit> {
            val svc = Oidc4VpService(kms = InMemoryKeyManagementService(), httpClient = OkHttpClient())
            assertFailsWith<Oidc4VpException.MetadataFetchFailed> {
                svc.fetchVerifierMetadata("http://verifier.example.com")
            }

            assertEquals(ClientIdScheme.DECENTRALIZED_IDENTIFIER, ClientIdScheme.fromString("decentralized_identifier"))
            assertEquals(ClientIdScheme.OPENID_FEDERATION, ClientIdScheme.fromString("openid_federation"))
            assertEquals(ClientIdScheme.X509_HASH, ClientIdScheme.fromString("x509_hash"))
            assertEquals(ClientIdScheme.ORIGIN, ClientIdScheme.fromString("origin"))
            assertFailsWith<IllegalArgumentException> { ClientIdScheme.fromString("bogus_scheme") }
        }

    @Test
    fun `createPermissionResponse enforces HAIP formats and transcodes DER ECDSA signatures to P1363`() =
        runBlocking<Unit> {
            val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            val ecPublicKey = kp.public as ECPublicKey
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
                        // Return raw ASN.1 DER signature from JCA SHA256withECDSA
                        val sig = Signature.getInstance("SHA256withECDSA")
                        sig.initSign(kp.private)
                        sig.update(data)
                        val derBytes = sig.sign()
                        assertTrue(EcdsaSignatureCodec.isDer(derBytes))
                        return SignResult.Success(derBytes)
                    }

                    override suspend fun deleteKey(keyId: KeyId): DeleteKeyResult = DeleteKeyResult.NotFound
                }

            val haipService = Oidc4VpService(kms = derKms, httpClient = OkHttpClient(), haipMode = true)
            val pr =
                PermissionRequest(
                    requestId = "req-1",
                    authorizationRequest =
                        AuthorizationRequest(
                            responseUri = "https://verifier.example/cb",
                            clientId = "decentralized_identifier:did:web:verifier.example",
                            clientIdScheme = ClientIdScheme.DECENTRALIZED_IDENTIFIER,
                            nonce = "nonce-ecdsa",
                            responseMode = "direct_post",
                        ),
                )

            val ldpCred =
                VerifiableCredential(
                    id = CredentialId("urn:uuid:1"),
                    type = listOf(CredentialType.VerifiableCredential),
                    issuer = Issuer.fromDid(Did("did:key:issuer")),
                    issuanceDate = Clock.System.now(),
                    credentialSubject = CredentialSubject.fromDid(Did("did:key:holder"), mapOf("name" to JsonPrimitive("Alice"))),
                    proof =
                        CredentialProof.LinkedDataProof(
                            "Ed25519Signature2020",
                            Clock.System.now(),
                            "did:key:issuer#1",
                            "assertionMethod",
                            "z123",
                        ),
                )
            assertFailsWith<Oidc4VpException.HaipViolationException> {
                haipService.createPermissionResponse(
                    permissionRequest = pr,
                    selectedCredentials = listOf(PresentableCredential("c1", ldpCred, "VerifiableCredential")),
                    holderDid = "did:key:holder",
                    keyId = "ec-key-1",
                )
            }

            val sdJwtCred = ldpCred.copy(proof = CredentialProof.SdJwtVcProof(sdJwtVc = "eyJhbGciOiJFUzI1NiJ9.e30.sig~"))
            val resp =
                haipService.createPermissionResponse(
                    permissionRequest = pr,
                    selectedCredentials = listOf(PresentableCredential("c2", sdJwtCred, "VerifiableCredential")),
                    holderDid = "did:key:holder",
                    keyId = "ec-key-1",
                )

            val signedJwt = SignedJWT.parse(resp.vpToken)
            assertEquals(JWSAlgorithm.ES256, signedJwt.header.algorithm)
            assertEquals(64, signedJwt.signature.decode().size, "ES256 JWS signature must be 64-byte IEEE P1363")
            val verifyKey = ECKey.Builder(Curve.P_256, ecPublicKey).build()
            assertTrue(signedJwt.verify(ECDSAVerifier(verifyKey)), "Transcoded P1363 VP token signature must verify with Nimbus")
        }
}
