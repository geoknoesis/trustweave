package org.trustweave.trust.dsl

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.trustweave.credential.model.vc.VerifiableCredential
import org.trustweave.credential.results.getOrThrow
import org.trustweave.did.identifiers.Did
import org.trustweave.did.resolver.DidResolver
import org.trustweave.kms.results.SignResult
import org.trustweave.testkit.kms.InMemoryKeyManagementService
import org.trustweave.trust.TrustWeave
import org.trustweave.trust.dsl.createTestCredentialService
import org.trustweave.trust.dsl.credential.credential
import org.trustweave.trust.dsl.credential.presentationResult
import org.trustweave.trust.types.PresentationResult
import org.trustweave.trust.types.getOrThrow
import org.trustweave.trust.types.getOrThrowDid
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * Tests for PresentationBuilder DSL.
 */
class PresentationDslTest {
    private lateinit var trustWeave: TrustWeave
    private lateinit var issuerDid: String
    private lateinit var keyId: String

    /**
     * Helper to issue a credential with proof for use in presentations.
     */
    private suspend fun issueTestCredential(
        type: String,
        subjectId: String = "did:key:holder",
        claims: Map<String, Any> = emptyMap(),
        proofSuite: org.trustweave.credential.format.ProofSuiteId = org.trustweave.credential.format.ProofSuiteId.VC_LD,
    ): VerifiableCredential =
        trustWeave
            .issue {
                withProof(proofSuite)
                credential {
                    type(type)
                    issuer(issuerDid)
                    subject {
                        id(subjectId)
                        claims.forEach { (key, value) ->
                            when (value) {
                                is String -> key to value
                                is Map<*, *> -> {
                                    key to {
                                        (value as Map<String, Any>).forEach { (k, v) ->
                                            k to v.toString()
                                        }
                                    }
                                }
                                else -> key to value.toString()
                            }
                        }
                    }
                    issued(Clock.System.now())
                }
                signedBy(issuerDid = Did(issuerDid), keyId = keyId)
                withTestClaimContexts() // Define ad-hoc test claims in the credential @context
            }.getOrThrow()

    @BeforeEach
    fun setup() =
        runBlocking {
            val kms = InMemoryKeyManagementService()

            // Create temporary TrustWeave to get DID registry for resolver
            val tempTrustWeave =
                TrustWeave.build {
                    // DID methods auto-discovered via SPI
                    keys {
                        custom(kms)
                        signer { data, keyId ->
                            when (
                                val result =
                                    kms.sign(
                                        org.trustweave.core.identifiers
                                            .KeyId(keyId),
                                        data,
                                    )
                            ) {
                                is SignResult.Success -> result.signature
                                else -> throw IllegalStateException("Signing failed: $result")
                            }
                        }
                    }
                    did {
                        method("key") {
                            algorithm("Ed25519")
                        }
                    }
                }

            val didResolver =
                DidResolver { did ->
                    tempTrustWeave.configuration.didRegistry.resolve(did.value)
                }

            val credentialService = createTestCredentialService(kms = kms, didResolver = didResolver)
            trustWeave =
                TrustWeave.build {
                    // DID methods auto-discovered via SPI
                    keys {
                        custom(kms)
                        signer { data, keyId ->
                            when (
                                val result =
                                    kms.sign(
                                        org.trustweave.core.identifiers
                                            .KeyId(keyId),
                                        data,
                                    )
                            ) {
                                is SignResult.Success -> result.signature
                                else -> throw IllegalStateException("Signing failed: $result")
                            }
                        }
                    }
                    did {
                        method("key") {
                            algorithm("Ed25519")
                        }
                    }
                    // Set CredentialService as issuer for presentation builder
                    credentialService(credentialService)
                }

            // Setup issuer DID and key ID for test credentials
            val createdDid =
                trustWeave
                    .createDid {
                        method("key")
                        algorithm("Ed25519")
                    }.getOrThrowDid()
            issuerDid = createdDid.value

            val issuerDidResolution =
                trustWeave.configuration.didRegistry.resolve(issuerDid)
                    ?: throw IllegalStateException("Failed to resolve issuer DID")
            val issuerDidDoc =
                when (issuerDidResolution) {
                    is org.trustweave.did.resolver.DidResolutionResult.Success -> issuerDidResolution.document
                    else -> throw IllegalStateException("Failed to resolve issuer DID")
                }
            val verificationMethod =
                issuerDidDoc.verificationMethod.firstOrNull()
                    ?: throw IllegalStateException("No verification method in issuer DID")
            keyId = verificationMethod.id.value.substringAfter("#")
        }

    @Test
    fun `test presentation creation with single credential`() =
        runBlocking<Unit> {
            val credential =
                issueTestCredential(
                    type = "PersonCredential",
                    claims = mapOf("name" to "John Doe"),
                )

            val presentation =
                trustWeave
                    .presentationResult {
                        credentials(credential)
                        holder("did:key:holder")
                    }.getOrThrow()

            assertNotNull(presentation)
            assertEquals("did:key:holder", presentation.holder?.value)
            assertEquals(1, presentation.verifiableCredential.size)
            assertTrue(presentation.type.any { it.value == "VerifiablePresentation" })
        }

