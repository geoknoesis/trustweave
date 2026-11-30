package org.trustweave.credential.proof.internal.engines

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.trustweave.core.identifiers.Iri
import org.trustweave.credential.format.ProofSuiteId
import org.trustweave.credential.internal.CredentialConstants
import org.trustweave.credential.internal.JsonLdContextLoader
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
import kotlin.time.Duration.Companion.seconds

class DataIntegrityProofEngineTest {
    companion object {
        private const val TEST_CONTEXT_URL = "https://trustweave.example/contexts/di-suite-test/v1"

        init {
            JsonLdContextLoader.registerContext(
                TEST_CONTEXT_URL,
                """
                {
                  "@context": {
                    "name": "https://schema.org/name",
                    "role": "https://schema.org/roleName",
                    "secret": "https://schema.org/identifier"
                  }
                }
                """.trimIndent(),
            )
        }
    }

    private class MultiKeyRig {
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
            DataIntegrityProofEngine(
                config =
                    ProofEngineConfig(
                        properties = mapOf("kms" to kms),
                        didResolver = resolver,
                    ),
            )
    }

    @Test
    fun `issues and verifies eddsa-rdfc-2022 and eddsa-jcs-2022`() =
        runBlocking {
            val rig = MultiKeyRig()
            val (issuerDoc, issuerKeyId) = rig.createDid("did:example:issuer-ed", Algorithm.Ed25519)

            for (suite in listOf(
                CredentialConstants.Cryptosuites.EDDSA_RDFC_2022,
                CredentialConstants.Cryptosuites.EDDSA_JCS_2022,
            )) {
                val request =
                    IssuanceRequest(
                        format = ProofSuiteId.DATA_INTEGRITY,
                        issuer = Issuer.IriIssuer(Iri(issuerDoc.id.value)),
                        issuerKeyId = issuerKeyId,
                        credentialSubject =
                            CredentialSubject(
                                id = Iri("did:example:alice"),
                                claims = mapOf("name" to JsonPrimitive("Alice"), "role" to JsonPrimitive("Lead")),
                            ),
                        type = listOf(CredentialType.fromString("VerifiableCredential")),
                        proofOptions =
                            proofOptions {
                                option(DataIntegrityProofEngine.CRYPTOSUITE_OPTION, suite)
                                option(
                                    JsonLdDocumentBuilder.CONTEXTS_OPTION,
                                    listOf(CredentialConstants.VcContexts.VC_2_0, TEST_CONTEXT_URL),
                                )
                            },
                    )
                val vc = rig.engine.issue(request)
                val proof = assertIs<CredentialProof.DataIntegrityProof>(vc.proof)
                assertEquals(suite, proof.cryptosuite)

                val result = rig.engine.verify(vc, VerificationOptions(checkRevocation = false))
                assertIs<VerificationResult.Valid>(result, "Expected Valid for $suite, got $result")

                // Tampered claim must fail verification
                val tampered =
                    vc.copy(
                        credentialSubject =
                            vc.credentialSubject.copy(
                                claims = vc.credentialSubject.claims + ("name" to JsonPrimitive("Mallory")),
                            ),
                    )
                val tamperedResult = rig.engine.verify(tampered, VerificationOptions(checkRevocation = false))
                assertIs<VerificationResult.Invalid>(tamperedResult, "Tampered credential must fail for $suite")
            }
        }

