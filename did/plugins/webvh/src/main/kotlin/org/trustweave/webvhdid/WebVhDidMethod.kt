package org.trustweave.webvhdid

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.trustweave.core.identifiers.KeyId
import org.trustweave.core.util.MultikeyCodec
import org.trustweave.did.DidCreationOptions
import org.trustweave.did.base.AbstractDidMethod
import org.trustweave.did.base.DidMethodUtils
import org.trustweave.did.base.ResolutionGuardedDns
import org.trustweave.did.base.ResolutionNetworkGuard
import org.trustweave.did.identifiers.Did
import org.trustweave.did.model.DidDocument
import org.trustweave.did.model.DidDocumentMetadata
import org.trustweave.did.parser.DidDocumentJsonParser
import org.trustweave.did.representation.DidDocumentJsonProducer
import org.trustweave.did.resolution.ResolutionOptions
import org.trustweave.did.resolver.DidResolutionMetadata
import org.trustweave.did.resolver.DidResolutionResult
import org.trustweave.kms.Algorithm
import org.trustweave.kms.KeyHandle
import org.trustweave.kms.KeyManagementService
import org.trustweave.kms.results.GenerateKeyResult
import org.trustweave.kms.results.SignResult
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Proxy
import java.net.UnknownHostException
import java.time.Duration
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * W3C / DIF `did:webvh` v1.0 DID Method implementation.
 *
 * Implements:
 * - Self-Certifying Identifier (SCID) derivation via SHA-256 multihash + RFC 8785 JCS
 * - Hash-chained `did.jsonl` log creation, update, key pre-rotation (`nextKeyHashes`), and deactivation
 * - Witness threshold verification (`did-witness.json`)
 * - Historical `versionId` and `versionTime` resolution via [resolveDid]
 */
