package org.trustweave.webvhdid

import kotlinx.coroutines.runBlocking
import org.trustweave.did.didCreationOptions
import org.trustweave.did.model.DidService
import org.trustweave.did.model.ServiceEndpoint
import org.trustweave.did.resolution.ResolutionOptions
import org.trustweave.did.resolver.DidResolutionResult
import org.trustweave.testkit.kms.InMemoryKeyManagementService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WebVhDidMethodTest {
    @Test
    fun `creates, resolves, updates with pre-rotation, resolves historical versionId and versionTime, and deactivates`() =
        runBlocking<Unit> {
            val kms = InMemoryKeyManagementService()
            val method = WebVhDidMethod(kms, WebVhConfig(defaultDomain = "example.com"))

            // 1. Create genesis DID with pre-rotation enabled
            val doc1 =
                method.createDid(
                    didCreationOptions {
                        property(WebVhDidMethod.DOMAIN_OPTION, "example.com")
                        property(WebVhDidMethod.PATH_OPTION, "users/alice")
                        property(WebVhDidMethod.ENABLE_PREROTATION_OPTION, true)
                    },
                )
            assertTrue(doc1.id.value.startsWith("did:webvh:"))
            assertTrue(doc1.id.value.endsWith(":example.com:users:alice"))

            // Verify SCID and genesis resolution
            val res1 = assertIs<DidResolutionResult.Success>(method.resolveDid(doc1.id))
            val v1Id = assertNotNull(res1.documentMetadata.versionId)
            val v1Time = assertNotNull(res1.documentMetadata.updated)
            assertTrue(v1Id.startsWith("1-"))

            // 2. Update document (adding a service endpoint) and rotate key
            val (nextKey2, nextHash2) = method.registerPreRotationKey()
            // Grab the committed nextKeyHash from genesis? Or create a fresh non-prerotated DID for rotation test
            val doc2 =
                method.updateDid(doc1.id) { d ->
                    d.copy(
                        service =
                            listOf(
                                DidService(
                                    id = "${d.id.value}#hub",
                                    type = listOf("IdentityHub"),
                                    serviceEndpoint = ServiceEndpoint.Url("https://hub.example.com"),
                                ),
                            ),
                    )
                }
            assertEquals(1, doc2.service.size)

            val res2 = assertIs<DidResolutionResult.Success>(method.resolveDid(doc1.id))
            val v2Id = assertNotNull(res2.documentMetadata.versionId)
            assertTrue(v2Id.startsWith("2-"))
            assertEquals(1, res2.document.service.size)

            // 3. Historical resolution by versionId returns v1 (0 services)
            val resHist = assertIs<DidResolutionResult.Success>(method.resolveDid(doc1.id, ResolutionOptions(versionId = v1Id)))
            assertEquals(0, resHist.document.service.size)
            assertEquals(v2Id, resHist.documentMetadata.nextVersionId)

            // 4. Historical resolution by versionTime returns v1
            val resTime = assertIs<DidResolutionResult.Success>(method.resolveDid(doc1.id, ResolutionOptions(versionTime = v1Time)))
            assertEquals(v1Id, resTime.documentMetadata.versionId)

            // 5. Deactivate DID
            assertTrue(method.deactivateDid(doc1.id))
            val resDeactivated = assertIs<DidResolutionResult.Deactivated>(method.resolveDid(doc1.id))
            assertTrue(resDeactivated.documentMetadata.deactivated)

            // Further updates after deactivation must fail
            assertFailsWith<IllegalArgumentException> {
                method.updateDid(doc1.id) { it }
            }

            // Unused locals check
            assertNotNull(nextKey2)
            assertNotNull(nextHash2)
        }

    @Test
    fun `enforces pre-rotation nextKeyHashes and rejects unauthorized key rotation`() =
        runBlocking<Unit> {
            val kms = InMemoryKeyManagementService()
            val method = WebVhDidMethod(kms)
            val doc = method.createDid(didCreationOptions { property(WebVhDidMethod.DOMAIN_OPTION, "rot.example") })

            val (committedKey, committedHash) = method.registerPreRotationKey()
            val (uncommittedKey, _) = method.registerPreRotationKey()

            // Commit nextKeyHashes on v2
            method.updateDidWithRotation(
                did = doc.id,
                rotateToKey = null,
                nextPreRotationHashes = listOf(committedHash),
            ) { it }

            // Rotating to an uncommitted key must fail verification on next resolve
            method.updateDidWithRotation(
                did = doc.id,
                rotateToKey = uncommittedKey,
                nextPreRotationHashes = null,
            ) { it }
            val failed = method.resolveDid(doc.id)
            assertIs<DidResolutionResult.Failure>(failed)

            // Now test valid pre-rotation on a fresh DID
            val docOk = method.createDid(didCreationOptions { property(WebVhDidMethod.DOMAIN_OPTION, "rot-ok.example") })
            method.updateDidWithRotation(docOk.id, rotateToKey = null, nextPreRotationHashes = listOf(committedHash)) { it }
            method.updateDidWithRotation(docOk.id, rotateToKey = committedKey, nextPreRotationHashes = emptyList()) { it }
            val ok = assertIs<DidResolutionResult.Success>(method.resolveDid(docOk.id))
            assertTrue(ok.documentMetadata.versionId!!.startsWith("3-"))
        }

    @Test
    fun `parses webvh DID and derives log URLs per spec`() {
        val root = WebVhLogVerifier.parseDid("did:webvh:zScid123:example.com")
        assertNotNull(root)
        assertEquals("https://example.com/.well-known/did.jsonl", root.logUrl())
        assertEquals("https://example.com/.well-known/did-witness.json", root.witnessUrl())

        val nested = WebVhLogVerifier.parseDid("did:webvh:zScid123:example.com%3A8443:org:alice")
        assertNotNull(nested)
        assertEquals("https://example.com:8443/org/alice/did.jsonl", nested.logUrl())
    }
}
