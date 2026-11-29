package org.trustweave.webvhdid

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import org.trustweave.core.util.JsonCanonicalization
import org.trustweave.core.util.MultikeyCodec
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import kotlin.time.Instant

/**
 * Cryptographic hash-chain, SCID, pre-rotation, and witness verifier for `did:webvh` v1.0.
 */
object WebVhLogVerifier {
    const val METHOD_VERSION = "did:webvh:1.0"
    const val SCID_PLACEHOLDER = "{SCID}"

    private val ED25519_SPKI_PREFIX =
        byteArrayOf(0x30, 0x2A, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65, 0x70, 0x03, 0x21, 0x00)

    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
        }

    /**
     * Parsed components of a `did:webvh:<scid>:<domain>[:<path>...]` identifier.
     */
    data class ParsedWebVhDid(
        val scid: String,
        val domain: String,
        val pathSegments: List<String>,
    ) {
        fun logUrl(scheme: String = "https"): String {
            val decodedDomain = domain.replace("%3A", ":").replace("%3a", ":")
            return if (pathSegments.isEmpty()) {
                "$scheme://$decodedDomain/.well-known/did.jsonl"
            } else {
                "$scheme://$decodedDomain/${pathSegments.joinToString("/")}/did.jsonl"
            }
        }

        fun witnessUrl(scheme: String = "https"): String = logUrl(scheme).removeSuffix("did.jsonl") + "did-witness.json"
    }

    /**
     * Result of verifying a complete `did.jsonl` log.
     */
    data class VerifiedLog(
        val scid: String,
        val entries: List<VerifiedEntry>,
        val deactivated: Boolean,
        val activeUpdateKeys: List<String>,
        val activeNextKeyHashes: List<String>,
    )

    data class VerifiedEntry(
        val versionNumber: Int,
        val entry: WebVhLogEntry,
        val versionTime: Instant,
        val effectiveParameters: WebVhParameters,
    )

    /** Parses `did:webvh:<scid>:<domain>[:<path>...]`. */
    fun parseDid(did: String): ParsedWebVhDid? {
        if (!did.startsWith("did:webvh:")) return null
        val rest = did.removePrefix("did:webvh:")
        val parts = rest.split(":")
        if (parts.size < 2) return null
        val scid = parts[0]
        val domain = parts[1]
        if (scid.isBlank() || domain.isBlank()) return null
        val pathSegments = parts.drop(2).filter { it.isNotBlank() }
        return ParsedWebVhDid(scid = scid, domain = domain, pathSegments = pathSegments)
    }

    /** Computes a `did:webvh` SHA-256 multihash base58btc (`z...`) over the JCS canonical form of [element]. */
    fun computeEntryHash(element: JsonElement): String {
        val canonical = JsonCanonicalization.canonicalizeToBytes(element)
        return MultikeyCodec.computeDigestMultibase(canonical, algorithm = "SHA-256", multibasePrefix = 'z')
    }

    /** Computes the pre-rotation key hash (`z...` SHA-256 multihash of the UTF-8 multikey string). */
    fun hashUpdateKey(multikey: String): String =
        MultikeyCodec.computeDigestMultibase(
            multikey.toByteArray(Charsets.UTF_8),
            algorithm = "SHA-256",
            multibasePrefix = 'z',
        )

    /**
     * Builds the canonical JSON representation of a log entry without `proof`, substituting
     * [versionIdOverride] into `versionId` (used for both SCID derivation and `entryHash` calculation).
     */
    fun entryJsonWithoutProof(
        entry: WebVhLogEntry,
        versionIdOverride: String = entry.versionId,
        parametersOverride: WebVhParameters = entry.parameters,
        stateOverride: JsonObject = entry.state,
    ): JsonObject =
        buildJsonObject {
            put("versionId", versionIdOverride)
            put("versionTime", entry.versionTime)
            put("parameters", json.encodeToJsonElement(parametersOverride))
            put("state", stateOverride)
        }

    /**
     * Derives the Self-Certifying Identifier (SCID) for a genesis entry where `state` and `versionId`
     * contain `{SCID}` placeholders and `parameters.scid` is `{SCID}`.
     */
    fun deriveScid(
        versionTime: String,
        parametersWithPlaceholder: WebVhParameters,
        stateWithPlaceholder: JsonObject,
    ): String {
        val preliminary =
            buildJsonObject {
                put("versionId", SCID_PLACEHOLDER)
                put("versionTime", versionTime)
                put("parameters", json.encodeToJsonElement(parametersWithPlaceholder.copy(scid = SCID_PLACEHOLDER)))
                put("state", stateWithPlaceholder)
            }
        return computeEntryHash(preliminary)
    }

    /**
     * Replaces all occurrences of [SCID_PLACEHOLDER] with [scid] throughout a JSON tree.
     */
    fun replaceScidPlaceholder(
        element: JsonElement,
        scid: String,
    ): JsonElement =
        when (element) {
            is JsonPrimitive ->
                if (element.isString && element.content.contains(SCID_PLACEHOLDER)) {
                    JsonPrimitive(element.content.replace(SCID_PLACEHOLDER, scid))
                } else {
                    element
                }
            is JsonObject -> JsonObject(element.mapValues { (_, v) -> replaceScidPlaceholder(v, scid) })
            is JsonArray -> JsonArray(element.map { replaceScidPlaceholder(it, scid) })
        }

    /**
     * Replaces all occurrences of [scid] back with [SCID_PLACEHOLDER] (used to re-derive and verify
     * the genesis SCID from a published version 1 entry).
     */
    fun restoreScidPlaceholder(
        element: JsonElement,
        scid: String,
    ): JsonElement =
        when (element) {
            is JsonPrimitive ->
                if (element.isString && element.content.contains(scid)) {
                    JsonPrimitive(element.content.replace(scid, SCID_PLACEHOLDER))
                } else {
                    element
                }
            is JsonObject -> JsonObject(element.mapValues { (_, v) -> restoreScidPlaceholder(v, scid) })
            is JsonArray -> JsonArray(element.map { restoreScidPlaceholder(it, scid) })
        }

    /**
     * Computes the `eddsa-jcs-2022` signing input: `SHA-256(JCS(proofOptions)) || SHA-256(JCS(entryWithoutProof))`.
     */
    fun computeProofSigningInput(
        entryWithoutProof: JsonObject,
        proof: WebVhProof,
    ): ByteArray {
        val proofOptions =
            buildJsonObject {
                put("type", proof.type)
                put("cryptosuite", proof.cryptosuite)
                put("verificationMethod", proof.verificationMethod)
                put("created", proof.created)
                put("proofPurpose", proof.proofPurpose)
            }
        val sha256 = MessageDigest.getInstance("SHA-256")
        val optionsHash = sha256.digest(JsonCanonicalization.canonicalizeToBytes(proofOptions))
        sha256.reset()
        val docHash = sha256.digest(JsonCanonicalization.canonicalizeToBytes(entryWithoutProof))
        return optionsHash + docHash
    }

    /** Verifies an `eddsa-jcs-2022` proof against an Ed25519 multikey (`z...`). */
    fun verifyEdDsaJcsProof(
        entryWithoutProof: JsonObject,
        proof: WebVhProof,
        signerMultikey: String,
    ): Boolean {
        if (proof.type != "DataIntegrityProof" || proof.cryptosuite != "eddsa-jcs-2022") return false
        return try {
            val decodedKey = MultikeyCodec.decodePublicKey(signerMultikey)
            if (decodedKey.keyType != MultikeyCodec.KeyType.ED25519) return false
            val sigBytes = MultikeyCodec.decodeMultibase(proof.proofValue)
            val signingInput = computeProofSigningInput(entryWithoutProof, proof)
            val pubKey = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(ED25519_SPKI_PREFIX + decodedKey.rawPublicKey))
            val verifier = Signature.getInstance("Ed25519")
            verifier.initVerify(pubKey)
            verifier.update(signingInput)
            verifier.verify(sigBytes)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Verifies a complete `did.jsonl` log string (and optional `did-witness.json` entries) for [expectedDid].
     *
     * Enforces:
     * 1. Non-empty log with sequential version numbers (`1-hash`, `2-hash`, ...).
     * 2. Monotonically increasing `versionTime`.
     * 3. Genesis SCID derivation matches `expectedDid`'s SCID and `parameters.scid`.
     * 4. Entry hash chain (`versionId = "$n-$entryHash"`).
     * 5. Authorized `updateKeys` signatures (`eddsa-jcs-2022`).
     * 6. Pre-rotation (`nextKeyHashes`) enforcement whenever active.
     * 7. No entries allowed after `parameters.deactivated == true`.
     * 8. Witness threshold verification when `parameters.witness` is configured.
     */
    fun verifyLog(
        expectedDid: String,
        jsonlContent: String,
        witnessEntries: List<WebVhWitnessEntry> = emptyList(),
    ): VerifiedLog {
        val parsedDid = parseDid(expectedDid) ?: throw IllegalArgumentException("Invalid did:webvh identifier: '$expectedDid'")
        val lines =
            jsonlContent
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toList()
        require(lines.isNotEmpty()) { "did.jsonl log is empty" }

        val witnessByVersion = witnessEntries.associateBy { it.versionId }
        val verifiedEntries = mutableListOf<VerifiedEntry>()

        var previousVersionId: String? = null
        var previousTime: Instant? = null
        var activeUpdateKeys: List<String> = emptyList()
        var activeNextKeyHashes: List<String> = emptyList()
        var activeWitness: WebVhWitnessConfig? = null
        var deactivated = false
        var effectivePortable = false

        for ((index, line) in lines.withIndex()) {
            require(!deactivated) { "Log contains entries after deactivation at version ${index + 1}" }
            val entry = json.decodeFromString<WebVhLogEntry>(line)
            val expectedVersionNum = index + 1
            val versionPrefix = "$expectedVersionNum-"
            require(entry.versionId.startsWith(versionPrefix)) {
                "Expected versionId starting with '$versionPrefix', got '${entry.versionId}'"
            }
            val claimedHash = entry.versionId.removePrefix(versionPrefix)

            val entryTime = Instant.parse(entry.versionTime)
            if (previousTime != null) {
                require(entryTime >= previousTime) {
                    "versionTime must not go backwards at version $expectedVersionNum"
                }
            }

            if (expectedVersionNum == 1) {
                require(entry.parameters.method == METHOD_VERSION) {
                    "Genesis entry must declare parameters.method = '$METHOD_VERSION'"
                }
                require(entry.parameters.scid == parsedDid.scid) {
                    "Genesis parameters.scid '${entry.parameters.scid}' does not match DID SCID '${parsedDid.scid}'"
                }
                val genesisKeys = entry.parameters.updateKeys
                require(!genesisKeys.isNullOrEmpty()) { "Genesis entry must declare at least one updateKey" }

                // Verify SCID derivation by restoring {SCID} placeholder in state and parameters
                val restoredState = restoreScidPlaceholder(entry.state, parsedDid.scid) as JsonObject
                val derivedScid = deriveScid(entry.versionTime, entry.parameters, restoredState)
                require(derivedScid == parsedDid.scid) {
                    "SCID verification failed: derived '$derivedScid' != expected '${parsedDid.scid}'"
                }

                // Entry hash for version 1 uses the SCID as the predecessor versionId
                val entryForHash = entryJsonWithoutProof(entry, versionIdOverride = parsedDid.scid)
                val computedHash = computeEntryHash(entryForHash)
                require(computedHash == claimedHash) {
                    "Genesis entryHash mismatch: computed '$computedHash' != claimed '$claimedHash'"
                }

                // Genesis proof must be signed by one of genesisKeys
                val entryForProof = entryJsonWithoutProof(entry)
                require(entry.proof.isNotEmpty()) { "Genesis entry is missing proof" }
                val validSig =
                    entry.proof.any { p ->
                        val signerKey = extractMultikeyFromVm(p.verificationMethod)
                        signerKey in genesisKeys && verifyEdDsaJcsProof(entryForProof, p, signerKey)
                    }
                require(validSig) { "Genesis proof verification failed" }

                activeUpdateKeys = genesisKeys
                activeNextKeyHashes = entry.parameters.nextKeyHashes.orEmpty()
                effectivePortable = entry.parameters.portable ?: false
                activeWitness = entry.parameters.witness
                deactivated = entry.parameters.deactivated == true
            } else {
                // Verify entryHash chained to previousVersionId
                val entryForHash = entryJsonWithoutProof(entry, versionIdOverride = previousVersionId!!)
                val computedHash = computeEntryHash(entryForHash)
                require(computedHash == claimedHash) {
                    "Entry hash chain broken at version $expectedVersionNum: computed '$computedHash' != claimed '$claimedHash'"
                }

                // Proof must be signed by a key in the PREVIOUS entry's activeUpdateKeys
                val entryForProof = entryJsonWithoutProof(entry)
                require(entry.proof.isNotEmpty()) { "Log entry $expectedVersionNum is missing proof" }
                val validSig =
                    entry.proof.any { p ->
                        val signerKey = extractMultikeyFromVm(p.verificationMethod)
                        signerKey in activeUpdateKeys && verifyEdDsaJcsProof(entryForProof, p, signerKey)
                    }
                require(validSig) { "Proof verification failed at version $expectedVersionNum" }

                // Enforce pre-rotation if activeNextKeyHashes was set
                val newKeys = entry.parameters.updateKeys
                if (activeNextKeyHashes.isNotEmpty() && newKeys != null && entry.parameters.deactivated != true) {
                    require(newKeys.isNotEmpty()) { "Pre-rotation requires non-empty updateKeys at version $expectedVersionNum" }
                    for (k in newKeys) {
                        val h = hashUpdateKey(k)
                        require(h in activeNextKeyHashes) {
                            "Pre-rotation violation at version $expectedVersionNum: key hash '$h' not in previous nextKeyHashes"
                        }
                    }
                }

                if (newKeys != null) activeUpdateKeys = newKeys
                if (entry.parameters.nextKeyHashes != null) activeNextKeyHashes = entry.parameters.nextKeyHashes
                if (entry.parameters.witness != null) activeWitness = entry.parameters.witness
                if (entry.parameters.deactivated == true) deactivated = true
            }

            // Witness verification (if configured and threshold > 0)
            val witnessCfg = activeWitness
            if (witnessCfg != null && witnessCfg.threshold > 0) {
                val allowedWitnesses = witnessCfg.witnesses.map { it.id }.toSet()
                val wEntry = witnessByVersion[entry.versionId]
                require(wEntry != null) { "Missing witness proofs for version '${entry.versionId}'" }
                val versionObj = buildJsonObject { put("versionId", entry.versionId) }
                val validWitnessIds =
                    wEntry.proof
                        .mapNotNull { wp ->
                            val witnessDid = wp.verificationMethod.substringBefore('#')
                            val multikey = extractMultikeyFromVm(wp.verificationMethod)
                            if (witnessDid in allowedWitnesses && verifyEdDsaJcsProof(versionObj, wp, multikey)) {
                                witnessDid
                            } else {
                                null
                            }
                        }.toSet()
                require(validWitnessIds.size >= witnessCfg.threshold) {
                    "Insufficient witness proofs for '${entry.versionId}': got ${validWitnessIds.size}, need ${witnessCfg.threshold}"
                }
            }

            val effective =
                WebVhParameters(
                    method = METHOD_VERSION,
                    scid = parsedDid.scid,
                    updateKeys = activeUpdateKeys,
                    nextKeyHashes = activeNextKeyHashes.ifEmpty { null },
                    portable = effectivePortable,
                    deactivated = deactivated,
                    witness = activeWitness,
                )
            verifiedEntries.add(VerifiedEntry(expectedVersionNum, entry, entryTime, effective))
            previousVersionId = entry.versionId
            previousTime = entryTime
        }

        return VerifiedLog(
            scid = parsedDid.scid,
            entries = verifiedEntries,
            deactivated = deactivated,
            activeUpdateKeys = activeUpdateKeys,
            activeNextKeyHashes = activeNextKeyHashes,
        )
    }

    private fun extractMultikeyFromVm(vm: String): String =
        when {
            vm.contains('#') -> vm.substringAfter('#')
            vm.startsWith("did:key:") -> vm.removePrefix("did:key:")
            else -> vm
        }
}
