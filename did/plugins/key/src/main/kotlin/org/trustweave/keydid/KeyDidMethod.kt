package org.trustweave.keydid

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.Collections
import org.trustweave.core.exception.TrustWeaveException
import org.trustweave.core.util.decodeBase58
import org.trustweave.core.util.encodeBase58
import org.trustweave.did.DidCreationOptions
import org.trustweave.did.base.AbstractDidMethod
import org.trustweave.did.base.DidMethodUtils
import org.trustweave.did.identifiers.Did
import org.trustweave.did.identifiers.VerificationMethodId
import org.trustweave.did.model.DidDocument
import org.trustweave.did.model.VerificationMethod
import org.trustweave.did.resolver.DidResolutionResult
import org.trustweave.kms.KeyManagementService

/**
 * Native implementation of did:key method.
 *
 * did:key is the simplest DID method - no external registry required:
 * - Format: `did:key:{multibase-encoded-public-key}`
 * - Public key is encoded using multibase (base58btc with 'z' prefix)
 * - Document is derived from the public key itself
 * - No external resolution needed
 *
 * **Example Usage:**
 * ```kotlin
 * val kms = InMemoryKeyManagementService()
 * val method = KeyDidMethod(kms)
 *
 * // Create DID
 * val options = didCreationOptions {
 *     algorithm = KeyAlgorithm.ED25519
 * }
 * val document = method.createDid(options)
 *
 * // Resolve DID (derived from public key)
 * val result = method.resolveDid(document.id)
 * ```
 */
