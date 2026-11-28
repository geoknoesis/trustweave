package org.trustweave.did.base

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import org.trustweave.core.exception.TrustWeaveException
import org.trustweave.did.DidMethod
import org.trustweave.did.exception.DidException
import org.trustweave.did.identifiers.Did
import org.trustweave.did.model.DidDocument
import org.trustweave.did.model.DidDocumentMetadata
import org.trustweave.did.parser.DidDocumentJsonParser
import org.trustweave.did.representation.DidDocumentJsonProducer
import org.trustweave.kms.KeyHandle
import org.trustweave.kms.KeyManagementService
import org.trustweave.kms.results.GenerateKeyResult
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Abstract base class for DID method implementations.
 *
 * Provides common functionality shared across DID method adapters:
 * - In-memory document storage for testing
 * - Common updateDid and deactivateDid implementations
 * - Document metadata helpers
 * - Error handling patterns
 *
 * Subclasses should implement:
 * - [createDid]: Create a new DID and return its initial DID Document
 * - [resolveDid]: Resolve a DID to its DID Document
 *
 * Pattern: Similar to `AbstractBlockchainAnchorClient` (~40% code reduction).
 *
 * **Example Usage:**
 * ```kotlin
 * class MyDidMethod(
 *     kms: KeyManagementService
 * ) : AbstractDidMethod("mymethod", kms) {
 *
 *     override suspend fun createDid(options: DidCreationOptions): DidDocument {
 *         // Implement method-specific creation logic
 *     }
 *
 *     override suspend fun resolveDid(did: Did): DidResolutionResult {
 *         // Implement method-specific resolution logic
 *     }
 * }
 * ```
 */
