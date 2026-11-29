package org.trustweave.credential.proof.internal.engines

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

class VcCoseProofEngineTest {
    private class CoseRig {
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
            VcCoseProofEngine(
                config = ProofEngineConfig(properties = mapOf("kms" to kms), didResolver = resolver),
            )
    }

    @Test
    fun `issues and verifies RFC 9052 COSE_Sign1 Tag 18 vc+cose across EdDSA and ES256`() =
        runBlocking {
            val rig = CoseRig()
            for ((didStr, alg) in listOf("did:example:cose-ed" to Algorithm.Ed25519, "did:example:cose-es256" to Algorithm.P256)) {
                val (issuerDoc, issuerKeyId) = rig.createDid(didStr, alg)
                val vc =
                    rig.engine.issue(
                        IssuanceRequest(
                            format = ProofSuiteId.VC_COSE,
                            issuer = Issuer.IriIssuer(Iri(issuerDoc.id.value)),
                            issuerKeyId = issuerKeyId,
                            credentialSubject =
                                CredentialSubject(
                                    id = Iri("did:example:sub"),
                                    claims =
                                        mapOf(
                                            "license" to JsonPrimitive("A1"),
                                        ),
                                ),
                            type = listOf(CredentialType.fromString("VerifiableCredential")),
                            validUntil = Clock.System.now() + 24.hours,
                        ),
                    )

                val proof = assertIs<CredentialProof.CoseProof>(vc.proof)
                assertEquals(CredentialConstants.MediaTypes.VC_COSE, proof.mediaType)
                // CBOR Tag 18 (major type 6, value 18 -> 0xD2)
                assertEquals(0xD2.toByte(), proof.coseSign1[0], "COSE_Sign1 must start with CBOR Tag 18 (0xD2)")

                val verified = rig.engine.verify(vc, VerificationOptions(checkRevocation = false))
                assertIs<VerificationResult.Valid>(verified, "Expected Valid for ${alg.name}, got $verified")

                // Flipping a byte in COSE_Sign1 must fail verification
                val corrupted = proof.coseSign1.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }
                val tamperedVc = vc.copy(proof = proof.copy(coseSign1 = corrupted))
                assertIs<VerificationResult.Invalid>(rig.engine.verify(tamperedVc, VerificationOptions(checkRevocation = false)))
            }
        }

    @Test
    fun `creates vp+cose presentation with EnvelopedVerifiableCredential`() =
        runBlocking {
            val rig = CoseRig()
            val (issuerDoc, issuerKeyId) = rig.createDid("did:example:cose-iss", Algorithm.Ed25519)
            val (holderDoc, holderKeyId) = rig.createDid("did:example:cose-hold", Algorithm.Ed25519)

            val vc =
                rig.engine.issue(
                    IssuanceRequest(
                        format = ProofSuiteId.VC_COSE,
                        issuer = Issuer.IriIssuer(Iri(issuerDoc.id.value)),
                        issuerKeyId = issuerKeyId,
                        credentialSubject =
                            CredentialSubject(
                                id = Iri(holderDoc.id.value),
                                claims = mapOf("role" to JsonPrimitive("Pilot")),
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
                                    challenge = "cose-nonce"
                                },
                        ),
                )
            val vpProof = assertIs<CredentialProof.CoseProof>(vp.proof)
            assertEquals(CredentialConstants.MediaTypes.VP_COSE, vpProof.mediaType)
            assertEquals(0xD2.toByte(), vpProof.coseSign1[0])
            assertEquals(1, vp.envelopedCredentials.size)
            assertTrue(
                vp.envelopedCredentials
                    .first()
                    .id
                    .startsWith("data:application/vc+cose;base64,"),
            )
        }
}
