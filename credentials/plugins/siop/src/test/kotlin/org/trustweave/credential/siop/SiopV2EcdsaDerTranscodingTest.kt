package org.trustweave.credential.siop

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jwt.SignedJWT
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import org.trustweave.core.identifiers.KeyId
import org.trustweave.credential.identifiers.CredentialId
import org.trustweave.credential.model.CredentialType
import org.trustweave.credential.model.vc.CredentialSubject
import org.trustweave.credential.model.vc.Issuer
import org.trustweave.credential.model.vc.VerifiableCredential
import org.trustweave.credential.model.vc.VerifiablePresentation
import org.trustweave.did.identifiers.Did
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock

class SiopV2EcdsaDerTranscodingTest {
    @Test
    fun `buildAuthorizationResponse transcodes DER ECDSA signatures to IEEE P1363 for id_token and vp_token`() =
        runBlocking<Unit> {
            val kp =
                KeyPairGenerator
                    .getInstance("EC")
                    .apply { initialize(ECGenParameterSpec("secp256r1")) }
                    .generateKeyPair()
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
                        val sig = Signature.getInstance("SHA256withECDSA")
                        sig.initSign(kp.private)
                        sig.update(data)
                        val derBytes = sig.sign()
                        assertTrue(EcdsaSignatureCodec.isDer(derBytes))
                        return SignResult.Success(derBytes)
                    }

                    override suspend fun deleteKey(keyId: KeyId): DeleteKeyResult = DeleteKeyResult.NotFound
                }

            val service = SiopV2Service(kms = derKms, httpClient = OkHttpClient())
            val holderDid = "did:key:z6MkpTHR8VNsBxYAAWHut2Geadd9jSwuias8sitwHwZbwfAX"
            val session =
                service.createAuthorizationRequest(
                    clientId = "did:web:verifier.example.com",
                    responseUri = "https://verifier.example.com/callback",
                    responseType = "id_token vp_token",
                )
            val presentation =
                VerifiablePresentation(
                    type = listOf(CredentialType.fromString("VerifiablePresentation")),
                    holder = Did(holderDid),
                    verifiableCredential =
                        listOf(
                            VerifiableCredential(
                                id = CredentialId("urn:uuid:siop-ecdsa-1"),
                                type = listOf(CredentialType.VerifiableCredential),
                                issuer = Issuer.fromDid(Did("did:key:issuer")),
                                issuanceDate = Clock.System.now(),
                                credentialSubject =
                                    CredentialSubject.fromDid(
                                        Did(holderDid),
                                        mapOf("name" to JsonPrimitive("Alice")),
                                    ),
                            ),
                        ),
                )

            val response =
                service.buildAuthorizationResponse(
                    session = session,
                    holderDid = holderDid,
                    keyId = "ec-p256-key",
                    presentation = presentation,
                )

            val verifyKey = ECKey.Builder(Curve.P_256, ecPublicKey).build()
            val verifier = ECDSAVerifier(verifyKey)

            val idTokenJwt = SignedJWT.parse(assertNotNull(response.idToken))
            assertEquals(JWSAlgorithm.ES256, idTokenJwt.header.algorithm)
            assertEquals(64, idTokenJwt.signature.decode().size, "ES256 id_token signature must be 64-byte P1363")
            assertTrue(idTokenJwt.verify(verifier), "Transcoded P1363 id_token signature must verify")

            val vpTokenJwt = SignedJWT.parse(assertNotNull(response.vpToken))
            assertEquals(JWSAlgorithm.ES256, vpTokenJwt.header.algorithm)
            assertEquals(64, vpTokenJwt.signature.decode().size, "ES256 vp_token signature must be 64-byte P1363")
            assertTrue(vpTokenJwt.verify(verifier), "Transcoded P1363 vp_token signature must verify")
        }

    @Test
    fun `buildAuthorizationResponse fails closed on malformed ECDSA signature`() =
        runBlocking<Unit> {
            val badKms =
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
                    ): SignResult = SignResult.Success(byteArrayOf(0x01, 0x02, 0x03, 0x04))

                    override suspend fun deleteKey(keyId: KeyId): DeleteKeyResult = DeleteKeyResult.NotFound
                }

            val service = SiopV2Service(kms = badKms, httpClient = OkHttpClient())
            val session =
                service.createAuthorizationRequest(
                    clientId = "did:web:verifier.example.com",
                    responseUri = "https://verifier.example.com/callback",
                    responseType = "id_token",
                )

            val ex =
                assertFailsWith<SiopV2Exception> {
                    service.buildAuthorizationResponse(
                        session = session,
                        holderDid = "did:key:holder",
                        keyId = "bad-ec-key",
                    )
                }
            assertEquals("SIGN_FAILED", ex.code)
        }
}
