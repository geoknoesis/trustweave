package org.trustweave.credential.proof.internal.engines

import com.nimbusds.jwt.SignedJWT
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.trustweave.core.identifiers.Iri
import org.trustweave.credential.format.ProofSuiteId
import org.trustweave.credential.model.CredentialType
import org.trustweave.credential.model.vc.CredentialProof
import org.trustweave.credential.model.vc.CredentialSubject
import org.trustweave.credential.model.vc.Issuer
import org.trustweave.credential.model.vc.SdJwtProfile
import org.trustweave.credential.proof.proofOptions
import org.trustweave.credential.requests.IssuanceRequest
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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SdJwtDualProfileTest {
    private class DualRig {
        val kms: KeyManagementService = MultiAlgTestKms()
        val docs = mutableMapOf<String, DidDocument>()

        fun createDid(
            didStr: String,
            algorithm: Algorithm,
        ): Triple<DidDocument, VerificationMethodId, Map<String, Any?>> =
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
                Triple(doc, vmId, gen.keyHandle.publicKeyJwk.orEmpty())
            }

        val resolver =
            object : DidResolver {
                override suspend fun resolve(did: Did): DidResolutionResult =
                    docs[did.value]?.let { DidResolutionResult.Success(it) }
                        ?: DidResolutionResult.Failure.NotFound(did)
            }

        fun engine(profile: SdJwtProfile) =
            SdJwtProofEngine(
                config = ProofEngineConfig(properties = mapOf("kms" to kms), didResolver = resolver),
                profile = profile,
            )
    }

    @Test
    fun `issues and verifies IETF dc+sd-jwt with ES256, cnf_jwk, and decoy _sd digests`() =
        runBlocking {
            val rig = DualRig()
            val (issuerDoc, issuerKeyId, _) = rig.createDid("did:example:sd-issuer-es256", Algorithm.P256)
            val (holderDoc, _, holderJwk) = rig.createDid("did:example:sd-holder-es256", Algorithm.P256)
            val engine = rig.engine(SdJwtProfile.IETF_DC_SD_JWT)

            val vc =
                engine.issue(
                    IssuanceRequest(
                        format = ProofSuiteId.SD_JWT_VC,
                        issuer = Issuer.IriIssuer(Iri(issuerDoc.id.value)),
                        issuerKeyId = issuerKeyId,
                        credentialSubject =
                            CredentialSubject(
                                id = Iri(holderDoc.id.value),
                                claims = mapOf("given_name" to JsonPrimitive("Alice"), "family_name" to JsonPrimitive("Smith")),
                            ),
                        type = listOf(CredentialType.fromString("VerifiableCredential"), CredentialType.fromString("PersonId")),
                        proofOptions =
                            proofOptions {
                                option(SdJwtProofEngine.HOLDER_JWK_OPTION, holderJwk)
                                option(SdJwtProofEngine.DECOY_DIGESTS_OPTION, 3)
                            },
                    ),
                )

            val proof = assertIs<CredentialProof.SdJwtVcProof>(vc.proof)
            assertEquals(SdJwtProfile.IETF_DC_SD_JWT, proof.profile)
            val jwt = SignedJWT.parse(proof.sdJwtVc.substringBefore("~"))
            assertEquals("dc+sd-jwt", jwt.header.type.toString())
            assertEquals("ES256", jwt.header.algorithm.name)
            // 2 real claims + 3 decoy digests = 5 _sd entries
            val sdArray = jwt.jwtClaimsSet.getStringListClaim("_sd")
            assertEquals(5, sdArray.size)
            val cnf = jwt.jwtClaimsSet.getJSONObjectClaim("cnf")
            assertNotNull(cnf["jwk"])

            val result = engine.verify(vc, VerificationOptions(checkRevocation = false))
            assertIs<VerificationResult.Valid>(result, "Expected Valid for ES256 dc+sd-jwt, got $result")
        }

    @Test
    fun `issues and verifies W3C vc+sd-jwt with EdDSA and top-level VCDM 2_0 payload`() =
        runBlocking {
            val rig = DualRig()
            val (issuerDoc, issuerKeyId, _) = rig.createDid("did:example:sd-issuer-w3c", Algorithm.Ed25519)
            val engine = rig.engine(SdJwtProfile.W3C_VC_SD_JWT)

            val vc =
                engine.issue(
                    IssuanceRequest(
                        format = ProofSuiteId.VC_SD_JWT,
                        issuer = Issuer.IriIssuer(Iri(issuerDoc.id.value)),
                        issuerKeyId = issuerKeyId,
                        credentialSubject =
                            CredentialSubject(
                                id = Iri("did:example:holder-w3c"),
                                claims = mapOf("degree" to JsonPrimitive("PhD")),
                            ),
                        type = listOf(CredentialType.fromString("VerifiableCredential"), CredentialType.fromString("DegreeCredential")),
                    ),
                )

            val proof = assertIs<CredentialProof.SdJwtVcProof>(vc.proof)
            assertEquals(SdJwtProfile.W3C_VC_SD_JWT, proof.profile)
            val jwt = SignedJWT.parse(proof.sdJwtVc.substringBefore("~"))
            assertEquals("vc+sd-jwt", jwt.header.type.toString())
            assertEquals("vc", jwt.header.contentType)
            assertEquals("EdDSA", jwt.header.algorithm.name)
            assertTrue(jwt.jwtClaimsSet.claims.containsKey("@context"))
            assertTrue(jwt.jwtClaimsSet.claims.containsKey("credentialSubject"))

            val result = engine.verify(vc, VerificationOptions(checkRevocation = false))
            assertIs<VerificationResult.Valid>(result, "Expected Valid for W3C vc+sd-jwt, got $result")
        }
}