abstract class AbstractDidMethod(
    override val method: String,
    protected val kms: KeyManagementService,
) : DidMethod {
    /**
     * In-memory storage for DID documents (for testing and fallback).
     * Used by default implementations of updateDid and deactivateDid.
     */
    protected val documents = ConcurrentHashMap<String, DidDocument>()

    /**
     * Guards every mutation of [documents] and [documentMetadata].
     *
     * **Invariant: no code may write either map outside this lock.** Both maps are
     * `ConcurrentHashMap`s, so each individual write is atomic on its own — but the writers do
     * read-modify-write (read the existing metadata, merge, write back), and [storeDocument] runs
     * on *every successful resolve*. An unlocked write landing between another writer's read and
     * its write is therefore silently overwritten. For a deactivation that is a security defect,
     * not a bookkeeping one: the DID resolves live again, breaking the DID Resolution 1.0 §4.4
     * guarantee that a deactivated DID resolves to no document.
     *
     * The writers held to this invariant are [updateDid], [deactivateDid], [storeDocument],
     * [removeStoredDocument] (the [deactivateDid] override used by `did:peer`, `did:plc`,
     * `did:orb`, `did:ebsi`, `did:ion` and `did:polygon`, which model deactivation as local-cache
     * eviction against an externally-authoritative registry),
     * [AbstractWebDidMethod.updateDocumentOnHttp], [AbstractWebDidMethod.deactivateDocumentOnHttp],
     * [AbstractBlockchainDidMethod.updateDocumentOnBlockchain],
     * [AbstractBlockchainDidMethod.deactivateDocumentOnBlockchain] and the inline cache-store in
     * `KeyDidMethod.resolveDid`. This list is the complete set as of this writing; a subclass that
     * writes to [documents] or [documentMetadata] any other way (rather than calling one of the
     * above) breaks the invariant and must take [updateMutex] itself.
     *
     * The `Mutex` is **not reentrant**: a holder that calls another lock-taking helper
     * self-deadlocks. Keep remote I/O (HTTP publish, chain anchor) and any call that reaches
     * [storeDocument] *outside* the critical section — the blockchain helpers in particular call
     * `anchorDocument()`, which stores, before taking the lock for their own writes.
     */
    protected val updateMutex = Mutex()

    /**
     * Document metadata storage.
     */
    protected val documentMetadata = ConcurrentHashMap<String, DidDocumentMetadata>()

    /**
     * When this instance last fetched (or wrote) each DID's document — i.e. how old the cached
     * copy in [documents] is.
     *
     * Deliberately **not** part of [DidDocumentMetadata]. §4.3 document metadata describes the
     * *document* (when it was created, when it was last Updated, whether it is deactivated); "when
     * did we last talk to the verifiable data registry" describes the *resolution process*, which
     * is §4.2 territory. Keeping it in a private map here means the §4.3 surface stays exactly
     * what the spec defines, and nothing about it can leak into a serialized document-metadata
     * structure by accident.
     *
     * Read it via [getLastFetched] and hand it to
     * [DidMethodUtils.createSuccessResolutionResult]'s `retrieved` parameter, which puts it on
     * §4.2 [org.trustweave.did.resolver.DidResolutionMetadata.retrieved] — the pre-existing,
     * spec-defined home for exactly this value, and where cache-freshness checks such as
     * `DecentralizedResolutionStrategy.isFresh()` now read it from.
     *
     * Written only under [updateMutex], alongside the maps it describes. `protected` rather than
     * `private` for the same reason [documents] and [documentMetadata] are: [AbstractWebDidMethod]
     * and [AbstractBlockchainDidMethod] write it directly (already holding [updateMutex]) from
     * `updateDocumentOnHttp`/`updateDocumentOnBlockchain` so a genuine Update operation also
     * counts as a fetch, per this property's own contract above.
     */
    protected val lastFetched = ConcurrentHashMap<String, Instant>()

    /**
     * Maximum number of live (non-deactivated) documents kept in the in-memory cache. Resolution
     * of `did:web` stores every resolved DID, and the DID string is chosen by the caller, so an
     * unbounded cache is a memory-exhaustion vector. When the bound is exceeded the least recently
     * fetched live entries are evicted (down to 90% of the bound). Override to tune.
     */
    protected open val maxCachedDocuments: Int get() = DEFAULT_MAX_CACHED_DOCUMENTS

    /**
     * Maximum age of a live cached document, measured from [lastFetched]. Older live entries are
     * dropped by the sweep that follows each cache-store. Deactivated records never expire by age.
     */
    protected open val cacheTtl: kotlin.time.Duration get() = DEFAULT_CACHE_TTL

    /**
     * Maximum number of *deactivated* records retained. Deactivation records are never evicted by
     * the live-entry LRU or by [cacheTtl] (evicting one would let the DID resolve live again). They
     * are only dropped, oldest first, if this very generous count cap is exceeded.
     */
    protected open val maxDeactivatedRecords: Int get() = DEFAULT_MAX_DEACTIVATED_RECORDS

    /**
     * Evicts expired and excess entries. Must be called while holding [updateMutex].
     * [keep] (the entry just written) is never evicted by this call.
     */
    protected fun enforceCacheBounds(keep: String? = null) {
        val now = Clock.System.now()
        val ttl = cacheTtl
        val deactivated = HashSet<String>()
        for (id in documents.keys) {
            if (documentMetadata[id]?.deactivated == true) deactivated.add(id)
        }
        // TTL for live entries
        for (id in documents.keys.toList()) {
            if (id == keep || id in deactivated) continue
            val fetched = lastFetched[id] ?: continue
            if (now - fetched > ttl) evictEntry(id)
        }
        val live = documents.keys.filter { it !in deactivated }
        val max = maxCachedDocuments.coerceAtLeast(1)
        if (live.size > max) {
            val target = (max * 9 / 10).coerceAtLeast(1)
            live
                .filter { it != keep }
                .sortedBy { lastFetched[it] ?: Instant.DISTANT_PAST }
                .take(live.size - target)
                .forEach { evictEntry(it) }
        }
        val maxDeact = maxDeactivatedRecords.coerceAtLeast(1)
        if (deactivated.size > maxDeact) {
            deactivated
                .filter { it != keep }
                .sortedBy { lastFetched[it] ?: Instant.DISTANT_PAST }
                .take(deactivated.size - maxDeact)
                .forEach { evictEntry(it) }
        }
    }

    /** Counter of cache writes since the last full [enforceCacheBounds] sweep (guarded by [updateMutex]). */
    private var writesSinceSweep = 0

    /**
     * Hook invoked under [updateMutex] whenever an entry is evicted from the local cache.
     * Subclasses maintaining auxiliary per-DID maps (e.g. `didToKmsKeyId`, `didToTxHash`)
     * should override this to remove the corresponding entry and prevent unbounded growth.
     */
    protected open fun onEvict(id: String) {}

    private fun evictEntry(id: String) {
        documents.remove(id)
        documentMetadata.remove(id)
        lastFetched.remove(id)
        onEvict(id)
    }

    /** Number of cached entries (live and deactivated). Exposed for diagnostics and tests. */
    protected fun cachedDocumentCount(): Int = documents.size

    /**
     * Default implementation of updateDid using in-memory storage.
     *
     * Subclasses can override for methods that require external updates.
     */
    override suspend fun updateDid(
        did: Did,
        updater: (DidDocument) -> DidDocument,
    ): DidDocument =
        withContext(Dispatchers.IO) {
            validateDidFormat(did)

            val didString = did.value

            // Atomically read-compute-write both documents and metadata to avoid lost-update races.
            updateMutex.withLock {
                val current =
                    documents[didString]
                        ?: throw org.trustweave.did.exception.DidException.DidNotFound(
                            did = did,
                            availableMethods = listOf(method),
                        )
                val updatedDocument = updater(current)
                requireSameDid(did, updatedDocument)
                documents[didString] = updatedDocument
                val now = Clock.System.now()
                // A genuine Update operation, so §4.3 `updated` moves. Contrast storeDocument,
                // which is a cache-store and must leave `updated` alone.
                documentMetadata[didString] =
                    (documentMetadata[didString] ?: DidDocumentMetadata(created = now))
                        .copy(updated = now)
                lastFetched[didString] = now
                enforceCacheBounds(keep = didString)
                updatedDocument
            }
        }

    /**
     * Default implementation of deactivateDid using in-memory storage.
     *
     * Subclasses can override for methods that require external deactivation.
     */
    override suspend fun deactivateDid(did: Did): Boolean =
        withContext(Dispatchers.IO) {
            validateDidFormat(did)

            val didString = did.value
            // Both maps must be updated atomically under updateMutex so a concurrent
            // storeDocument/updateDid cannot observe a state where the document is gone
            // but the metadata still exists (or vice versa).
            var removed = false
            updateMutex.withLock {
                removed = documents.remove(didString) != null
                documentMetadata.remove(didString)
                lastFetched.remove(didString)
            }
            removed
        }

    /**
     * Removes [did]'s document, metadata and fetch-timestamp atomically under [updateMutex].
     *
     * Building block for a [deactivateDid] override that models deactivation as local-cache
     * eviction rather than an in-memory-authoritative delete — the pattern used by DID methods
     * whose real deactivation authority is a remote registry (`did:peer`, `did:plc`, `did:orb`,
     * `did:ebsi`, `did:ion`, `did:polygon`). Those overrides used to write [documents] and
     * [documentMetadata] directly, outside [updateMutex], which is exactly the race the invariant
     * above forbids; calling this instead closes it the same way [storeDocument] does.
     *
     * @return whether an entry was present and removed.
     */
    protected suspend fun removeStoredDocument(did: Any): Boolean {
        val didString =
            when (did) {
                is Did -> did.value
                is String -> did
                else -> throw IllegalArgumentException("did must be Did or String, got ${did::class}")
            }
        return updateMutex.withLock {
            val removed = documents.remove(didString) != null
            documentMetadata.remove(didString)
            lastFetched.remove(didString)
            removed
        }
    }

    /**
     * An update must leave the document about the same subject: `updater(doc).id` must equal [did].
     * Otherwise a caller could file another subject's document under this DID (or this DID's under
     * another).
     *
     * @throws TrustWeaveException.ValidationFailed if the ids differ
     */
    protected fun requireSameDid(
        did: Did,
        updated: DidDocument,
    ) {
        if (updated.id.value != did.value) {
            throw TrustWeaveException.ValidationFailed(
                field = "id",
                reason = "An update may not change the document id: expected ${did.value}, got ${updated.id.value}",
                value = updated.id.value,
            )
        }
    }

    /**
     * For a self-certifying DID (the key material is part of the identifier) an update may change
     * services and the like but never substitute keys: the verification methods and every
     * verification relationship of [updated] must equal those of [current].
     *
     * @throws TrustWeaveException.ValidationFailed on any difference
     */
    protected fun requireKeysUnchanged(
        current: DidDocument,
        updated: DidDocument,
    ) {
        val unchanged =
            current.verificationMethod == updated.verificationMethod &&
                current.authentication == updated.authentication &&
                current.assertionMethod == updated.assertionMethod &&
                current.keyAgreement == updated.keyAgreement &&
                current.capabilityInvocation == updated.capabilityInvocation &&
                current.capabilityDelegation == updated.capabilityDelegation
        if (!unchanged) {
            throw TrustWeaveException.ValidationFailed(
                field = "verificationMethod",
                reason = "The keys of a self-certifying ${current.id.value} are fixed by its identifier and cannot be changed",
                value = null,
            )
        }
    }

    /**
     * Records [did] as deactivated (W3C DID Core §7.3) after the authoritative registry accepted the
     * deactivation: keeps [document] and flags the §4.3 metadata, atomically under [updateMutex].
     * From then on this instance resolves the DID as deactivated whatever a registry read returns.
     */
    protected suspend fun recordLocalDeactivation(
        did: String,
        document: DidDocument,
    ) {
        updateMutex.withLock {
            val now = Clock.System.now()
            documents[did] = document
            documentMetadata[did] =
                (documentMetadata[did] ?: DidDocumentMetadata(created = now))
                    .copy(updated = now, deactivated = true)
            lastFetched[did] = now
        }
    }

    /**
     * Validates that the DID matches this method's format.
     *
     * @param did The DID to validate
     * @throws DidException.InvalidDidFormat if the DID format is invalid
     */
    protected fun validateDidFormat(did: Did) {
        if (!did.value.startsWith("did:$method:")) {
            throw DidException.InvalidDidFormat(
                did = did.value,
                reason = "Expected did:$method:*, got ${did.value}",
            )
        }
        if (did.method != method) {
            throw DidException.InvalidDidFormat(
                did = did.value,
                reason = "Method mismatch: expected $method, got ${did.method}",
            )
        }
    }

    /**
     * Stores a DID document in memory.
     *
     * Useful for methods that need to cache resolved documents.
     *
     * **A cache-store is not a DID operation, and this method never pretends otherwise.** It runs
     * on every successful resolve, not only on writes, so it leaves existing [DidDocumentMetadata]
     * completely untouched: `created`, `updated` and `deactivated` all keep the values the last
     * real Create/Update/Deactivate operation gave them. Metadata is *seeded* (with `created`
     * only) the first time a DID is stored and never rewritten afterwards.
     *
     * That is what DID Resolution 1.0 §4.3 requires: `updated` is "the timestamp of the last
     * Update operation for the document version which was resolved", and is omitted entirely when
     * no Update operation has ever happened. This method used to bump `updated` to now on every
     * store, so a live DID reported a fabricated timestamp that advanced on every read. It also
     * makes the §7.3 rule fall out for free — deactivation is terminal, so a deactivated DID's
     * `updated` stays pinned at the deactivation time — rather than needing a special case, and it
     * means a re-cache can never resurrect a DID this instance recorded as deactivated.
     *
     * The genuinely useful "when did we last fetch this?" signal is recorded separately in
     * [lastFetched] and surfaced as §4.2 resolution metadata; see [getLastFetched].
     *
     * @param did The DID identifier (can be Did object or String)
     * @param document The DID document
     * @param created Optional creation timestamp (defaults to now); only used to seed metadata
     *   the first time this DID is stored — ignored once metadata already exists
     */
    protected suspend fun storeDocument(
        did: Any,
        document: DidDocument,
        created: Instant? = null,
    ) {
        val didString =
            when (did) {
                is Did -> did.value
                is String -> did
                else -> throw IllegalArgumentException("did must be Did or String, got ${did::class}")
            }
        // Acquire updateMutex so that both map writes are atomic with respect to
        // concurrent updateDid / deactivateDid / storeDocument calls (RACE-1). Reading existing
        // metadata and merging it here — rather than callers pre-reading it outside the lock —
        // also closes a lost-update race: a concurrent deactivateDid can no longer be missed
        // (a stale pre-lock read) or clobbered (an unconditional overwrite) by this store.
        updateMutex.withLock {
            val fetchedAt = Clock.System.now()
            documents[didString] = document
            lastFetched[didString] = fetchedAt
            // Seed §4.3 metadata on first store only. Never rewrite it: a cache-store is not a
            // Create, an Update or a Deactivate, so it has nothing to say about `created`,
            // `updated` or `deactivated`.
            documentMetadata.putIfAbsent(didString, DidDocumentMetadata(created = created ?: fetchedAt))
            writesSinceSweep++
            if (documents.size > maxCachedDocuments || documents.size > maxDeactivatedRecords || writesSinceSweep >= SWEEP_INTERVAL) {
                writesSinceSweep = 0
                enforceCacheBounds(keep = didString)
            }
        }
    }

    /**
     * Gets a stored DID document.
     *
     * @param did The DID identifier (can be Did object or String)
     * @return The DID document or null if not found or expired
     */
    protected fun getStoredDocument(did: Any): DidDocument? {
        val didString =
            when (did) {
                is Did -> did.value
                is String -> did
                else -> throw IllegalArgumentException("did must be Did or String, got ${did::class}")
            }
        val doc = documents[didString] ?: return null
        if (documentMetadata[didString]?.deactivated != true) {
            val fetched = lastFetched[didString]
            if (fetched != null && Clock.System.now() - fetched > cacheTtl) {
                return null
            }
        }
        return doc
    }

    /**
     * Gets document metadata.
     *
     * @param did The DID identifier (can be Did object or String)
     * @return The document metadata or null if not found
     */
    protected fun getDocumentMetadata(did: Any): DidDocumentMetadata? {
        val didString =
            when (did) {
                is Did -> did.value
                is String -> did
                else -> throw IllegalArgumentException("did must be Did or String, got ${did::class}")
            }
        return documentMetadata[didString]
    }

    /**
     * When this instance last fetched or wrote the DID's document, or `null` if it has never
     * stored one.
     *
     * This is the value to pass as `retrieved` to
     * [DidMethodUtils.createSuccessResolutionResult]: it becomes §4.2
     * [org.trustweave.did.resolver.DidResolutionMetadata.retrieved], which is how a caching
     * resolver (e.g. `DecentralizedResolutionStrategy`) judges whether a locally cached answer is
     * still fresh. Do not substitute §4.3 `updated` for it — `updated` moves only on a real Update
     * operation and may be years old (or absent) on a document that was fetched a second ago.
     *
     * @param did The DID identifier (can be Did object or String)
     */
    protected fun getLastFetched(did: Any): Instant? {
        val didString =
            when (did) {
                is Did -> did.value
                is String -> did
                else -> throw IllegalArgumentException("did must be Did or String, got ${did::class}")
            }
        return lastFetched[didString]
    }

    /**
     * Creates resolution metadata for successful resolution.
     *
     * @return Map of resolution metadata
     */
    protected fun createSuccessResolutionMetadata(): Map<String, Any?> =
        mapOf(
            "method" to method,
            "driver" to this.javaClass.simpleName,
        )

    /**
     * Creates resolution metadata for error cases.
     *
     * @param error Error code
     * @param message Error message
     * @return Map of resolution metadata
     */
    protected fun createErrorResolutionMetadata(
        error: String,
        message: String? = null,
    ): Map<String, Any?> =
        buildMap {
            put("error", error)
            if (message != null) {
                put("errorMessage", message)
            }
            put("method", method)
        }

    /**
     * Serialises a [DidDocument] to a JSON representation (DID 1.1, v1.1 @context).
     *
     * Single definition shared by all AbstractDidMethod subclasses.
     * Delegates to [DidDocumentJsonProducer].
     */
    protected fun documentToJsonElement(document: DidDocument): JsonElement =
        DidDocumentJsonProducer.toJsonObject(document, useV1_1Context = true)

    /**
     * Deserialises a [JsonElement] to a [DidDocument] using the canonical [DidDocumentJsonParser].
     *
     * Replaces the duplicated hand-rolled parsing that previously lived in
     * [AbstractWebDidMethod] and [AbstractBlockchainDidMethod].
     */
    protected fun jsonElementToDocument(json: JsonElement): DidDocument = DidDocumentJsonParser.parse(json.jsonObject)

    /**
     * Generates a key via the KMS and returns the [KeyHandle].
     *
     * Encapsulates the duplicated [GenerateKeyResult] when-expression that previously appeared in
     * every DID method's createDid() implementation. Throws [TrustWeaveException.Unknown] for all
     * failure cases so callers only need to handle the happy path.
     *
     * @param algorithm The key algorithm name (e.g. "Ed25519", "secp256k1").
     * @param options   Additional properties forwarded to the KMS (e.g. from [DidCreationOptions.additionalProperties]).
     * @return The [KeyHandle] for the generated key.
     */
    protected suspend fun generateKey(
        algorithm: String,
        options: Map<String, Any?> = emptyMap(),
    ): KeyHandle =
        when (val result = kms.generateKey(algorithm, options)) {
            is GenerateKeyResult.Success -> result.keyHandle
            is GenerateKeyResult.Failure.UnsupportedAlgorithm -> throw TrustWeaveException.Unknown(
                code = "UNSUPPORTED_ALGORITHM",
                message = result.reason ?: "Algorithm not supported: $algorithm",
            )
            is GenerateKeyResult.Failure.InvalidOptions -> throw TrustWeaveException.Unknown(
                code = "INVALID_OPTIONS",
                message = result.reason,
                cause = result.cause,
            )
            is GenerateKeyResult.Failure.DuplicateKeyId -> throw TrustWeaveException.Unknown(
                code = "DUPLICATE_KEY_ID",
                message = "Key with ID '${result.keyId.value}' already exists",
            )
            is GenerateKeyResult.Failure.Error -> throw TrustWeaveException.Unknown(
                code = "KEY_GENERATION_ERROR",
                message = result.reason,
                cause = result.cause,
            )
        }

    private companion object {
        const val DEFAULT_MAX_CACHED_DOCUMENTS = 10_000
        const val DEFAULT_MAX_DEACTIVATED_RECORDS = 100_000
        const val SWEEP_INTERVAL = 100
        val DEFAULT_CACHE_TTL: kotlin.time.Duration = kotlin.time.Duration.parse("PT24H")
    }
}
