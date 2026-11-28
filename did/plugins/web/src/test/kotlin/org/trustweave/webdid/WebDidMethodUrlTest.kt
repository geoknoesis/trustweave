package org.trustweave.webdid

import okhttp3.OkHttpClient
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.trustweave.testkit.kms.InMemoryKeyManagementService
import kotlin.test.assertEquals

/**
 * Tests for the W3C did:web DID-to-URL transformation:
 * - bare domain → /.well-known/did.json
 * - path-based → {path}/did.json (well-known is ONLY for bare domains)
 * - percent-encoded ports in the host segment
 */
class WebDidMethodUrlTest {
    private val method = WebDidMethod(InMemoryKeyManagementService(), OkHttpClient())

    @Test
    fun `dot-dot path segments are rejected`() {
        // "https://example.com/" + "../../admin/did.json" resolves to a path the DID never named.
        // The host is unchanged, so an SSRF host guard does not see this - the escape is within
        // the same origin, reaching an endpoint the DID subject does not control.
        assertThrows<IllegalArgumentException> {
            method.getDocumentUrl("did:web:example.com:..:..:admin")
        }
    }

    @Test
    fun `single-dot path segments are rejected`() {
        assertThrows<IllegalArgumentException> {
            method.getDocumentUrl("did:web:example.com:.:user")
        }
    }

    @Test
    fun `percent-encoded dot-dot path segments are rejected`() {
        // Rejection must happen after percent-decoding, or %2E%2E walks straight past it.
        assertThrows<IllegalArgumentException> {
            method.getDocumentUrl("did:web:example.com:%2E%2E:admin")
        }
    }

    @Test
    fun `backslash in a path segment is rejected because HTTP clients read it as a slash`() {
        // OkHttp treats "\\" as "/" and then normalises "..", so x\..\y would walk the URL.
        assertThrows<IllegalArgumentException> {
            method.getDocumentUrl("did:web:example.com:x%5C..%5Cy")
        }
    }

    @Test
    fun `lowercase and mixed-case percent-encoded dot segments are rejected`() {
        for (did in listOf("did:web:example.com:%2e%2e:admin", "did:web:example.com:%2E.:admin", "did:web:example.com:.%2e:admin")) {
            assertThrows<IllegalArgumentException>(did) { method.getDocumentUrl(did) }
        }
    }

    @Test
    fun `lowercase percent-encoded backslash and encoded slash segments are rejected`() {
        for (did in listOf("did:web:example.com:x%5c..%5cy", "did:web:example.com:a%2Fb", "did:web:example.com:a%2fb")) {
            assertThrows<IllegalArgumentException>(did) { method.getDocumentUrl(did) }
        }
    }

    @Test
    fun `double-encoded dot segments never decode into a traversal`() {
        // %252E%252E decodes once to the literal text "%2E%2E", which is an ordinary segment and not "..".
        val url = runCatching { method.getDocumentUrl("did:web:example.com:%252E%252E:admin") }
        url.onSuccess { assertEquals(false, it.contains("/../"), it) }
    }

    @Test
    fun `empty path segments are rejected`() {
        assertThrows<IllegalArgumentException> { method.getDocumentUrl("did:web:example.com::admin") }
        assertThrows<IllegalArgumentException> { method.getDocumentUrl("did:web:example.com:user:") }
    }

    @Test
    fun `bare domain resolves to well-known location`() {
        assertEquals(
            "https://example.com/.well-known/did.json",
            method.getDocumentUrl("did:web:example.com"),
        )
    }

    @Test
    fun `path-based did uses path plus did json without well-known`() {
        assertEquals(
            "https://example.com/user/alice/did.json",
            method.getDocumentUrl("did:web:example.com:user:alice"),
        )
    }

    @Test
    fun `single path segment`() {
        assertEquals(
            "https://w3c-ccg.github.io/user/did.json",
            method.getDocumentUrl("did:web:w3c-ccg.github.io:user"),
        )
    }

    @Test
    fun `percent-encoded port on bare domain`() {
        assertEquals(
            "https://example.com:8080/.well-known/did.json",
            method.getDocumentUrl("did:web:example.com%3A8080"),
        )
    }

    @Test
    fun `percent-encoded port with path`() {
        assertEquals(
            "https://example.com:8080/user/did.json",
            method.getDocumentUrl("did:web:example.com%3A8080:user"),
        )
    }