class KeyDidMethod(
    kms: KeyManagementService,
) : AbstractDidMethod("key", kms) {
    private val logger = org.slf4j.LoggerFactory.getLogger(KeyDidMethod::class.java)

    /**
     * Internal bounded LRU mapping from created/registered `did:key` identifiers to their
     * underlying KMS key IDs. Kept separate from the DID Document so `verificationMethod.id`
     * always conforms to W3C did:key §3.2 (`$did#$multibaseEncoded`) and resolves identically
     * across processes. Bounded by [maxCachedDocuments] so direct [registerKmsKeyId] calls
     * cannot grow memory without bound.
     */
    private val didToKmsKeyId: MutableMap<String, org.trustweave.core.identifiers.KeyId> =
        Collections.synchronizedMap(
            object : LinkedHashMap<String, org.trustweave.core.identifiers.KeyId>(64, 0.75f, true) {
                override fun removeEldestEntry(
                    eldest: MutableMap.MutableEntry<String, org.trustweave.core.identifiers.KeyId>?,
                ): Boolean = size > maxCachedDocuments
            },
        )

    override fun kmsKeyIdFor(did: Did): org.trustweave.core.identifiers.KeyId? = didToKmsKeyId[did.value]

    /**
     * Registers a mapping from a `did:key` identifier to its underlying KMS [keyId].
     *
     * Useful when restoring persisted `did:key` issuing identities across process restarts so
     * signing paths can resolve the real KMS key handle.
     */
    fun registerKmsKeyId(
        did: Did,
        keyId: org.trustweave.core.identifiers.KeyId,
    ) {
        didToKmsKeyId[did.value] = keyId
    }

    override fun onEvict(id: String) {
        didToKmsKeyId.remove(id)
    }

    override suspend fun deactivateDid(did: Did): Boolean {
        val removed = super.deactivateDid(did)
        didToKmsKeyId.remove(did.value)
        return removed
    }

    private suspend fun cleanupFailedCreate(
        keyId: org.trustweave.core.identifiers.KeyId?,
        did: String?,
    ) {
        did?.let { didToKmsKeyId.remove(it) }
        if (keyId != null) {
            withContext(NonCancellable) {
                try {
                    kms.deleteKey(keyId)
                } catch (cleanupEx: Exception) {
                    logger.warn("Failed to clean up orphaned KMS key '{}' after did:key creation failure", keyId.value, cleanupEx)
                }
            }
        }
    }

    override suspend fun createDid(options: DidCreationOptions): DidDocument =
        withContext(Dispatchers.IO) {
            var generatedKeyId: org.trustweave.core.identifiers.KeyId? = null
            var registeredDid: String? = null
            try {
                val algorithm = options.algorithm.algorithmName
                val keyHandle = generateKey(algorithm, options.additionalProperties)
                generatedKeyId = keyHandle.id

                // Get public key bytes. The multicodec table (secp256k1-pub, p256-pub, ...)
                // requires COMPRESSED SEC1 points for EC keys, so normalize before prefixing.
                val rawPublicKeyBytes = getPublicKeyBytes(keyHandle, algorithm)
                val publicKeyBytes =
                    if (DidMethodUtils.ecCoordinateSize(algorithm) != null) {
                        DidMethodUtils.compressEcPublicKey(algorithm, rawPublicKeyBytes)
                    } else {
                        rawPublicKeyBytes
                    }

                // Create multicodec prefix based on algorithm
                val multicodecPrefix = getMulticodecPrefix(algorithm)

                // Combine prefix + public key
                val prefixedKey = multicodecPrefix + publicKeyBytes

                // Encode as multibase (base58btc with 'z' prefix)
                val multibaseEncoded = encodeMultibase(prefixedKey)

                // Create did:key identifier
                val did = "did:key:$multibaseEncoded"
                val didObj = Did(did)

                val vmIdStr = "$did#$multibaseEncoded"
                val vmId = VerificationMethodId.parse(vmIdStr, didObj)
                val vmType = DidMethodUtils.algorithmToVerificationMethodType(algorithm)
                val jwk = keyHandle.publicKeyJwk ?: buildJwkFromBytes(algorithm, publicKeyBytes)
                val verificationMethod =
                    VerificationMethod(
                        id = vmId,
                        type = vmType,
                        controller = didObj,
                        publicKeyJwk = jwk,
                        publicKeyMultibase = multibaseEncoded,
                    )

                val isKeyAgreementOnly = algorithm.uppercase() == "X25519"
                // Build DID document
                val document =
                    DidMethodUtils.buildDidDocument(
                        did = did,
                        verificationMethod = listOf(verificationMethod),
                        authentication = if (isKeyAgreementOnly) emptyList() else listOf(vmIdStr),
                        assertionMethod = if (isKeyAgreementOnly) null else listOf(vmIdStr),
                        keyAgreement = if (isKeyAgreementOnly) listOf(vmIdStr) else null,
                    )

                // Store locally (did:key documents are derived, not stored externally)
                storeDocument(document.id.value, document)

                // W3C did:key v0.7 §3.2: verificationMethod.id MUST be `$did#$multibaseEncoded`
                // so cross-process resolution and verification always match the issued proof's
                // verificationMethod URI. Keep the KMS key handle ID in a separate internal map
                // only after document assembly and storage succeed.
                didToKmsKeyId[did] = keyHandle.id
                registeredDid = did

                document
            } catch (e: CancellationException) {
                cleanupFailedCreate(generatedKeyId, registeredDid)
                throw e
            } catch (e: TrustWeaveException) {
                cleanupFailedCreate(generatedKeyId, registeredDid)
                throw e
            } catch (e: IllegalArgumentException) {
                cleanupFailedCreate(generatedKeyId, registeredDid)
                throw e
            } catch (e: Exception) {
                cleanupFailedCreate(generatedKeyId, registeredDid)
                throw org.trustweave.core.exception.TrustWeaveException.Unknown(
                    message = "Failed to create did:key: ${e.message ?: "Unknown error"}",
                    context = mapOf("method" to "key"),
                    cause = e,
                )
            }
        }

    override suspend fun resolveDid(did: Did): DidResolutionResult =
        withContext(Dispatchers.IO) {
            try {
                validateDidFormat(did)

                // Extract multibase-encoded public key from DID
                val multibaseEncoded = did.value.substringAfter("did:key:")

                // Decode multibase to get prefixed key
                val prefixedKey =
                    try {
                        decodeMultibase(multibaseEncoded)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        return@withContext DidMethodUtils.createErrorResolutionResult(
                            "invalidDid",
                            "Invalid multibase encoding: ${e.message}",
                            method,
                            did.value,
                        )
                    }

                // Extract multicodec prefix and algorithm
                val (algorithm, publicKeyBytes) =
                    parseMulticodecPrefixedKey(prefixedKey)
                        ?: return@withContext DidMethodUtils.createErrorResolutionResult(
                            "invalidDid",
                            "Unsupported multicodec prefix",
                            method,
                            did.value,
                        )

                // Reuse a locally created document when cached (preserving its creation metadata);
                // the cache only holds documents created here (bounded by AbstractDidMethod), never
                // ones merely resolved.
                getStoredDocument(did)?.let { stored ->
                    if (stored.verificationMethod.firstOrNull()?.publicKeyMultibase == multibaseEncoded) {
                        val metadata = getDocumentMetadata(did)
                        return@withContext DidMethodUtils.createSuccessResolutionResult(
                            stored,
                            method,
                            metadata?.created,
                            metadata?.updated,
                        )
                    }
                }

                // did:key is self-certifying: reconstruct the document deterministically from the
                // public key bytes encoded in the DID itself. No external registry required, and the
                // result is never retained: the DID string is caller-chosen, so caching every resolved
                // document would be an unbounded-memory vector for no benefit.
                val vmType = DidMethodUtils.algorithmToVerificationMethodType(algorithm)
                val didStr = did.value
                val didObj = Did(didStr)
                val vmIdStr = "$didStr#$multibaseEncoded"
                val vmId = VerificationMethodId.parse(vmIdStr, didObj)

                // parseMulticodecKey already rejected malformed EC points, so the JWK is derivable.
                val jwk = buildJwkFromBytes(algorithm, publicKeyBytes)
                val verificationMethod =
                    VerificationMethod(
                        id = vmId,
                        type = vmType,
                        controller = didObj,
                        publicKeyMultibase = multibaseEncoded,
                        publicKeyJwk = jwk,
                    )

                // X25519 keys are key-agreement-only (DIDComm encryption); signature
                // algorithms get authentication/assertion relationships instead.
                val isKeyAgreementOnly = algorithm.uppercase() == "X25519"
                val document =
                    DidMethodUtils.buildDidDocument(
                        did = didStr,
                        verificationMethod = listOf(verificationMethod),
                        authentication = if (isKeyAgreementOnly) emptyList() else listOf(vmIdStr),
                        assertionMethod = if (isKeyAgreementOnly) null else listOf(vmIdStr),
                        keyAgreement = if (isKeyAgreementOnly) listOf(vmIdStr) else null,
                    )

                // §4.3 `updated` is omitted: did:key can never be the subject of an Update operation.
                DidMethodUtils.createSuccessResolutionResult(
                    document,
                    method,
                    kotlin.time.Clock.System
                        .now(),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: TrustWeaveException) {
                DidMethodUtils.createErrorResolutionResult(
                    "invalidDid",
                    e.message,
                    method,
                    did.value,
                )
            } catch (e: Exception) {
                // Log full details internally; surface only a generic message to callers
                // so that KMS hostnames and internal variable names are not leaked.
                logger.error("Unexpected error resolving DID {}: {}", did.value, e.message, e)
                DidMethodUtils.createErrorResolutionResult(
                    "resolutionError",
                    "Internal resolution error",
                    method,
                    did.value,
                )
            }
        }

    /**
     * Gets public key bytes from a key handle.
     */
    private fun getPublicKeyBytes(
        keyHandle: org.trustweave.kms.KeyHandle,
        algorithm: String,
    ): ByteArray {
        // Try multibase first — the encoded value may include a multicodec prefix; strip it so
        // the caller can re-apply the correct prefix without double-prefixing.
        val multibase = keyHandle.publicKeyMultibase
        if (multibase != null && multibase.startsWith("z")) {
            val decoded = decodeMultibase(multibase)
            val parsed = parseMulticodecPrefixedKey(decoded)
            return parsed?.second ?: decoded
        }

        // Try JWK format
        val jwk = keyHandle.publicKeyJwk
        if (jwk != null) {
            // Extract public key from JWK
            // This is simplified - in production, use a proper JWK library
            val x = jwk["x"] as? String
            val y = jwk["y"] as? String
            val n = jwk["n"] as? String
            val e = jwk["e"] as? String

            return when (algorithm.uppercase()) {
                "ED25519", "X25519" -> {
                    // Ed25519 / X25519 public key from JWK 'x' field (base64url)
                    if (x != null) {
                        java.util.Base64
                            .getUrlDecoder()
                            .decode(x)
                    } else {
                        throw org.trustweave.core.exception.TrustWeaveException.ValidationFailed(
                            field = "jwk.x",
                            reason = "Missing 'x' field in $algorithm JWK",
                            value = null,
                        )
                    }
                }
                "SECP256K1", "P-256", "P-384", "P-521" -> {
                    // EC public key: combine x and y coordinates into an uncompressed point.
                    // RFC 7518 §6.2.1.2: JWK coordinates may omit leading zero bytes, so each
                    // coordinate must be left-padded to the curve's field size before concatenation.
                    if (x != null && y != null) {
                        val coordSize =
                            when (algorithm.uppercase()) {
                                "SECP256K1", "P-256" -> 32
                                "P-384" -> 48
                                "P-521" -> 66
                                else -> null
                            }

                        // normalizeTo strips a single legal leading 0x00 sign byte (produced by
                        // BigInteger.toByteArray() or many JWK libraries), left-pads short arrays,
                        // and rejects anything else out of range so a corrupt coordinate is caught
                        // here rather than silently producing a malformed uncompressed point.
                        fun ByteArray.normalizeTo(targetSize: Int): ByteArray =
                            when {
                                size == targetSize -> this
                                size == targetSize + 1 && this[0] == 0.toByte() -> copyOfRange(1, size)
                                size < targetSize -> ByteArray(targetSize - size) + this
                                else -> throw IllegalArgumentException(
                                    "JWK coordinate is $size bytes; expected $targetSize for this curve",
                                )
                            }
                        val xBytes =
                            java.util.Base64
                                .getUrlDecoder()
                                .decode(x)
                        val yBytes =
                            java.util.Base64
                                .getUrlDecoder()
                                .decode(y)
                        val xPadded = if (coordSize != null) xBytes.normalizeTo(coordSize) else xBytes
                        val yPadded = if (coordSize != null) yBytes.normalizeTo(coordSize) else yBytes
                        byteArrayOf(0x04) + xPadded + yPadded // 0x04 = uncompressed point
                    } else {
                        throw org.trustweave.core.exception.TrustWeaveException.ValidationFailed(
                            field = "jwk.x/y",
                            reason = "Missing 'x' or 'y' field in EC JWK",
                            value = null,
                        )
                    }
                }
                else -> throw org.trustweave.core.exception.TrustWeaveException.UnsupportedAlgorithm(
                    algorithm = algorithm,
                    supportedAlgorithms = listOf("ED25519", "X25519", "SECP256K1", "P-256", "P-384", "P-521"),
                )
            }
        }

        throw org.trustweave.core.exception.TrustWeaveException.ValidationFailed(
            field = "keyHandle",
            reason = "KeyHandle must have either publicKeyMultibase or publicKeyJwk",
            value = null,
        )
    }

    /**
     * Gets multicodec prefix for an algorithm.
     *
     * See: https://github.com/multiformats/multicodec/blob/master/table.csv
     */
    private fun getMulticodecPrefix(algorithm: String): ByteArray = DidMethodUtils.getMulticodecPrefix(algorithm)

    private fun parseMulticodecPrefixedKey(prefixedKey: ByteArray): Pair<String, ByteArray>? =
        DidMethodUtils.parseMulticodecKey(prefixedKey)

    /**
     * Builds a JWK map from raw public key bytes and algorithm name.
     *
     * EC keys are expected in SEC1 COMPRESSED form (0x02/0x03 prefix) per the
     * multicodec table; compliant compressed keys from other stacks are
     * decompressed by solving the curve equation. Legacy uncompressed
     * (0x04-prefixed) input is still accepted for backward compatibility.
     *
     * Returns null for unsupported algorithms or malformed points
     * (publicKeyMultibase is the primary representation).
     */
    private fun buildJwkFromBytes(
        algorithm: String,
        publicKeyBytes: ByteArray,
    ): Map<String, Any?>? {
        val b64url =
            java.util.Base64
                .getUrlEncoder()
                .withoutPadding()
        return when (algorithm.uppercase()) {
            "ED25519" ->
                mapOf(
                    "kty" to "OKP",
                    "crv" to "Ed25519",
                    "x" to b64url.encodeToString(publicKeyBytes),
                )
            "X25519" ->
                mapOf(
                    "kty" to "OKP",
                    "crv" to "X25519",
                    "x" to b64url.encodeToString(publicKeyBytes),
                )
            "SECP256K1", "P-256", "P-384", "P-521" -> {
                val coordSize = DidMethodUtils.ecCoordinateSize(algorithm) ?: return null
                val uncompressed =
                    try {
                        DidMethodUtils.decompressEcPublicKey(algorithm, publicKeyBytes)
                    } catch (e: IllegalArgumentException) {
                        return null
                    }
                val crv =
                    when (algorithm.uppercase()) {
                        "SECP256K1" -> "secp256k1"
                        else -> algorithm.uppercase()
                    }
                mapOf(
                    "kty" to "EC",
                    "crv" to crv,
                    "x" to b64url.encodeToString(uncompressed.sliceArray(1..coordSize)),
                    "y" to b64url.encodeToString(uncompressed.sliceArray(coordSize + 1..2 * coordSize)),
                )
            }
            else -> null
        }
    }

    private fun encodeMultibase(bytes: ByteArray): String = "z${bytes.encodeBase58()}"

    private fun decodeMultibase(encoded: String): ByteArray {
        require(encoded.isNotEmpty()) { "Empty multibase string" }
        return when (val prefix = encoded[0]) {
            'z' -> encoded.substring(1).decodeBase58()
            else -> throw IllegalArgumentException("Unsupported multibase prefix: $prefix")
        }
    }
}