class WebVhDidMethod(
    kms: KeyManagementService,
    private val config: WebVhConfig = WebVhConfig(),
    private val fetcher: WebVhLogFetcher = DefaultHttpWebVhLogFetcher(config),
) : AbstractDidMethod("webvh", kms) {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
        }

    /** Local in-memory log store for DIDs created/managed by this instance. */
    private val localLogs = ConcurrentHashMap<String, MutableList<WebVhLogEntry>>()
    private val localWitnesses = ConcurrentHashMap<String, MutableList<WebVhWitnessEntry>>()
    private val updateKeyIdByMultikey = ConcurrentHashMap<String, KeyId>()

    companion object {
        const val DOMAIN_OPTION = "domain"
        const val PATH_OPTION = "path"
        const val PORTABLE_OPTION = "portable"
        const val ENABLE_PREROTATION_OPTION = "prerotation"
        const val WITNESS_CONFIG_OPTION = "witness"
    }

    /** Returns the `did.jsonl` text for a locally managed DID, or `null` if unknown locally. */
    fun exportLogJsonl(did: Did): String? = localLogs[did.value]?.joinToString("\n") { json.encodeToString(it) }

    /** Registers a pre-built `did.jsonl` log locally (useful for offline verification or testing). */
    fun importLogJsonl(
        did: Did,
        jsonl: String,
        witnesses: List<WebVhWitnessEntry> = emptyList(),
    ) {
        val entries =
            jsonl
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { json.decodeFromString<WebVhLogEntry>(it) }
                .toMutableList()
        localLogs[did.value] = entries
        if (witnesses.isNotEmpty()) {
            localWitnesses[did.value] = witnesses.toMutableList()
        }
    }

    override suspend fun createDid(options: DidCreationOptions): DidDocument =
        withContext(Dispatchers.IO) {
            val domain = (options.additionalProperties[DOMAIN_OPTION] as? String)?.takeIf { it.isNotBlank() } ?: config.defaultDomain
            val path = (options.additionalProperties[PATH_OPTION] as? String)?.trim('/')?.takeIf { it.isNotBlank() }
            val portable = (options.additionalProperties[PORTABLE_OPTION] as? Boolean) ?: false
            val prerotation = (options.additionalProperties[ENABLE_PREROTATION_OPTION] as? Boolean) ?: false
            val witnessConfig = options.additionalProperties[WITNESS_CONFIG_OPTION] as? WebVhWitnessConfig

            val updateKeyHandle = generateEd25519Key()
            val updateMultikey = ed25519MultikeyOf(updateKeyHandle)
            updateKeyIdByMultikey[updateMultikey] = updateKeyHandle.id

            val nextKeyHashes =
                if (prerotation) {
                    val nextHandle = generateEd25519Key()
                    val nextMultikey = ed25519MultikeyOf(nextHandle)
                    updateKeyIdByMultikey[nextMultikey] = nextHandle.id
                    listOf(WebVhLogVerifier.hashUpdateKey(nextMultikey))
                } else {
                    null
                }

            val didTemplate =
                if (path != null) {
                    "did:webvh:${WebVhLogVerifier.SCID_PLACEHOLDER}:$domain:${path.replace('/', ':')}"
                } else {
                    "did:webvh:${WebVhLogVerifier.SCID_PLACEHOLDER}:$domain"
                }

            val nowStr = Clock.System.now().toString()
            val vmIdTemplate = "$didTemplate#key-1"
            val placeholderState =
                buildJsonObject {
                    put(
                        "@context",
                        buildJsonArray {
                            add(JsonPrimitive("https://www.w3.org/ns/did/v1.1"))
                            add(JsonPrimitive("https://w3id.org/security/multikey/v1"))
                        },
                    )
                    put("id", didTemplate)
                    put(
                        "verificationMethod",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("id", vmIdTemplate)
                                    put("type", "Multikey")
                                    put("controller", didTemplate)
                                    put("publicKeyMultibase", updateMultikey)
                                },
                            )
                        },
                    )
                    put("authentication", JsonArray(listOf(JsonPrimitive(vmIdTemplate))))
                    put("assertionMethod", JsonArray(listOf(JsonPrimitive(vmIdTemplate))))
                }

            val placeholderParams =
                WebVhParameters(
                    method = WebVhLogVerifier.METHOD_VERSION,
                    scid = WebVhLogVerifier.SCID_PLACEHOLDER,
                    updateKeys = listOf(updateMultikey),
                    nextKeyHashes = nextKeyHashes,
                    portable = portable,
                    witness = witnessConfig,
                )

            val scid = WebVhLogVerifier.deriveScid(nowStr, placeholderParams, placeholderState)
            val realDid = didTemplate.replace(WebVhLogVerifier.SCID_PLACEHOLDER, scid)
            val realState = WebVhLogVerifier.replaceScidPlaceholder(placeholderState, scid) as JsonObject
            val realParams = placeholderParams.copy(scid = scid)

            val preliminaryForHash =
                WebVhLogVerifier.entryJsonWithoutProof(
                    WebVhLogEntry(versionId = scid, versionTime = nowStr, parameters = realParams, state = realState),
                    versionIdOverride = scid,
                )
            val entryHash = WebVhLogVerifier.computeEntryHash(preliminaryForHash)
            val versionId = "1-$entryHash"

            val unsignedEntry =
                WebVhLogEntry(
                    versionId = versionId,
                    versionTime = nowStr,
                    parameters = realParams,
                    state = realState,
                )
            val proof = signLogEntry(unsignedEntry, updateMultikey, updateKeyHandle.id, nowStr)
            val signedEntry = unsignedEntry.copy(proof = listOf(proof))

            localLogs[realDid] = mutableListOf(signedEntry)
            val doc = DidDocumentJsonParser.parse(realState)
            storeDocument(realDid, doc)
            doc
        }

    override suspend fun updateDid(
        did: Did,
        updater: (DidDocument) -> DidDocument,
    ): DidDocument = updateDidWithRotation(did = did, rotateToKey = null, nextPreRotationHashes = null, updater = updater)

    /**
     * Updates a locally managed `did:webvh` document, optionally rotating the `updateKeys`
     * (satisfying any active `nextKeyHashes` pre-rotation commitment).
     */
    suspend fun updateDidWithRotation(
        did: Did,
        rotateToKey: String? = null,
        nextPreRotationHashes: List<String>? = null,
        updater: (DidDocument) -> DidDocument,
    ): DidDocument =
        withContext(Dispatchers.IO) {
            val entries =
                localLogs[did.value]
                    ?: throw IllegalStateException("No local did.jsonl log for ${did.value}")
            val verified = WebVhLogVerifier.verifyLog(did.value, entries.joinToString("\n") { json.encodeToString(it) })
            require(!verified.deactivated) { "Cannot update deactivated DID: ${did.value}" }

            val last = verified.entries.last()
            val signerMultikey =
                verified.activeUpdateKeys.firstOrNull { updateKeyIdByMultikey.containsKey(it) }
                    ?: throw IllegalStateException("No KMS key available for active updateKeys of ${did.value}")
            val signerKeyId = updateKeyIdByMultikey.getValue(signerMultikey)

            val currentDoc = DidDocumentJsonParser.parse(last.entry.state)
            val updatedDoc = updater(currentDoc)
            val updatedState = DidDocumentJsonProducer.toJsonObject(updatedDoc)

            val nextVersionNum = last.versionNumber + 1
            val now = Clock.System.now()
            val entryTime = if (now <= last.versionTime) Instant.fromEpochSeconds(last.versionTime.epochSeconds + 1) else now
            val entryTimeStr = entryTime.toString()

            val updateParams =
                WebVhParameters(
                    updateKeys = rotateToKey?.let { listOf(it) },
                    nextKeyHashes = nextPreRotationHashes,
                )

            val forHash =
                WebVhLogVerifier.entryJsonWithoutProof(
                    WebVhLogEntry(
                        versionId = last.entry.versionId,
                        versionTime = entryTimeStr,
                        parameters = updateParams,
                        state = updatedState,
                    ),
                    versionIdOverride = last.entry.versionId,
                )
            val entryHash = WebVhLogVerifier.computeEntryHash(forHash)
            val versionId = "$nextVersionNum-$entryHash"

            val unsignedEntry =
                WebVhLogEntry(
                    versionId = versionId,
                    versionTime = entryTimeStr,
                    parameters = updateParams,
                    state = updatedState,
                )
            val proof = signLogEntry(unsignedEntry, signerMultikey, signerKeyId, entryTimeStr)
            entries.add(unsignedEntry.copy(proof = listOf(proof)))
            storeDocument(did.value, updatedDoc)
            updatedDoc
        }

    override suspend fun deactivateDid(did: Did): Boolean =
        withContext(Dispatchers.IO) {
            val entries = localLogs[did.value] ?: return@withContext false
            val verified = WebVhLogVerifier.verifyLog(did.value, entries.joinToString("\n") { json.encodeToString(it) })
            if (verified.deactivated) return@withContext true

            val last = verified.entries.last()
            val signerMultikey =
                verified.activeUpdateKeys.firstOrNull { updateKeyIdByMultikey.containsKey(it) }
                    ?: return@withContext false
            val signerKeyId = updateKeyIdByMultikey.getValue(signerMultikey)

            val nextVersionNum = last.versionNumber + 1
            val now = Clock.System.now()
            val entryTime = if (now <= last.versionTime) Instant.fromEpochSeconds(last.versionTime.epochSeconds + 1) else now
            val entryTimeStr = entryTime.toString()

            val deactivateParams =
                WebVhParameters(
                    updateKeys = emptyList(),
                    deactivated = true,
                )
            val forHash =
                WebVhLogVerifier.entryJsonWithoutProof(
                    WebVhLogEntry(
                        versionId = last.entry.versionId,
                        versionTime = entryTimeStr,
                        parameters = deactivateParams,
                        state = last.entry.state,
                    ),
                    versionIdOverride = last.entry.versionId,
                )
            val entryHash = WebVhLogVerifier.computeEntryHash(forHash)
            val versionId = "$nextVersionNum-$entryHash"

            val unsignedEntry =
                WebVhLogEntry(
                    versionId = versionId,
                    versionTime = entryTimeStr,
                    parameters = deactivateParams,
                    state = last.entry.state,
                )
            val proof = signLogEntry(unsignedEntry, signerMultikey, signerKeyId, entryTimeStr)
            entries.add(unsignedEntry.copy(proof = listOf(proof)))
            true
        }

    override suspend fun resolveDid(did: Did): DidResolutionResult = resolveDid(did, ResolutionOptions())

    override suspend fun resolveDid(
        did: Did,
        options: ResolutionOptions,
    ): DidResolutionResult =
        withContext(Dispatchers.IO) {
            val parsed =
                WebVhLogVerifier.parseDid(did.value)
                    ?: return@withContext DidMethodUtils.createErrorResolutionResult(
                        "invalidDid",
                        "Invalid did:webvh identifier: '${did.value}'",
                        method,
                        did.value,
                    )

            val scheme = if (config.allowHttpForTesting) "http" else "https"
            val localJsonl = exportLogJsonl(did)
            val jsonl =
                localJsonl
                    ?: fetcher.fetchLog(parsed.logUrl(scheme, config.allowHttpForTesting))
                    ?: return@withContext DidMethodUtils.createErrorResolutionResult(
                        "notFound",
                        "did.jsonl log not found for '${did.value}'",
                        method,
                        did.value,
                    )

            val witnesses =
                if (localJsonl != null) {
                    localWitnesses[did.value]?.toList().orEmpty()
                } else {
                    fetcher.fetchWitnesses(parsed.witnessUrl(scheme, config.allowHttpForTesting))?.let { raw ->
                        runCatching { json.decodeFromString<List<WebVhWitnessEntry>>(raw) }.getOrDefault(emptyList())
                    } ?: emptyList()
                }

            val verified =
                try {
                    WebVhLogVerifier.verifyLog(did.value, jsonl, witnesses)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return@withContext DidMethodUtils.createErrorResolutionResult(
                        "invalidDid",
                        "did:webvh log verification failed: ${e.message}",
                        method,
                        did.value,
                    )
                }

            val selected =
                when {
                    options.versionId != null -> {
                        verified.entries.firstOrNull { it.entry.versionId == options.versionId }
                            ?: return@withContext DidMethodUtils.createErrorResolutionResult(
                                "notFound",
                                "versionId '${options.versionId}' not found in did:webvh log",
                                method,
                                did.value,
                            )
                    }
                    options.versionTime != null -> {
                        verified.entries.lastOrNull { it.versionTime <= options.versionTime!! }
                            ?: return@withContext DidMethodUtils.createErrorResolutionResult(
                                "notFound",
                                "No did:webvh log entry at or before versionTime '${options.versionTime}'",
                                method,
                                did.value,
                            )
                    }
                    else -> verified.entries.last()
                }

            val doc = DidDocumentJsonParser.parse(selected.entry.state)
            val nextEntry = verified.entries.getOrNull(selected.versionNumber)
            val metadata =
                DidDocumentMetadata(
                    created = verified.entries.first().versionTime,
                    updated = selected.versionTime,
                    deactivated = selected.effectiveParameters.deactivated == true,
                    versionId = selected.entry.versionId,
                    nextUpdate = nextEntry?.versionTime,
                    nextVersionId = nextEntry?.entry?.versionId,
                )
            val resMeta = DidResolutionMetadata(pattern = method)

            if (metadata.deactivated && options.versionId == null && options.versionTime == null) {
                DidResolutionResult.Deactivated(
                    did = did,
                    documentMetadata = metadata,
                    resolutionMetadata = resMeta,
                )
            } else {
                DidResolutionResult.Success(
                    document = doc,
                    documentMetadata = metadata,
                    resolutionMetadata = resMeta,
                )
            }
        }

    /** Registers an Ed25519 key in KMS and returns its multikey (`z...`) for pre-rotation use. */
    suspend fun registerPreRotationKey(): Pair<String, String> {
        val handle = generateEd25519Key()
        val multikey = ed25519MultikeyOf(handle)
        updateKeyIdByMultikey[multikey] = handle.id
        return multikey to WebVhLogVerifier.hashUpdateKey(multikey)
    }

    private suspend fun generateEd25519Key(): KeyHandle =
        when (val res = kms.generateKey(Algorithm.Ed25519)) {
            is GenerateKeyResult.Success -> res.keyHandle
            else -> throw IllegalStateException("Failed to generate Ed25519 key for did:webvh: $res")
        }

    private fun ed25519MultikeyOf(handle: KeyHandle): String {
        handle.publicKeyMultibase?.let { if (it.startsWith("z")) return it }
        val x =
            handle.publicKeyJwk?.get("x") as? String
                ?: throw IllegalStateException("Ed25519 key handle '${handle.id.value}' has neither publicKeyMultibase nor JWK 'x'")
        val raw = Base64.getUrlDecoder().decode(x)
        return MultikeyCodec.encodePublicKey(MultikeyCodec.KeyType.ED25519, raw, 'z')
    }

    private suspend fun signLogEntry(
        entry: WebVhLogEntry,
        signerMultikey: String,
        signerKeyId: KeyId,
        created: String,
    ): WebVhProof {
        val template =
            WebVhProof(
                verificationMethod = "did:key:$signerMultikey#$signerMultikey",
                created = created,
                proofValue = "",
            )
        val entryWithoutProof = WebVhLogVerifier.entryJsonWithoutProof(entry)
        val signingInput = WebVhLogVerifier.computeProofSigningInput(entryWithoutProof, template)
        val sigBytes =
            when (val res = kms.sign(signerKeyId, signingInput)) {
                is SignResult.Success -> res.signature
                else -> throw IllegalStateException("Failed to sign did:webvh log entry: $res")
            }
        return template.copy(proofValue = MultikeyCodec.encodeMultibase(sigBytes, 'z'))
    }
}

