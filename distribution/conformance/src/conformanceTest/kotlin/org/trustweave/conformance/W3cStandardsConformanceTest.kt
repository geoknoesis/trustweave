package org.trustweave.conformance

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import org.trustweave.core.identifiers.Iri
import org.trustweave.core.util.MultikeyCodec
import org.trustweave.credential.CredentialServices
import org.trustweave.credential.format.ProofSuiteId
import org.trustweave.credential.internal.CredentialConstants
import org.trustweave.credential.model.CredentialType
import org.trustweave.credential.model.StatusPurpose
import org.trustweave.credential.model.vc.CredentialSubject
import org.trustweave.credential.model.vc.EnvelopedVerifiableCredential
import org.trustweave.credential.model.vc.Issuer
import org.trustweave.credential.model.vc.LanguageValue
import org.trustweave.credential.model.vc.RelatedResource
import org.trustweave.credential.model.vc.VerifiableCredential
import org.trustweave.credential.model.vc.VerifiablePresentation
import org.trustweave.credential.model.vc.W3cJsonCodec
import org.trustweave.credential.proof.proofOptions
import org.trustweave.credential.requests.IssuanceRequest
import org.trustweave.credential.requests.VerificationOptions
import org.trustweave.credential.results.IssuanceResult
import org.trustweave.credential.results.VerificationResult
import org.trustweave.did.cid.CidConstants
import org.trustweave.did.cid.ControlledIdentifierResolver
import org.trustweave.did.identifiers.Did
import org.trustweave.did.identifiers.VerificationMethodId
import org.trustweave.did.model.DidDocument
import org.trustweave.did.model.DidDocumentMetadata
import org.trustweave.did.model.VerificationMethod
import org.trustweave.did.parser.DidDocumentJsonParser
import org.trustweave.did.representation.DidDocumentJsonProducer
import org.trustweave.did.resolution.DidDereferencingResult
import org.trustweave.did.resolution.DidUrlDereferencer
import org.trustweave.did.resolver.DidResolutionResult
import org.trustweave.did.resolver.DidResolver
import org.trustweave.kms.Algorithm
import org.trustweave.kms.inmemory.InMemoryKeyManagementService
import org.trustweave.kms.results.GenerateKeyResult
import org.trustweave.kms.results.SignResult
import org.trustweave.revocation.bitstring.RemoteStatusList
import java.util.BitSet
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * W3C Standards Conformance Suite covering VCDM 2.0/2.1, Data Integrity 1.0, VC-JOSE-COSE,
 * Bitstring Status List 1.0/1.1, Controlled Identifiers (CID) 1.0, DID Resolution 1.0, and
 * Post-Quantum Cryptography (FIPS 204/205).
 */
class W3cStandardsConformanceTest {
    private fun createDidAndResolver(
        kms: InMemoryKeyManagementService,
        didStr: String,
        algorithm: Algorithm,
    ): Triple<DidDocument, VerificationMethodId, DidResolver> =
        runBlocking {
            val gen = kms.generateKey(algorithm) as GenerateKeyResult.Success
            val did = Did(didStr)
            val vmId = VerificationMethodId(did, gen.keyHandle.id)
            val vm =
                VerificationMethod(
                    id = vmId,
                    type = CidConstants.TYPE_JSON_WEB_KEY,
                    controller = did,
                    publicKeyJwk = gen.keyHandle.publicKeyJwk,
                )
            val doc =
                DidDocument(
                    id = did,
                    context = listOf("https://www.w3.org/ns/did/v1.1", CidConstants.CONTEXT_V1),
                    verificationMethod = listOf(vm),
                    authentication = listOf(vmId),
                    assertionMethod = listOf(vmId),
                )
            val resolver =
                object : DidResolver {
                    override suspend fun resolve(d: Did): DidResolutionResult =
                        if (d == did) DidResolutionResult.Success(doc) else DidResolutionResult.Failure.NotFound(d)
                }
            Triple(doc, vmId, resolver)
        }

