package org.trustweave.credential.internal

import com.apicatalog.jsonld.JsonLdError
import com.apicatalog.jsonld.JsonLdErrorCode
import com.apicatalog.jsonld.document.Document
import com.apicatalog.jsonld.document.JsonDocument
import com.apicatalog.jsonld.loader.DocumentLoader
import com.apicatalog.jsonld.loader.DocumentLoaderOptions
import okhttp3.Request
import org.trustweave.core.net.readBodyBounded
import org.trustweave.core.net.ssrfGuardedOkHttpClient
import java.io.StringReader
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/**
 * Offline-first JSON-LD context loader for canonicalization.
 *
 * **Security rationale:** JSON-LD canonicalization resolves every `@context` URL of a
 * document. Fetching contexts over the network at signing/verification time is both a
 * determinism hazard (a changed remote context silently changes the signed bytes) and an
 * SSRF/availability hazard. This loader therefore:
 *
 * 1. Serves the core W3C credential and security-suite contexts from classpath resources
 *    bundled with this module (see `org/trustweave/credential/contexts/`).
 * 2. Allows additional contexts to be registered programmatically via [registerContext]
 *    (e.g. issuer-specific claim vocabularies).
 * 3. **Disables remote context fetching by default.** It can be re-enabled explicitly by
 *    setting the system property [ALLOW_REMOTE_CONTEXTS_PROPERTY] to `true`. Even then only
 *    `https:` URLs are fetched; plain `http:` additionally requires
 *    [ALLOW_HTTP_CONTEXTS_PROPERTY], and every other scheme (`file:`, `jar:`, ...) is refused.
 *    Fetched contexts are kept in a bounded in-memory LRU cache ([REMOTE_CACHE_MAX_ENTRIES]).
 *
 * The bundled context files are the **official, unmodified W3C context documents**
 * (JSON-LD 1.1). They are processed by titanium-json-ld, a conformant JSON-LD 1.1
 * processor, so the canonical N-Quads produced here are interoperable with other
 * conformant verifiers.
 */
internal object JsonLdContextLoader {
    /**
     * System property that re-enables remote JSON-LD context fetching when set to `true`.
     * Disabled by default for security.
     */
    const val ALLOW_REMOTE_CONTEXTS_PROPERTY = "org.trustweave.credential.jsonld.allowRemoteContexts"

    /**
     * System property that additionally allows plain `http:` context URLs when remote fetching
     * is enabled. Off by default: an unauthenticated context fetch lets a network attacker
     * change the canonicalized bytes.
     */
    const val ALLOW_HTTP_CONTEXTS_PROPERTY = "org.trustweave.credential.jsonld.allowHttpContexts"

    /** Maximum number of remotely fetched contexts kept in memory. */
    const val REMOTE_CACHE_MAX_ENTRIES = 64

    private const val RESOURCE_BASE = "/org/trustweave/credential/contexts"

    private val bundledContextResources: Map<String, String> =
        mapOf(
            CredentialConstants.VcContexts.VC_1_1 to "$RESOURCE_BASE/credentials-v1.jsonld",
            CredentialConstants.VcContexts.VC_2_0 to "$RESOURCE_BASE/credentials-v2.jsonld",
            CredentialConstants.SecuritySuites.ED25519_2020_V1 to "$RESOURCE_BASE/ed25519-2020-v1.jsonld",
            CredentialConstants.SecuritySuites.JSON_WEB_SIGNATURE_2020_V1 to "$RESOURCE_BASE/jws-2020-v1.jsonld",
            CredentialConstants.SecuritySuites.DATA_INTEGRITY_V2 to "$RESOURCE_BASE/data-integrity-v2.jsonld",
            "https://www.w3.org/ns/cid/v1" to "$RESOURCE_BASE/cid-v1.jsonld",
        )

    private val bundledContexts: Map<String, Document> by lazy {
        bundledContextResources.mapValues { (url, resourcePath) ->
            val stream =
                JsonLdContextLoader::class.java.getResourceAsStream(resourcePath)
                    ?: throw IllegalStateException(
                        "Bundled JSON-LD context resource not found on classpath: $resourcePath (for $url)",
                    )
            stream.use { input ->
                JsonDocument.of(input).also { it.documentUrl = URI.create(url) }
            }
        }
    }

    private val registeredContexts = ConcurrentHashMap<String, Document>()

    /**
     * Register an additional JSON-LD context document so it can be resolved offline.
     *
     * Use this for issuer-specific claim vocabularies referenced from credential
     * `@context` arrays. Registration is process-wide.
     *
     * @param url The context URL exactly as it appears in `@context`
     * @param contextJson The full JSON context document as a string
     */
    fun registerContext(
        url: String,
        contextJson: String,
    ) {
        registeredContexts[url] =
            JsonDocument.of(StringReader(contextJson)).also {
                it.documentUrl = URI.create(url)
            }
    }

