package org.trustweave.webdid

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.trustweave.core.exception.TrustWeaveException
import org.trustweave.did.DidCreationOptions
import org.trustweave.did.KeyPurpose
import org.trustweave.did.base.AbstractWebDidMethod
import org.trustweave.did.base.DidMethodUtils
import org.trustweave.did.exception.DidException
import org.trustweave.did.identifiers.Did
import org.trustweave.did.model.DidDocument
import org.trustweave.did.resolver.DidResolutionResult
import org.trustweave.kms.KeyManagementService
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Implementation of did:web method per W3C specification.
 *
 * did:web resolves DID documents from HTTPS URLs:
 * - Format: `did:web:{domain}` or `did:web:{domain}:{path}`
 * - Bare domain: `did:web:example.com` → `https://example.com/.well-known/did.json`
 * - With path: `did:web:example.com:user:alice` → `https://example.com/user/alice/did.json`
 * - With port (percent-encoded): `did:web:example.com%3A8080:user` → `https://example.com:8080/user/did.json`
 *
 * **Example Usage:**
 * ```kotlin
 * val kms = InMemoryKeyManagementService()
 * val httpClient = OkHttpClient()
 * val config = WebDidConfig.default()
 * val method = WebDidMethod(kms, httpClient, config)
 *
 * // Create DID
 * val domain = "example.com"
 * val options = didCreationOptions {
 *     property("domain", domain)
 * }
 * val document = method.createDid(options)
 *
 * // Resolve DID
 * val result = method.resolveDid("did:web:example.com")
 * ```
 *
 * @see <a href="https://w3c-ccg.github.io/did-method-web/">W3C did:web Specification</a>
 */