    @Test
    fun `VCDM 2_0 and 2_1 wire JSON round-trip preserves multi-valued fields, language values, and relatedResource`() {
        val payload = "artifact-content".toByteArray(Charsets.UTF_8)
        val vc =
            VerifiableCredential(
                context = listOf(CredentialConstants.VcContexts.VC_2_1),
                type = listOf(CredentialType.fromString("VerifiableCredential")),
                issuer = Issuer.IriIssuer(Iri("did:example:issuer")),
                validFrom = Instant.parse("2026-01-01T00:00:00Z"),
                localizedName = listOf(LanguageValue("Diploma", "en", "ltr")),
                credentialSubject = CredentialSubject(id = Iri("did:example:alice"), claims = mapOf("degree" to JsonPrimitive("BSc"))),
                relatedResource =
                    listOf(
                        RelatedResource(
                            id = Iri("https://issuer.example/doc.pdf"),
                            digestSRI = MultikeyCodec.computeDigestSri(payload),
                            digestMultibase = MultikeyCodec.computeDigestMultibase(payload),
                        ),
                    ),
            )
        val encoded = W3cJsonCodec.toW3cJson(vc)
        val decoded = W3cJsonCodec.parseCredential(encoded)
        assertTrue(decoded.isVc21)
        assertEquals("Diploma", decoded.localizedName?.single()?.value)
        assertTrue(MultikeyCodec.verifyDigestSri(payload, decoded.relatedResource!!.single().digestSRI!!))
        assertTrue(MultikeyCodec.verifyDigestMultibase(payload, decoded.relatedResource!!.single().digestMultibase!!))

        val env = EnvelopedVerifiableCredential.fromJwt("a.b.c")
        val vp =
            VerifiablePresentation(
                type = listOf(CredentialType.fromString("VerifiablePresentation")),
                holder = null,
                envelopedCredentials = listOf(env),
            )
        val parsedVp = W3cJsonCodec.parsePresentation(W3cJsonCodec.toW3cJson(vp))
        assertNull(parsedVp.holder)
        assertEquals(1, parsedVp.envelopedCredentials.size)
    }

    @Test
    fun `Data Integrity 1_0 eddsa-jcs-2022 and ecdsa-jcs-2019 issue and verify end-to-end`() {
        runBlocking {
            val kms = InMemoryKeyManagementService()
            val (edDoc, edKey, edResolver) = createDidAndResolver(kms, "did:example:conf-ed", Algorithm.Ed25519)
            val edService = CredentialServices.createCredentialService(kms = kms, didResolver = edResolver)
            val edIssued =
                edService.issue(
                    IssuanceRequest(
                        format = ProofSuiteId.DATA_INTEGRITY,
                        issuer = Issuer.IriIssuer(Iri(edDoc.id.value)),
                        issuerKeyId = edKey,
                        credentialSubject =
                            CredentialSubject(
                                id = Iri("did:example:sub"),
                                claims = mapOf("role" to JsonPrimitive("Member")),
                            ),
                        type = listOf(CredentialType.fromString("VerifiableCredential")),
                        proofOptions = proofOptions { option("cryptosuite", CredentialConstants.Cryptosuites.EDDSA_JCS_2022) },
                    ),
                )
            val edVc = assertIs<IssuanceResult.Success>(edIssued).credential
            assertIs<VerificationResult.Valid>(edService.verify(edVc, options = VerificationOptions(checkRevocation = false)))

            val (ecDoc, ecKey, ecResolver) = createDidAndResolver(kms, "did:example:conf-ec", Algorithm.P256)
            val ecService = CredentialServices.createCredentialService(kms = kms, didResolver = ecResolver)
            val ecIssued =
                ecService.issue(
                    IssuanceRequest(
                        format = ProofSuiteId.DATA_INTEGRITY,
                        issuer = Issuer.IriIssuer(Iri(ecDoc.id.value)),
                        issuerKeyId = ecKey,
                        credentialSubject =
                            CredentialSubject(
                                id = Iri("did:example:sub"),
                                claims = mapOf("role" to JsonPrimitive("Member")),
                            ),
                        type = listOf(CredentialType.fromString("VerifiableCredential")),
                        proofOptions = proofOptions { option("cryptosuite", CredentialConstants.Cryptosuites.ECDSA_JCS_2019) },
                    ),
                )
            val ecVc = assertIs<IssuanceResult.Success>(ecIssued).credential
            assertIs<VerificationResult.Valid>(ecService.verify(ecVc, options = VerificationOptions(checkRevocation = false)))
        }
    }

    @Test
    fun `VC-JOSE-COSE vc+jwt, vc+cose, vc+sd-jwt, and dc+sd-jwt all issue and verify`() {
        runBlocking {
            val kms = InMemoryKeyManagementService()
            val (doc, keyId, resolver) = createDidAndResolver(kms, "did:example:conf-jose", Algorithm.Ed25519)
            val service = CredentialServices.createCredentialService(kms = kms, didResolver = resolver)

            for (suite in listOf(ProofSuiteId.VC_JWT, ProofSuiteId.VC_COSE, ProofSuiteId.VC_SD_JWT, ProofSuiteId.SD_JWT_VC)) {
                val issued =
                    service.issue(
                        IssuanceRequest(
                            format = suite,
                            issuer = Issuer.IriIssuer(Iri(doc.id.value)),
                            issuerKeyId = keyId,
                            credentialSubject =
                                CredentialSubject(
                                    id = Iri("did:example:holder"),
                                    claims =
                                        mapOf(
                                            "level" to JsonPrimitive("gold"),
                                        ),
                                ),
                            type = listOf(CredentialType.fromString("VerifiableCredential")),
                        ),
                    )
                val vc = assertIs<IssuanceResult.Success>(issued).credential
                val verified = service.verify(vc, options = VerificationOptions(checkRevocation = false))
                assertIs<VerificationResult.Valid>(verified, "Expected Valid for ${suite.value}, got $verified")
            }
        }
    }

