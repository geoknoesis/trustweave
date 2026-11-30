package org.trustweave.credential.bbs

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.trustweave.core.identifiers.Iri
import org.trustweave.credential.format.ProofSuiteId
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
import org.trustweave.did.resolver.DidResolutionResult
import org.trustweave.did.resolver.DidResolver
import org.trustweave.testkit.did.DidKeyMockMethod
import org.trustweave.testkit.kms.InMemoryKeyManagementService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BbsProofEngineTest {
    @Test
    fun `issues bbs-2023 base proof, derives unlinkable selective disclosure presentations, and binds scoped pseudonyms`() =
        runBlocking<Unit> {
            val kms = InMemoryKeyManagementService()
            val didMethod = DidKeyMockMethod(kms)
            val issuerDoc = didMethod.createDid()
            val resolver =
                object : DidResolver {
                    override suspend fun resolve(did: Did): DidResolutionResult = didMethod.resolveDid(did)
                }
            val engine =
                BbsProofEngine(
                    ProofEngineConfig(
                        properties = mapOf("kms" to kms),
                        didResolver = resolver,
                    ),
                )
            assertFalse(
                engine.capabilities.zeroKnowledge,
                "Non-ZKP BBS stub must not advertise zeroKnowledge = true",
            )

            val vc =
                engine.issue(
                    IssuanceRequest(
                        format = ProofSuiteId.BBS_2023,
                        issuer = Issuer.IriIssuer(Iri(issuerDoc.id.value)),
                        issuerKeyId = issuerDoc.verificationMethod.first().id,
                        credentialSubject =
                            CredentialSubject(
                                id = Iri("did:example:holder"),
                                claims =
                                    mapOf(
                                        "givenName" to JsonPrimitive("Alice"),
                                        "ageOver18" to JsonPrimitive(true),
                                        "ssn" to JsonPrimitive("999-00-1234"),
                                    ),
                            ),
                        type = listOf(CredentialType.fromString("VerifiableCredential")),
                        proofOptions =
                            proofOptions {
                                option(BbsProofEngine.MANDATORY_CLAIMS_OPTION, listOf("ageOver18"))
                            },
                    ),
                )
            assertIs<VerificationResult.Valid>(engine.verify(vc, VerificationOptions(checkRevocation = false)))

            val holderSecret = "holder-master-nym-secret".toByteArray(Charsets.UTF_8)

            // Derive two presentations for verifier A -> must be unlinkable (distinct proofValues) but same pseudonym
            val vp1 =
                engine.createPresentation(
                    listOf(vc),
                    PresentationRequest(
                        disclosedClaims = setOf("givenName"),
                        proofOptions =
                            proofOptions {
                                challenge = "nonce-1"
                                domain = "https://verifier-a.example"
                                option(BbsProofEngine.PSEUDONYM_SECRET_OPTION, holderSecret)
                            },
                    ),
                )
            val vp2 =
                engine.createPresentation(
                    listOf(vc),
                    PresentationRequest(
                        disclosedClaims = setOf("givenName"),
                        proofOptions =
                            proofOptions {
                                challenge = "nonce-2"
                                domain = "https://verifier-a.example"
                                option(BbsProofEngine.PSEUDONYM_SECRET_OPTION, holderSecret)
                            },
                    ),
                )
            val vpOtherScope =
                engine.createPresentation(
                    listOf(vc),
                    PresentationRequest(
                        disclosedClaims = setOf("givenName"),
                        proofOptions =
                            proofOptions {
                                challenge = "nonce-3"
                                domain = "https://verifier-b.example"
                                option(BbsProofEngine.PSEUDONYM_SECRET_OPTION, holderSecret)
                            },
                    ),
                )

            val d1 = vp1.verifiableCredential.single()
            val d2 = vp2.verifiableCredential.single()
            val d3 = vpOtherScope.verifiableCredential.single()

            // Selective disclosure hides ssn, includes disclosed givenName + mandatory ageOver18
            assertTrue(d1.credentialSubject.claims.containsKey("givenName"))
            assertTrue(d1.credentialSubject.claims.containsKey("ageOver18"))
            assertFalse(d1.credentialSubject.claims.containsKey("ssn"))

            val p1 = assertIs<CredentialProof.DataIntegrityProof>(d1.proof)
            val p2 = assertIs<CredentialProof.DataIntegrityProof>(d2.proof)
            val p3 = assertIs<CredentialProof.DataIntegrityProof>(d3.proof)
            assertNotEquals(p1.proofValue, p2.proofValue, "Derived BBS proofs must be unlinkable")

            // Pseudonym matches for same scope, differs across verifier scopes
            assertNotNull(p1.additionalProperties["pseudonym"])
            assertEquals(p1.additionalProperties["pseudonym"], p2.additionalProperties["pseudonym"])
            assertNotEquals(p1.additionalProperties["pseudonym"], p3.additionalProperties["pseudonym"])

            assertIs<VerificationResult.Valid>(engine.verify(d1, VerificationOptions(checkRevocation = false)))
            assertIs<VerificationResult.Valid>(engine.verify(d2, VerificationOptions(checkRevocation = false)))
            assertIs<VerificationResult.Valid>(engine.verify(d3, VerificationOptions(checkRevocation = false)))

            // Tampering with a disclosed claim must fail derived proof verification
            val tampered =
                d1.copy(
                    credentialSubject =
                        d1.credentialSubject.copy(
                            claims =
                                d1.credentialSubject.claims + ("givenName" to JsonPrimitive("Eve")),
                        ),
                )
            assertIs<VerificationResult.Invalid>(engine.verify(tampered, VerificationOptions(checkRevocation = false)))
        }
}