class WebDidMethod internal constructor(
    kms: KeyManagementService,
    httpClient: OkHttpClient,
    private val config: WebDidConfig,
    ownsHttpClient: Boolean,
) : AbstractWebDidMethod("web", kms, httpClient, ownsHttpClient) {
    constructor(
        kms: KeyManagementService,
        httpClient: OkHttpClient,
        config: WebDidConfig = WebDidConfig.default(),
    ) : this(kms, httpClient, config, ownsHttpClient = false)
    companion object {
        /**
         * Default document path per W3C spec.
         */
        const val DEFAULT_DOCUMENT_PATH = "/.well-known/did.json"

        /**
         * Characters that must never appear in a percent-decoded HOST segment.
         * `:` is deliberately allowed (port separator, `%3A`).
         */
        private const val HOST_FORBIDDEN_CHARS = "@/\\?#"

        /**
         * Characters that must never appear in a percent-decoded PATH segment.
         * `@` is legal inside a URL path, so it is allowed here.
         */
        private const val PATH_FORBIDDEN_CHARS = "/\\?#"

        /**
         * RFC 1123 hostname label validation pattern (1..63 alphanumeric/hyphen chars, no leading/trailing hyphen).
         */
        private val RFC_1123_LABEL_REGEX = Regex("^[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?$")

        /**
         * Redirect hops followed when [WebDidConfig.followRedirects] is enabled. Each hop is
         * re-checked against the HTTPS requirement and the SSRF guard.
         */
        const val MAX_REDIRECTS = 5

        /**
         * [WebDidConfig.additionalProperties] key: how many seconds a cached document may be
         * served when the endpoint is unreachable. Absent or `0` (the default) disables the
         * offline fallback, so an unreachable endpoint fails resolution.
         */
        const val MAX_STALE_CACHE_SECONDS = "maxStaleCacheSeconds"

        /**
         * Creates a WebDidMethod with default configuration.
         *
         * When [httpClient] is omitted, an internal [OkHttpClient] is created and shut down
         * when [close] is called.
         */
        fun create(
            kms: KeyManagementService,
            httpClient: OkHttpClient? = null,
        ): WebDidMethod =
            if (httpClient != null) {
                WebDidMethod(kms, httpClient, WebDidConfig.default(), ownsHttpClient = false)
            } else {
                WebDidMethod(kms, OkHttpClient(), WebDidConfig.default(), ownsHttpClient = true)
            }
    }

    private val logger = org.slf4j.LoggerFactory.getLogger(WebDidMethod::class.java)

    /** [WebDidConfig.requireHttps] controls whether HTTPS is enforced for resolution and publishing. */
    override val requireHttps: Boolean
        get() = config.requireHttps

    /** [WebDidConfig.followRedirects] enables up to [MAX_REDIRECTS] manually checked hops. */
    override val maxRedirects: Int
        get() = if (config.followRedirects) MAX_REDIRECTS else 0

    /** Read from [WebDidConfig.additionalProperties] under [MAX_STALE_CACHE_SECONDS]. */
    override val maxStaleCacheAge: Duration
        get() = ((config.additionalProperties[MAX_STALE_CACHE_SECONDS] as? Number)?.toLong() ?: 0L).coerceAtLeast(0L).seconds

    /**
     * Bounds each resolution request by [WebDidConfig.timeoutSeconds] (OkHttp call timeout), on
     * top of whatever connect/read timeouts the supplied client already has.
     */
    override fun configureResolutionClient(builder: OkHttpClient.Builder) {
        if (config.timeoutSeconds > 0) {
            builder.callTimeout(config.timeoutSeconds.toLong(), TimeUnit.SECONDS)
        }
    }

    /**
     * Transforms a did:web identifier into its DID document URL per the W3C spec:
     * - `did:web:example.com` → `https://example.com/.well-known/did.json`
     * - `did:web:example.com:user:alice` → `https://example.com/user/alice/did.json`
     * - `did:web:example.com%3A8080:user` → `https://example.com:8080/user/did.json`
     *
     * The `/.well-known/` location applies ONLY to bare-domain DIDs; path-based DIDs
     * use `{path}/did.json`. Method-specific-id segments are percent-decoded before
     * URL construction, which is how ports are expressed (`%3A` → `:`).
     */
    public override fun getDocumentUrl(did: String): String {
        val (domain, pathSegments) = parseWebDid(did)
        val normalizedDomain = DidMethodUtils.normalizeDomain(domain)

        val urlPath =
            if (pathSegments.isNotEmpty()) {
                "/${pathSegments.joinToString("/")}/did.json"
            } else {
                config.documentPath
            }

        val scheme = if (config.requireHttps) "https" else "http"
        val url = "$scheme://$normalizedDomain$urlPath"

        // Validate HTTPS if required
        if (config.requireHttps) {
            validateHttps(url)
        }

        return url
    }

    override suspend fun publishDocument(
        url: String,
        document: DidDocument,
    ): Boolean =
        withContext(Dispatchers.IO) {
            try {
                if (config.requireHttps) {
                    validateHttps(url)
                }

                val request = createPublishRequest(url, document)
                // Close the response on every path to avoid leaking the OkHttp connection.
                executeRequest(request).use { response ->
                    if (!response.isSuccessful) {
                        throw TrustWeaveException.Unknown(
                            code = "HTTP_ERROR",
                            message = "Failed to publish DID document: HTTP ${response.code} ${response.message}",
                        )
                    }
                }

                true
            } catch (e: TrustWeaveException) {
                throw e
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                throw TrustWeaveException.Unknown(
                    code = "PUBLISH_FAILED",
                    message = "Failed to publish DID document to $url: ${e.message}",
                    cause = e,
                )
            }
        }

    override suspend fun createDid(options: DidCreationOptions): DidDocument =
        withContext(Dispatchers.IO) {
            try {
                // Extract domain from options
                val domain =
                    options.additionalProperties["domain"] as? String
                        ?: throw IllegalArgumentException("did:web requires 'domain' option")

                val normalizedDomain = DidMethodUtils.normalizeDomain(domain)
                val path = options.additionalProperties["path"] as? String

                // Build DID identifier
                val did = DidMethodUtils.buildWebDid(normalizedDomain, path)

                val algorithm = options.algorithm.algorithmName
                val keyHandle = generateKey(algorithm, options.additionalProperties)

                // Create verification method
                val verificationMethod =
                    DidMethodUtils.createVerificationMethod(
                        did = did,
                        keyHandle = keyHandle,
                        algorithm = options.algorithm,
                    )

                // Build DID document
                val document =
                    DidMethodUtils.buildDidDocument(
                        did = did,
                        verificationMethod = listOf(verificationMethod),
                        authentication = listOf(verificationMethod.id.value),
                        assertionMethod =
                            if (options.purposes.contains(KeyPurpose.ASSERTION)) {
                                listOf(verificationMethod.id.value)
                            } else {
                                null
                            },
                    )

                // Publish document if hosting is available
                val hostingUrl = options.additionalProperties["hostingUrl"] as? String
                if (hostingUrl != null) {
                    val publishUrl =
                        if (hostingUrl.endsWith("/")) {
                            hostingUrl.dropLast(1) + config.documentPath
                        } else {
                            hostingUrl + config.documentPath
                        }
                    publishDocument(publishUrl, document)
                }

                // Store locally
                storeDocument(document.id, document)

                document
            } catch (e: TrustWeaveException) {
                throw e
            } catch (e: IllegalArgumentException) {
                throw e
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                throw TrustWeaveException.Unknown(
                    code = "CREATE_FAILED",
                    message = "Failed to create did:web: ${e.message}",
                    cause = e,
                )
            }
        }

    override suspend fun resolveDid(did: Did): DidResolutionResult =
        withContext(Dispatchers.IO) {
            try {
                validateDidFormat(did)
                resolveFromHttp(did.value)
            } catch (e: TrustWeaveException.NotFound) {
                DidMethodUtils.createErrorResolutionResult("notFound", e.message, method, did.value)
            } catch (e: DidException.InvalidDidFormat) {
                DidMethodUtils.createErrorResolutionResult("invalidDid", e.message, method, did.value)
            } catch (e: IllegalArgumentException) {
                DidMethodUtils.createErrorResolutionResult("invalidDid", e.message, method, did.value)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: TrustWeaveException) {
                // Transport failures, SSRF-guard and redirect refusals, oversized or malformed
                // responses: log full details internally and return a sanitized error message.
                logger.warn("Failed to resolve did:web '{}': {}", did.value, e.message, e)
                DidMethodUtils.createErrorResolutionResult("internalError", sanitizeResolutionError(e), method, did.value)
            } catch (e: Exception) {
                logger.warn("Unexpected error resolving did:web '{}': {}", did.value, e.message, e)
                DidMethodUtils.createErrorResolutionResult("internalError", "Failed to resolve did:web document", method, did.value)
            }
        }

    private fun sanitizeResolutionError(e: TrustWeaveException): String {
        val msg = e.message.orEmpty()
        return when {
            msg.contains("SSRF guard", ignoreCase = true) ->
                "Resolution rejected by did:web SSRF guard"
            msg.contains("redirect", ignoreCase = true) ->
                "Resolution rejected by did:web redirect policy"
            msg.contains("exceeds maximum allowed size", ignoreCase = true) ->
                "DID document exceeds maximum allowed size"
            msg.contains("HTTP ", ignoreCase = false) ->
                "Failed to resolve did:web document from remote endpoint"
            else -> "Failed to resolve did:web document"
        }
    }

    override suspend fun updateDid(
        did: Did,
        updater: (DidDocument) -> DidDocument,
    ): DidDocument =
        withContext(Dispatchers.IO) {
            try {
                validateDidFormat(did)

                val didString = did.value
                // Resolve current document
                val currentResult = resolveFromHttp(didString)
                val currentDocument =
                    when (currentResult) {
                        is DidResolutionResult.Success -> currentResult.document
                        else -> throw TrustWeaveException.NotFound(
                            message = "DID document not found: $didString",
                        )
                    }

                // Apply updater
                val updatedDocument = updater(currentDocument)

                // An updater must not be able to publish (and cache) a document for another DID
                // at this DID's location: its id is the DID being updated, exactly.
                if (updatedDocument.id.value != didString) {
                    throw TrustWeaveException.InvalidOperation(
                        message =
                            "did:web update refused: the updated document's id '${updatedDocument.id.value}' " +
                                "does not equal the DID being updated '$didString'",
                    )
                }

                // Publish updated document
                updateDocumentOnHttp(didString, updatedDocument)

                updatedDocument
            } catch (e: TrustWeaveException.NotFound) {
                throw e
            } catch (e: TrustWeaveException) {
                throw e
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                throw TrustWeaveException.Unknown(
                    code = "UPDATE_FAILED",
                    message = "Failed to update did:web: ${e.message}",
                    cause = e,
                )
            }
        }

    override suspend fun deactivateDid(did: Did): Boolean =
        withContext(Dispatchers.IO) {
            try {
                validateDidFormat(did)

                val didString = did.value
                // Resolve current document
                val currentResult = resolveFromHttp(didString)
                val currentDocument =
                    when (currentResult) {
                        is DidResolutionResult.Success -> currentResult.document
                        else -> return@withContext false
                    }

                // Create deactivated document (with deactivated flag in metadata or empty document)
                val deactivatedDocument =
                    currentDocument.copy(
                        verificationMethod = emptyList(),
                        authentication = emptyList(),
                        assertionMethod = emptyList(),
                        keyAgreement = emptyList(),
                        capabilityInvocation = emptyList(),
                        capabilityDelegation = emptyList(),
                    )

                // Publish deactivated document
                deactivateDocumentOnHttp(didString, deactivatedDocument)

                true
            } catch (e: TrustWeaveException.NotFound) {
                false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                throw TrustWeaveException.Unknown(
                    code = "DEACTIVATE_FAILED",
                    message = "Failed to deactivate did:web: ${e.message}",
                    cause = e,
                )
            }
        }

    /**
     * Parses a did:web identifier into domain and percent-decoded path segments.
     *
     * Per the W3C did:web spec, the method-specific identifier is split on `:` and
     * each segment is percent-decoded before URL construction. This is what allows
     * a port to be expressed: `did:web:example.com%3A8080` → host `example.com:8080`.
     *
     * Security: because the decoded segments are concatenated into an
     * `https://{host}{path}` URL, percent-decoding must not be allowed to introduce
     * URL metacharacters. In the host segment only `:` (the port separator) may be
     * introduced — a decoded host containing `@` (userinfo trick: `did:web:foo%40evil.com`
     * would fetch from `evil.com`), `/`, `?`, `#`, whitespace, or control characters is
     * rejected. Decoded path segments must not contain `/`, `?`, `#`, or control
     * characters (`%2F` would otherwise inject extra path levels, e.g. `..%2F` traversal).
     *
     * @param did The DID string (e.g., "did:web:example.com" or "did:web:example.com:user:alice")
     * @return Pair of (domain, pathSegments) where pathSegments may be empty
     * @throws IllegalArgumentException if the DID is malformed or a decoded segment
     *         contains forbidden URL metacharacters
     */
    private fun parseWebDid(did: String): Pair<String, List<String>> {
        val parsed =
            DidMethodUtils.parseDid(did)
                ?: throw IllegalArgumentException("Invalid DID format: $did")

        if (parsed.first != "web") {
            throw IllegalArgumentException("Not a did:web DID: $did")
        }

        val rawSegments = parsed.second.split(":")
        if (rawSegments.any { it.isEmpty() }) {
            throw IllegalArgumentException(
                "Invalid did:web DID: empty method-specific-id segment in $did",
            )
        }

        val segments = rawSegments.map { DidMethodUtils.percentDecode(it) }

        // A segment is decoded exactly once. A '%' that survives decoding is a double encoding
        // (%252e -> %2e): it would reach the URL as a literal that servers and proxies commonly
        // decode a second time into '.', '/' or '\\', defeating every check below.
        if (segments.any { '%' in it }) {
            throw IllegalArgumentException(
                "Invalid did:web DID: segment is still percent-encoded after decoding (double encoding): $did",
            )
        }

        val host = segments.first()
        if (host.any { it in HOST_FORBIDDEN_CHARS || it.isWhitespace() || it.isISOControl() }) {
            throw IllegalArgumentException(
                "Invalid did:web DID: decoded host segment contains forbidden URL characters: $did",
            )
        }

        val hostParts = host.split(":")
        if (hostParts.size > 2) {
            throw IllegalArgumentException(
                "Invalid did:web DID: decoded host contains multiple ':' separators: $did",
            )
        }
        val hostname = hostParts[0]
        if (hostname.isEmpty() || hostname.length > 253) {
            throw IllegalArgumentException(
                "Invalid did:web DID: hostname length must be between 1 and 253 characters: $did",
            )
        }
        val labels = hostname.split(".")
        if (labels.any { it.isEmpty() || !RFC_1123_LABEL_REGEX.matches(it) }) {
            throw IllegalArgumentException(
                "Invalid did:web DID: hostname '$hostname' does not conform to RFC 1123: $did",
            )
        }
        if (hostParts.size == 2) {
            val portStr = hostParts[1]
            val port = portStr.toIntOrNull()
            if (portStr.isEmpty() || !portStr.all { it.isDigit() } || port == null || port !in 1..65535) {
                throw IllegalArgumentException(
                    "Invalid did:web DID: port '$portStr' must be a numeric port in 1..65535: $did",
                )
            }
        }

        val pathSegments = segments.drop(1)
        pathSegments.forEach { segment ->
            if (segment.any { it in PATH_FORBIDDEN_CHARS || it.isWhitespace() || it.isISOControl() }) {
                throw IllegalArgumentException(
                    "Invalid did:web DID: decoded path segment contains forbidden URL characters: $did",
                )
            }
            // Dot segments walk the resolved URL somewhere the DID never named. The host is
            // unchanged, so a private-address guard does not see it: the escape stays on the same
            // origin and reaches a path the DID subject does not control. Checked after
            // percent-decoding, otherwise %2E%2E slips through.
            if (segment == "." || segment == "..") {
                throw IllegalArgumentException(
                    "Invalid did:web DID: path segment '$segment' would escape the DID's own path: $did",
                )
            }
        }

        return host to pathSegments
    }
}