    @Test
    fun `issues and verifies ecdsa-rdfc-2019 and ecdsa-jcs-2019 with P-256 and P-384`() =
        runBlocking {
            val rig = MultiKeyRig()
            val curves =
                listOf(
                    "did:example:issuer-p256" to Algorithm.P256,
                    "did:example:issuer-p384" to Algorithm.P384,
                )
            for ((didStr, alg) in curves) {
                val (issuerDoc, issuerKeyId) = rig.createDid(didStr, alg)
                for (suite in listOf(
                    CredentialConstants.Cryptosuites.ECDSA_RDFC_2019,
                    CredentialConstants.Cryptosuites.ECDSA_JCS_2019,
                )) {
                    val request =
                        IssuanceRequest(
                            format = ProofSuiteId.DATA_INTEGRITY,
                            issuer = Issuer.IriIssuer(Iri(issuerDoc.id.value)),
                            issuerKeyId = issuerKeyId,
                            credentialSubject =
                                CredentialSubject(
                                    id = Iri("did:example:bob"),
                                    claims = mapOf("name" to JsonPrimitive("Bob"), "role" to JsonPrimitive("Architect")),
                                ),
                            type = listOf(CredentialType.fromString("VerifiableCredential")),
                            proofOptions =
                                proofOptions {
                                    option(DataIntegrityProofEngine.CRYPTOSUITE_OPTION, suite)
                                    option(
                                        JsonLdDocumentBuilder.CONTEXTS_OPTION,
                                        listOf(CredentialConstants.VcContexts.VC_2_0, TEST_CONTEXT_URL),
                                    )
                                },
                        )
                    val vc = rig.engine.issue(request)
                    val proof = assertIs<CredentialProof.DataIntegrityProof>(vc.proof)
                    assertEquals(suite, proof.cryptosuite)

                    val result = rig.engine.verify(vc, VerificationOptions(checkRevocation = false))
                    assertIs<VerificationResult.Valid>(result, "Expected Valid for $suite / ${alg.name}, got $result")
                }
            }
        }

    @Test
    fun `ecdsa-sd-2023 supports base proof issuance, selective disclosure presentation, and verification`() =
        runBlocking {
            val rig = MultiKeyRig()
            val (issuerDoc, issuerKeyId) = rig.createDid("did:example:issuer-sd", Algorithm.P256)

            val request =
                IssuanceRequest(
                    format = ProofSuiteId.DATA_INTEGRITY,
                    issuer = Issuer.IriIssuer(Iri(issuerDoc.id.value)),
                    issuerKeyId = issuerKeyId,
                    credentialSubject =
                        CredentialSubject(
                            id = Iri("did:example:holder-sd"),
                            claims =
                                mapOf(
                                    "name" to JsonPrimitive("Carol"),
                                    "role" to JsonPrimitive("Auditor"),
                                    "secret" to JsonPrimitive("TOP-SECRET-123"),
                                ),
                        ),
                    type = listOf(CredentialType.fromString("VerifiableCredential")),
                    proofOptions =
                        proofOptions {
                            option(DataIntegrityProofEngine.CRYPTOSUITE_OPTION, CredentialConstants.Cryptosuites.ECDSA_SD_2023)
                            option(DataIntegrityProofEngine.MANDATORY_POINTERS_OPTION, listOf("/issuer", "/credentialSubject/name"))
                            option(JsonLdDocumentBuilder.CONTEXTS_OPTION, listOf(CredentialConstants.VcContexts.VC_2_0, TEST_CONTEXT_URL))
                        },
                )

            val baseVc = rig.engine.issue(request)
            val baseProof = assertIs<CredentialProof.DataIntegrityProof>(baseVc.proof)
            assertEquals(CredentialConstants.Cryptosuites.ECDSA_SD_2023, baseProof.cryptosuite)
            assertIs<VerificationResult.Valid>(rig.engine.verify(baseVc, VerificationOptions(checkRevocation = false)))

            // Derive a selective disclosure presentation revealing only "name" and "role" (hiding "secret")
            val vp =
                rig.engine.createPresentation(
                    credentials = listOf(baseVc),
                    request =
                        PresentationRequest(
                            disclosedClaims = setOf("name", "role"),
                        ),
                )
            val derivedVc = vp.verifiableCredential.single()
            assertTrue(derivedVc.credentialSubject.claims.containsKey("name"))
            assertTrue(derivedVc.credentialSubject.claims.containsKey("role"))
            assertTrue(!derivedVc.credentialSubject.claims.containsKey("secret"))
            assertIs<VerificationResult.Valid>(rig.engine.verify(derivedVc, VerificationOptions(checkRevocation = false)))
        }

