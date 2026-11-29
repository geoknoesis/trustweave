package org.trustweave.revocation.bitstring

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import org.trustweave.core.exception.ConfigException
import org.trustweave.core.exception.TrustWeaveException
import org.trustweave.core.identifiers.Iri
import org.trustweave.core.serialization.SerializationModule
import org.trustweave.credential.identifiers.StatusListId
import org.trustweave.credential.jsonld.JsonLdContexts
import org.trustweave.credential.model.CredentialType
import org.trustweave.credential.model.StatusPurpose
import org.trustweave.credential.model.vc.CredentialSubject
import org.trustweave.credential.model.vc.Issuer
import org.trustweave.credential.model.vc.VerifiableCredential
import org.trustweave.credential.proof.KMS_KEY_ID_OPTION
import org.trustweave.credential.proof.ProofOptions
import org.trustweave.credential.requests.IssuanceRequest
import org.trustweave.credential.revocation.CredentialRevocationManager
import org.trustweave.credential.revocation.RevocationStatus
import org.trustweave.credential.revocation.StatusListMetadata
import org.trustweave.credential.revocation.StatusListStatistics
import org.trustweave.credential.revocation.StatusUpdate
import org.trustweave.credential.spi.proof.ProofEngine
import org.trustweave.did.identifiers.VerificationMethodId
import org.trustweave.kms.KeyManagementService
import java.io.ByteArrayOutputStream
import java.sql.Connection
import java.sql.SQLException
import java.sql.SQLIntegrityConstraintViolationException
import java.sql.Timestamp
import java.util.Base64
import java.util.BitSet
import java.util.UUID
import java.util.zip.GZIPOutputStream
import javax.sql.DataSource
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * W3C Bitstring Status List v1.0 implementation of [CredentialRevocationManager].
 *
 * Encodes credential status as a GZIP-compressed, base64url-encoded bitstring per the
 * W3C Bitstring Status List specification (https://www.w3.org/TR/vc-bitstring-status-list/).
 *
 * **Encoding:**
 * - Allocates a [BitSet] of `size` bits (minimum 131072 bits = 16KB, enforced per spec).
 * - Packs bits MSB-first: the left-most bit of each byte is the lowest index
 *   (index 0 = bit 7 of byte 0), as required by the spec.
 * - GZIP-compresses the raw byte array.
 * - base64url-encodes (no padding) the gzipped bytes and prepends the multibase
 *   prefix `u` → `encodedList`.
 *
 * Decoding accepts only spec-compliant `u`-prefixed values; the prefix doubles as the
 * format-version marker. Legacy un-prefixed values were written by pre-MSB-first
 * versions of this class using the opposite (LSB-first) bit order and are REJECTED
 * fail-closed (`STATUS_LIST_LEGACY_FORMAT`) — they must be regenerated/migrated,
 * never reinterpreted.
 *
 * **Multi-purpose (2 bits per entry):**
 * When `bitsPerEntry = 2`, each credential occupies two adjacent bit positions:
 * - even index = revocation bit, odd index = suspension bit.
 *
 * **Storage:** HikariCP [DataSource] backed by three tables initialised on construction:
 * `bitstring_status_lists`, `bitstring_credential_indices`, `bitstring_next_index`.
 *
 * **Signing:** The status list VC is signed via the configured [proofEngine] using the
 * issuer's real [issuerKeyId] (a verification method published in the issuer's DID
 * document). If no engine/key is configured, [buildStatusListVc] fails with a
 * [ConfigException] — keys are never fabricated.
 *
 * **Fail-closed semantics:** Status lookups against an unknown status list, or with an
 * out-of-range index, throw instead of reporting "not revoked".
 *
 * @param dataSource JDBC [DataSource]
 * @param kms Retained for source compatibility; no longer used for signing
 * @param issuerDid DID of the issuer used in status list VCs
 * @param bitsPerEntry 1 for single-purpose lists, 2 for combined revocation + suspension
 * @param proofEngine Proof engine (wired to the issuer's KMS) used to sign status list VCs
 * @param issuerKeyId Issuer verification method used as the signing key for status list VCs
 * @param baseUrl Optional base URL where status list VCs are published. When set, the status
 *   list VC's `credentialSubject.id` is `"<baseUrl>/<statusListId>"` (an absolute http(s) URL);
 *   when null it defaults to `"urn:uuid:<statusListId>"`. Either way the id is an ABSOLUTE IRI,
 *   so the subject's triples survive JSON-LD canonicalization and are covered by the signature.
 * @param remoteStatusLists Optional resolver for status lists this manager does not hold locally
 *   (status list credentials published by other issuers). When set, an `https:` status list URL
 *   that is unknown locally is fetched, its proof verified and its bitstring decoded; any failure
 *   fails closed. When null (default), unknown status lists fail closed with
 *   `STATUS_LIST_UNAVAILABLE`.
 *
 * **Remote status lists — operational notes.**
 * - *Enabling:* build a [RemoteStatusListResolver] (`RemoteStatusListResolver.create(credentialService)`
 *   or the constructor with your own [StatusListCredentialVerifier]) and pass it here, to
 *   [BitstringStatusListManagerFactory.create], or set `BitstringStatusListManagerProvider.remoteStatusLists`.
 * - *Revocation latency:* verified remote lists are cached by the resolver (5 minutes by default,
 *   or the list's own `ttl` if shorter), so a revocation at the remote issuer can take up to that
 *   long to be observed here.
 * - *Local shadows remote:* a status list row held in THIS manager's database is authoritative.
 *   If a credential names an `https:` status list URL that also exists locally (same id), the local
 *   row is used and the remote URL is never fetched. Whether an id is local is cached for a minute
 *   per manager instance (created/deleted lists are reflected immediately on the same instance).
 *
 * **Index release.** [releaseStatusListIndex] returns an index that was allocated for a credential
 * that was then never issued (e.g. signing failed). An index whose status was ever changed, or
 * whose bit is set, is never released or reused.
 */
class BitstringStatusListManager(
    private val dataSource: DataSource,
    @Suppress("unused") private val kms: KeyManagementService,
    private val issuerDid: String,
    private val bitsPerEntry: Int = 1,
    private val proofEngine: ProofEngine? = null,
    private val issuerKeyId: VerificationMethodId? = null,
    private val baseUrl: String? = null,
    private val remoteStatusLists: RemoteStatusListResolver? = null,
    /**
     * How long [buildStatusListVc] reuses the signed credential it built for a list whose bits have
     * not changed. Signing is the expensive step and the endpoint is public, so without this every
     * request re-signs (and rewrites the stored credential). A change to the list always yields a
     * fresh credential regardless of this value; [kotlin.time.Duration.ZERO] disables the reuse.
     */
    private val signedStatusListCacheTtl: kotlin.time.Duration = DEFAULT_SIGNED_CACHE_TTL,
    /**
     * Optional explicit KMS key ID to use when signing status list VCs, for DID methods
     * (such as `did:key` backed by Vault Transit) where the KMS key ID differs from the
     * verification method fragment in [issuerKeyId].
     */
    private val kmsKeyId: String? = null,
) : CredentialRevocationManager {
    /** Binary-compatible constructor from before [kmsKeyId] existed. */
    constructor(
        dataSource: DataSource,
        kms: KeyManagementService,
        issuerDid: String,
        bitsPerEntry: Int,
        proofEngine: ProofEngine?,
        issuerKeyId: VerificationMethodId?,
        baseUrl: String?,
        remoteStatusLists: RemoteStatusListResolver?,
        signedStatusListCacheTtl: kotlin.time.Duration,
    ) : this(dataSource, kms, issuerDid, bitsPerEntry, proofEngine, issuerKeyId, baseUrl, remoteStatusLists, signedStatusListCacheTtl, null)

    /** Binary-compatible constructor from before [signedStatusListCacheTtl] existed. */
    constructor(
        dataSource: DataSource,
        kms: KeyManagementService,
        issuerDid: String,
        bitsPerEntry: Int,
        proofEngine: ProofEngine?,
        issuerKeyId: VerificationMethodId?,
        baseUrl: String?,
        remoteStatusLists: RemoteStatusListResolver?,
    ) : this(dataSource, kms, issuerDid, bitsPerEntry, proofEngine, issuerKeyId, baseUrl, remoteStatusLists, DEFAULT_SIGNED_CACHE_TTL)

    /** Binary-compatible constructor from before [remoteStatusLists] existed. */
    constructor(
        dataSource: DataSource,
        kms: KeyManagementService,
        issuerDid: String,
        bitsPerEntry: Int,
        proofEngine: ProofEngine?,
        issuerKeyId: VerificationMethodId?,
        baseUrl: String?,
    ) : this(dataSource, kms, issuerDid, bitsPerEntry, proofEngine, issuerKeyId, baseUrl, null)

    companion object {
        /** Default for `signedStatusListCacheTtl`. */
        val DEFAULT_SIGNED_CACHE_TTL: kotlin.time.Duration = kotlin.time.Duration.parse("5m")

        private const val SIGNED_CACHE_MAX_ENTRIES = 256

        /**
         * Spec minimum: the uncompressed bitstring MUST be at least 16KB (131,072 bits).
         */
        const val MIN_STATUS_LIST_SIZE_BITS: Int = 131_072

        /** Multibase prefix for base64url-no-pad, required on `encodedList` by the spec. */
        private const val MULTIBASE_BASE64URL_NO_PAD_PREFIX: String = "u"

        /**
         * W3C VC 2.0 base context. It is the context that defines the Bitstring Status List
         * terms (`BitstringStatusList`, `statusPurpose`, `encodedList`); the status list VC is
         * issued under it so those subject claims survive JSON-LD canonicalization and are
         * covered by the proof signature.
         */
        private const val VC_2_0_CONTEXT: String = "https://www.w3.org/ns/credentials/v2"

        /**
         * Maximum attempts to claim a free index when concurrent writers race on the
         * `UNIQUE (status_list_id, entry_index)` constraint.
         */
        private const val MAX_INDEX_ASSIGNMENT_RETRIES: Int = 5

        private const val MAX_LOCAL_MEMBERSHIP_ENTRIES: Int = 1024
        private const val LOCAL_MEMBERSHIP_TTL_NANOS: Long = 60_000_000_000L

        /**
         * Bits between cooperative-cancellation probes when encoding or decoding a bitstring.
         *
         * Small enough that a cancelled call abandons a default 131072-bit list after at most
         * 8192 bit operations, large enough that the probe itself is not measurable against the
         * per-bit work. Must stay a divisor of 8 so the byte-indexed decode loop probes on the
         * same stride as the bit-indexed encode loop.
         */
        private const val CANCELLATION_PROBE_STRIDE: Int = 8192

        private val vcJson =
            Json {
                serializersModule = SerializationModule.default
                ignoreUnknownKeys = true
            }
    }

    private val logger = LoggerFactory.getLogger(BitstringStatusListManager::class.java)

    /** status list id -> (held locally?, expiry in [System.nanoTime] terms); see [isLocalList]. */
    private val localListMembership = java.util.concurrent.ConcurrentHashMap<String, Pair<Boolean, Long>>()

    init {
        require(bitsPerEntry == 1 || bitsPerEntry == 2) {
            "bitsPerEntry must be 1 or 2, got $bitsPerEntry"
        }
        baseUrl?.let { validateBaseUrl(it) }
        initializeSchema()
    }

    /**
     * Fail fast on a misconfigured [baseUrl].
     *
     * The status list VC's `credentialSubject.id` is derived as `"<baseUrl>/<statusListId>"`.
     * If [baseUrl] is not a valid absolute http(s) URL (e.g. `"my host:8080"`), that derived id
     * is a syntactically-invalid IRI — JSON-LD `toRdf` would DROP the subject's triples, leaving
     * `statusPurpose`/`encodedList` UNSIGNED while the VC still verifies (forgeable revocation
     * data). Rejecting at construction time keeps the bypass closed before any VC is issued.
     */
    private fun validateBaseUrl(baseUrl: String) {
        val uri =
            try {
                java.net.URI(baseUrl)
            } catch (e: java.net.URISyntaxException) {
                throw IllegalArgumentException(
                    "baseUrl must be a valid absolute http(s) URL; '$baseUrl' is not a valid URI " +
                        "(${e.reason}). The status list VC's credentialSubject.id is derived from it " +
                        "as \"<baseUrl>/<id>\"; a malformed baseUrl would yield an invalid IRI whose " +
                        "triples JSON-LD toRdf drops, leaving the status (encodedList) unsigned.",
                )
            }
        val scheme = uri.scheme?.lowercase()
        require(uri.isAbsolute && (scheme == "http" || scheme == "https")) {
            "baseUrl must be a valid absolute http(s) URL; '$baseUrl' is not " +
                "(scheme='${uri.scheme}'). The status list VC's credentialSubject.id is derived " +
                "from it as \"<baseUrl>/<id>\"; a non-http(s) or relative baseUrl would yield an " +
                "invalid/relative IRI whose triples JSON-LD toRdf drops, leaving the status " +
                "(encodedList) unsigned."
        }
    }

    // -------------------------------------------------------------------------
    // Schema initialisation
    // -------------------------------------------------------------------------

    private fun initializeSchema() {
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            try {
                conn
                    .prepareStatement(
                        """
                        CREATE TABLE IF NOT EXISTS bitstring_status_lists (
                            id VARCHAR(255) PRIMARY KEY,
                            issuer_did VARCHAR(255) NOT NULL,
                            purpose VARCHAR(50) NOT NULL,
                            size INT NOT NULL,
                            bits_per_entry INT NOT NULL DEFAULT 1,
                            encoded_list TEXT NOT NULL,
                            status_list_vc TEXT,
                            created_at TIMESTAMP NOT NULL,
                            updated_at TIMESTAMP NOT NULL
                        )
                        """.trimIndent(),
                    ).use { it.execute() }

                conn
                    .prepareStatement(
                        """
                        CREATE TABLE IF NOT EXISTS bitstring_credential_indices (
                            credential_id VARCHAR(255) NOT NULL,
                            status_list_id VARCHAR(255) NOT NULL REFERENCES bitstring_status_lists(id),
                            entry_index INT NOT NULL,
                            PRIMARY KEY (credential_id, status_list_id)
                        )
                        """.trimIndent(),
                    ).use { it.execute() }

                // Each bit position may be bound to at most ONE credential: two concurrent
                // assignments racing to the same index must not both succeed (one retries).
                conn
                    .prepareStatement(
                        """
                        CREATE UNIQUE INDEX IF NOT EXISTS ux_bitstring_indices_list_entry
                        ON bitstring_credential_indices (status_list_id, entry_index)
                        """.trimIndent(),
                    ).use { it.execute() }

                conn
                    .prepareStatement(
                        """
                        CREATE TABLE IF NOT EXISTS bitstring_next_index (
                            status_list_id VARCHAR(255) PRIMARY KEY REFERENCES bitstring_status_lists(id),
                            next_index INT NOT NULL DEFAULT 0
                        )
                        """.trimIndent(),
                    ).use { it.execute() }

                // Free list of indices that were allocated but never issued (see releaseStatusListIndex).
                conn
                    .prepareStatement(
                        """
                        CREATE TABLE IF NOT EXISTS bitstring_released_indices (
                            status_list_id VARCHAR(255) NOT NULL,
                            entry_index INT NOT NULL,
                            released_at TIMESTAMP NOT NULL,
                            PRIMARY KEY (status_list_id, entry_index)
                        )
                        """.trimIndent(),
                    ).use { it.execute() }

                // Indices whose status was ever written. Such an index was demonstrably in use by an
                // issued credential, so it can never be released for reuse, even if its bit is clear now.
                conn
                    .prepareStatement(
                        """
                        CREATE TABLE IF NOT EXISTS bitstring_touched_indices (
                            status_list_id VARCHAR(255) NOT NULL,
                            entry_index INT NOT NULL,
                            PRIMARY KEY (status_list_id, entry_index)
                        )
                        """.trimIndent(),
                    ).use { it.execute() }

                conn.commit()
            } catch (e: Exception) {
                runCatching { conn.rollback() }
                throw TrustWeaveException.InvalidState(
                    message = "Failed to initialise bitstring status list schema: ${e.message}",
                    cause = e,
                )
            } finally {
                runCatching { conn.autoCommit = true }
            }
        }
    }

    // -------------------------------------------------------------------------
    // CredentialRevocationManager
    // -------------------------------------------------------------------------

    override suspend fun createStatusList(
        issuerDid: String,
        purpose: StatusPurpose,
        size: Int,
        customId: String?,
    ): StatusListId =
        withContext(Dispatchers.IO) {
            val id = customId ?: UUID.randomUUID().toString()
            val effectiveSize =
                if (size < MIN_STATUS_LIST_SIZE_BITS) {
                    logger.warn(
                        "Requested status list size {} is below the W3C Bitstring Status List minimum of {} bits; " +
                            "using the minimum instead",
                        size,
                        MIN_STATUS_LIST_SIZE_BITS,
                    )
                    MIN_STATUS_LIST_SIZE_BITS
                } else {
                    size
                }
            val bitSet = BitSet(effectiveSize)
            val encodedList = encodeBitSet(bitSet, effectiveSize)
            val now = Clock.System.now()

            dataSource.connection.use { conn ->
                conn.autoCommit = false
                try {
                    conn
                        .prepareStatement(
                            """
                            INSERT INTO bitstring_status_lists
                                (id, issuer_did, purpose, size, bits_per_entry, encoded_list, status_list_vc, created_at, updated_at)
                            VALUES (?, ?, ?, ?, ?, ?, NULL, ?, ?)
                            """.trimIndent(),
                        ).use { stmt ->
                            stmt.setString(1, id)
                            stmt.setString(2, issuerDid)
                            stmt.setString(3, purpose.name)
                            stmt.setInt(4, effectiveSize)
                            stmt.setInt(5, bitsPerEntry)
                            stmt.setString(6, encodedList)
                            stmt.setTimestamp(7, Timestamp(now.toEpochMilliseconds()))
                            stmt.setTimestamp(8, Timestamp(now.toEpochMilliseconds()))
                            stmt.executeUpdate()
                        }

                    conn
                        .prepareStatement(
                            "INSERT INTO bitstring_next_index (status_list_id, next_index) VALUES (?, 0)",
                        ).use { stmt ->
                            stmt.setString(1, id)
                            stmt.executeUpdate()
                        }

                    conn.commit()
                } catch (e: CancellationException) {
                    runCatching { conn.rollback() }
                    throw e
                } catch (e: Exception) {
                    runCatching { conn.rollback() }
                    throw TrustWeaveException.InvalidState(
                        message = "Failed to create bitstring status list: ${e.message}",
                        cause = e,
                    )
                } finally {
                    runCatching { conn.autoCommit = true }
                }
            }

            localListMembership.remove(id)
            StatusListId(id)
        }

    override suspend fun revokeCredential(
        credentialId: String,
        statusListId: StatusListId,
    ): Boolean =
        withContext(Dispatchers.IO) {
            updateCredentialStatus(credentialId, statusListId.toString(), revoked = true, suspended = null)
        }

    override suspend fun suspendCredential(
        credentialId: String,
        statusListId: StatusListId,
    ): Boolean =
        withContext(Dispatchers.IO) {
            updateCredentialStatus(credentialId, statusListId.toString(), revoked = null, suspended = true)
        }

    override suspend fun unrevokeCredential(
        credentialId: String,
        statusListId: StatusListId,
    ): Boolean =
        withContext(Dispatchers.IO) {
            updateCredentialStatus(credentialId, statusListId.toString(), revoked = false, suspended = null)
        }

    override suspend fun unsuspendCredential(
        credentialId: String,
        statusListId: StatusListId,
    ): Boolean =
        withContext(Dispatchers.IO) {
            updateCredentialStatus(credentialId, statusListId.toString(), revoked = null, suspended = false)
        }

    override suspend fun checkRevocationStatus(credential: VerifiableCredential): RevocationStatus =
        withContext(Dispatchers.IO) {
            val credentialStatus =
                credential.credentialStatus
                    ?: return@withContext RevocationStatus(revoked = false, suspended = false)

            // Fail closed: once a credential declares a status entry, an undeterminable
            // index or an unknown status list must surface as an error, never as "valid".
            val statusListId = credentialStatus.statusListCredential ?: credentialStatus.id
            if (remoteStatusLists != null && isRemoteCandidate(statusListId)) {
                val declaredSize =
                    credentialStatus.statusSize
                        ?: (credentialStatus.formatData["statusSize"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull()
                if (declaredSize != null && declaredSize !in 1..8) {
                    throw TrustWeaveException.InvalidState(
                        code = "STATUS_SIZE_UNSUPPORTED",
                        message = "Remote status entries with statusSize $declaredSize are not supported (expected 1..8); failing closed",
                        context = mapOf("statusListId" to statusListId.toString()),
                    )
                }
                val entryMessages =
                    credentialStatus.statusMessage
                        ?.mapNotNull { sm ->
                            val code =
                                if (sm.status.startsWith("0x", ignoreCase = true)) {
                                    sm.status.substring(2).toIntOrNull(16)
                                } else {
                                    sm.status.toIntOrNull()
                                }
                            code?.let { it to sm.message }
                        }?.toMap()
                        .orEmpty()
                val remoteIndex =
                    credentialStatus.statusListIndex?.toIntOrNull()
                        ?: throw TrustWeaveException.InvalidState(
                            code = "STATUS_LIST_INDEX_UNKNOWN",
                            message = "Credential status entry for remote list $statusListId has no numeric statusListIndex",
                            context = mapOf("statusListId" to statusListId.toString()),
                        )
                return@withContext checkRemote(
                    statusListId,
                    remoteIndex,
                    expectedIssuer = credential.issuer.id.value,
                    entryPurpose = credentialStatus.statusPurpose,
                    entryStatusSize = declaredSize,
                    entryStatusMessages = entryMessages,
                )
            }
            val index =
                credentialStatus.statusListIndex?.toIntOrNull()
                    ?: credential.id?.toString()?.let { getCredentialIndex(it, statusListId) }
                    ?: throw TrustWeaveException.InvalidState(
                        code = "STATUS_LIST_INDEX_UNKNOWN",
                        message =
                            "Credential declares a status entry in status list $statusListId " +
                                "but its status list index cannot be determined; " +
                                "failing closed instead of reporting a valid status",
                        context =
                            mapOf(
                                "statusListId" to statusListId.toString(),
                                "credentialId" to credential.id?.toString(),
                            ),
                    )

            checkStatusByIndexInternal(statusListId, index, expectedPurpose = credentialStatus.statusPurpose)
        }

    override suspend fun checkStatusByIndex(
        statusListId: StatusListId,
        index: Int,
    ): RevocationStatus = checkStatusByIndexInternal(statusListId, index, expectedPurpose = null)

    private suspend fun checkStatusByIndexInternal(
        statusListId: StatusListId,
        index: Int,
        expectedPurpose: StatusPurpose?,
    ): RevocationStatus =
        withContext(Dispatchers.IO) {
            if (remoteStatusLists != null && isRemoteCandidate(statusListId)) {
                return@withContext checkRemote(statusListId, index, expectedIssuer = null, entryPurpose = expectedPurpose)
            }
            val row =
                loadStatusListRow(statusListId.toString())
                    ?: throw statusListUnavailable(statusListId)

            requireIndexInRange(index, row, statusListId)

            val bitSet = decodeBitSet(row.encodedList, row.size)
            val purpose = parsePurpose(row.purpose)

            if (row.bitsPerEntry == 1 && expectedPurpose != null && expectedPurpose != purpose) {
                throw TrustWeaveException.InvalidState(
                    code = "STATUS_PURPOSE_MISMATCH",
                    message =
                        "Credential status entry purpose ${expectedPurpose.stringValue} does not match the " +
                            "status list purpose ${purpose.stringValue}; failing closed",
                    context = mapOf("statusListId" to statusListId.toString()),
                )
            }

            val (revoked, suspended) =
                when {
                    row.bitsPerEntry == 2 -> {
                        val revBit = index * 2
                        val susBit = index * 2 + 1
                        Pair(bitSet.get(revBit), bitSet.get(susBit))
                    }
                    purpose == StatusPurpose.REVOCATION -> Pair(bitSet.get(index), false)
                    else -> Pair(false, bitSet.get(index))
                }

            RevocationStatus(
                revoked = revoked,
                suspended = suspended,
                statusListId = statusListId,
                index = index,
            )
        }

    override suspend fun checkStatusByCredentialId(
        credentialId: String,
        statusListId: StatusListId,
    ): RevocationStatus =
        withContext(Dispatchers.IO) {
            if (loadStatusListRow(statusListId.toString()) == null) {
                throw statusListUnavailable(statusListId)
            }
            // Fail closed: without an index assignment the status cannot be determined.
            val index =
                getCredentialIndex(credentialId, statusListId)
                    ?: throw TrustWeaveException.NotFound(
                        resource =
                            "status list index for credential '$credentialId' " +
                                "in status list '$statusListId'",
                    )
            checkStatusByIndex(statusListId, index)
        }

    override suspend fun getCredentialIndex(
        credentialId: String,
        statusListId: StatusListId,
    ): Int? =
        withContext(Dispatchers.IO) {
            dataSource.connection.use { conn ->
                conn
                    .prepareStatement(
                        "SELECT entry_index FROM bitstring_credential_indices WHERE credential_id = ? AND status_list_id = ?",
                    ).use { stmt ->
                        stmt.setString(1, credentialId)
                        stmt.setString(2, statusListId.toString())
                        stmt.executeQuery().use { rs ->
                            if (rs.next()) rs.getInt("entry_index") else null
                        }
                    }
            }
        }

    override suspend fun assignCredentialIndex(
        credentialId: String,
        statusListId: StatusListId,
        index: Int?,
    ): Int =
        withContext(Dispatchers.IO) {
            val row =
                loadStatusListRow(statusListId.toString())
                    ?: throw IllegalArgumentException("Status list not found: $statusListId")
            index?.let { requireIndexInRange(it, row, statusListId) }

            dataSource.connection.use { conn ->
                conn.autoCommit = false
                try {
                    val sid = statusListId.toString()
                    // Idempotent: return existing index if already assigned
                    val existingIndex =
                        conn
                            .prepareStatement(
                                "SELECT entry_index FROM bitstring_credential_indices WHERE credential_id = ? AND status_list_id = ?",
                            ).use { stmt ->
                                stmt.setString(1, credentialId)
                                stmt.setString(2, sid)
                                stmt.executeQuery().use { rs ->
                                    if (rs.next()) rs.getInt("entry_index") else null
                                }
                            }
                    if (existingIndex != null) {
                        conn.rollback()
                        return@withContext existingIndex
                    }

                    val assignedIndex =
                        if (index != null) {
                            val count =
                                conn
                                    .prepareStatement(
                                        "SELECT COUNT(*) AS cnt FROM bitstring_credential_indices WHERE status_list_id = ? AND entry_index = ?",
                                    ).use { stmt ->
                                        stmt.setString(1, sid)
                                        stmt.setInt(2, index)
                                        stmt.executeQuery().use { rs ->
                                            rs.next()
                                            rs.getInt("cnt")
                                        }
                                    }
                            if (count > 0) {
                                throw IllegalArgumentException("Index $index is already assigned in status list $statusListId")
                            }
                            conn
                                .prepareStatement(
                                    "INSERT INTO bitstring_credential_indices (credential_id, status_list_id, entry_index) VALUES (?, ?, ?)",
                                ).use { stmt ->
                                    stmt.setString(1, credentialId)
                                    stmt.setString(2, sid)
                                    stmt.setInt(3, index)
                                    stmt.executeUpdate()
                                }
                            conn
                                .prepareStatement(
                                    "DELETE FROM bitstring_released_indices WHERE status_list_id = ? AND entry_index = ?",
                                ).use { stmt ->
                                    stmt.setString(1, sid)
                                    stmt.setInt(2, index)
                                    stmt.executeUpdate()
                                }
                            index
                        } else {
                            insertNextAvailableIndex(credentialId, sid, row, conn)
                        }

                    conn.commit()
                    assignedIndex
                } catch (cancelled: CancellationException) {
                    runCatching { conn.rollback() }
                    throw cancelled
                } catch (e: Exception) {
                    runCatching { conn.rollback() }
                    throw e
                } finally {
                    runCatching { conn.autoCommit = true }
                }
            }
        }

    override suspend fun revokeCredentials(
        credentialIds: List<String>,
        statusListId: StatusListId,
    ): Map<String, Boolean> =
        withContext(Dispatchers.IO) {
            val row =
                loadStatusListRow(statusListId.toString())
                    ?: return@withContext credentialIds.associateWith { false }

            if (row.bitsPerEntry == 1 && parsePurpose(row.purpose) != StatusPurpose.REVOCATION) {
                return@withContext credentialIds.associateWith { false }
            }

            dataSource.connection.use { conn ->
                conn.autoCommit = false
                try {
                    // Lock the status list row and re-read encoded_list AND size INSIDE this
                    // transaction: decoding a pre-transaction snapshot would let a concurrent
                    // update be silently overwritten (lost update), and re-encoding at a stale
                    // size would truncate a concurrently expanded tail region.
                    val locked = lockAndReadStatusList(statusListId.toString(), conn)
                    val lockedRow = row.copy(size = locked.size, encodedList = locked.encodedList)
                    val bitSet = decodeBitSet(locked.encodedList, locked.size)
                    val results = mutableMapOf<String, Boolean>()

                    for (credentialId in credentialIds) {
                        val entryIndex = getOrAssignIndex(credentialId, statusListId.toString(), lockedRow, conn)
                        requireIndexInRange(entryIndex, lockedRow, statusListId)
                        val bitIndex = if (lockedRow.bitsPerEntry == 2) entryIndex * 2 else entryIndex
                        bitSet.set(bitIndex, true)
                        markTouched(conn, statusListId.toString(), entryIndex)
                        results[credentialId] = true
                    }

                    val newEncodedList = encodeBitSet(bitSet, locked.size)
                    persistEncodedList(statusListId.toString(), newEncodedList, conn)

                    conn.commit()
                    results
                } catch (e: CancellationException) {
                    runCatching { conn.rollback() }
                    throw e
                } catch (e: Exception) {
                    runCatching { conn.rollback() }
                    logger.error(
                        "Failed to revoke credentials in bitstring status list {}: {}",
                        statusListId,
                        e.message,
                        e,
                    )
                    throw TrustWeaveException.InvalidState(
                        message = "Failed to revoke credentials in bitstring status list $statusListId: ${e.message}",
                        cause = e,
                    )
                } finally {
                    runCatching { conn.autoCommit = true }
                }
            }
        }

    /**
     * Apply a batch of status updates in a single transaction.
     *
     * Concurrency: the status list row is locked and both `encoded_list` and `size`
     * are re-read INSIDE the write transaction via [lockAndReadStatusList], so
     * concurrent writers serialize on the row instead of overwriting each other's
     * bits from a stale pre-transaction snapshot (lost update), and the re-encode
     * uses the locked size so a concurrent [expandStatusList] is never truncated
     * back to the stale pre-transaction size.
     *
     * Index validation deliberately uses the pre-transaction size: indices valid
     * against the old size remain valid under the lock (size only grows), and
     * validating before the transaction lets RANGE_ERROR surface as-is without
     * writing anything for a partially invalid batch.
     */
    override suspend fun updateStatusListBatch(
        statusListId: StatusListId,
        updates: List<StatusUpdate>,
    ) = withContext(Dispatchers.IO) {
        val row =
            loadStatusListRow(statusListId.toString())
                ?: throw IllegalArgumentException("Status list not found: $statusListId")

        val purpose = parsePurpose(row.purpose)
        // Validate every index before opening the transaction so RANGE_ERROR surfaces
        // as-is and nothing is written for a partially invalid batch.
        for (update in updates) {
            requireIndexInRange(update.index, row, statusListId)
        }

        dataSource.connection.use { conn ->
            conn.autoCommit = false
            try {
                // Lock the status list row and re-read encoded_list AND size INSIDE this
                // transaction: decoding a pre-transaction snapshot would let a concurrent
                // update be silently overwritten (lost update), and re-encoding at a stale
                // size would truncate a concurrently expanded tail region.
                val locked = lockAndReadStatusList(statusListId.toString(), conn)
                val bitSet = decodeBitSet(locked.encodedList, locked.size)

                for (update in updates) {
                    if (update.revoked != null || update.suspended != null) {
                        markTouched(conn, statusListId.toString(), update.index)
                    }
                    if (row.bitsPerEntry == 2) {
                        update.revoked?.let { bitSet.set(update.index * 2, it) }
                        update.suspended?.let { bitSet.set(update.index * 2 + 1, it) }
                    } else {
                        when {
                            update.revoked != null && purpose == StatusPurpose.REVOCATION ->
                                bitSet.set(update.index, update.revoked!!)
                            update.suspended != null && purpose == StatusPurpose.SUSPENSION ->
                                bitSet.set(update.index, update.suspended!!)
                        }
                    }
                }

                val newEncodedList = encodeBitSet(bitSet, locked.size)
                persistEncodedList(statusListId.toString(), newEncodedList, conn)
                conn.commit()
            } catch (e: CancellationException) {
                runCatching { conn.rollback() }
                throw e
            } catch (e: Exception) {
                runCatching { conn.rollback() }
                logger.error(
                    "Failed to apply batch status updates to bitstring status list {}: {}",
                    statusListId,
                    e.message,
                    e,
                )
                throw TrustWeaveException.InvalidState(
                    message =
                        "Failed to apply batch status updates to bitstring status list " +
                            "$statusListId: ${e.message}",
                    cause = e,
                )
            } finally {
                runCatching { conn.autoCommit = true }
            }
        }
    }

    override suspend fun getStatusListStatistics(statusListId: StatusListId): StatusListStatistics? =
        withContext(Dispatchers.IO) {
            val row = loadStatusListRow(statusListId.toString()) ?: return@withContext null

            val usedIndices =
                dataSource.connection.use { conn ->
                    conn
                        .prepareStatement(
                            "SELECT COUNT(*) AS cnt FROM bitstring_credential_indices WHERE status_list_id = ?",
                        ).use { stmt ->
                            stmt.setString(1, statusListId.toString())
                            stmt.executeQuery().use { rs ->
                                rs.next()
                                rs.getInt("cnt")
                            }
                        }
                }

            val bitSet = decodeBitSet(row.encodedList, row.size)
            val purpose = parsePurpose(row.purpose)
            val totalCapacity = if (row.bitsPerEntry == 2) row.size / 2 else row.size

            StatusListStatistics(
                statusListId = statusListId,
                issuerDid = row.issuerDid,
                purpose = purpose,
                totalCapacity = totalCapacity,
                usedIndices = usedIndices,
                revokedCount =
                    if (purpose == StatusPurpose.REVOCATION || row.bitsPerEntry == 2) {
                        countBits(bitSet, row.bitsPerEntry, revocationBit = true)
                    } else {
                        0
                    },
                suspendedCount =
                    if (purpose == StatusPurpose.SUSPENSION || row.bitsPerEntry == 2) {
                        countBits(bitSet, row.bitsPerEntry, revocationBit = false)
                    } else {
                        0
                    },
                availableIndices = totalCapacity - usedIndices,
                lastUpdated = row.updatedAt,
            )
        }

    override suspend fun getStatusList(statusListId: StatusListId): StatusListMetadata? =
        withContext(Dispatchers.IO) {
            val row = loadStatusListRow(statusListId.toString()) ?: return@withContext null
            StatusListMetadata(
                id = statusListId,
                issuerDid = row.issuerDid,
                purpose = parsePurpose(row.purpose),
                size = row.size,
                createdAt = row.createdAt,
                lastUpdated = row.updatedAt,
            )
        }

    override suspend fun listStatusLists(issuerDid: String?): List<StatusListMetadata> =
        withContext(Dispatchers.IO) {
            dataSource.connection.use { conn ->
                val sql =
                    if (issuerDid != null) {
                        "SELECT id, issuer_did, purpose, size, created_at, updated_at FROM bitstring_status_lists WHERE issuer_did = ?"
                    } else {
                        "SELECT id, issuer_did, purpose, size, created_at, updated_at FROM bitstring_status_lists"
                    }
                conn.prepareStatement(sql).use { stmt ->
                    if (issuerDid != null) stmt.setString(1, issuerDid)

                    stmt.executeQuery().use { rs ->
                        val results = mutableListOf<StatusListMetadata>()
                        while (rs.next()) {
                            val createdAt = rs.getTimestamp("created_at")?.toKotlinInstant() ?: Clock.System.now()
                            val updatedAt = rs.getTimestamp("updated_at")?.toKotlinInstant() ?: Clock.System.now()
                            results.add(
                                StatusListMetadata(
                                    id = StatusListId(rs.getString("id")),
                                    issuerDid = rs.getString("issuer_did"),
                                    purpose = parsePurpose(rs.getString("purpose")),
                                    size = rs.getInt("size"),
                                    createdAt = createdAt,
                                    lastUpdated = updatedAt,
                                ),
                            )
                        }
                        results
                    }
                }
            }
        }

    override suspend fun deleteStatusList(statusListId: StatusListId): Boolean =
        withContext(Dispatchers.IO) {
            dataSource.connection.use { conn ->
                conn.autoCommit = false
                try {
                    val id = statusListId.toString()
                    for (table in listOf("bitstring_released_indices", "bitstring_touched_indices")) {
                        conn
                            .prepareStatement("DELETE FROM $table WHERE status_list_id = ?")
                            .use { stmt ->
                                stmt.setString(1, id)
                                stmt.executeUpdate()
                            }
                    }
                    conn
                        .prepareStatement(
                            "DELETE FROM bitstring_credential_indices WHERE status_list_id = ?",
                        ).use { stmt ->
                            stmt.setString(1, id)
                            stmt.executeUpdate()
                        }
                    conn
                        .prepareStatement(
                            "DELETE FROM bitstring_next_index WHERE status_list_id = ?",
                        ).use { stmt ->
                            stmt.setString(1, id)
                            stmt.executeUpdate()
                        }
                    val deleted =
                        conn
                            .prepareStatement(
                                "DELETE FROM bitstring_status_lists WHERE id = ?",
                            ).use { stmt ->
                                stmt.setString(1, id)
                                stmt.executeUpdate() > 0
                            }
                    conn.commit()
                    localListMembership.remove(id)
                    synchronized(signedCache) { signedCache.remove(id) }
                    deleted
                } catch (cancelled: CancellationException) {
                    runCatching { conn.rollback() }
                    throw cancelled
                } catch (e: SQLException) {
                    runCatching { conn.rollback() }
                    logger.error("Failed to delete bitstring status list {}: {}", statusListId, e.message, e)
                    throw TrustWeaveException.InvalidState(
                        message = "Failed to delete bitstring status list $statusListId: ${e.message}",
                        cause = e,
                    )
                } finally {
                    runCatching { conn.autoCommit = true }
                }
            }
        }

    /**
     * Grow the status list by [additionalSize] bits, preserving all existing bits.
     *
     * Concurrency: the status list row is locked and both `encoded_list` and `size`
     * are re-read INSIDE the write transaction via [lockAndReadStatusList], so a
     * concurrent status update or expansion committed after the initial existence
     * check is never overwritten from a stale snapshot (lost update / size rollback).
     *
     * The expanded list is re-encoded through [encodeBitSet], so the multibase `u`
     * prefix and MSB-first bit ordering of `encodedList` are preserved.
     */
    override suspend fun expandStatusList(
        statusListId: StatusListId,
        additionalSize: Int,
    ) = withContext(Dispatchers.IO) {
        require(additionalSize > 0) {
            "additionalSize must be positive, got $additionalSize"
        }
        if (loadStatusListRow(statusListId.toString()) == null) {
            throw IllegalArgumentException("Status list not found: $statusListId")
        }

        dataSource.connection.use { conn ->
            conn.autoCommit = false
            try {
                // Lock the status list row and re-read encoded_list AND size INSIDE this
                // transaction: expanding a pre-transaction snapshot would silently discard
                // bits set by a concurrent writer (lost update), and a stale size would
                // undo a concurrent expansion committed after the existence check above.
                val locked = lockAndReadStatusList(statusListId.toString(), conn)
                val currentBitSet = decodeBitSet(locked.encodedList, locked.size)
                val currentSize = locked.size

                require(additionalSize <= Int.MAX_VALUE - currentSize) {
                    "Expanding status list $statusListId of size $currentSize by $additionalSize exceeds Int.MAX_VALUE"
                }

                val newSize = currentSize + additionalSize
                val newBitSet = BitSet(newSize)
                for (i in 0 until currentSize) {
                    if (currentBitSet.get(i)) newBitSet.set(i, true)
                }

                val newEncodedList = encodeBitSet(newBitSet, newSize)
                persistEncodedList(statusListId.toString(), newEncodedList, conn)
                conn
                    .prepareStatement(
                        "UPDATE bitstring_status_lists SET size = ? WHERE id = ?",
                    ).use { stmt ->
                        stmt.setInt(1, newSize)
                        stmt.setString(2, statusListId.toString())
                        stmt.executeUpdate()
                    }
                conn.commit()
            } catch (cancelled: CancellationException) {
                runCatching { conn.rollback() }
                throw cancelled
            } catch (e: Exception) {
                runCatching { conn.rollback() }
                throw e
            } finally {
                runCatching { conn.autoCommit = true }
            }
        }
        Unit
    }

    // -------------------------------------------------------------------------
    // Status list VC building and signing
    // -------------------------------------------------------------------------

    /**
     * Build a signed [VerifiableCredential] for the given status list.
     *
     * The VC type is `["VerifiableCredential", "BitstringStatusListCredential"]`.
     * The `credentialSubject` contains `type = "BitstringStatusList"`, `statusPurpose`,
     * and `encodedList` as specified by W3C Bitstring Status List v1.0.
     *
     * Signing is delegated to the configured [proofEngine] using the issuer's real
     * [issuerKeyId] (a verification method published in the issuer's DID document),
     * so the resulting credential is verifiable by third parties. Keys are never
     * fabricated for signing.
     *
     * @throws ConfigException if no [proofEngine]/[issuerKeyId] is configured, or the
     *   configured key does not belong to the status list's issuer DID
     * @throws IllegalArgumentException if the status list does not exist
     */
    private class SignedCacheEntry(
        val encodedList: String,
        val issuerDid: String,
        val purpose: String,
        val credential: VerifiableCredential,
        val signedAt: Instant,
    )

    private val signedCache =
        object : LinkedHashMap<String, SignedCacheEntry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SignedCacheEntry>?): Boolean =
                size > SIGNED_CACHE_MAX_ENTRIES
        }

    suspend fun buildStatusListVc(statusListId: StatusListId): VerifiableCredential =
        withContext(Dispatchers.IO) {
            val engine =
                proofEngine ?: throw ConfigException.InvalidFormat(
                    parseError =
                        "No proof engine configured for signing status list credentials. " +
                            "Provide a ProofEngine (wired to the issuer's KMS) when constructing " +
                            "BitstringStatusListManager; status list credentials are never signed " +
                            "with fabricated keys.",
                    field = "proofEngine",
                )
            val signingKeyId =
                issuerKeyId ?: throw ConfigException.InvalidFormat(
                    parseError =
                        "No issuer signing key configured for status list credentials. " +
                            "Provide the issuer's verification method ID (issuerKeyId) when " +
                            "constructing BitstringStatusListManager.",
                    field = "issuerKeyId",
                )

            val row =
                loadStatusListRow(statusListId.toString())
                    ?: throw IllegalArgumentException("Status list not found: $statusListId")

            if (signingKeyId.did.value != row.issuerDid) {
                throw ConfigException.InvalidFormat(
                    parseError =
                        "Configured issuerKeyId belongs to '${signingKeyId.did.value}' " +
                            "but the status list is issued by '${row.issuerDid}'; refusing to sign.",
                    field = "issuerKeyId",
                )
            }

            // The same bits under the same issuer and purpose, signed recently enough: serve what was signed.
            if (signedStatusListCacheTtl.isPositive()) {
                val cached = synchronized(signedCache) { signedCache[statusListId.toString()] }
                if (cached != null &&
                    cached.encodedList == row.encodedList &&
                    cached.issuerDid == row.issuerDid &&
                    cached.purpose == row.purpose &&
                    Clock.System.now() - cached.signedAt < signedStatusListCacheTtl
                ) {
                    return@withContext cached.credential
                }
            }

            val purpose = parsePurpose(row.purpose)

            val ttlMs =
                if (signedStatusListCacheTtl.isPositive()) {
                    signedStatusListCacheTtl.inWholeMilliseconds
                } else {
                    DEFAULT_SIGNED_CACHE_TTL.inWholeMilliseconds
                }
            val subjectClaims =
                buildJsonObject {
                    put("type", "BitstringStatusList")
                    put("statusPurpose", purpose.stringValue)
                    put("encodedList", row.encodedList)
                    put("ttl", ttlMs)
                }

            // SECURITY: the credentialSubject.id MUST be an ABSOLUTE IRI. JSON-LD RDFC-1.0
            // canonicalization (JsonLd.toRdf) DROPS every triple whose subject is a relative IRI;
            // a bare status-list id (e.g. a raw UUID with no scheme) would therefore leave the
            // subject's statusPurpose/encodedList triples UNSIGNED while the VC still verifies —
            // forgeable revocation data. We always derive an absolute IRI:
            //   - baseUrl set  -> "<baseUrl>/<id>" (an absolute http(s) URL where the list is hosted)
            //   - baseUrl null -> "urn:uuid:<id>"  (StatusListId is a UUID by default; urn:uuid is
            //                      an absolute IRI whose triples ARE emitted and signed)
            val subjectId =
                baseUrl?.let { "${it.trimEnd('/')}/$statusListId" }
                    ?: "urn:uuid:$statusListId"

            val nowInstant = Clock.System.now()
            val request =
                IssuanceRequest(
                    format = engine.format,
                    issuer = Issuer.from(row.issuerDid),
                    issuerKeyId = signingKeyId,
                    validFrom = nowInstant,
                    validUntil = nowInstant + kotlin.time.Duration.parse("${ttlMs}ms"),
                    credentialSubject =
                        CredentialSubject.fromIri(
                            Iri(subjectId),
                            claims = subjectClaims,
                        ),
                    type =
                        listOf(
                            CredentialType.VerifiableCredential,
                            CredentialType.Custom("BitstringStatusListCredential"),
                        ),
                    // The W3C Bitstring Status List terms (BitstringStatusList, statusPurpose,
                    // encodedList) are defined only in the VC 2.0 base context. Declare it so the
                    // proof engine does not drop these subject claims at JSON-LD canonicalization
                    // (which would otherwise fail closed, since dropped claims are not signed).
                    proofOptions =
                        ProofOptions(
                            additionalOptions =
                                buildMap {
                                    put(JsonLdContexts.CONTEXTS_PROOF_OPTION, listOf(VC_2_0_CONTEXT))
                                    kmsKeyId?.takeIf { it.isNotBlank() }?.let { put(KMS_KEY_ID_OPTION, it) }
                                },
                        ),
                )

            val signedVc = engine.issue(request)
            // Post-check: never trust the engine to have honored the request — the published
            // status list VC must be issued by the status list's issuer DID.
            if (signedVc.issuer.id.value != row.issuerDid) {
                throw TrustWeaveException.InvalidState(
                    code = "STATUS_LIST_VC_ISSUER_MISMATCH",
                    message =
                        "Proof engine returned a status list credential issued by " +
                            "'${signedVc.issuer.id.value}' but status list $statusListId is issued by " +
                            "'${row.issuerDid}'; refusing to publish",
                )
            }
            if (signedVc.proof == null) {
                throw TrustWeaveException.InvalidState(
                    code = "STATUS_LIST_VC_UNSIGNED",
                    message =
                        "Proof engine returned an unsigned status list credential " +
                            "for $statusListId; refusing to publish",
                )
            }

            val signedVcJson = vcJson.encodeToString(VerifiableCredential.serializer(), signedVc)

            dataSource.connection.use { conn ->
                conn
                    .prepareStatement(
                        "UPDATE bitstring_status_lists SET status_list_vc = ?, updated_at = ? WHERE id = ?",
                    ).use { stmt ->
                        stmt.setString(1, signedVcJson)
                        stmt.setTimestamp(2, Timestamp(Clock.System.now().toEpochMilliseconds()))
                        stmt.setString(3, statusListId.toString())
                        stmt.executeUpdate()
                    }
            }

            if (signedStatusListCacheTtl.isPositive()) {
                synchronized(signedCache) {
                    signedCache[statusListId.toString()] =
                        SignedCacheEntry(row.encodedList, row.issuerDid, row.purpose, signedVc, Clock.System.now())
                }
            }

            signedVc
        }

    // -------------------------------------------------------------------------
    // Private helpers
    // -------------------------------------------------------------------------

    private suspend fun updateCredentialStatus(
        credentialId: String,
        statusListId: String,
        revoked: Boolean?,
        suspended: Boolean?,
    ): Boolean {
        val row = loadStatusListRow(statusListId) ?: return false
        val purpose = parsePurpose(row.purpose)

        // Validate purpose vs operation when single-bit mode.
        // Always use the list's persisted bits_per_entry, not this manager's constructor
        // value — a manager configured differently must not misinterpret an existing list.
        if (row.bitsPerEntry == 1) {
            if (revoked != null && purpose != StatusPurpose.REVOCATION) return false
            if (suspended != null && purpose != StatusPurpose.SUSPENSION) return false
        }

        return dataSource.connection.use { conn ->
            conn.autoCommit = false
            try {
                // Lock the status list row and re-read encoded_list AND size INSIDE this
                // transaction: decoding a pre-transaction snapshot would let a concurrent
                // update be silently overwritten (lost update), and re-encoding at a stale
                // size would truncate a concurrently expanded tail region.
                val locked = lockAndReadStatusList(statusListId, conn)
                val lockedRow = row.copy(size = locked.size, encodedList = locked.encodedList)
                val entryIndex = getOrAssignIndex(credentialId, statusListId, lockedRow, conn)
                requireIndexInRange(entryIndex, lockedRow, StatusListId(statusListId))
                val bitSet = decodeBitSet(locked.encodedList, locked.size)
                markTouched(conn, statusListId, entryIndex)

                if (row.bitsPerEntry == 2) {
                    revoked?.let { bitSet.set(entryIndex * 2, it) }
                    suspended?.let { bitSet.set(entryIndex * 2 + 1, it) }
                } else {
                    revoked?.let { bitSet.set(entryIndex, it) }
                    suspended?.let { bitSet.set(entryIndex, it) }
                }

                val newEncodedList = encodeBitSet(bitSet, locked.size)
                persistEncodedList(statusListId, newEncodedList, conn)
                conn.commit()
                true
            } catch (e: CancellationException) {
                runCatching { conn.rollback() }
                throw e
            } catch (e: Exception) {
                runCatching { conn.rollback() }
                logger.error(
                    "Failed to update status entry for credential {} in bitstring status list {}: {}",
                    credentialId,
                    statusListId,
                    e.message,
                    e,
                )
                throw TrustWeaveException.InvalidState(
                    message =
                        "Failed to update status entry for credential $credentialId " +
                            "in bitstring status list $statusListId: ${e.message}",
                    cause = e,
                )
            } finally {
                runCatching { conn.autoCommit = true }
            }
        }
    }

    /** Records that [index]'s status was written, which permanently bars it from release. */
    private fun markTouched(
        conn: Connection,
        statusListId: String,
        index: Int,
    ) {
        val exists =
            conn
                .prepareStatement(
                    "SELECT 1 FROM bitstring_touched_indices WHERE status_list_id = ? AND entry_index = ?",
                ).use { stmt ->
                    stmt.setString(1, statusListId)
                    stmt.setInt(2, index)
                    stmt.executeQuery().use { rs -> rs.next() }
                }
        if (exists) return
        conn
            .prepareStatement("INSERT INTO bitstring_touched_indices (status_list_id, entry_index) VALUES (?, ?)")
            .use { stmt ->
                stmt.setString(1, statusListId)
                stmt.setInt(2, index)
                stmt.executeUpdate()
            }
    }

    /**
     * Release an index allocated for a credential that was never issued.
     *
     * Releases only when ALL hold, checked under the list and counter row locks:
     * the index is currently bound to a credential; its status was never written
     * (no revoke/suspend/unrevoke/unsuspend, batch or otherwise, ever touched it);
     * and its bit(s) are clear. On success the binding is removed and the index goes
     * on a free list that the next allocation consumes before advancing the counter.
     * Anything else (unknown list, unallocated, out of range, ever-touched, bit set)
     * returns `false` and changes nothing.
     */
    override suspend fun releaseStatusListIndex(
        statusListId: StatusListId,
        index: Int,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val id = statusListId.toString()
            val row = loadStatusListRow(id) ?: return@withContext false
            if (index < 0 || index >= row.size / row.bitsPerEntry) return@withContext false

            dataSource.connection.use { conn ->
                conn.autoCommit = false
                try {
                    val locked = lockAndReadStatusList(id, conn)
                    // Same lock order as updateCredentialStatus (list row, then counter row); the
                    // counter row lock also fences concurrent allocators.
                    conn
                        .prepareStatement("SELECT next_index FROM bitstring_next_index WHERE status_list_id = ? FOR UPDATE")
                        .use { stmt ->
                            stmt.setString(1, id)
                            stmt.executeQuery().use { rs -> rs.next() }
                        }

                    val bound =
                        conn
                            .prepareStatement(
                                "SELECT 1 FROM bitstring_credential_indices WHERE status_list_id = ? AND entry_index = ?",
                            ).use { stmt ->
                                stmt.setString(1, id)
                                stmt.setInt(2, index)
                                stmt.executeQuery().use { rs -> rs.next() }
                            }
                    val touched =
                        conn
                            .prepareStatement(
                                "SELECT 1 FROM bitstring_touched_indices WHERE status_list_id = ? AND entry_index = ?",
                            ).use { stmt ->
                                stmt.setString(1, id)
                                stmt.setInt(2, index)
                                stmt.executeQuery().use { rs -> rs.next() }
                            }
                    if (!bound || touched) {
                        conn.rollback()
                        return@withContext false
                    }
                    val bits = decodeBitSet(locked.encodedList, locked.size)
                    val anySet = (0 until row.bitsPerEntry).any { bits.get(index * row.bitsPerEntry + it) }
                    if (anySet) {
                        conn.rollback()
                        return@withContext false
                    }

                    conn
                        .prepareStatement(
                            "DELETE FROM bitstring_credential_indices WHERE status_list_id = ? AND entry_index = ?",
                        ).use { stmt ->
                            stmt.setString(1, id)
                            stmt.setInt(2, index)
                            stmt.executeUpdate()
                        }
                    conn
                        .prepareStatement(
                            "INSERT INTO bitstring_released_indices (status_list_id, entry_index, released_at) VALUES (?, ?, ?)",
                        ).use { stmt ->
                            stmt.setString(1, id)
                            stmt.setInt(2, index)
                            stmt.setTimestamp(3, Timestamp(Clock.System.now().toEpochMilliseconds()))
                            stmt.executeUpdate()
                        }
                    conn.commit()
                    true
                } catch (cancelled: CancellationException) {
                    runCatching { conn.rollback() }
                    throw cancelled
                } catch (e: SQLException) {
                    runCatching { conn.rollback() }
                    throw TrustWeaveException.InvalidState(
                        message = "Failed to release index $index of bitstring status list $statusListId: ${e.message}",
                        cause = e,
                    )
                } finally {
                    runCatching { conn.autoCommit = true }
                }
            }
        }

    private fun getOrAssignIndex(
        credentialId: String,
        statusListId: String,
        row: StatusListRow,
        conn: Connection,
    ): Int {
        val existingIndex =
            conn
                .prepareStatement(
                    "SELECT entry_index FROM bitstring_credential_indices WHERE credential_id = ? AND status_list_id = ?",
                ).use { stmt ->
                    stmt.setString(1, credentialId)
                    stmt.setString(2, statusListId)
                    stmt.executeQuery().use { rs ->
                        if (rs.next()) rs.getInt("entry_index") else null
                    }
                }

        if (existingIndex != null) return existingIndex

        return insertNextAvailableIndex(credentialId, statusListId, row, conn)
    }

    /**
     * Claim the next free index for [credentialId] and insert the assignment row.
     *
     * Concurrency: the `UNIQUE (status_list_id, entry_index)` constraint guarantees a bit
     * position can never be bound to two credentials. If a concurrent writer claimed the
     * candidate index first, the insert fails with a unique violation; we roll back to a
     * savepoint (keeping the counter advance) and retry with the next index, bounded by
     * [MAX_INDEX_ASSIGNMENT_RETRIES]. Must be called inside an open transaction.
     */
    private fun insertNextAvailableIndex(
        credentialId: String,
        statusListId: String,
        row: StatusListRow,
        conn: Connection,
    ): Int {
        repeat(MAX_INDEX_ASSIGNMENT_RETRIES) {
            val next = getNextAvailableIndex(statusListId, conn)
            requireIndexInRange(next, row, StatusListId(statusListId))
            val savepoint = conn.setSavepoint()
            try {
                conn
                    .prepareStatement(
                        "INSERT INTO bitstring_credential_indices (credential_id, status_list_id, entry_index) VALUES (?, ?, ?)",
                    ).use { stmt ->
                        stmt.setString(1, credentialId)
                        stmt.setString(2, statusListId)
                        stmt.setInt(3, next)
                        stmt.executeUpdate()
                    }
                return next
            } catch (e: SQLException) {
                if (!isUniqueViolation(e)) throw e
                // A concurrent writer bound this index first; discard the failed insert
                // (but keep the counter advance) and retry with the next index.
                conn.rollback(savepoint)
            }
        }
        throw TrustWeaveException.InvalidState(
            code = "STATUS_LIST_INDEX_CONTENTION",
            message =
                "Could not assign a status list index for credential '$credentialId' " +
                    "in status list '$statusListId' after $MAX_INDEX_ASSIGNMENT_RETRIES attempts " +
                    "due to concurrent index assignments",
            context =
                mapOf(
                    "statusListId" to statusListId,
                    "credentialId" to credentialId,
                ),
        )
    }

    private fun isUniqueViolation(e: SQLException): Boolean =
        e is SQLIntegrityConstraintViolationException || e.sqlState?.startsWith("23") == true

    private fun getNextAvailableIndex(
        statusListId: String,
        conn: Connection,
    ): Int {
        // FOR UPDATE serializes concurrent assigners on the per-list counter row.
        val (counterRowExists, next) =
            conn
                .prepareStatement(
                    "SELECT next_index FROM bitstring_next_index WHERE status_list_id = ? FOR UPDATE",
                ).use { stmt ->
                    stmt.setString(1, statusListId)
                    stmt.executeQuery().use { rs ->
                        if (rs.next()) {
                            true to rs.getInt("next_index")
                        } else {
                            false to 0
                        }
                    }
                }

        // Prefer an index released because its credential was never issued. The counter row lock
        // taken above serializes concurrent allocators, so the delete below claims it exactly once.
        if (counterRowExists) {
            val released =
                conn
                    .prepareStatement(
                        "SELECT MIN(entry_index) AS idx FROM bitstring_released_indices WHERE status_list_id = ?",
                    ).use { stmt ->
                        stmt.setString(1, statusListId)
                        stmt.executeQuery().use { r ->
                            if (r.next()) r.getInt("idx").takeUnless { r.wasNull() } else null
                        }
                    }
            if (released != null) {
                conn
                    .prepareStatement(
                        "DELETE FROM bitstring_released_indices WHERE status_list_id = ? AND entry_index = ?",
                    ).use { stmt ->
                        stmt.setString(1, statusListId)
                        stmt.setInt(2, released)
                        stmt.executeUpdate()
                    }
                return released
            }
        }

        // UPDATE-then-INSERT rather than an upsert: `MERGE ... KEY (...)` is H2-only and is a
        // syntax error on PostgreSQL ("syntax error at or near \"(\""), while `ON CONFLICT` and
        // `ON DUPLICATE KEY UPDATE` are each specific to one of the other two supported databases.
        // This form is portable across all three, and it is safe here because the SELECT above
        // took a FOR UPDATE lock on the counter row inside the caller's transaction: no concurrent
        // assigner can slip between the UPDATE and the INSERT.
        val updated =
            conn
                .prepareStatement(
                    "UPDATE bitstring_next_index SET next_index = ? WHERE status_list_id = ?",
                ).use { stmt ->
                    stmt.setInt(1, next + 1)
                    stmt.setString(2, statusListId)
                    stmt.executeUpdate()
                }

        if (updated == 0) {
            conn
                .prepareStatement(
                    "INSERT INTO bitstring_next_index (status_list_id, next_index) VALUES (?, ?)",
                ).use { stmt ->
                    stmt.setString(1, statusListId)
                    stmt.setInt(2, next + 1)
                    stmt.executeUpdate()
                }
        }

        return next
    }

    /**
     * The authoritative `(encoded_list, size)` pair of a status list row, read under
     * a `SELECT ... FOR UPDATE` row lock inside an open write transaction.
     */
    private data class LockedStatusListState(
        val encodedList: String,
        val size: Int,
    )

    /**
     * Re-read `encoded_list` AND `size` with a row lock inside the caller's open
     * transaction, so concurrent writers serialize on the status list row instead of
     * working from a stale snapshot read before the transaction began. Re-reading both
     * columns together prevents two distinct lost-update hazards:
     *
     * - stale `encoded_list`: a concurrent status update would be silently overwritten;
     * - stale `size`: re-encoding at a pre-transaction size after a concurrent
     *   [expandStatusList] would truncate the expanded tail region (and any bits a
     *   third party set there), shrinking `encoded_list` below the committed `size`.
     */
    private fun lockAndReadStatusList(
        statusListId: String,
        conn: Connection,
    ): LockedStatusListState =
        conn
            .prepareStatement(
                "SELECT encoded_list, size FROM bitstring_status_lists WHERE id = ? FOR UPDATE",
            ).use { stmt ->
                stmt.setString(1, statusListId)
                stmt.executeQuery().use { rs ->
                    if (!rs.next()) throw statusListUnavailable(StatusListId(statusListId))
                    LockedStatusListState(
                        encodedList = rs.getString("encoded_list"),
                        size = rs.getInt("size"),
                    )
                }
            }

    private fun persistEncodedList(
        statusListId: String,
        encodedList: String,
        conn: Connection,
    ) {
        conn
            .prepareStatement(
                "UPDATE bitstring_status_lists SET encoded_list = ?, updated_at = ? WHERE id = ?",
            ).use { stmt ->
                stmt.setString(1, encodedList)
                stmt.setTimestamp(2, Timestamp(Clock.System.now().toEpochMilliseconds()))
                stmt.setString(3, statusListId)
                stmt.executeUpdate()
            }
    }

    // -------------------------------------------------------------------------
    // Encoding helpers
    // -------------------------------------------------------------------------

    /**
     * Encode a [BitSet] of [size] bits to a multibase (`u`-prefixed), GZIP-compressed,
     * base64url (no-padding) string.
     *
     * Bit ordering follows the W3C spec: the LEFT-MOST bit of each byte (the most
     * significant bit) is the lowest index, i.e. entry 0 = bit 7 of byte 0 (0x80).
     */
    private suspend fun encodeBitSet(
        bitSet: BitSet,
        size: Int,
    ): String {
        val byteCount = (size + 7) / 8
        val bytes = ByteArray(byteCount)
        // A default list is 131072 bits and callers may configure far more. Probe cooperative
        // cancellation on a fixed stride so a cancelled refresh stops promptly instead of burning
        // a Dispatchers.IO thread to completion.
        for (i in 0 until size) {
            if (i % CANCELLATION_PROBE_STRIDE == 0) currentCoroutineContext().ensureActive()
            if (bitSet.get(i)) {
                bytes[i / 8] = (bytes[i / 8].toInt() or (1 shl (7 - (i % 8)))).toByte()
            }
        }

        val gzipped =
            ByteArrayOutputStream().use { baos ->
                GZIPOutputStream(baos).use { gzip -> gzip.write(bytes) }
                baos.toByteArray()
            }

        return MULTIBASE_BASE64URL_NO_PAD_PREFIX +
            Base64.getUrlEncoder().withoutPadding().encodeToString(gzipped)
    }

    /**
     * Decode a GZIP-compressed, base64url-encoded string back to a [BitSet],
     * reading bits MSB-first (left-most bit of each byte = lowest index).
     *
     * Only spec-compliant values carrying the multibase `u` prefix are accepted; the
     * prefix is the format-version marker. Legacy un-prefixed values were written
     * LSB-first by pre-MSB-first versions of this class, so reading them with the
     * current decoder would mirror every bit within its byte — e.g. a credential
     * revoked at index 0 would silently read as NOT revoked. Such values are
     * rejected fail-closed ([TrustWeaveException.InvalidState] with code
     * `STATUS_LIST_LEGACY_FORMAT`); a raw GZIP payload base64url-encodes to
     * `H4s...`, so the prefix detection is unambiguous.
     */
    private suspend fun decodeBitSet(
        encoded: String,
        expectedSizeBits: Int = MIN_STATUS_LIST_SIZE_BITS,
    ): BitSet {
        if (!encoded.startsWith(MULTIBASE_BASE64URL_NO_PAD_PREFIX)) {
            throw TrustWeaveException.InvalidState(
                code = "STATUS_LIST_LEGACY_FORMAT",
                message =
                    "Stored encodedList lacks the multibase 'u' prefix that marks the " +
                        "current MSB-first bitstring format. Un-prefixed values were written by a " +
                        "legacy version of this library using the opposite (LSB-first) bit order; " +
                        "reading them with the current decoder would invert bit positions and could " +
                        "report revoked credentials as valid. Failing closed: regenerate or migrate " +
                        "this status list to the current format.",
            )
        }
        val payload = encoded.substring(MULTIBASE_BASE64URL_NO_PAD_PREFIX.length)
        val gzipped = Base64.getUrlDecoder().decode(payload)
        val maxDecodedBytes =
            maxOf(
                ((expectedSizeBits.coerceAtLeast(0).toLong() + 7L) / 8L)
                    .coerceAtMost(Int.MAX_VALUE.toLong())
                    .toInt(),
                RemoteStatusListResolver.DEFAULT_MAX_DECODED_BYTES,
            )
        val bytes =
            try {
                java.util.zip
                    .GZIPInputStream(gzipped.inputStream())
                    .use { HttpsStatusListCredentialFetcher.readCapped(it, maxDecodedBytes) }
            } catch (e: IllegalStateException) {
                throw TrustWeaveException.InvalidState(
                    code = "STATUS_LIST_TOO_LARGE",
                    message = "Stored encodedList exceeds $maxDecodedBytes decoded bytes; failing closed",
                    cause = e,
                )
            }
        val bitSet = BitSet(bytes.size * 8)
        // Same stride as encodeBitSet, counted in bits so both directions probe at the same rate.
        for (i in bytes.indices) {
            if ((i * 8) % CANCELLATION_PROBE_STRIDE == 0) currentCoroutineContext().ensureActive()
            for (j in 0..7) {
                if ((bytes[i].toInt() and (1 shl (7 - j))) != 0) {
                    bitSet.set(i * 8 + j)
                }
            }
        }
        return bitSet
    }

    // -------------------------------------------------------------------------
    // Fail-closed helpers
    // -------------------------------------------------------------------------

    /**
     * Error raised when a referenced status list cannot be obtained and verified.
     *
     * Per W3C Bitstring Status List v1.0, an unavailable status list must surface
     * as an error — never as a "valid" status. Lists not held locally are only consulted
     * through a configured [RemoteStatusListResolver]; without one they fail closed.
     */
    private fun statusListUnavailable(statusListId: StatusListId): TrustWeaveException =
        TrustWeaveException.InvalidState(
            code = "STATUS_LIST_UNAVAILABLE",
            message =
                "Status list $statusListId could not be retrieved and verified " +
                    "(unknown locally and no remote status list resolver is configured for it). " +
                    "Failing closed: credential status is unknown, not valid.",
            context = mapOf("statusListId" to statusListId.toString()),
        )

    /** A status list is resolved remotely when it is not held locally and is an https URL. */
    private fun isRemoteCandidate(statusListId: StatusListId): Boolean {
        val id = statusListId.toString()
        return id.startsWith("https://", ignoreCase = true) && !isLocalList(id)
    }

    /** Local-row membership with a short TTL, so a remote status check does not cost a DB hit. */
    private fun isLocalList(id: String): Boolean {
        val now = System.nanoTime()
        localListMembership[id]?.let { (local, expiresAt) -> if (now - expiresAt < 0) return local }
        val local = loadStatusListRow(id) != null
        if (localListMembership.size >= MAX_LOCAL_MEMBERSHIP_ENTRIES) localListMembership.clear()
        localListMembership[id] = local to (now + LOCAL_MEMBERSHIP_TTL_NANOS)
        return local
    }

    private suspend fun checkRemote(
        statusListId: StatusListId,
        index: Int,
        expectedIssuer: String?,
        entryPurpose: StatusPurpose?,
        entryStatusSize: Int? = null,
        entryStatusMessages: Map<Int, String> = emptyMap(),
    ): RevocationStatus {
        val resolver = remoteStatusLists ?: throw statusListUnavailable(statusListId)
        val list = resolver.resolve(statusListId.toString(), expectedIssuer)
        if (entryPurpose != null && entryPurpose != list.purpose) {
            throw TrustWeaveException.InvalidState(
                code = "STATUS_PURPOSE_MISMATCH",
                message =
                    "Credential status entry purpose ${entryPurpose.stringValue} does not match the " +
                        "status list purpose ${list.purpose.stringValue}; failing closed",
                context = mapOf("statusListId" to statusListId.toString()),
            )
        }
        if (entryStatusSize != null && entryStatusSize != list.statusSize) {
            throw TrustWeaveException.InvalidState(
                code = "STATUS_SIZE_MISMATCH",
                message = "Credential status entry statusSize $entryStatusSize does not match list statusSize ${list.statusSize}",
                context = mapOf("statusListId" to statusListId.toString()),
            )
        }
        if (index < 0 || index >= list.entryCount) {
            throw TrustWeaveException.InvalidOperation(
                code = "RANGE_ERROR",
                message = "Status list index $index is out of range [0, ${list.entryCount - 1}] for status list $statusListId",
                context = mapOf("statusListId" to statusListId.toString(), "index" to index, "capacity" to list.entryCount),
            )
        }
        val statusValue = list.readStatusValue(index)
        val set = statusValue != 0
        val message = list.resolveMessage(index, entryStatusMessages)
        return RevocationStatus(
            revoked = list.purpose == StatusPurpose.REVOCATION && set,
            suspended = list.purpose == StatusPurpose.SUSPENSION && set,
            reason =
                message
                    ?: if (list.purpose == StatusPurpose.MESSAGE ||
                        list.purpose == StatusPurpose.REFRESH
                    ) {
                        "0x${statusValue.toString(16)}"
                    } else {
                        null
                    },
            statusListId = statusListId,
            index = index,
        )
    }

    /**
     * Validate that [index] addresses an entry within the status list (RANGE_ERROR
     * per W3C Bitstring Status List v1.0 otherwise).
     */
    private fun requireIndexInRange(
        index: Int,
        row: StatusListRow,
        statusListId: StatusListId,
    ) {
        val capacity = row.size / row.bitsPerEntry
        if (index < 0 || index >= capacity) {
            throw TrustWeaveException.InvalidOperation(
                code = "RANGE_ERROR",
                message =
                    "Status list index $index is out of range [0, ${capacity - 1}] " +
                        "for status list $statusListId",
                context =
                    mapOf(
                        "statusListId" to statusListId.toString(),
                        "index" to index,
                        "capacity" to capacity,
                    ),
            )
        }
    }

    // -------------------------------------------------------------------------
    // DB row helper
    // -------------------------------------------------------------------------

    private data class StatusListRow(
        val id: String,
        val issuerDid: String,
        val purpose: String,
        val size: Int,
        val bitsPerEntry: Int,
        val encodedList: String,
        val createdAt: Instant,
        val updatedAt: Instant,
    )

    private fun loadStatusListRow(statusListId: String): StatusListRow? =
        dataSource.connection.use { conn ->
            conn
                .prepareStatement(
                    """
                    SELECT id, issuer_did, purpose, size, bits_per_entry, encoded_list, created_at, updated_at
                    FROM bitstring_status_lists WHERE id = ?
                    """.trimIndent(),
                ).use { stmt ->
                    stmt.setString(1, statusListId)
                    stmt.executeQuery().use { rs ->
                        if (!rs.next()) return@use null
                        StatusListRow(
                            id = rs.getString("id"),
                            issuerDid = rs.getString("issuer_did"),
                            purpose = rs.getString("purpose"),
                            size = rs.getInt("size"),
                            bitsPerEntry = rs.getInt("bits_per_entry"),
                            encodedList = rs.getString("encoded_list"),
                            createdAt = rs.getTimestamp("created_at")?.toKotlinInstant() ?: Clock.System.now(),
                            updatedAt = rs.getTimestamp("updated_at")?.toKotlinInstant() ?: Clock.System.now(),
                        )
                    }
                }
        }

    // -------------------------------------------------------------------------
    // Utility
    // -------------------------------------------------------------------------

    private fun parsePurpose(value: String): StatusPurpose =
        try {
            StatusPurpose.valueOf(value.uppercase())
        } catch (e: IllegalArgumentException) {
            throw TrustWeaveException.InvalidState(
                code = "STATUS_LIST_MALFORMED",
                message = "Unknown status purpose '$value' in stored status list; failing closed",
                cause = e,
            )
        }

    private fun countBits(
        bitSet: BitSet,
        bitsPerEntry: Int,
        revocationBit: Boolean,
    ): Int {
        if (bitsPerEntry == 1) return bitSet.cardinality()
        var count = 0
        val offset = if (revocationBit) 0 else 1
        var i = offset
        while (i < bitSet.size()) {
            if (bitSet.get(i)) count++
            i += 2
        }
        return count
    }

    private fun Timestamp.toKotlinInstant(): Instant = Instant.fromEpochMilliseconds(this.time)
}
