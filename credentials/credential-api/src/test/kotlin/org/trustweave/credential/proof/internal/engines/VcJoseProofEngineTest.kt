package org.trustweave.credential.proof.internal.engines

import com.nimbusds.jwt.SignedJWT
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.trustweave.core.identifiers.Iri
import org.trustweave.credential.format.ProofSuiteId
import org.trustweave.credential.internal.CredentialConstants
import org.trustweave.credential.model.CredentialType
import org.trustweave.credential.model.vc.CredentialProof
import org.trustweave.credential.model.vc.CredentialSubject
import org.trustweave.credential.model.vc.Issuer
import org.trustweave.credential.proof.proofOptions
import org.trustweave.credential.requests.IssuanceRequest
import org.trustweave.credential.requests.PresentationRequest
import org.trustweave.credential.requests.VerificationOptions
import org.trustweave.credential.results.VerificationResult
import org.trustweave.credential.spi.proof.ProofEngineConfig
import org.trustweave.did.identifiers.Did
import org.trustweave.did.identifiers.VerificationMethodId
import org.trustweave.did.model.DidDocument
import org.trustweave.did.model.VerificationMethod
import org.trustweave.did.resolver.DidResolutionResult
import org.trustweave.did.resolver.DidResolver
import org.trustweave.kms.Algorithm
import org.trustweave.kms.KeyManagementService
import org.trustweave.kms.results.GenerateKeyResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours

class VcJoseProofEngineTest {
    private class JoseRig {
        val kms: KeyManagementService = MultiAlgTestKms()
        val docs = mutableMapOf<String, DidDocument>()

        fun createDid(
            didStr: String,
            algorithm: Algorithm,
        ): Pair<DidDocument, VerificationMethodId> =
            runBlocking {
                val gen = kms.generateKey(algorithm) as GenerateKeyResult.Success
                val did = Did(didStr)
                val vmId = VerificationMethodId(did, gen.keyHandle.id)
                val vm =
                    VerificationMethod(
                        id = vmId,
                        type = "JsonWebKey",
                        controller = did,
                        publicKeyJwk = gen.keyHandle.publicKeyJwk,
                    )
                val doc =
                    DidDocument(
                        id = did,
                        verificationMethod = listOf(vm),
                        authentication = listOf(vmId),
                        assertionMethod = listOf(vmId),
                    )
                docs[didStr] = doc
                doc to vmId
            }

        val resolver =
            object : DidResolver {
                override suspend fun resolve(did: Did): DidResolutionResult =
                    docs[did.value]?.let { DidResolutionResult.Success(it) }
                        ?: DidResolutionResult.Failure.NotFound(did)
            }

        val engine =
            VcJoseProofEngine(
                config = ProofEngineConfig(properties = mapOf("kms" to kms), didResolver = resolver),
            )
    }

    @Test
    fun `issues and verifies application_vc+jwt across EdDSA and ES256`() =
        runBlocking {
            val rig = JoseRig()
            val cases =
                listOf(
                    Triple("did:example:jose-ed", Algorithm.Ed25519, "EdDSA"),
                    Triple("did:example:jose-es256", Algorithm.P256, "ES256"),
                )
            for ((didStr, alg, expectedJwsAlg) in cases) {
                val (issuerDoc, issuerKeyId) = rig.createDid(didStr, alg)
                val vc =
                    rig.engine.issue(
                        IssuanceRequest(
                            format = ProofSuiteId.VC_JWT,
                            issuer = Issuer.IriIssuer(Iri(issuerDoc.id.value)),
                            issuerKeyId = issuerKeyId,
                            credentialSubject =
                                CredentialSubject(
                                    id = Iri("did:example:holder"),
                                    claims =
                                        mapOf(
                                            "degree" to JsonPrimitive("BSc"),
                                        ),
                                ),
                            type = listOf(CredentialType.fromString("VerifiableCredential")),
                            validUntil = Clock.System.now() + 24.hours,
                        ),
                    )

                val proof = assertIs<CredentialProof.JwtProof>(vc.proof)
                assertEquals(CredentialConstants.MediaTypes.VC_JWT, proof.mediaType)
                val parsed = SignedJWT.parse(proof.jwt)
                assertEquals(VcJoseProofEngine.TYP_VC_JWT, parsed.header.type.toString())
                assertEquals(VcJoseProofEngine.CTY_VC, parsed.header.contentType)
                assertEquals(expectedJwsAlg, parsed.header.algorithm.name)

                val verified = rig.engine.verify(vc, VerificationOptions(checkRevocation = false))
                assertIs<VerificationResult.Valid>(verified, "Expected Valid for $expectedJwsAlg, got $verified")

                // Envelope validUntil tampering must be rejected
                val tampered = vc.copy(validUntil = Clock.System.now() + 999.hours)
                assertIs<VerificationResult.Invalid>(rig.engine.verify(tampered, VerificationOptions(checkRevocation = false)))
            }
        }

    @Test
    fun `creates vp+jwt presentation wrapping EnvelopedVerifiableCredential`() =
        runBlocking {
            val rig = JoseRig()
            val (issuerDoc, issuerKeyId) = rig.createDid("did:example:issuer-vp", Algorithm.Ed25519)
            val (holderDoc, holderKeyId) = rig.createDid("did:example:holder-vp", Algorithm.Ed25519)

            val vc =
                rig.engine.issue(
                    IssuanceRequest(
                        format = ProofSuiteId.VC_JWT,
                        issuer = Issuer.IriIssuer(Iri(issuerDoc.id.value)),
                        issuerKeyId = issuerKeyId,
                        credentialSubject =
                            CredentialSubject(
                                id = Iri(holderDoc.id.value),
                                claims = mapOf("name" to JsonPrimitive("Alice")),
                            ),
                        type = listOf(CredentialType.fromString("VerifiableCredential")),
                    ),
                )

            val vp =
                rig.engine.createPresentation(
                    credentials = listOf(vc),
                    request =
                        PresentationRequest(
                            proofOptions =
                                proofOptions {
                                    verificationMethod = holderKeyId.value
                                    challenge = "nonce-123"
                                    domain = "https://verifier.example"
                                },
                        ),
                )
            val vpProof = assertIs<CredentialProof.JwtProof>(vp.proof)
            assertEquals(CredentialConstants.MediaTypes.VP_JWT, vpProof.mediaType)
            assertEquals(1, vp.envelopedCredentials.size)
            assertTrue(
                vp.envelopedCredentials
                    .first()
                    .id
                    .startsWith("data:application/vc+jwt,"),
            )

            val parsedVp = SignedJWT.parse(vpProof.jwt)
            assertEquals(VcJoseProofEngine.TYP_VP_JWT, parsedVp.header.type.toString())
            assertEquals("nonce-123", parsedVp.jwtClaimsSet.getStringClaim("nonce"))
        }
}
