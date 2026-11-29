package org.trustweave.credential.proof.internal.engines

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.trustweave.core.identifiers.Iri
import org.trustweave.credential.CredentialServices
import org.trustweave.credential.format.ProofSuiteId
import org.trustweave.credential.internal.CredentialConstants
import org.trustweave.credential.internal.JsonLdContextLoader
import org.trustweave.credential.model.CredentialType
import org.trustweave.credential.model.vc.CredentialProof
import org.trustweave.credential.model.vc.CredentialSubject
import org.trustweave.credential.model.vc.Issuer
import org.trustweave.credential.proof.ProofPurpose
import org.trustweave.credential.proof.proofOptions
import org.trustweave.credential.requests.IssuanceRequest
import org.trustweave.credential.requests.PresentationRequest
import org.trustweave.credential.requests.VerificationOptions
import org.trustweave.credential.results.VerificationResult
import org.trustweave.credential.spi.proof.ProofEngineConfig
import org.trustweave.did.identifiers.Did
import org.trustweave.did.model.DidDocument
import org.trustweave.did.resolver.DidResolutionResult
import org.trustweave.did.resolver.DidResolver
import org.trustweave.kms.KeyManagementService
import org.trustweave.testkit.did.DidKeyMockMethod
import org.trustweave.testkit.kms.InMemoryKeyManagementService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock

class DataIntegrityProofEdDsaRdfc2022Test {
    companion object {
        private const val TEST_CONTEXT_URL = "https://trustweave.example/contexts/di-v2-claims/v1"

        init {
            JsonLdContextLoader.registerContext(
                TEST_CONTEXT_URL,
                """
                {
                  "@context": {
                    "name": "https://schema.org/name",
                    "role": "https://schema.org/roleName"
                  }
                }
                """.trimIndent(),
            )
        }
    }

    private class TestRig {
        val kms: KeyManagementService = InMemoryKeyManagementService()
        val didMethod = DidKeyMockMethod(kms)
        val issuerDocument: DidDocument = runBlocking { didMethod.createDid() }
        val holderDocument: DidDocument = runBlocking { didMethod.createDid() }
        val didResolver =
            object : DidResolver {
                override suspend fun resolve(did: Did): DidResolutionResult = didMethod.resolveDid(did)
            }
        val engine =
            VcLdProofEngine(
                config =
                    ProofEngineConfig(
                        properties = mapOf("kms" to kms),
                        didResolver = didResolver,
                    ),
            )
        val service =
            CredentialServices.createCredentialService(
                kms = kms,
                didResolver = didResolver,
                formats = listOf(ProofSuiteId.VC_LD),
            )

        fun issuanceRequest(
            contexts: List<String>,
            proofType: String? = null,
            cryptosuite: String? = null,
        ): IssuanceRequest =
            IssuanceRequest(
                format = ProofSuiteId.VC_LD,
                issuer = Issuer.IriIssuer(Iri(issuerDocument.id.value)),
                issuerKeyId = issuerDocument.verificationMethod.first().id,
                credentialSubject =
                    CredentialSubject(
                        id = Iri(holderDocument.id.value),
                        claims = mapOf("name" to JsonPrimitive("Alice"), "role" to JsonPrimitive("Engineer")),
                    ),
                type = listOf(CredentialType.fromString("VerifiableCredential")),
                issuedAt = Clock.System.now(),
                proofOptions =
                    proofOptions {
                        option(JsonLdDocumentBuilder.CONTEXTS_OPTION, contexts)
                        proofType?.let { option("proofType", it) }
                        cryptosuite?.let { option("cryptosuite", it) }
                    },
            )
    }

    @Test
    fun `VC 2_0 defaults to DataIntegrityProof with eddsa-rdfc-2022 and round-trips cleanly`() =
        runBlocking<Unit> {
            val rig = TestRig()
            val vc =
                rig.engine.issue(
                    rig.issuanceRequest(contexts = listOf(CredentialConstants.VcContexts.VC_2_0, TEST_CONTEXT_URL)),
                )

            val proof = assertIs<CredentialProof.LinkedDataProof>(vc.proof)
            assertEquals("DataIntegrityProof", proof.type)
            assertEquals(JsonPrimitive("eddsa-rdfc-2022"), proof.additionalProperties["cryptosuite"])
            assertTrue(proof.proofValue.startsWith("z"), "proofValue must be multibase base58-btc")
            assertEquals(CredentialConstants.VcContexts.VC_2_0, vc.context.first())

            val verified = rig.engine.verify(vc, VerificationOptions())
            assertIs<VerificationResult.Valid>(verified)
            assertEquals(JsonPrimitive("eddsa-rdfc-2022"), verified.formatMetadata["cryptosuite"])

            // Tampering with cryptosuite must fail verification
            val badSuite =
                vc.copy(
                    proof = proof.copy(additionalProperties = proof.additionalProperties + ("cryptosuite" to JsonPrimitive("bbs-2023"))),
                )
            assertIs<VerificationResult.Invalid.InvalidProof>(rig.engine.verify(badSuite, VerificationOptions()))
        }