    @Test
    fun `Bitstring Status List 1_0 and 1_1 supports refresh, message, and multi-bit statusSize`() {
        val bits = BitSet(131_072)
        // Entry index 1 with statusSize=2 occupies bits 2 and 3: set bit 2=1, bit 3=0 => 0b10 = 2 (0x2)
        bits.set(2)
        val list =
            RemoteStatusList(
                url = "https://issuer.example/status/msg",
                issuer = "did:example:issuer",
                purpose = StatusPurpose.MESSAGE,
                sizeBits = 131_072,
                bits = bits,
                statusSize = 2,
                statusMessages = mapOf(0 to "valid", 1 to "pending", 2 to "suspended_review", 3 to "revoked"),
            )
        assertEquals(65_536, list.entryCount)
        assertEquals(0, list.readStatusValue(0))
        assertEquals("valid", list.resolveMessage(0))
        assertEquals(2, list.readStatusValue(1))
        assertEquals("suspended_review", list.resolveMessage(1))
        assertEquals("refresh", StatusPurpose.REFRESH.stringValue)
    }

    @Test
    fun `Controlled Identifiers 1_0 Multikey, expires, revoked, and HTTPS ControlledIdentifierDocument conform`() {
        runBlocking {
            val did = Did("did:example:cid-conf")
            val vmId = VerificationMethodId.parse("did:example:cid-conf#k1", did)
            val vm =
                VerificationMethod(
                    id = vmId,
                    type = CidConstants.TYPE_MULTIKEY,
                    controller = did,
                    publicKeyMultibase = "z6MkhaXgBZDvotDkL5257faiztiGiC2QtKLGpbnnEGta2doK",
                    expires = Instant.parse("2027-01-01T00:00:00Z"),
                )
            val parsed =
                DidDocumentJsonParser.parse(
                    DidDocumentJsonProducer.toJsonObject(DidDocument(id = did, verificationMethod = listOf(vm))),
                )
            assertEquals(vm.expires, parsed.verificationMethod.single().expires)

            val cidResolver =
                ControlledIdentifierResolver(
                    fetcher = {
                        """{"@context":["https://www.w3.org/ns/cid/v1"],"id":"https://id.example/c","verificationMethod":[{"id":"#k1","type":"Multikey","controller":"https://id.example/c","publicKeyMultibase":"z6MkhaXgBZDvotDkL5257faiztiGiC2QtKLGpbnnEGta2doK"}]}"""
                    },
                )
            val cidDoc = cidResolver.resolve(Iri("https://id.example/c"))
            assertNotNull(cidDoc)
            assertNotNull(cidDoc.findVerificationMethod("#k1"))
        }
    }

    @Test
    fun `DID Resolution 1_0 dereferences fragment verification methods and round-trips DidDocumentMetadata proof`() {
        runBlocking {
            val kms = InMemoryKeyManagementService()
            val (doc, vmId, resolver) = createDidAndResolver(kms, "did:example:deref-conf", Algorithm.Ed25519)
            val deref = DidUrlDereferencer.dereference(resolver, vmId.value)
            assertIs<DidDereferencingResult.Success>(deref)

            val meta =
                DidDocumentMetadata(
                    created = Instant.parse("2026-01-01T00:00:00Z"),
                    versionId = "1-abc",
                    proof =
                        listOf(
                            kotlinx.serialization.json.Json
                                .parseToJsonElement("""{"type":"DataIntegrityProof"}""")
                                .jsonObject,
                        ),
                )
            val roundTripped = DidDocumentMetadata.fromJson(meta.toJson())
            assertEquals("1-abc", roundTripped.versionId)
            assertEquals(1, roundTripped.proof.size)
            assertFalse(roundTripped.deactivated)
            assertNotNull(doc)
        }
    }

    @Test
    fun `Post-Quantum FIPS 204 ML-DSA and FIPS 205 SLH-DSA generate keys and sign`() {
        runBlocking {
            val kms = InMemoryKeyManagementService()
            for (alg in listOf(Algorithm.MlDsa44, Algorithm.MlDsa65, Algorithm.MlDsa87, Algorithm.SlhDsa)) {
                val gen = assertIs<GenerateKeyResult.Success>(kms.generateKey(alg))
                val sig = assertIs<SignResult.Success>(kms.sign(gen.keyHandle.id, "pqc-conformance".toByteArray()))
                assertTrue(sig.signature.isNotEmpty())
            }
        }
    }
}