    /**
     * Create a [DocumentLoader] that resolves bundled and registered contexts offline
     * and refuses remote fetching unless explicitly enabled.
     */
    fun createDocumentLoader(): DocumentLoader = OfflineFirstDocumentLoader

    private fun isRemoteLoadingAllowed(): Boolean =
        System.getProperty(ALLOW_REMOTE_CONTEXTS_PROPERTY)?.equals("true", ignoreCase = true) == true

    private fun isHttpAllowed(): Boolean = System.getProperty(ALLOW_HTTP_CONTEXTS_PROPERTY)?.equals("true", ignoreCase = true) == true

    private const val MAX_REMOTE_CONTEXT_BYTES = 1024L * 1024L

    private val ssrfHttpClient by lazy { ssrfGuardedOkHttpClient() }

    private object SsrfSafeRemoteDocumentLoader : DocumentLoader {
        override fun loadDocument(
            url: URI,
            options: DocumentLoaderOptions,
        ): Document {
            val request =
                Request
                    .Builder()
                    .url(url.toString())
                    .header("Accept", "application/ld+json, application/json;q=0.9")
                    .get()
                    .build()
            try {
                ssrfHttpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw JsonLdError(
                            JsonLdErrorCode.LOADING_REMOTE_CONTEXT_FAILED,
                            "Failed to fetch remote JSON-LD context '$url': HTTP ${response.code}",
                        )
                    }
                    val body =
                        response.readBodyBounded(MAX_REMOTE_CONTEXT_BYTES)
                            ?: throw JsonLdError(
                                JsonLdErrorCode.LOADING_REMOTE_CONTEXT_FAILED,
                                "Empty response body for remote JSON-LD context '$url'",
                            )
                    return JsonDocument.of(StringReader(body)).also { it.documentUrl = url }
                }
            } catch (e: JsonLdError) {
                throw e
            } catch (e: Exception) {
                throw JsonLdError(
                    JsonLdErrorCode.LOADING_REMOTE_CONTEXT_FAILED,
                    "Failed to fetch remote JSON-LD context '$url': ${e.message}",
                    e,
                )
            }
        }
    }

    /** Loader used for permitted remote fetches; replaceable in tests. */
    @Volatile
    internal var remoteLoader: DocumentLoader = SsrfSafeRemoteDocumentLoader

    private val remoteCache =
        object : LinkedHashMap<String, Document>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Document>?): Boolean = size > REMOTE_CACHE_MAX_ENTRIES
        }

    /** Drops every cached remote context (tests, or after a context host rotation). */
    internal fun clearRemoteContextCache() {
        synchronized(remoteCache) { remoteCache.clear() }
    }

    internal fun remoteContextCacheSize(): Int = synchronized(remoteCache) { remoteCache.size }

    private fun loadRemote(
        url: URI,
        options: DocumentLoaderOptions,
    ): Document {
        val scheme = url.scheme?.lowercase()
        val permitted = scheme == "https" || (scheme == "http" && isHttpAllowed())
        if (!permitted) {
            throw JsonLdError(
                JsonLdErrorCode.LOADING_REMOTE_CONTEXT_FAILED,
                "Refusing to load JSON-LD context '$url': only https: URLs may be fetched" +
                    (if (scheme == "http") " (set -D$ALLOW_HTTP_CONTEXTS_PROPERTY=true to allow http:)" else "") +
                    ".",
            )
        }
        val key = url.toString()
        synchronized(remoteCache) { remoteCache[key] }?.let { return it }
        val document = remoteLoader.loadDocument(url, options)
        synchronized(remoteCache) { remoteCache[key] = document }
        return document
    }

    private object OfflineFirstDocumentLoader : DocumentLoader {
        override fun loadDocument(
            url: URI,
            options: DocumentLoaderOptions,
        ): Document {
            val key = url.toString()
            JsonLdContextLoader.bundledContexts[key]?.let { return it }
            JsonLdContextLoader.registeredContexts[key]?.let { return it }
            if (!JsonLdContextLoader.isRemoteLoadingAllowed()) {
                throw JsonLdError(
                    JsonLdErrorCode.LOADING_REMOTE_CONTEXT_FAILED,
                    "Remote JSON-LD context loading is disabled for security. Context '$url' is not " +
                        "bundled and has not been registered. Register it via " +
                        "JsonLdContexts.register(url, json) or set the system property " +
                        "-D${JsonLdContextLoader.ALLOW_REMOTE_CONTEXTS_PROPERTY}=true to allow remote fetching.",
                )
            }
            // Explicitly enabled remote loading: https only (http behind a second opt-in),
            // never file:/jar: or other local schemes, served from a bounded cache.
            return JsonLdContextLoader.loadRemote(url, options)
        }
    }
}