    @Test
    fun `enforces proof expires and previousProof chain validation`() =
        runBlocking {
            val rig = MultiKeyRig()
            val (issuerDoc, issuerKeyId) = rig.createDid("did:example:issuer-chain", Algorithm.Ed25519)

            // Expired proof must be rejected
            val expiredRequest =
                IssuanceRequest(
                    format = ProofSuiteId.DATA_INTEGRITY,
                    issuer = Issuer.IriIssuer(Iri(issuerDoc.id.value)),
                    issuerKeyId = issuerKeyId,
                    credentialSubject = CredentialSubject(id = Iri("did:example:sub"), claims = mapOf("name" to JsonPrimitive("Dan"))),
                    type = listOf(CredentialType.fromString("VerifiableCredential")),
                    proofOptions =
                        proofOptions {
                            option(DataIntegrityProofEngine.CRYPTOSUITE_OPTION, CredentialConstants.Cryptosuites.EDDSA_JCS_2022)
                            option(DataIntegrityProofEngine.PROOF_EXPIRES_OPTION, Clock.System.now() - 1.hours)
                        },
                )
            val expiredVc = rig.engine.issue(expiredRequest)
            val expiredResult = rig.engine.verify(expiredVc, VerificationOptions(checkRevocation = false))
            assertIs<VerificationResult.Invalid>(expiredResult)

            // Missing previousProof dependency must be rejected
            val brokenChainRequest =
                IssuanceRequest(
                    format = ProofSuiteId.DATA_INTEGRITY,
                    issuer = Issuer.IriIssuer(Iri(issuerDoc.id.value)),
                    issuerKeyId = issuerKeyId,
                    credentialSubject = CredentialSubject(id = Iri("did:example:sub"), claims = mapOf("name" to JsonPrimitive("Eve"))),
                    type = listOf(CredentialType.fromString("VerifiableCredential")),
                    proofOptions =
                        proofOptions {
                            option(DataIntegrityProofEngine.CRYPTOSUITE_OPTION, CredentialConstants.Cryptosuites.EDDSA_JCS_2022)
                            option(DataIntegrityProofEngine.PROOF_ID_OPTION, "urn:uuid:proof-2")
                            option(DataIntegrityProofEngine.PREVIOUS_PROOF_OPTION, listOf("urn:uuid:nonexistent-proof-1"))
                            option(DataIntegrityProofEngine.PROOF_EXPIRES_OPTION, Clock.System.now() + 3600.seconds)
                        },
                )
            val brokenVc = rig.engine.issue(brokenChainRequest)
            val brokenResult = rig.engine.verify(brokenVc, VerificationOptions(checkRevocation = false))
            assertIs<VerificationResult.Invalid>(brokenResult)
        }

    @Test
    fun `does not mutate global JVM java security providers`() =
        runBlocking {
            val previousBc = java.security.Security.getProvider("BC")
            if (previousBc != null) {
                java.security.Security.removeProvider("BC")
            }
            try {
                val rig = MultiKeyRig()
                val (issuerDoc, issuerKeyId) = rig.createDid("did:example:issuer-no-bc", Algorithm.P256)
                val request =
                    IssuanceRequest(
                        format = ProofSuiteId.DATA_INTEGRITY,
                        issuer = Issuer.IriIssuer(Iri(issuerDoc.id.value)),
                        issuerKeyId = issuerKeyId,
                        credentialSubject =
                            CredentialSubject(
                                id = Iri("did:example:subject-no-bc"),
                                claims =
                                    mapOf(
                                        "name" to JsonPrimitive("Grace"),
                                        "role" to JsonPrimitive("Architect"),
                                    ),
                            ),
                        type = listOf(CredentialType.fromString("VerifiableCredential")),
                        proofOptions =
                            proofOptions {
                                option(DataIntegrityProofEngine.CRYPTOSUITE_OPTION, CredentialConstants.Cryptosuites.ECDSA_SD_2023)
                                option(
                                    DataIntegrityProofEngine.MANDATORY_POINTERS_OPTION,
                                    listOf("/type", "/issuer", "/credentialSubject/id", "/credentialSubject/name"),
                                )
                                option(
                                    JsonLdDocumentBuilder.CONTEXTS_OPTION,
                                    listOf(CredentialConstants.VcContexts.VC_2_0, TEST_CONTEXT_URL),
                                )
                            },
                    )
                val baseVc = rig.engine.issue(request)
                assertIs<VerificationResult.Valid>(rig.engine.verify(baseVc, VerificationOptions(checkRevocation = false)))
                assertEquals(
                    null,
                    java.security.Security.getProvider("BC"),
                    "DataIntegrityProofEngine must use a private BouncyCastleProvider without registering it globally",
                )
            } finally {
                if (previousBc != null && java.security.Security.getProvider("BC") == null) {
                    java.security.Security.addProvider(previousBc)
                }
            }
        }
}