    @Test
    fun `non did-web identifier is rejected`() {
        assertThrows<IllegalArgumentException> {
            method.getDocumentUrl("did:key:z6MkhaXgBZDvotDkL5257faiztiGiC2QtKLGpbnnEGta2doK")
        }
    }

    // ── Security: percent-decoding must not introduce URL metacharacters ──

    @Test
    fun `percent-encoded userinfo at-sign in host is rejected`() {
        // Would otherwise build https://foo@evil.com/... — actual fetch host is evil.com
        assertThrows<IllegalArgumentException> {
            method.getDocumentUrl("did:web:foo%40evil.com")
        }
    }

    @Test
    fun `percent-encoded backslash in host is rejected`() {
        // OkHttp treats a backslash in the authority like a slash, java.net.URL does not.
        assertThrows<IllegalArgumentException> {
            method.getDocumentUrl("did:web:evil.com%5C@good.com")
        }
        assertThrows<IllegalArgumentException> {
            method.getDocumentUrl("did:web:good.com%5Cevil.com")
        }
    }

    @Test
    fun `percent-encoded slash in path segment is rejected`() {
        // Would otherwise inject extra path levels: https://example.com/path/../etc/did.json
        assertThrows<IllegalArgumentException> {
            method.getDocumentUrl("did:web:example.com:path%2F..%2Fetc")
        }
    }

    @Test
    fun `percent-encoded slash in host is rejected`() {
        assertThrows<IllegalArgumentException> {
            method.getDocumentUrl("did:web:evil.com%2Fexample.com")
        }
    }

    @Test
    fun `percent-encoded question mark in path segment is rejected`() {
        assertThrows<IllegalArgumentException> {
            method.getDocumentUrl("did:web:example.com:user%3Fadmin=true")
        }
    }

    @Test
    fun `percent-encoded hash in path segment is rejected`() {
        assertThrows<IllegalArgumentException> {
            method.getDocumentUrl("did:web:example.com:user%23frag")
        }
    }

    @Test
    fun `percent-encoded whitespace in host is rejected`() {
        assertThrows<IllegalArgumentException> {
            method.getDocumentUrl("did:web:exa%20mple.com")
        }
    }

    @Test
    fun `percent-encoded control character in path segment is rejected`() {
        assertThrows<IllegalArgumentException> {
            method.getDocumentUrl("did:web:example.com:user%0Aalice")
        }
    }

    @Test
    fun `literal at-sign in path segment is allowed`() {
        assertEquals(
            "https://example.com/user@org/did.json",
            method.getDocumentUrl("did:web:example.com:user%40org"),
        )
    }

    // ── Empty method-specific-id segments ──

    @Test
    fun `trailing empty segment is rejected`() {
        assertThrows<IllegalArgumentException> {
            method.getDocumentUrl("did:web:example.com:")
        }
    }

    @Test
    fun `embedded empty segment is rejected`() {
        assertThrows<IllegalArgumentException> {
            method.getDocumentUrl("did:web:example.com::user")
        }
    }

    @Test
    fun `multiple colons in decoded host are rejected`() {
        assertThrows<IllegalArgumentException> {
            method.getDocumentUrl("did:web:example.com%3A8080%3A9090")
        }
    }

    @Test
    fun `invalid or out-of-range ports in decoded host are rejected`() {
        for (did in listOf(
            "did:web:example.com%3A0",
            "did:web:example.com%3A65536",
            "did:web:example.com%3Aabc",
            "did:web:example.com%3A",
        )) {
            assertThrows<IllegalArgumentException>(did) { method.getDocumentUrl(did) }
        }
    }

    @Test
    fun `non-RFC-1123 hostnames are rejected`() {
        for (did in listOf(
            "did:web:-bad.example.com",
            "did:web:bad-.example.com",
            "did:web:bad..example.com",
            "did:web:bad_host.example.com",
        )) {
            assertThrows<IllegalArgumentException>(did) { method.getDocumentUrl(did) }
        }
    }

    @Test
    fun `percent-encoded whitespace in path segment is rejected`() {
        assertThrows<IllegalArgumentException> {
            method.getDocumentUrl("did:web:example.com:user%20alice")
        }
    }
}
