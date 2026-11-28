package org.trustweave.hashicorpkms

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import org.trustweave.core.identifiers.KeyId
import org.trustweave.kms.Algorithm
import org.trustweave.kms.KeyHandle
import org.trustweave.kms.KeyManagementService
import org.trustweave.kms.KmsOptionKeys
import org.trustweave.kms.results.DeleteKeyResult
import org.trustweave.kms.results.GenerateKeyResult
import org.trustweave.kms.results.GetPublicKeyResult
import org.trustweave.kms.results.SignResult
import org.trustweave.kms.util.EcdsaSignatureCodec
import org.trustweave.kms.util.KmsErrorHandler
import org.trustweave.kms.util.KmsInputValidator
import java.util.Base64
import java.util.Collections
import java.util.LinkedHashMap
import java.util.UUID

/**
 * HashiCorp Vault implementation of KeyManagementService using the Transit engine.
 *
 * Supports all Vault Transit-compatible algorithms:
 * - Ed25519 (ed25519)
 * - secp256k1 (ecdsa-p256k1)
 * - P-256, P-384, P-521 (ecdsa-p256/384/521)
 * - RSA-2048, RSA-3072, RSA-4096 (rsa-2048/3072/4096)
 *
 * **Example:**
 * ```kotlin
 * val config = VaultKmsConfig.builder()
 *     .address("http://localhost:8200")
 *     .token("hvs.xxx")
 *     .build()
 * val kms = VaultKeyManagementService(config)
 * val result = kms.generateKey(Algorithm.Ed25519)
 * when (result) {
 *     is GenerateKeyResult.Success -> println("Key created: ${result.keyHandle.id}")
 *     is GenerateKeyResult.Failure -> println("Error: ${result.reason}")
 * }
 * ```
 */
