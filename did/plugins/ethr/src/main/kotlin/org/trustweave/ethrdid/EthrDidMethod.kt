package org.trustweave.ethrdid

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.trustweave.anchor.BlockchainAnchorClient
import org.trustweave.core.exception.TrustWeaveException
import org.trustweave.did.DidCreationOptions
import org.trustweave.did.KeyPurpose
import org.trustweave.did.base.AbstractBlockchainDidMethod
import org.trustweave.did.base.DidMethodUtils
import org.trustweave.did.identifiers.Did
import org.trustweave.did.model.DidDocument
import org.trustweave.did.resolver.DidResolutionResult
import org.trustweave.kms.KeyManagementService
import org.trustweave.kms.results.GetPublicKeyResult
import org.web3j.crypto.Keys
import org.web3j.protocol.Web3j
import org.web3j.protocol.http.HttpService
import org.web3j.tx.RawTransactionManager
import org.web3j.tx.TransactionManager
import java.math.BigInteger
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Implementation of did:ethr method for Ethereum blockchain.
 *
 * **⚠️ EXPERIMENTAL — NOT SPEC-COMPLIANT ⚠️**
 *
 * This implementation does NOT resolve DIDs through the ERC-1056 (`EthereumDIDRegistry`)
 * contract that the did:ethr specification is built on. Resolution relies on TrustWeave's
 * generic blockchain anchoring plus a local in-memory cache, so DIDs created by other
 * did:ethr implementations will generally not resolve here, and DIDs created here are not
 * visible to standard ethr-did resolvers. Use for experimentation only.
 *
 * **In-memory only:** the mapping from a DID to the transaction that anchored its document is held
 * in memory, so a DID is resolvable only by the instance that created or updated it, and only until
 * that process restarts. After a restart (or on another instance) it resolves as notFound, although
 * the anchor is still on chain. Persisting the index, or resolving through the registry contract, is
 * not implemented.
 *
 * What IS real: Ethereum addresses are derived correctly from the secp256k1 public key
 * (Keccak-256 over the 64-byte uncompressed key, last 20 bytes, EIP-55 checksummed), so
 * the `did:ethr:0x...` identifiers themselves are genuine Ethereum addresses.
 *
 * did:ethr uses Ethereum addresses as DID identifiers:
 * - Format: `did:ethr:{network}:{address}` or `did:ethr:{address}`
 * - Stores DID documents on Ethereum blockchain via anchoring
 * - Requires secp256k1 keys (other algorithms cannot derive an Ethereum address)
 *
 * **Example Usage:**
 * ```kotlin
 * val kms = InMemoryKeyManagementService()
 * val config = EthrDidConfig.sepolia("https://eth-sepolia.g.alchemy.com/v2/KEY")
 * val anchorClient = PolygonBlockchainAnchorClient(config.chainId, config.toMap())
 * val method = EthrDidMethod(kms, anchorClient, config)
 *
 * // Create DID
 * val options = didCreationOptions {
 *     algorithm = KeyAlgorithm.SECP256K1
 * }
 * val document = method.createDid(options)
 *
 * // Resolve DID
 * val result = method.resolveDid("did:ethr:0x...")
 * ```
 *
 * @see <a href="https://github.com/decentralized-identity/ethr-did-resolver">ethr-did-resolver</a>
 */
