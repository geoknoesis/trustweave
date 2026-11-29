package org.trustweave.celdid

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.trustweave.did.model.DidService
import org.trustweave.did.model.ServiceEndpoint
import org.trustweave.did.resolver.DidResolutionResult
import org.trustweave.testkit.kms.InMemoryKeyManagementService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CelDidMethodTest {
    @Test
    fun `creates, updates, verifies hash-chained CEL log, and deactivates did_cel`() =
        runBlocking {
            val kms = InMemoryKeyManagementService()
            val method = CelDidMethod(kms)

            val doc1 = method.createDid()
            assertTrue(doc1.id.value.startsWith("did:cel:z"))
            val res1 = assertIs<DidResolutionResult.Success>(method.resolveDid(doc1.id))
            assertEquals(doc1.id, res1.document.id)

            val doc2 =
                method.updateDid(doc1.id) { d ->
                    d.copy(
                        service =
                            listOf(
                                DidService(
                                    id = "${d.id.value}#svc",
                                    type = listOf("LinkedDomains"),
                                    serviceEndpoint = ServiceEndpoint.Url("https://cel.example"),
                                ),
                            ),
                    )
                }
            assertEquals(1, doc2.service.size)
            val log = method.exportLog(doc1.id)!!
            assertEquals(2, log.events.size)
            assertEquals(CelEventType.CREATE, log.events[0].type)
            assertEquals(CelEventType.UPDATE, log.events[1].type)

            assertTrue(method.deactivateDid(doc1.id))
            assertIs<DidResolutionResult.Deactivated>(method.resolveDid(doc1.id))
        }

    @Test
    fun `builds and verifies VCDM 2_1 post-hoc integrity attestation via relatedResource digests`() {
        val pdfBytes = "Official signed PDF report bytes".toByteArray(Charsets.UTF_8)
        val uri = "https://archive.example/reports/2026-q4.pdf"
        val attestation =
            PostHocAttestationProfile.buildAttestation(
                issuerDid = "did:cel:zAttester",
                artifactUri = uri,
                artifactBytes = pdfBytes,
                mediaType = "application/pdf",
                attestationClaims = mapOf("auditor" to JsonPrimitive("GeoKnoesis Audit")),
            )

        assertTrue(attestation.isVc21)
        assertTrue(PostHocAttestationProfile.verifyArtifactIntegrity(attestation, uri, pdfBytes))
        assertFalse(PostHocAttestationProfile.verifyArtifactIntegrity(attestation, uri, "tampered".toByteArray()))
    }
}
