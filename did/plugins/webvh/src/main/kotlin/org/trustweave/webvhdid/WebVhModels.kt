package org.trustweave.webvhdid

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Witness entry in `did:webvh` v1.0 `parameters.witness.witnesses`.
 */
@Serializable
data class WebVhWitness(
    val id: String,
)

/**
 * Witness threshold configuration in `did:webvh` v1.0 `parameters.witness`.
 */
@Serializable
data class WebVhWitnessConfig(
    val threshold: Int,
    val witnesses: List<WebVhWitness> = emptyList(),
)

/**
 * Parameters object for a `did:webvh` v1.0 log entry.
 */
@Serializable
data class WebVhParameters(
    val method: String? = null,
    val scid: String? = null,
    val updateKeys: List<String>? = null,
    val nextKeyHashes: List<String>? = null,
    val portable: Boolean? = null,
    val prerotation: Boolean? = null,
    val deactivated: Boolean? = null,
    val ttl: Long? = null,
    val witness: WebVhWitnessConfig? = null,
)

/**
 * Data Integrity proof attached to a `did:webvh` log entry (typically `eddsa-jcs-2022`).
 */
@Serializable
data class WebVhProof(
    val type: String = "DataIntegrityProof",
    val cryptosuite: String = "eddsa-jcs-2022",
    val verificationMethod: String,
    val created: String,
    val proofPurpose: String = "assertionMethod",
    val proofValue: String,
)

/**
 * Single line in a `did:webvh` v1.0 `did.jsonl` hash-chained log.
 */
@Serializable
data class WebVhLogEntry(
    val versionId: String,
    val versionTime: String,
    val parameters: WebVhParameters = WebVhParameters(),
    val state: JsonObject,
    val proof: List<WebVhProof> = emptyList(),
)

/**
 * Witness proof record (from `did-witness.json`) attesting to a specific `versionId`.
 */
@Serializable
data class WebVhWitnessEntry(
    val versionId: String,
    val proof: List<WebVhProof> = emptyList(),
)

/**
 * Configuration for [WebVhDidMethod].
 */
data class WebVhConfig(
    val allowHttpForTesting: Boolean = false,
    val defaultDomain: String = "example.com",
    val timeoutSeconds: Long = 10,
)

/**
 * Pluggable fetcher for `did:webvh` `did.jsonl` logs and optional `did-witness.json` files.
 */
interface WebVhLogFetcher {
    suspend fun fetchLog(url: String): String?

    suspend fun fetchWitnesses(url: String): String? = null
}