class VaultKeyManagementService(
    private val config: VaultKmsConfig,
    private val vaultClient: VaultHttpClient = VaultKmsClientFactory.createClient(config),
) : KeyManagementService,
    AutoCloseable {
    companion object {
        /**
         * Algorithms supported by Vault Transit engine.
         */
        val SUPPORTED_ALGORITHMS =
            setOf(
                Algorithm.Ed25519,
                Algorithm.Secp256k1,
                Algorithm.P256,
                Algorithm.P384,
                Algorithm.P521,
                Algorithm.RSA.RSA_2048,
                Algorithm.RSA.RSA_3072,
                Algorithm.RSA.RSA_4096,
            )

        private const val LOCK_STRIPES = 256
        private const val MAX_CACHED_KEY_METADATA = 4096
    }

    private val logger = LoggerFactory.getLogger(VaultKeyManagementService::class.java)

    // Striped per-key mutexes to serialize create/delete for the same key name without
    // unbounded map growth, closing the TOCTOU race between keyExists() and write().
    private val keyMutexStripes = Array(LOCK_STRIPES) { Mutex() }

    // Bounded LRU cache of Transit key name -> resolved Algorithm to avoid a redundant
    // GET transit/keys/:name round trip on every sign() call.
    private val keyAlgorithmCache: MutableMap<String, Algorithm> =
        Collections.synchronizedMap(
            object : LinkedHashMap<String, Algorithm>(64, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Algorithm>?): Boolean =
                    size > MAX_CACHED_KEY_METADATA
            },
        )

    private val canReauthenticateWithAppRole: Boolean =
        config.token == null && !config.roleId.isNullOrBlank() && !config.secretId.isNullOrBlank()

    private val authLock = Any()

    @Volatile
    private var activeClient: VaultHttpClient = vaultClient

    @Volatile
    private var leaseRefreshAtMs: Long? = VaultKmsClientFactory.consumeInitialLeaseRefresh(vaultClient)

    private fun mutexForKey(keyName: String): Mutex =
        keyMutexStripes[(keyName.hashCode() and 0x7fffffff) % LOCK_STRIPES]

    /**
     * Executes [block] against the current Vault client. When AppRole authentication is
     * configured, proactively refreshes the client token past 80% of its lease duration and
     * performs a single synchronized re-authentication + retry on HTTP 401/403 responses.
     */
    private inline fun <T> withVaultClient(block: (VaultHttpClient) -> T): T {
        val client = currentClient()
        return try {
            val result = block(client)
            val status = (result as? VaultLogicalResponse)?.statusCode
            if (status == 401 || status == 403) {
                if (canReauthenticateWithAppRole) {
                    val refreshed = refreshAppRoleClient(failedClient = client)
                    val retried = block(refreshed)
                    val retryStatus = (retried as? VaultLogicalResponse)?.statusCode
                    if (retryStatus == 401 || retryStatus == 403) {
                        throw VaultHttpException("Vault returned HTTP $retryStatus", retryStatus)
                    }
                    retried
                } else {
                    throw VaultHttpException("Vault returned HTTP $status", status)
                }
            } else {
                result
            }
        } catch (e: VaultHttpException) {
            val httpCode = getHttpCode(e)
            if (canReauthenticateWithAppRole && (httpCode == 401 || httpCode == 403)) {
                val refreshed = refreshAppRoleClient(failedClient = client)
                val retried = block(refreshed)
                val retryStatus = (retried as? VaultLogicalResponse)?.statusCode
                if (retryStatus == 401 || retryStatus == 403) {
                    throw VaultHttpException("Vault returned HTTP $retryStatus", retryStatus)
                }
                retried
            } else {
                throw e
            }
        }
    }

    private fun currentClient(): VaultHttpClient {
        if (!canReauthenticateWithAppRole) return activeClient
        val refreshAt = leaseRefreshAtMs ?: return activeClient
        if (System.currentTimeMillis() < refreshAt) return activeClient
        return refreshAppRoleClient(failedClient = activeClient)
    }

    private fun refreshAppRoleClient(failedClient: VaultHttpClient): VaultHttpClient =
        synchronized(authLock) {
            // Avoid thundering herd if another thread already refreshed the client.
            val currentRefreshAt = leaseRefreshAtMs
            if (activeClient !== failedClient &&
                (currentRefreshAt == null || System.currentTimeMillis() < currentRefreshAt)
            ) {
                return activeClient
            }
            logger.debug("Re-authenticating HashiCorp Vault client via AppRole: address={}", config.address)
            val authenticated =
                VaultKmsClientFactory.createClientWithLease(
                    config = config,
                    httpClient = vaultClient.httpClient,
                )
            VaultKmsClientFactory.consumeInitialLeaseRefresh(authenticated.client)
            activeClient = authenticated.client
            leaseRefreshAtMs = authenticated.leaseRefreshAtMs
            authenticated.client
        }

    override suspend fun getSupportedAlgorithms(): Set<Algorithm> = SUPPORTED_ALGORITHMS

    override suspend fun generateKey(
        algorithm: Algorithm,
        options: Map<String, Any?>,
    ): GenerateKeyResult =
        withContext(Dispatchers.IO) {
            if (!supportsAlgorithm(algorithm)) {
                return@withContext GenerateKeyResult.Failure.UnsupportedAlgorithm(
                    algorithm = algorithm,
                    supportedAlgorithms = SUPPORTED_ALGORITHMS,
                )
            }

            // Validate key name if provided
            val keyName = (options[KmsOptionKeys.KEY_NAME] as? String)?.takeIf { it.isNotBlank() }
            keyName?.let {
                val validationError = KmsInputValidator.validateKeyId(it)
                if (validationError != null) {
                    logger.warn("Invalid key name provided: keyName={}, error={}", it, validationError)
                    return@withContext GenerateKeyResult.Failure.InvalidOptions(
                        algorithm = algorithm,
                        reason = "Invalid key name: $validationError",
                        invalidOptions = options,
                    )
                }
            }

            try {
                val finalKeyName = keyName ?: generateKeyName(algorithm)
                val vaultKeyType = AlgorithmMapping.toVaultKeyType(algorithm)

                // Create key in Vault Transit
                val createParams =
                    mutableMapOf<String, Any>(
                        "type" to vaultKeyType,
                    )

                // Add optional parameters
                (options[KmsOptionKeys.EXPORTABLE] as? Boolean)?.let {
                    createParams["exportable"] = it
                }
                (options[HashiCorpKmsOptionKeys.ALLOW_PLAINTEXT_BACKUP] as? Boolean)?.let {
                    createParams["allow_plaintext_backup"] = it
                }

                val createPath = "${config.transitPath}/keys/$finalKeyName"

                val keyInfo =
                    mutexForKey(finalKeyName).withLock {
                        // Transit's key create is idempotent: writing to an existing name returns
                        // success and leaves the old key in place. Serialize per key name and refuse
                        // so a caller never receives (and signs with) a pre-existing key while
                        // believing it generated a new one.
                        if (keyExists(createPath)) {
                            logger.warn("Refusing to generate over an existing Vault Transit key: keyName={}", finalKeyName)
                            return@withContext GenerateKeyResult.Failure.DuplicateKeyId(
                                KeyId("${config.transitPath}/keys/$finalKeyName"),
                            )
                        }

                        withVaultClient { it.logical().write(createPath, createParams) }

                        logger.debug("Created key in Vault Transit: keyName={}, algorithm={}", finalKeyName, algorithm.name)

                        // Get public key
                        withVaultClient { it.logical().read(createPath) }
                    }

                val publicKeyPem =
                    VaultPublicKeyResponse.extract(keyInfo)
                        ?: return@withContext GenerateKeyResult.Failure.Error(
                            algorithm = algorithm,
                            reason = "Failed to retrieve public key from Vault",
                            cause = null,
                        )

                // Convert PEM to JWK
                val publicKeyJwk = AlgorithmMapping.publicKeyPemToJwk(publicKeyPem, algorithm)

                // Cache resolved algorithm metadata
                keyAlgorithmCache[finalKeyName] = algorithm

                // Full key path for identification
                val keyIdStr = "${config.transitPath}/keys/$finalKeyName"
                val keyId = KeyId(keyIdStr)

                logger.info("Generated key in Vault Transit: keyId={}, algorithm={}", keyId.value, algorithm.name)

                GenerateKeyResult.Success(
                    KeyHandle(
                        id = keyId,
                        algorithm = algorithm.name,
                        publicKeyJwk = publicKeyJwk,
                    ),
                )
            } catch (e: VaultHttpException) {
                val httpCode = getHttpCode(e)
                val context =
                    KmsErrorHandler.createErrorContext(
                        algorithm = algorithm,
                        operation = "generateKey",
                        additional =
                            mapOf(
                                "vaultAddress" to config.address,
                                "transitPath" to config.transitPath,
                                "httpCode" to (httpCode ?: "unknown"),
                            ),
                    )

                when (httpCode) {
                    400, 403 -> {
                        logger.error("Invalid request to Vault Transit: context={}", context, e)
                        GenerateKeyResult.Failure.InvalidOptions(
                            algorithm = algorithm,
                            reason = "Invalid request to Vault: ${e.message ?: "Unknown error"}",
                            invalidOptions = options,
                        )
                    }
                    404 -> {
                        logger.error("Resource not found in Vault: context={}", context, e)
                        GenerateKeyResult.Failure.Error(
                            algorithm = algorithm,
                            reason = "Resource not found in Vault: ${e.message ?: "Unknown error"}",
                            cause = e,
                        )
                    }
                    401 -> {
                        logger.error("Authentication failed with Vault: context={}", context, e)
                        GenerateKeyResult.Failure.Error(
                            algorithm = algorithm,
                            reason = "Authentication failed. Check Vault token: ${e.message ?: "Unknown error"}",
                            cause = e,
                        )
                    }
                    else -> {
                        logger.error("Failed to generate key in Vault Transit: context={}", context, e)
                        GenerateKeyResult.Failure.Error(
                            algorithm = algorithm,
                            reason = "Failed to generate key: ${e.message ?: "Unknown error"}",
                            cause = e,
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                logger.error(
                    "Unexpected error generating key in Vault Transit: algorithm={}, vaultAddress={}",
                    algorithm.name,
                    config.address,
                    e,
                )
                GenerateKeyResult.Failure.Error(
                    algorithm = algorithm,
                    reason = "Failed to generate key: ${e.message ?: "Unknown error"}",
                    cause = e,
                )
            }
        }

    override suspend fun getPublicKey(keyId: KeyId): GetPublicKeyResult =
        withContext(Dispatchers.IO) {
            try {
                val keyName = AlgorithmMapping.resolveKeyName(keyId.value, config)
                val keyInfoPath = "${config.transitPath}/keys/$keyName"

                val keyInfo = withVaultClient { it.logical().read(keyInfoPath) }

                if (keyInfo.data.isEmpty()) {
                    keyAlgorithmCache.remove(keyName)
                    logger.debug("Key not found in Vault Transit: keyId={}", keyId.value)
                    return@withContext GetPublicKeyResult.Failure.KeyNotFound(keyId = keyId)
                }

                val keyType =
                    keyInfo.getString("type")
                        ?: return@withContext GetPublicKeyResult.Failure.Error(
                            keyId = keyId,
                            reason = "Key type not found in Vault response",
                        )

                val algorithm =
                    AlgorithmMapping.fromVaultKeyType(keyType)
                        ?: return@withContext GetPublicKeyResult.Failure.Error(
                            keyId = keyId,
                            reason = "Unknown key type: $keyType",
                        )

                val publicKeyPem =
                    VaultPublicKeyResponse.extract(keyInfo)
                        ?: return@withContext GetPublicKeyResult.Failure.Error(
                            keyId = keyId,
                            reason = "Public key not found for key: ${keyId.value}",
                        )

                val publicKeyJwk = AlgorithmMapping.publicKeyPemToJwk(publicKeyPem, algorithm)
                keyAlgorithmCache[keyName] = algorithm

                GetPublicKeyResult.Success(
                    KeyHandle(
                        id = keyId,
                        algorithm = algorithm.name,
                        publicKeyJwk = publicKeyJwk,
                    ),
                )
            } catch (e: VaultHttpException) {
                val httpCode = getHttpCode(e)
                if (httpCode == 404) {
                    runCatching { AlgorithmMapping.resolveKeyName(keyId.value, config) }
                        .getOrNull()
                        ?.let { keyAlgorithmCache.remove(it) }
                    logger.debug("Key not found in Vault Transit: keyId={}", keyId.value)
                    GetPublicKeyResult.Failure.KeyNotFound(keyId = keyId)
                } else {
                    logger.error(
                        "Failed to get public key from Vault Transit: keyId={}, httpCode={}, vaultAddress={}",
                        keyId.value,
                        httpCode ?: "unknown",
                        config.address,
                        e,
                    )
                    GetPublicKeyResult.Failure.Error(
                        keyId = keyId,
                        reason = "Failed to get public key: ${e.message ?: "Unknown error"}",
                        cause = e,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                logger.error(
                    "Unexpected error getting public key from Vault Transit: keyId={}, vaultAddress={}",
                    keyId.value,
                    config.address,
                    e,
                )
                GetPublicKeyResult.Failure.Error(
                    keyId = keyId,
                    reason = "Failed to get public key: ${e.message ?: "Unknown error"}",
                    cause = e,
                )
            }
        }

    /**
     * Signs [data] with Vault Transit `sign/:name`.
     *
     * **Empty data is accepted.** Transit's `input` is a base64 string and an empty one is a valid
     * message (for Ed25519 this is the signature over the empty string). Only the size bound of
     * `KmsInputValidator` applies. Should a particular Vault server refuse the request, Vault's own
     * refusal is returned as [SignResult.Failure.Error].
     */
    override suspend fun sign(
        keyId: KeyId,
        data: ByteArray,
        algorithm: Algorithm?,
    ): SignResult =
        withContext(Dispatchers.IO) {
            // Validate input data
            // Vault Transit's `input` is a base64 string and an empty one is a valid message, so only
            // the size bound applies here; if a Vault server nevertheless refuses it, that refusal
            // surfaces as a SignResult.Failure.Error carrying Vault's own message.
            val dataValidationError = KmsInputValidator.validateSignData(data, allowEmpty = true)
            if (dataValidationError != null) {
                logger.warn("Invalid data for signing: keyId={}, error={}", keyId.value, dataValidationError)
                return@withContext SignResult.Failure.Error(
                    keyId = keyId,
                    reason = dataValidationError,
                )
            }

            try {
                val keyName = AlgorithmMapping.resolveKeyName(keyId.value, config)

                // Use cached key algorithm metadata when present and compatible with the requested
                // algorithm; refresh from Vault on cache miss or mismatch so recreated/rotated keys
                // are picked up accurately while avoiding a GET transit/keys/:name per sign().
                val cachedAlgorithm = keyAlgorithmCache[keyName]
                val keyAlgorithm =
                    if (cachedAlgorithm != null && (algorithm == null || algorithm.isCompatibleWith(cachedAlgorithm))) {
                        cachedAlgorithm
                    } else {
                        val keyInfo = withVaultClient { it.logical().read("${config.transitPath}/keys/$keyName") }
                        if (keyInfo.data.isEmpty()) {
                            keyAlgorithmCache.remove(keyName)
                            logger.debug("Key not found for signing in Vault Transit: keyId={}", keyId.value)
                            return@withContext SignResult.Failure.KeyNotFound(keyId = keyId)
                        }
                        val keyType = keyInfo.getString("type")
                        val resolved = keyType?.let { AlgorithmMapping.fromVaultKeyType(it) }

                        // Fail closed: a key whose type TrustWeave cannot map is never signed with,
                        // whether or not the caller named an algorithm.
                        if (resolved == null) {
                            keyAlgorithmCache.remove(keyName)
                            logger.warn("Unmapped Vault key type: keyId={}, keyType={}", keyId.value, keyType)
                            return@withContext SignResult.Failure.UnsupportedAlgorithm(
                                keyId = keyId,
                                requestedAlgorithm = algorithm,
                                keyAlgorithm = Algorithm.Custom(keyType ?: "unknown"),
                                reason =
                                    "Cannot determine signing algorithm for key: ${keyId.value} " +
                                        "(Vault key type '${keyType ?: "unknown"}' is not a supported signing type)",
                            )
                        }
                        keyAlgorithmCache[keyName] = resolved
                        resolved
                    }

                if (algorithm != null && !algorithm.isCompatibleWith(keyAlgorithm)) {
                    logger.warn(
                        "Algorithm incompatibility: keyId={}, requestedAlgorithm={}, keyAlgorithm={}",
                        keyId.value,
                        algorithm.name,
                        keyAlgorithm.name,
                    )
                    return@withContext SignResult.Failure.UnsupportedAlgorithm(
                        keyId = keyId,
                        requestedAlgorithm = algorithm,
                        keyAlgorithm = keyAlgorithm,
                        reason = "Algorithm '${algorithm.name}' is not compatible with key algorithm '${keyAlgorithm.name}'",
                    )
                }

                val signingAlgorithm = algorithm ?: keyAlgorithm

                val hashAlgorithm = AlgorithmMapping.toVaultHashAlgorithm(signingAlgorithm)

                // Base64 encode the data
                val base64Data = Base64.getEncoder().encodeToString(data)

                // Sign using Vault Transit
                val signPath = "${config.transitPath}/sign/$keyName"
                val signParams =
                    mutableMapOf<String, Any>(
                        "input" to base64Data,
                        "hash_algorithm" to hashAlgorithm,
                        "marshaling_algorithm" to "asn1",
                    )
                if (signingAlgorithm is Algorithm.RSA) {
                    // Transit signs RSA with PSS unless told otherwise; the KeyManagementService
                    // contract (and every other plugin) is RSASSA-PKCS1-v1_5.
                    signParams["signature_algorithm"] = "pkcs1v15"
                }

                val signResponse = withVaultClient { it.logical().write(signPath, signParams) }
                val signature =
                    signResponse.getString("signature")
                        ?: return@withContext SignResult.Failure.Error(
                            keyId = keyId,
                            reason = "Signature not found in Vault response",
                        )

                // Extract signature from Vault format (vault:v1:base64signature)
                val signatureBase64 =
                    signature
                        .substringAfter(":")
                        .substringAfter(":")

                // marshaling_algorithm=asn1 makes Vault return ECDSA signatures in DER; the
                // KeyManagementService contract requires P1363 (raw r||s) with low-s for
                // secp256k1, so normalize before returning. Ed25519/RSA pass through unchanged.
                val signatureBytes =
                    EcdsaSignatureCodec.normalize(
                        Base64.getDecoder().decode(signatureBase64),
                        signingAlgorithm,
                    )

                logger.debug(
                    "Successfully signed data: keyId={}, algorithm={}, dataSize={}, signatureSize={}",
                    keyId.value,
                    signingAlgorithm.name,
                    data.size,
                    signatureBytes.size,
                )

                SignResult.Success(signatureBytes)
            } catch (e: VaultHttpException) {
                val httpCode = getHttpCode(e)
                if (httpCode == 404) {
                    runCatching { AlgorithmMapping.resolveKeyName(keyId.value, config) }
                        .getOrNull()
                        ?.let { keyAlgorithmCache.remove(it) }
                    logger.debug("Key not found for signing in Vault Transit: keyId={}", keyId.value)
                    SignResult.Failure.KeyNotFound(keyId = keyId)
                } else {
                    logger.error(
                        "Failed to sign data in Vault Transit: keyId={}, httpCode={}, vaultAddress={}",
                        keyId.value,
                        httpCode ?: "unknown",
                        config.address,
                        e,
                    )
                    SignResult.Failure.Error(
                        keyId = keyId,
                        reason = "Failed to sign data: ${e.message ?: "Unknown error"}",
                        cause = e,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                logger.error(
                    "Unexpected error signing data in Vault Transit: keyId={}, vaultAddress={}",
                    keyId.value,
                    config.address,
                    e,
                )
                SignResult.Failure.Error(
                    keyId = keyId,
                    reason = "Failed to sign data: ${e.message ?: "Unknown error"}",
                    cause = e,
                )
            }
        }

    override suspend fun deleteKey(keyId: KeyId): DeleteKeyResult =
        withContext(Dispatchers.IO) {
            try {
                val keyName = AlgorithmMapping.resolveKeyName(keyId.value, config)
                val deletePath = "${config.transitPath}/keys/$keyName"

                mutexForKey(keyName).withLock {
                    // Vault Transit doesn't support key deletion by default
                    // Keys can be rotated or archived, but deletion requires special configuration
                    // For now, we'll attempt to delete and return appropriate result
                    withVaultClient { it.logical().delete(deletePath) }
                    keyAlgorithmCache.remove(keyName)
                }

                logger.info("Deleted key from Vault Transit: keyId={}", keyId.value)
                DeleteKeyResult.Deleted
            } catch (e: VaultHttpException) {
                val httpCode = getHttpCode(e)
                if (httpCode == 404) {
                    runCatching { AlgorithmMapping.resolveKeyName(keyId.value, config) }
                        .getOrNull()
                        ?.let { keyAlgorithmCache.remove(it) }
                    logger.debug("Key not found for deletion in Vault Transit: keyId={}", keyId.value)
                    DeleteKeyResult.NotFound
                } else {
                    logger.error(
                        "Failed to delete key from Vault Transit: keyId={}, httpCode={}, vaultAddress={}",
                        keyId.value,
                        httpCode ?: "unknown",
                        config.address,
                        e,
                    )
                    DeleteKeyResult.Failure.Error(
                        keyId = keyId,
                        reason =
                            "Failed to delete key: ${e.message ?: "Unknown error"}. " +
                                "Note: Vault Transit may require special policy configuration for key deletion.",
                        cause = e,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                logger.error(
                    "Unexpected error deleting key from Vault Transit: keyId={}, vaultAddress={}",
                    keyId.value,
                    config.address,
                    e,
                )
                DeleteKeyResult.Failure.Error(
                    keyId = keyId,
                    reason = "Failed to delete key: ${e.message ?: "Unknown error"}",
                    cause = e,
                )
            }
        }

    /**
     * Generates a unique key name for a given algorithm.
     */
    private fun generateKeyName(algorithm: Algorithm): String {
        val prefix =
            when (algorithm) {
                is Algorithm.Ed25519 -> "ed25519"
                is Algorithm.Secp256k1 -> "secp256k1"
                is Algorithm.P256 -> "p256"
                is Algorithm.P384 -> "p384"
                is Algorithm.P521 -> "p521"
                is Algorithm.RSA -> "rsa${algorithm.keySize}"
                else -> "key"
            }
        // Retain the full UUID. Truncating to eight hex characters leaves only 32 bits
        // and can silently reuse an existing Transit key as the fleet grows.
        return "$prefix-${UUID.randomUUID()}"
    }

    /** True when a Transit key already exists at [path]; a 404 or an empty read means it does not. */
    private fun keyExists(path: String): Boolean =
        try {
            val info = withVaultClient { it.logical().read(path) }
            info.data.isNotEmpty()
        } catch (e: VaultHttpException) {
            if (getHttpCode(e) == 404) false else throw e
        }

    /**
     * Extracts the HTTP status code from a [VaultHttpException]. Returns the exact HTTP status
     * code reported by OkHttp when positive; message matching is only a fallback for non-HTTP
     * errors (status == 0).
     */
    private fun getHttpCode(e: VaultHttpException): Int? {
        val status = e.httpStatusCode
        if (status > 0) return status
        val message = e.message ?: ""
        return when {
            message.contains("404") || message.contains("not found") -> 404
            message.contains("403") || message.contains("permission denied") -> 403
            message.contains("401") || message.contains("unauthorized") -> 401
            else -> null
        }
    }

    override fun close() {
        keyAlgorithmCache.clear()
        activeClient.close()
        if (activeClient !== vaultClient) {
            vaultClient.close()
        }
    }
}