    @Test
    fun `explicit DataIntegrityProof works on VC 1_1 credentials with data-integrity-v2 context`() =
        runBlocking<Unit> {
            val rig = TestRig()
            val vc =
                rig.engine.issue(
                    rig.issuanceRequest(
                        contexts = listOf(CredentialConstants.VcContexts.VC_1_1, TEST_CONTEXT_URL),
                        proofType = "DataIntegrityProof",
                        cryptosuite = "eddsa-rdfc-2022",
                    ),
                )

            val proof = assertIs<CredentialProof.LinkedDataProof>(vc.proof)
            assertEquals("DataIntegrityProof", proof.type)
            assertEquals(CredentialConstants.VcContexts.VC_1_1, vc.context.first())
            assertTrue(CredentialConstants.SecuritySuites.DATA_INTEGRITY_V2 in vc.context)

            assertIs<VerificationResult.Valid>(rig.engine.verify(vc, VerificationOptions()))
        }

    @Test
    fun `unknown proofType is rejected on both issuance and verification`() =
        runBlocking<Unit> {
            val rig = TestRig()
            assertFailsWith<IllegalArgumentException> {
                rig.engine.issue(
                    rig.issuanceRequest(
                        contexts = listOf(CredentialConstants.VcContexts.VC_1_1, TEST_CONTEXT_URL),
                        proofType = "UnsupportedSignature2099",
                    ),
                )
            }

            val validVc = rig.engine.issue(rig.issuanceRequest(contexts = listOf(TEST_CONTEXT_URL)))
            val proof = assertIs<CredentialProof.LinkedDataProof>(validVc.proof)
            val unknownTypeVc = validVc.copy(proof = proof.copy(type = "UnsupportedSignature2099"))
            val result = rig.engine.verify(unknownTypeVc, VerificationOptions())
            assertIs<VerificationResult.Invalid.InvalidProof>(result)
            assertTrue(result.reason.contains("Unsupported", ignoreCase = true))
        }

    @Test
    fun `VC 2_0 presentation uses VC 2_0 context and DataIntegrityProof eddsa-rdfc-2022 end-to-end`() =
        runBlocking<Unit> {
            val rig = TestRig()
            val vc =
                rig.engine.issue(
                    rig.issuanceRequest(contexts = listOf(CredentialConstants.VcContexts.VC_2_0, TEST_CONTEXT_URL)),
                )
            val holderVm =
                rig.holderDocument.verificationMethod
                    .first()
                    .id.value
            val vp =
                rig.service.createPresentation(
                    credentials = listOf(vc),
                    request =
                        PresentationRequest(
                            proofOptions =
                                proofOptions {
                                    purpose = ProofPurpose.Authentication
                                    challenge = "di-vp-nonce-99"
                                    domain = "verifier.example"
                                    verificationMethod = holderVm
                                },
                        ),
                )

            assertEquals(CredentialConstants.VcContexts.VC_2_0, vp.context.first())
            val vpProof = assertIs<CredentialProof.LinkedDataProof>(vp.proof)
            assertEquals("DataIntegrityProof", vpProof.type)
            assertEquals(JsonPrimitive("eddsa-rdfc-2022"), vpProof.additionalProperties["cryptosuite"])

            val verified =
                rig.service.verifyPresentation(
                    presentation = vp,
                    options =
                        VerificationOptions(
                            verifyPresentationProof = true,
                            enforceHolderBinding = true,
                            verifyChallenge = true,
                            expectedChallenge = "di-vp-nonce-99",
                            verifyDomain = true,
                            expectedDomain = "verifier.example",
                        ),
                )
            assertIs<VerificationResult.Valid>(verified, "VC 2.0 DataIntegrityProof VP must verify, got $verified")
        }
}