class EthrDidMethod(
    kms: KeyManagementService,
    private val anchorClient: BlockchainAnchorClient,
    private val config: EthrDidConfig,
) : AbstractBlockchainDidMethod("ethr", kms) {
    private val web3j: Web3j
    private val transactionManager: TransactionManager?

    /**
     * Anchor transaction hashes of documents this instance wrote (create/update). Accessed from
     * concurrent coroutines, hence a concurrent map.
     */
    private val didToTxHash = ConcurrentHashMap<String, String>()

    init {
        // Initialize Web3j client
        web3j = Web3j.build(HttpService(config.rpcUrl))

        // Initialize the transaction manager if a private key is configured. A configured but
        // unusable key (or chain id) is a configuration error and fails construction: silently
        // dropping it would leave the method looking configured while it can never sign.
        transactionManager =
            config.privateKey?.let { privateKeyHex ->
                val hex = privateKeyHex.removePrefix("0x")
                require(hex.length == 64 && hex.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
                    "Invalid did:ethr privateKey: expected 32 bytes of hex (64 hex digits, optional 0x prefix)"
                }
                val credentials =
                    org.web3j.crypto.Credentials
                        .create(hex)
                RawTransactionManager(web3j, credentials, parseChainId(config.chainId))
            }
    }

    override fun getBlockchainAnchorClient(): BlockchainAnchorClient = anchorClient

    override fun getChainId(): String = config.chainId

    override suspend fun canSubmitTransaction(): Boolean = transactionManager != null

    /**
     * The anchor transaction of [did], if this instance anchored it.
     *
     * There is no ERC-1056 registry lookup (see the class KDoc), so a DID anchored by another
     * instance cannot be found here: resolution then falls back to this instance's local store
     * and otherwise reports notFound.
     */
    override suspend fun findDocumentTxHash(did: String): String? = didToTxHash[did]

    override fun onEvict(id: String) {
        didToTxHash.remove(id)
    }

    override suspend fun createDid(options: DidCreationOptions): DidDocument =
        withContext(Dispatchers.IO) {
            try {
                // For did:ethr, we need to derive an Ethereum address from a key.
                // Only secp256k1 keys can produce an Ethereum address.
                val algorithm = options.algorithm.algorithmName
                if (algorithm.uppercase() != "SECP256K1") {
                    throw IllegalArgumentException(
                        "did:ethr requires the secp256k1 algorithm: Ethereum addresses are derived " +
                            "from secp256k1 public keys. Requested: $algorithm",
                    )
                }

                val keyHandle = generateKey(algorithm, options.additionalProperties)

                // Derive the Ethereum address from the secp256k1 public key (Keccak-256)
                val ethereumAddress = deriveEthereumAddress(keyHandle)

                // Build DID identifier
                val did =
                    if (config.network != null) {
                        "did:ethr:${config.network}:$ethereumAddress"
                    } else {
                        "did:ethr:$ethereumAddress"
                    }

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

                // Anchor the document. A failure fails the creation: reporting a DID as created
                // when nothing was anchored would hand out an identifier no one else can resolve.
                didToTxHash[did] = anchorDocument(document)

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
                    message = "Failed to create did:ethr: ${e.message}",
                    cause = e,
                )
            }
        }

    override suspend fun resolveDid(did: Did): DidResolutionResult =
        withContext(Dispatchers.IO) {
            try {
                validateDidFormat(did)

                networkMismatch(did)?.let { reason ->
                    return@withContext DidMethodUtils.createErrorResolutionResult(
                        "invalidDid",
                        reason,
                        method,
                        did.value,
                    )
                }

                val didString = did.value
                // Try to resolve from blockchain
                try {
                    return@withContext resolveFromBlockchain(didString, didToTxHash[didString])
                } catch (e: TrustWeaveException.NotFound) {
                    // If not found on blockchain, try stored document
                    val stored = getStoredDocument(did)
                    if (stored != null) {
                        return@withContext DidMethodUtils.createSuccessResolutionResult(
                            stored,
                            method,
                            getDocumentMetadata(did)?.created,
                            getDocumentMetadata(did)?.updated,
                            retrieved = getLastFetched(did),
                        )
                    }

                    // Return not found
                    return@withContext DidMethodUtils.createErrorResolutionResult(
                        "notFound",
                        "DID document not found on blockchain",
                        method,
                        didString,
                    )
                }
            } catch (e: TrustWeaveException) {
                throw e
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                DidMethodUtils.createErrorResolutionResult(
                    "invalidDid",
                    e.message,
                    method,
                    did.value,
                )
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
                val currentResult = resolveDid(did)
                val currentDocument =
                    when (currentResult) {
                        is DidResolutionResult.Success -> currentResult.document
                        else -> throw TrustWeaveException.NotFound(
                            message = "DID document not found: $didString",
                        )
                    }

                // Apply updater
                val updatedDocument = updater(currentDocument)

                // Anchor updated document to blockchain
                val txHash = updateDocumentOnBlockchain(didString, updatedDocument)
                didToTxHash[didString] = txHash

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
                    message = "Failed to update did:ethr: ${e.message}",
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
                val currentResult = resolveDid(did)
                val currentDocument =
                    when (currentResult) {
                        is DidResolutionResult.Success -> currentResult.document
                        else -> return@withContext false
                    }

                // Create deactivated document
                val deactivatedDocument =
                    currentDocument.copy(
                        verificationMethod = emptyList(),
                        authentication = emptyList(),
                        assertionMethod = emptyList(),
                        keyAgreement = emptyList(),
                        capabilityInvocation = emptyList(),
                        capabilityDelegation = emptyList(),
                    )

                // Anchor deactivated document
                deactivateDocumentOnBlockchain(didString, deactivatedDocument)

                // Remove from cache
                didToTxHash.remove(didString)

                true
            } catch (e: TrustWeaveException.NotFound) {
                false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                throw TrustWeaveException.Unknown(
                    code = "DEACTIVATE_FAILED",
                    message = "Failed to deactivate did:ethr: ${e.message}",
                    cause = e,
                )
            }
        }

    /**
     * Derives the Ethereum address for a secp256k1 key handle.
     *
     * Standard Ethereum address derivation: Keccak-256 over the 64-byte uncompressed
     * secp256k1 public key (`x || y`, without the `0x04` prefix), last 20 bytes,
     * EIP-55 checksummed and `0x`-prefixed (via web3j [Keys]).
     *
     * The public key coordinates are read from the KMS key handle's JWK; if the handle
     * does not carry one, it is fetched from the KMS.
     *
     * @throws IllegalArgumentException if the key is not a secp256k1 key
     * @throws TrustWeaveException.Unknown if the KMS does not expose a usable public key JWK
     */
    private suspend fun deriveEthereumAddress(keyHandle: org.trustweave.kms.KeyHandle): String {
        if (!keyHandle.algorithm.equals("secp256k1", ignoreCase = true)) {
            throw IllegalArgumentException(
                "did:ethr requires a secp256k1 key to derive an Ethereum address, " +
                    "but key '${keyHandle.id.value}' uses algorithm '${keyHandle.algorithm}'",
            )
        }

        val jwk =
            keyHandle.publicKeyJwk
                ?: when (val result = kms.getPublicKey(keyHandle.id)) {
                    is GetPublicKeyResult.Success -> result.keyHandle.publicKeyJwk
                    is GetPublicKeyResult.Failure -> null
                }
                ?: throw TrustWeaveException.Unknown(
                    code = "ETHR_ADDRESS_DERIVATION_FAILED",
                    message =
                        "Cannot derive Ethereum address: the KMS did not expose a public key " +
                            "JWK for key '${keyHandle.id.value}'",
                )

        val kty = jwk["kty"] as? String
        val crv = jwk["crv"] as? String
        if (!"EC".equals(kty, ignoreCase = true) || !"secp256k1".equals(crv, ignoreCase = true)) {
            throw TrustWeaveException.Unknown(
                code = "ETHR_ADDRESS_DERIVATION_FAILED",
                message =
                    "Cannot derive Ethereum address: expected an EC/secp256k1 JWK for key " +
                        "'${keyHandle.id.value}', got kty='$kty', crv='$crv'",
            )
        }

        val x = decodeJwkCoordinate(jwk["x"], "x", keyHandle.id.value)
        val y = decodeJwkCoordinate(jwk["y"], "y", keyHandle.id.value)

        // Uncompressed public key without the 0x04 prefix: x || y (64 bytes).
        // Keys.getAddress = last 20 bytes of Keccak-256 over those 64 bytes.
        val publicKey = BigInteger(1, x + y)
        return Keys.toChecksumAddress(Keys.getAddress(publicKey))
    }

    /**
     * Decodes a base64url JWK EC coordinate, validating it fits the secp256k1 32-byte field.
     */
    private fun decodeJwkCoordinate(
        value: Any?,
        name: String,
        keyId: String,
    ): ByteArray {
        val encoded =
            value as? String
                ?: throw TrustWeaveException.Unknown(
                    code = "ETHR_ADDRESS_DERIVATION_FAILED",
                    message =
                        "Cannot derive Ethereum address: JWK for key '$keyId' is missing " +
                            "the '$name' coordinate",
                )
        val bytes =
            try {
                Base64.getUrlDecoder().decode(encoded)
            } catch (e: IllegalArgumentException) {
                throw TrustWeaveException.Unknown(
                    code = "ETHR_ADDRESS_DERIVATION_FAILED",
                    message =
                        "Cannot derive Ethereum address: JWK '$name' coordinate of key " +
                            "'$keyId' is not valid base64url",
                    cause = e,
                )
            }
        if (bytes.size > 32) {
            throw TrustWeaveException.Unknown(
                code = "ETHR_ADDRESS_DERIVATION_FAILED",
                message =
                    "Cannot derive Ethereum address: JWK '$name' coordinate of key " +
                        "'$keyId' is ${bytes.size} bytes, expected at most 32 for secp256k1",
            )
        }
        // Left-pad to the 32-byte field width.
        return if (bytes.size == 32) bytes else ByteArray(32 - bytes.size) + bytes
    }

    /**
     * Describes why [did] does not belong to the chain this method is configured for, or null when
     * it does.
     *
     * `did:ethr` puts the network in the identifier, so `did:ethr:sepolia:0xabc` and
     * `did:ethr:0xabc` are different subjects even though the address is identical — each resolves
     * against the registry on its own chain. Answering for the wrong one returns one network's
     * state under another network's identifier, and nothing in the result reveals the swap: the
     * address matches and the document is well-formed.
     *
     * Per the did:ethr spec an omitted network segment means mainnet, so it is compared as such
     * rather than treated as "any network".
     */
    private fun networkMismatch(did: Did): String? {
        val declared = didNetwork(did) ?: MAINNET_NETWORK
        val configured = config.network ?: MAINNET_NETWORK
        return if (declared.equals(configured, ignoreCase = true)) {
            null
        } else {
            "DID declares network '$declared' but this resolver is configured for network " +
                "'$configured'; refusing to answer for a different chain"
        }
    }

    /**
     * The network segment of a did:ethr identifier, or null when omitted.
     *
     * `did:ethr:<network>:<address>` has two segments; `did:ethr:<address>` has one.
     */
    private fun didNetwork(did: Did): String? {
        val methodSpecificId = did.value.removePrefix("did:ethr:")
        val segments = methodSpecificId.split(":")
        return if (segments.size >= 2) segments.first() else null
    }

    /** Parses a CAIP-2 `eip155:<n>` chain id to its numeric chain id. */
    private fun parseChainId(chainId: String): Long {
        require(chainId.startsWith("eip155:")) {
            "Invalid Ethereum chain ID format: $chainId"
        }
        val idStr = chainId.substringAfter(":")
        return idStr.toLongOrNull() ?: throw IllegalArgumentException("Invalid chain ID: $chainId")
    }

    private companion object {
        /** did:ethr treats an omitted network segment as mainnet. */
        const val MAINNET_NETWORK = "mainnet"
    }
}
