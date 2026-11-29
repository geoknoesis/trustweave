package org.trustweave.did.cid

import kotlinx.coroutines.runBlocking
import org.trustweave.core.identifiers.Iri
import org.trustweave.did.identifiers.Did
import org.trustweave.did.identifiers.VerificationMethodId
import org.trustweave.did.model.DidDocument
import org.trustweave.did.model.VerificationMethod
import org.trustweave.did.parser.DidDocumentJsonParser
import org.trustweave.did.representation.DidDocumentJsonProducer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class ControlledIdentifierTest {
    @Test
    fun `round trips VerificationMethod expires and revoked through producer and parser`() {
        val did = Did("did:example:cid-test")
        val vmId = VerificationMethodId.parse("did:example:cid-test#key-1", did)
        val expires = Instant.parse("2027-01-01T00:00:00Z")
        val revoked = Instant.parse("2026-06-01T00:00:00Z")
        val doc =
            DidDocument(
                id = did,
                verificationMethod =
                    listOf(
                        VerificationMethod(
                            id = vmId,
                            type = CidConstants.TYPE_MULTIKEY,
                            controller = did,
                            publicKeyMultibase = "z6MkhaXgBZDvotDkL5257faiztiGiC2QtKLGpbnnEGta2doK",
                            expires = expires,
                            revoked = revoked,
                        ),
                    ),
                assertionMethod = listOf(vmId),
            )

        val produced = DidDocumentJsonProducer.toJsonObject(doc)
        val parsed = DidDocumentJsonParser.parse(produced)
        val parsedVm = parsed.verificationMethod.single()
        assertEquals(CidConstants.TYPE_MULTIKEY, parsedVm.type)
        assertEquals(expires, parsedVm.expires)
        assertEquals(revoked, parsedVm.revoked)
        assertFalse(parsedVm.isExpiredOrRevokedAt(Instant.parse("2026-05-01T00:00:00Z")))
        assertTrue(parsedVm.isExpiredOrRevokedAt(Instant.parse("2026-06-01T00:00:00Z")))
        assertTrue(parsedVm.isExpiredOrRevokedAt(Instant.parse("2027-02-01T00:00:00Z")))
    }

    @Test
    fun `resolves HTTPS ControlledIdentifierDocument with Multikey and JsonWebKey methods`() =
        runBlocking {
            val cidJson =
                """
                {
                  "@context": ["https://www.w3.org/ns/cid/v1"],
                  "id": "https://issuer.example/controller.json",
                  "verificationMethod": [
                    {
                      "id": "#key-1",
                      "type": "Multikey",
                      "controller": "https://issuer.example/controller.json",
                      "publicKeyMultibase": "z6MkhaXgBZDvotDkL5257faiztiGiC2QtKLGpbnnEGta2doK",
                      "expires": "2028-01-01T00:00:00Z"
                    }
                  ],
                  "assertionMethod": ["#key-1"]
                }
                """.trimIndent()

            val resolver = ControlledIdentifierResolver(fetcher = { cidJson })
            val doc = resolver.resolve(Iri("https://issuer.example/controller.json"))
            assertNotNull(doc)
            assertEquals("https://issuer.example/controller.json", doc.id.value)
            assertEquals(listOf("https://issuer.example/controller.json#key-1"), doc.assertionMethod)
            val vm = doc.findVerificationMethod("#key-1")
            assertNotNull(vm)
            assertEquals("Multikey", vm.type)
            assertTrue(vm.isActiveAt(Instant.parse("2026-11-01T00:00:00Z")))
            assertFalse(vm.isActiveAt(Instant.parse("2029-01-01T00:00:00Z")))
        }
}