/**
 * Default HTTP/HTTPS fetcher for `did:webvh` logs with SSRF, redirect, proxy, and body-size hardening.
 *
 * Security invariants:
 * - Enforces HTTPS unless [WebVhConfig.allowHttpForTesting] is explicitly enabled.
 * - Rejects URLs carrying userinfo (`user:pass@host`).
 * - Enforces DNS-pinned SSRF protection via [ResolutionNetworkGuard] and [ResolutionGuardedDns],
 *   blocking loopback, private (RFC 1918 / IPv6 ULA), link-local (including `169.254.169.254`),
 *   unspecified (`0.0.0.0`, `::`), CGNAT, multicast, and embedded-IPv4 IPv6 targets.
 * - Disables HTTP/HTTPS redirects (`followRedirects = false`, `followSslRedirects = false`) and
 *   system proxies (`Proxy.NO_PROXY`) so DNS pinning cannot be bypassed.
 * - Caps response body reads at [maxResponseBytes] (default 2 MiB) using bounded streaming.
 */
class DefaultHttpWebVhLogFetcher(
    private val config: WebVhConfig = WebVhConfig(),
    private val maxResponseBytes: Int = DEFAULT_MAX_RESPONSE_BYTES,
    private val dns: Dns = Dns.SYSTEM,
) : WebVhLogFetcher {
    init {
        require(maxResponseBytes > 0) { "maxResponseBytes must be positive" }
    }

    internal val client: OkHttpClient =
        OkHttpClient
            .Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .proxy(Proxy.NO_PROXY)
            .dns(ResolutionGuardedDns(dns))
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .callTimeout(Duration.ofSeconds(config.timeoutSeconds))
            .build()

    override suspend fun fetchLog(url: String): String? = fetchText(url)

    override suspend fun fetchWitnesses(url: String): String? = fetchText(url)

    private suspend fun fetchText(url: String): String? =
        withContext(Dispatchers.IO) {
            val httpUrl =
                url.toHttpUrlOrNull()
                    ?: throw IllegalArgumentException("Invalid did:webvh URL: '$url'")
            if (!config.allowHttpForTesting && !httpUrl.isHttps) {
                throw IllegalArgumentException("did:webvh requires HTTPS URLs: '$url'")
            }
            require(httpUrl.username.isEmpty() && httpUrl.password.isEmpty()) {
                "did:webvh URL must not contain userinfo: '$url'"
            }

            // Pre-flight SSRF check covers both hostnames and IP literals (which OkHttp skips Dns.lookup for).
            val host = httpUrl.host.removePrefix("[").removeSuffix("]")
            val resolved =
                try {
                    dns.lookup(host)
                } catch (e: UnknownHostException) {
                    throw IllegalArgumentException("did:webvh SSRF guard rejected host '$host': ${e.message}", e)
                }
            require(resolved.isNotEmpty()) {
                "did:webvh SSRF guard rejected host '$host': did not resolve"
            }
            resolved.firstOrNull { ResolutionNetworkGuard.isDisallowed(it) }?.let { disallowed ->
                throw IllegalArgumentException(
                    "did:webvh SSRF guard rejected host '$host': resolves to disallowed address (${disallowed.hostAddress})",
                )
            }

            val request =
                Request
                    .Builder()
                    .url(httpUrl)
                    .get()
                    .build()
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val body = resp.body ?: return@withContext null
                String(readCapped(body.byteStream(), maxResponseBytes), Charsets.UTF_8)
            }
        }

    companion object {
        /** Default maximum response body size (2 MiB) for `did.jsonl` and `did-witness.json`. */
        const val DEFAULT_MAX_RESPONSE_BYTES: Int = 2 * 1024 * 1024

        internal fun readCapped(
            input: InputStream,
            maxBytes: Int,
        ): ByteArray {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) {
                    throw IllegalStateException("did:webvh response exceeds maximum allowed size of $maxBytes bytes")
                }
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }
    }
}