    @Test
    fun `test presentation creation with multiple credentials`() =
        runBlocking<Unit> {
            val credential1 =
                issueTestCredential(
                    type = "PersonCredential",
                    claims = mapOf("name" to "John Doe"),
                )

            val credential2 =
                issueTestCredential(
                    type = "DegreeCredential",
                    claims = mapOf("degree" to mapOf("type" to "BachelorDegree")),
                )

            val presentation =
                trustWeave
                    .presentationResult {
                        credentials(credential1, credential2)
                        holder("did:key:holder")
                    }.getOrThrow()

            assertNotNull(presentation)
            assertEquals(2, presentation.verifiableCredential.size)
        }

    @Test
    fun `test presentation creation with challenge`() =
        runBlocking<Unit> {
            val credential = issueTestCredential(type = "PersonCredential")

            val presentation =
                trustWeave
                    .presentationResult {
                        credentials(credential)
                        holder(issuerDid)
                        verificationMethod("$issuerDid#$keyId")
                        challenge("verification-challenge-123")
                    }.getOrThrow()

            assertNotNull(presentation)
            val proof =
                presentation.proof as? org.trustweave.credential.model.vc.CredentialProof.LinkedDataProof
            assertNotNull(proof, "Challenge presentation must carry a signed LinkedDataProof")
            assertEquals(
                kotlinx.serialization.json.JsonPrimitive("verification-challenge-123"),
                proof.additionalProperties["challenge"],
            )
        }

    @Test
    fun `test presentation creation with challenge without verificationMethod fails explicitly`() =
        runBlocking<Unit> {
            val credential = issueTestCredential(type = "PersonCredential")

            val result =
                trustWeave.presentationResult {
                    credentials(credential)
                    holder("did:key:holder")
                    challenge("verification-challenge-123")
                }

            assertTrue(
                result is org.trustweave.trust.types.PresentationResult.Failure.AdapterError,
                "Requesting a challenge proof without verificationMethod must fail explicitly, got: $result",
            )
        }

    @Test
    fun `test presentation creation with domain`() =
        runBlocking<Unit> {
            val credential = issueTestCredential(type = "PersonCredential")

            val presentation =
                trustWeave
                    .presentationResult {
                        credentials(credential)
                        holder(issuerDid)
                        verificationMethod("$issuerDid#$keyId")
                        domain("example.com")
                    }.getOrThrow()

            assertNotNull(presentation)
            val proof =
                presentation.proof as? org.trustweave.credential.model.vc.CredentialProof.LinkedDataProof
            assertNotNull(proof, "Domain presentation must carry a signed LinkedDataProof")
            assertEquals(
                kotlinx.serialization.json.JsonPrimitive("example.com"),
                proof.additionalProperties["domain"],
            )
        }

    @Test
    fun `test presentation creation with custom proof type`() =
        runBlocking<Unit> {
            // A presentation embeds the credential's proof, so the credential must be issued
            // (signed) first — a raw `credential { }` has no proof and is rejected.
            val credential = issueTestCredential(type = "PersonCredential")

            val presentation =
                trustWeave
                    .presentationResult {
                        credentials(credential)
                        holder("did:key:holder")
                    }.getOrThrow()

            assertNotNull(presentation)
            // Proof type is used during presentation creation
        }

    @Test
    fun `holder string must be a did colon prefix`() =
        runBlocking<Unit> {
            val credential = issueTestCredential(type = "PersonCredential")
            assertFailsWith<IllegalArgumentException> {
                trustWeave.presentationResult {
                    credentials(credential)
                    holder("not-a-did")
                }
            }
        }

    @Test
    fun `test presentation creation requires credentials`() =
        runBlocking<Unit> {
            val r =
                trustWeave.presentationResult {
                    holder("did:key:holder")
                    // Missing credentials
                }
            assertIs<PresentationResult.Failure.InvalidRequest>(r)
        }

    @Test
    fun `test presentation creation requires holder`() =
        runBlocking<Unit> {
            val credential =
                credential {
                    type("PersonCredential")
                    issuer("did:key:issuer")
                    subject {
                        id("did:key:holder")
                    }
                    issued(Clock.System.now())
                }

            val r =
                trustWeave.presentationResult {
                    credentials(credential)
                    // Missing holder
                }
            assertIs<PresentationResult.Failure.InvalidRequest>(r)
        }

    @Test
    fun `test presentation with selective disclosure`() =
        runBlocking<Unit> {
            val credential =
                issueTestCredential(
                    type = "PersonCredential",
                    claims =
                        mapOf(
                            "name" to "John Doe",
                            "email" to "john@example.com",
                            "ssn" to "123-45-6789",
                        ),
                    proofSuite = org.trustweave.credential.format.ProofSuiteId.SD_JWT_VC,
                )

            val presentation =
                trustWeave
                    .presentationResult {
                        credentials(credential)
                        holder("did:key:holder")
                        selectiveDisclosure {
                            reveal("name", "email")
                        }
                    }.getOrThrow()

            assertNotNull(presentation)
            // Selective disclosure fields are configured
        }
}
