package org.trustweave.webvhdid

import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import org.trustweave.did.base.ResolutionGuardedDns
import org.trustweave.did.didCreationOptions
import org.trustweave.did.model.DidService
import org.trustweave.did.model.ServiceEndpoint
import org.trustweave.did.resolution.ResolutionOptions
import org.trustweave.did.resolver.DidResolutionResult
import org.trustweave.testkit.kms.InMemoryKeyManagementService
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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

        // Non-HTTPS schemes must be rejected unless allowHttpForTesting = true
        assertFailsWith<IllegalArgumentException> { root.logUrl("http") }
        assertFailsWith<IllegalArgumentException> { root.logUrl("file") }
        assertFailsWith<IllegalArgumentException> { root.witnessUrl("http") }
        assertEquals("http://example.com/.well-known/did.jsonl", root.logUrl("http", allowHttpForTesting = true))
    }

    @Test
    fun `rejects IP literals, path traversal, double-encoding, and malformed webvh DIDs`() {
        val rejectedDids =
            listOf(
                // IP literals (IPv4, metadata, private, decimal, hex, IPv6)
                "did:webvh:zScid123:127.0.0.1",
                "did:webvh:zScid123:169.254.169.254",
                "did:webvh:zScid123:10.0.0.1",
                "did:webvh:zScid123:0.0.0.0",
                "did:webvh:zScid123:2130706433",
                "did:webvh:zScid123:0x7f000001",
                "did:webvh:zScid123:[::1]",
                "did:webvh:zScid123:%5B::1%5D",
                // Path traversal & dot-segments (literal and percent-encoded)
                "did:webvh:zScid123:example.com:..",
                "did:webvh:zScid123:example.com:users:..:admin",
                "did:webvh:zScid123:example.com:.",
                "did:webvh:zScid123:example.com:%2e%2e",
                "did:webvh:zScid123:example.com:users:%2E%2E:secret",
                // Double-percent encoding
                "did:webvh:zScid123:example.com:%252e%252e",
                "did:webvh:zScid123:example.com%253A8443",
                // Forbidden URL metacharacters (@, ?, #, /, \, whitespace)
                "did:webvh:zScid123:user%40evil.com",
                "did:webvh:zScid123:example.com:user@evil",
                "did:webvh:zScid123:example.com%3Fquery=1",
                "did:webvh:zScid123:example.com:path?foo=bar",
                "did:webvh:zScid123:example.com:path#frag",
                "did:webvh:zScid123:example.com:path%2Fescape",
                "did:webvh:zScid123:example.com:path%5Cescape",
                "did:webvh:zScid123:example.com:has space",
                // Invalid hostnames & ports & empty segments
                "did:webvh:zScid123:-bad.example.com",
                "did:webvh:zScid123:bad..example.com",
                "did:webvh:zScid123:example.com%3A99999",
                "did:webvh:zScid123:example.com%3A0",
                "did:webvh:zScid123:example.com:",
                "did:webvh:zScid123::example.com",
            )
        for (bad in rejectedDids) {
            assertNull(WebVhLogVerifier.parseDid(bad), "Expected malformed did:webvh to be rejected: $bad")
        }
    }

    @Test
    fun `DefaultHttpWebVhLogFetcher enforces SSRF protection, disables redirects and proxies, and caps body size`() =
        runBlocking<Unit> {
            val fetcher = DefaultHttpWebVhLogFetcher()

            // Verify OkHttpClient hardening invariants
            assertFalse(fetcher.client.followRedirects)
            assertFalse(fetcher.client.followSslRedirects)
            assertEquals(Proxy.NO_PROXY, fetcher.client.proxy)
            assertIs<ResolutionGuardedDns>(fetcher.client.dns)

            // Non-HTTPS URL rejected by default
            assertFailsWith<IllegalArgumentException> {
                fetcher.fetchLog("http://example.com/.well-known/did.jsonl")
            }

            // Userinfo URL rejected
            assertFailsWith<IllegalArgumentException> {
                fetcher.fetchLog("https://user:pass@example.com/.well-known/did.jsonl")
            }

            // Private / loopback / metadata / ULA / unspecified IP literals rejected before connecting
            val blockedUrls =
                listOf(
                    "https://127.0.0.1/.well-known/did.jsonl",
                    "https://10.0.0.1/.well-known/did.jsonl",
                    "https://172.16.0.1/.well-known/did.jsonl",
                    "https://192.168.1.1/.well-known/did.jsonl",
                    "https://169.254.169.254/latest/meta-data/",
                    "https://0.0.0.0/.well-known/did.jsonl",
                    "https://[::1]/.well-known/did.jsonl",
                    "https://[fc00::1]/.well-known/did.jsonl",
                    "https://[fe80::1]/.well-known/did.jsonl",
                )
            for (url in blockedUrls) {
                val ex =
                    assertFailsWith<IllegalArgumentException>("Expected SSRF guard to block $url") {
                        fetcher.fetchLog(url)
                    }
                assertTrue(ex.message!!.contains("SSRF guard", ignoreCase = true), "Unexpected message for $url: ${ex.message}")
            }

            // DNS-pinned rejection when a public-looking domain resolves to a private IP
            val poisonedDns =
                object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        listOf(InetAddress.getByAddress(byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 254.toByte())))
                }
            val pinnedFetcher = DefaultHttpWebVhLogFetcher(dns = poisonedDns)
            val dnsEx =
                assertFailsWith<IllegalArgumentException> {
                    pinnedFetcher.fetchLog("https://attacker.example/.well-known/did.jsonl")
                }
            assertTrue(dnsEx.message!!.contains("SSRF guard", ignoreCase = true))

            // Bounded body reader accepts <= 2 MiB and rejects > 2 MiB
            val cap = DefaultHttpWebVhLogFetcher.DEFAULT_MAX_RESPONSE_BYTES
            assertEquals(2 * 1024 * 1024, cap)
            val exactBytes = ByteArray(1024) { 'a'.code.toByte() }
            assertEquals(1024, DefaultHttpWebVhLogFetcher.readCapped(ByteArrayInputStream(exactBytes), 1024).size)
            val oversized = ByteArray(1025) { 'a'.code.toByte() }
            assertFailsWith<IllegalStateException> {
                DefaultHttpWebVhLogFetcher.readCapped(ByteArrayInputStream(oversized), 1024)
            }
        }
}
