package org.trustweave.anchor.evm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.trustweave.anchor.AbstractBlockchainAnchorClient
import org.trustweave.anchor.AnchorResult
import org.trustweave.anchor.exceptions.BlockchainException
import org.trustweave.anchor.exceptions.TreasuryException
import org.trustweave.anchor.payment.AssetRef
import org.trustweave.anchor.payment.PaymentContext
import org.trustweave.anchor.payment.TokenAmount
import org.trustweave.core.exception.TrustWeaveException
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.DefaultBlockParameter
import org.web3j.protocol.core.DefaultBlockParameterName
import org.web3j.protocol.core.methods.response.TransactionReceipt
import org.web3j.protocol.http.HttpService
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * Static, per-instance configuration of an EVM chain, resolved by the concrete
 * plugin (typically in its companion) BEFORE the base constructor runs, so
 * chain-id validation happens before any client state is built.
 *
 * @param numericChainId The EIP-155 numeric chain id used for transaction signing
 * @param defaultRpcUrl RPC endpoint used when the `rpcUrl` option is absent. Blank
 *   ([EvmChainConfig.NO_DEFAULT_RPC_URL]) means there is no default and the `rpcUrl` option is
 *   required — used for mainnets, which must never silently fall back to a shared public
 *   endpoint whose answers a verifier would then trust
 * @param blockchainName Human-readable chain name for error messages
 * @param networkName Value of the `network` key in [org.trustweave.anchor.AnchorRef.extra]
 * @param credentialsRequired When true, a missing `privateKey` option fails
 *   construction (e.g. Ganache) instead of producing a read-only client
 */
data class EvmChainConfig(
    val numericChainId: Long,
    val defaultRpcUrl: String,
    val blockchainName: String,
    val networkName: String,
    val credentialsRequired: Boolean = false,
    /**
     * Blocks required on top of an anchor's block before it can be read back, unless the
     * `minConfirmations` option overrides it.
     *
     * Chain-level policy rather than a global constant: a single-node development chain mines a
     * block per transaction and never re-orgs, so requiring a confirmation there would reject an
     * anchor that was just written. Public chains keep the default.
     */
    val defaultMinConfirmations: Long = AbstractEvmAnchorClient.DEFAULT_MIN_CONFIRMATIONS,
) {
    public companion object {
        /** [defaultRpcUrl] value meaning "no default: the `rpcUrl` option is required". */
        public const val NO_DEFAULT_RPC_URL: String = ""
    }
}

/**
 * Shared base class for EVM-compatible blockchain anchor clients.
 *
 * Anchoring on an EVM chain is identical everywhere: the payload is carried as
 * calldata on a zero-value self-send, signed locally with EIP-155 replay
 * protection (the signature encodes [EvmChainConfig.numericChainId]) and
 * submitted via `eth_sendRawTransaction`, then confirmed by polling
 * `eth_getTransactionReceipt`. This class holds that whole pipeline once:
 *
 * - web3j client construction (`rpcUrl` option, falling back to
 *   [EvmChainConfig.defaultRpcUrl])
 * - credential parsing — a present-but-invalid `privateKey` fails closed with
 *   [BlockchainException.ConfigurationFailed] carrying the parse failure as cause
 * - PENDING-nonce retrieval, serialised per client by a mutex held from the nonce read to the send
 *   (one retry on "nonce too low"), so concurrent anchors from one account never reuse a nonce
 * - gas-limit derivation via the overridable [deriveGasLimit] strategy
 *   (default: intrinsic calldata gas via [EvmGas.txGasLimit]; chains where
 *   `eth_estimateGas` is authoritative override it using [tryEstimateGas])
 * - EIP-155 raw-transaction build/sign/send ([submitTransaction], [signWithChainId])
 * - receipt polling bounded by the confirmation options ([waitForReceipt])
 * - receipt-based fee computation ([computeActualFee])
 * - payload reads via `eth_getTransactionByHash` with real block timestamps
 *   ([readTransactionFromBlockchain])
 *
 * All JSON-RPC calls (web3j's `.send()` blocks the calling thread) run on [Dispatchers.IO].
 *
 * **Legacy digest envelopes.** Reading an anchor is chain-level; whether a digest envelope without
 * `canon = "JCS"` counts as verified is decided by [AbstractBlockchainAnchorClient.OPTION_REQUIRE_CANONICAL_ENVELOPE]
 * (default: accepted, with a once-per-client warning). Prefer `requireCanonicalEnvelope=true` for
 * deployments that never wrote legacy anchors.
 *
 * **Chain identity.** The first RPC use (a submission or a read) calls `eth_chainId` once and requires it to
 * equal [EvmChainConfig.numericChainId]; a mismatch or an unanswered call fails closed with
 * [BlockchainException.ConfigurationFailed], so a misconfigured or hostile endpoint serving another network is
 * never signed against or read from. **Gas.** The limit always covers the EIP-7623 calldata floor
 * ([EvmGas.requiredGas]); see [deriveGasLimit].
 *
 * Subclasses provide only chain identity (validation + [EvmChainConfig]) and any
 * chain-specific behavior (e.g. the Ethereum plugin's payment plane).
 *
 * **Options** (in addition to [AbstractBlockchainAnchorClient]'s):
 * - `rpcUrl` (String): JSON-RPC endpoint; defaults to [EvmChainConfig.defaultRpcUrl]
 * - `privateKey` (String): hex private key, with or without `0x` prefix; required
 *   for real transactions
 * - `contractAddress` (String): optional registry contract recorded on anchor refs
 * - `expectedSender` (String): address that must have sent every anchor this client reads
 *   ([OPTION_EXPECTED_SENDER]); defaults to the address of the configured `privateKey` account.
 *   A client without credentials (verify-only) must set it, or explicitly opt in to
 *   `acceptAnySelfSend=true` ([OPTION_ACCEPT_ANY_SELF_SEND]); otherwise reads fail with a clear
 *   error, because any third party can self-send arbitrary calldata
 * - `maxGasPrice` (wei, Number or String): ceiling for the node-quoted `eth_gasPrice`
 *   ([OPTION_MAX_GAS_PRICE]); a higher quote fails the submission before anything is signed
 * - `expectedRecipient` (String): address every anchor this client reads must be sent to
 *   ([OPTION_EXPECTED_RECIPIENT]); unset means the anchor must be a self-send, the only
 *   shape [submitTransaction] produces
 */
abstract class AbstractEvmAnchorClient(
    chainId: String,
    options: Map<String, Any?>,
    protected val chain: EvmChainConfig,
) : AbstractBlockchainAnchorClient(chainId, options),
    java.io.Closeable {
    /** The resolved JSON-RPC endpoint (the `rpcUrl` option or the chain default). */
    protected val rpcUrl: String =
        requireTransportSecurity(
            (options["rpcUrl"] as? String)?.takeIf { it.isNotBlank() }
                ?: chain.defaultRpcUrl.takeIf { it.isNotBlank() }
                ?: throw BlockchainException.ConfigurationFailed(
                    chainId = chainId,
                    configKey = "rpcUrl",
                    reason =
                        "rpcUrl is required for ${chain.blockchainName} ${chain.networkName}: there is no " +
                            "default endpoint for this network. Configure your own (or your provider's) " +
                            "JSON-RPC URL; anchors read through it are trusted for verification.",
                ),
        )

    /**
     * Signing credentials parsed from the `privateKey` option, or null when the
     * client is read-only. Validated BEFORE [web3j] is constructed so an invalid
     * configuration never leaks an unclosed Web3j / OkHttp client.
     */
    protected val credentials: org.web3j.crypto.Credentials? =
        run {
            val privateKeyHex = options["privateKey"] as? String
            when {
                privateKeyHex != null ->
                    try {
                        org.web3j.crypto.Credentials
                            .create(privateKeyHex.removePrefix("0x"))
                    } catch (e: Exception) {
                        throw BlockchainException.ConfigurationFailed(
                            chainId = chainId,
                            configKey = "privateKey",
                            reason = "Invalid ${chain.blockchainName} private key: ${e.message ?: "Unknown error"}",
                            cause = e,
                        )
                    }
                chain.credentialsRequired -> throw BlockchainException.ConfigurationFailed(
                    chainId = chainId,
                    configKey = "privateKey",
                    reason = "privateKey is required for ${this::class.java.simpleName}",
                )
                else -> null
            }
        }

    /** The validated `maxGasPrice` option in wei, or null when unset. Validated before [web3j] is built. */
    private val maxGasPrice: BigInteger? = parseMaxGasPrice(chainId, options[OPTION_MAX_GAS_PRICE])

    /** Blocks required on top of an anchor's block before it is read. Validated before [web3j] is built. */
    private val minConfirmations: Long = parseMinConfirmations(chainId, options[OPTION_MIN_CONFIRMATIONS], chain.defaultMinConfirmations)

    /** The web3j client for [rpcUrl]. Built only after all options validate cleanly; shut down via [close]. */
    protected val web3j: Web3j = Web3j.build(HttpService(rpcUrl))

    /**
     * The numeric chain id every transaction from this client is signed with
     * (EIP-155 replay protection). Always [EvmChainConfig.numericChainId].
     */
    val eip155ChainId: Long get() = chain.numericChainId

    /**
     * Rejects a plaintext JSON-RPC endpoint on a public host.
     *
     * Everything this client does crosses that connection: the signed raw transaction on the way
     * out, and on the way back the receipt and calldata a verifier treats as the anchored payload.
     * Over plaintext both are readable and rewritable in transit. The chain defaults are https, but
     * the `rpcUrl` option overrides them with no check at all.
     *
     * `http` stays available for loopback and private-range hosts, where a local or in-cluster
     * development node is the normal case and TLS buys nothing.
     */
    private fun requireTransportSecurity(url: String): String =
        try {
            // Delegated so the locality decision lives in one place. The previous inline version
            // asked PrivateNetworkGuard.rejectionReason() and read "has a reason" as "is local" —
            // but that reports a reason both for a private host and for one that cannot be
            // resolved, so an unresolvable public host was treated as local and got plaintext.
            // The shared helper establishes locality positively instead.
            org.trustweave.core.net.TransportSecurity.requireSecureForPublicHosts(
                url,
                "Signed transactions and the anchored payload",
            )
        } catch (e: IllegalArgumentException) {
            throw BlockchainException.ConfigurationFailed(
                chainId = "eip155:${chain.numericChainId}",
                configKey = "rpcUrl",
                reason = e.message ?: "Refusing an insecure JSON-RPC endpoint",
                cause = e,
            )
        }

    override fun canSubmitTransaction(): Boolean = credentials != null

    override suspend fun submitTransactionToBlockchain(payloadBytes: ByteArray): String = submitTransaction(payloadBytes).transactionHash

    override suspend fun readTransactionFromBlockchain(txHash: String): AnchorResult =
        withContext(Dispatchers.IO) {
            verifyChainIdOnce()
            val ethGetTransactionReceipt = web3j.ethGetTransactionReceipt(txHash).send()
            if (!ethGetTransactionReceipt.transactionReceipt.isPresent) {
                throw TrustWeaveException.NotFound(resource = "Transaction receipt not found: $txHash")
            }

            val receipt = ethGetTransactionReceipt.transactionReceipt.get()
            requireSameTransaction(requested = txHash, returned = receipt.transactionHash, source = "receipt")
            // A reverted transaction still carries its calldata, but nothing was anchored by it.
            if (!receipt.isStatusOK) {
                throw BlockchainException.TransactionFailed(
                    chainId = chainId,
                    txHash = txHash,
                    operation = "readTransaction",
                    reason = "Transaction reverted on chain (status=${receipt.status}); it is not an anchor",
                )
            }

            val tx =
                web3j
                    .ethGetTransactionByHash(txHash)
                    .send()
                    .transaction
                    .orElse(null)
                    ?: throw TrustWeaveException.NotFound(resource = "Transaction not found: $txHash")
            requireSameTransaction(requested = txHash, returned = tx.hash, source = "transaction")
            requireSameBlock(txHash, receipt, tx)
            requireExpectedParties(txHash, from = tx.from, to = tx.to)

            requireBuried(txHash, receipt)

            val input = tx.input
            if (input == null || input.isEmpty() || input == "0x") {
                throw TrustWeaveException.NotFound(resource = "Transaction data not found: $txHash")
            }

            val payload = parseAnchoredPayload(txHash, input)

            AnchorResult(
                ref =
                    buildAnchorRef(
                        txHash = txHash,
                        contract = getContractAddress(),
                    ),
                payload = payload,
                mediaType = "application/json",
                timestamp = readBlockTimestamp(receipt),
            )
        }

    /**
     * Decodes calldata as the JSON anchor payload. Calldata that is not valid UTF-8 or not valid JSON
     * (anyone can put arbitrary bytes on chain) is reported as a clear [BlockchainException.TransactionFailed],
     * never as a raw serialization error, so a verifier sees "this is not an anchor" rather than a
     * parser stack trace.
     */
    private fun parseAnchoredPayload(
        txHash: String,
        input: String,
    ): kotlinx.serialization.json.JsonElement {
        fun notAnAnchor(
            why: String,
            cause: Throwable?,
        ): Nothing =
            throw BlockchainException.TransactionFailed(
                chainId = chainId,
                txHash = txHash,
                operation = "readTransaction",
                reason = "Transaction calldata is not a JSON anchor payload ($why); it is not an anchor",
                cause = cause,
            )

        val dataBytes =
            try {
                org.web3j.utils.Numeric
                    .hexStringToByteArray(input)
            } catch (e: RuntimeException) {
                notAnAnchor("calldata is not valid hex", e)
            }
        val text =
            try {
                StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(dataBytes))
                    .toString()
            } catch (e: java.nio.charset.CharacterCodingException) {
                notAnAnchor("calldata is not valid UTF-8", e)
            }
        return try {
            Json.parseToJsonElement(text)
        } catch (e: SerializationException) {
            notAnAnchor("calldata is not valid JSON", e)
        } catch (e: IllegalArgumentException) {
            notAnAnchor("calldata is not valid JSON", e)
        }
    }

    /**
     * Asserts the receipt and the transaction describe the same inclusion: both must name a block,
     * and the block hash and number must agree. One node answering with a receipt from one block and a
     * transaction from another (a reorg race, a buggy or malicious proxy) must not be read as one anchor.
     */
    private fun requireSameBlock(
        txHash: String,
        receipt: TransactionReceipt,
        tx: org.web3j.protocol.core.methods.response.Transaction,
    ) {
        fun reject(reason: String): Nothing =
            throw BlockchainException.TransactionFailed(
                chainId = chainId,
                txHash = txHash,
                operation = "readTransaction",
                reason = reason,
            )

        val receiptHash = receipt.blockHash
        val txBlockHash = tx.blockHash
        if (receiptHash.isNullOrBlank() || txBlockHash.isNullOrBlank()) {
            reject("Receipt or transaction does not name a containing block; refusing to treat it as a settled anchor")
        }
        if (!receiptHash.equals(txBlockHash, ignoreCase = true)) {
            reject("Receipt is in block $receiptHash but the transaction reports block $txBlockHash; refusing to read an anchor from it")
        }
        val receiptNumber = receipt.blockNumber
        val txNumber = tx.blockNumber
        if (receiptNumber == null || txNumber == null || receiptNumber != txNumber) {
            reject("Receipt is at block number $receiptNumber but the transaction reports $txNumber; refusing to read an anchor from it")
        }
    }

    override fun getContractAddress(): String? = options["contractAddress"] as? String

    override fun buildExtraMetadata(mediaType: String): Map<String, String> =
        mapOf(
            "network" to chain.networkName,
            "mediaType" to mediaType,
        )

    override fun generateTestTxHash(): String = "0x${uniqueTestHashHex()}"

    override fun getBlockchainName(): String = chain.blockchainName

    /**
     * Gas limit for an anchor transaction carrying [data] as calldata, sent by [from].
     *
     * Default strategy: `eth_estimateGas` (+10% margin) when the node answers, floored at
     * [EvmGas.requiredGas] - the larger of the intrinsic calldata gas and the EIP-7623 calldata floor, below
     * which a transaction is invalid whatever the node estimated. When estimation fails the limit is
     * [EvmGas.txGasLimit] (required gas + 10%), never a blanket multi-million default. Chains whose gas
     * model differs (Arbitrum Nitro, zkSync Era, ...) override this with their own strategy built on
     * [tryEstimateGas].
     */
    protected open fun deriveGasLimit(
        data: ByteArray,
        from: String,
    ): BigInteger {
        val estimated = tryEstimateGas(data, from) ?: return EvmGas.txGasLimit(data)
        return EvmGas.withMargin(estimated).max(EvmGas.requiredGas(data))
    }

    /**
     * Calls `eth_chainId` once per client and requires the answer to equal [EvmChainConfig.numericChainId].
     * A mismatch, or a node that does not answer, fails closed with [BlockchainException.ConfigurationFailed];
     * only a successful check is remembered, so an unreachable node is asked again next time.
     */
    private fun verifyChainIdOnce() {
        if (chainIdVerified.get()) return
        val reported =
            try {
                val response = web3j.ethChainId().send()
                if (response.hasError() || response.result == null) null else response.chainId
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        if (reported == null) {
            throw BlockchainException.ConfigurationFailed(
                chainId = chainId,
                configKey = "rpcUrl",
                reason = "Could not verify eth_chainId on the configured ${chain.blockchainName} endpoint; refusing to use it unverified",
            )
        }
        if (reported != BigInteger.valueOf(chain.numericChainId)) {
            throw BlockchainException.ConfigurationFailed(
                chainId = chainId,
                configKey = "rpcUrl",
                reason =
                    "RPC endpoint reports chain id $reported but ${chain.blockchainName} ${chain.networkName} " +
                        "is ${chain.numericChainId}; refusing to sign or read against another network",
            )
        }
        chainIdVerified.set(true)
    }

    private val chainIdVerified = AtomicBoolean(false)

    private fun parseMaxGasPrice(
        chainId: String,
        raw: Any?,
    ): BigInteger? {
        if (raw == null) return null
        val parsed =
            when (raw) {
                is BigInteger -> raw
                is Byte, is Short, is Int, is Long -> BigInteger.valueOf((raw as Number).toLong())
                is String ->
                    raw.trim().toBigIntegerOrNull()
                        ?: throw BlockchainException.ConfigurationFailed(
                            chainId = chainId,
                            configKey = OPTION_MAX_GAS_PRICE,
                            reason = "Invalid '$OPTION_MAX_GAS_PRICE' value '$raw': expected a non-negative integer in wei",
                        )
                else ->
                    throw BlockchainException.ConfigurationFailed(
                        chainId = chainId,
                        configKey = OPTION_MAX_GAS_PRICE,
                        reason = "Invalid '$OPTION_MAX_GAS_PRICE' type ${raw::class.java.simpleName}: expected an integer or numeric string in wei",
                    )
            }
        if (parsed.signum() < 0) {
            throw BlockchainException.ConfigurationFailed(
                chainId = chainId,
                configKey = OPTION_MAX_GAS_PRICE,
                reason = "'$OPTION_MAX_GAS_PRICE' must not be negative (got $parsed)",
            )
        }
        return parsed
    }

    private fun parseMinConfirmations(
        chainId: String,
        raw: Any?,
        defaultValue: Long,
    ): Long {
        if (raw == null) return defaultValue
        val parsed =
            when (raw) {
                is Byte, is Short, is Int, is Long -> (raw as Number).toLong()
                is String ->
                    raw.trim().toLongOrNull()
                        ?: throw BlockchainException.ConfigurationFailed(
                            chainId = chainId,
                            configKey = OPTION_MIN_CONFIRMATIONS,
                            reason = "Invalid '$OPTION_MIN_CONFIRMATIONS' value '$raw': expected a non-negative integer",
                        )
                else ->
                    throw BlockchainException.ConfigurationFailed(
                        chainId = chainId,
                        configKey = OPTION_MIN_CONFIRMATIONS,
                        reason = "Invalid '$OPTION_MIN_CONFIRMATIONS' type ${raw::class.java.simpleName}: expected an integer or numeric string",
                    )
            }
        if (parsed < 0L) {
            throw BlockchainException.ConfigurationFailed(
                chainId = chainId,
                configKey = OPTION_MIN_CONFIRMATIONS,
                reason = "'$OPTION_MIN_CONFIRMATIONS' must not be negative (got $parsed)",
            )
        }
        return parsed
    }

    /**
     * Asks the node how much gas the anchor transaction (a data-carrying self-send
     * of [data] from/to [from]) needs via `eth_estimateGas`. Returns null when the
     * node reports an error or the call fails, letting callers fall back to
     * intrinsic-gas math.
     */
    protected fun tryEstimateGas(
        data: ByteArray,
        from: String,
    ): BigInteger? =
        try {
            val tx =
                org.web3j.protocol.core.methods.request.Transaction.createFunctionCallTransaction(
                    from,
                    null,
                    null,
                    null,
                    from, // Anchors are data-carrying self-sends
                    BigInteger.ZERO,
                    org.web3j.utils.Numeric
                        .toHexString(data),
                )
            val response = web3j.ethEstimateGas(tx).send()
            if (response.hasError() || response.result == null) null else response.amountUsed
        } catch (_: Exception) {
            null
        }

    /**
     * Builds, signs ([signWithChainId]) and submits a raw transaction carrying [data]
     * as calldata (zero-value self-send) and waits for on-chain confirmation.
     *
     * `eth_sendRawTransaction` only means the node accepted the tx into its pool —
     * the receipt wait ensures dropped or reverted txs are never reported as
     * successful anchors.
     *
     * @return the confirmed transaction receipt
     */
    protected suspend fun submitTransaction(data: ByteArray): TransactionReceipt = submitTransaction(data, null)

    /**
     * As [submitTransaction], additionally enforcing [PaymentContext.maxFee] against the fee the signed
     * transaction can actually cost (`gasLimit * gasPrice`, in wei): a transaction that could exceed the
     * cap is never signed, and the failure is [TreasuryException.CallerCapExceeded].
     */
    protected suspend fun submitTransaction(
        data: ByteArray,
        paymentContext: PaymentContext?,
    ): TransactionReceipt =
        withContext(Dispatchers.IO) {
            val creds =
                credentials
                    ?: throw IllegalStateException("Credentials not configured. Provide 'privateKey' in options.")

            // One account, one nonce sequence: the read of the PENDING count, the signature and the send
            // must not interleave with another submission from this client, or both would use the same
            // nonce and one anchor would replace (or be rejected as a duplicate of) the other. The lock
            // is released before the receipt wait, so successive anchors still overlap their confirmations.
            val txHash = nonceMutex.withLock { sendWithFreshNonce(data, creds, paymentContext) }
            waitForReceipt(txHash, data.size.toLong())
        }

    /** Held from the nonce read to the end of `eth_sendRawTransaction`; see [submitTransaction]. */
    private val nonceMutex = Mutex()

    private sealed interface EvmFeeParams {
        val effectiveMaxGasPrice: BigInteger

        data class Eip1559(
            val maxFeePerGas: BigInteger,
            val maxPriorityFeePerGas: BigInteger,
        ) : EvmFeeParams {
            override val effectiveMaxGasPrice: BigInteger get() = maxFeePerGas
        }

        data class Legacy(
            val gasPrice: BigInteger,
        ) : EvmFeeParams {
            override val effectiveMaxGasPrice: BigInteger get() = gasPrice
        }
    }

    /**
     * Resolves EIP-1559 Type-2 fee parameters (`maxFeePerGas` = `2 * baseFee + tip`,
     * `maxPriorityFeePerGas` from `eth_maxPriorityFeePerGas` with a 1.5 gwei fallback) when the
     * `latest` block exposes `baseFeePerGas`, falling back cleanly to Type-0 `eth_gasPrice` on
     * legacy chains that lack `baseFeePerGas`. Respects [maxGasPrice] on both paths.
     */
    private fun resolveFeeParams(payloadSize: Long): EvmFeeParams {
        val latestBaseFee: BigInteger? =
            try {
                val blockResponse =
                    web3j
                        .ethGetBlockByNumber(DefaultBlockParameterName.LATEST, false)
                        .send()
                if (!blockResponse.hasError()) {
                    val block = blockResponse.block
                    if (block != null && !block.baseFeePerGasRaw.isNullOrBlank()) {
                        runCatching { block.baseFeePerGas }.getOrNull()
                    } else {
                        null
                    }
                } else {
                    null
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }

        if (latestBaseFee != null) {
            val priorityFee =
                try {
                    val tipResponse = web3j.ethMaxPriorityFeePerGas().send()
                    if (!tipResponse.hasError() && tipResponse.result != null) {
                        tipResponse.maxPriorityFeePerGas
                    } else {
                        DEFAULT_EIP1559_PRIORITY_FEE_WEI
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    DEFAULT_EIP1559_PRIORITY_FEE_WEI
                }
            val maxFeePerGas = latestBaseFee.multiply(BigInteger.TWO).add(priorityFee)
            maxGasPrice?.let { cap ->
                if (maxFeePerGas > cap) {
                    throw BlockchainException.TransactionFailed(
                        chainId = chainId,
                        txHash = null,
                        operation = "submitTransaction",
                        payloadSize = payloadSize,
                        reason = "EIP-1559 maxFeePerGas $maxFeePerGas wei exceeds the configured '$OPTION_MAX_GAS_PRICE' of $cap wei",
                    )
                }
            }
            return EvmFeeParams.Eip1559(
                maxFeePerGas = maxFeePerGas,
                maxPriorityFeePerGas = priorityFee,
            )
        }

        val gasPriceResponse = web3j.ethGasPrice().send()
        if (gasPriceResponse.hasError() || gasPriceResponse.result == null) {
            throw BlockchainException.TransactionFailed(
                chainId = chainId,
                txHash = null,
                operation = "submitTransaction",
                payloadSize = payloadSize,
                reason = "eth_gasPrice RPC error: ${gasPriceResponse.error?.message ?: "null result"}",
            )
        }
        val gasPrice = gasPriceResponse.gasPrice
        maxGasPrice?.let { cap ->
            if (gasPrice > cap) {
                throw BlockchainException.TransactionFailed(
                    chainId = chainId,
                    txHash = null,
                    operation = "submitTransaction",
                    payloadSize = payloadSize,
                    reason = "Node gas price $gasPrice wei exceeds the configured '$OPTION_MAX_GAS_PRICE' of $cap wei",
                )
            }
        }
        return EvmFeeParams.Legacy(gasPrice = gasPrice)
    }

    /**
     * Reads the PENDING nonce, signs and sends; on "nonce too low" (another sender, or a node that
     * lagged, used the nonce) re-reads once and tries again. Any other error, or a second "too low", fails.
     */
    private fun sendWithFreshNonce(
        data: ByteArray,
        creds: org.web3j.crypto.Credentials,
        paymentContext: PaymentContext?,
    ): String {
        verifyChainIdOnce()
        var attempt = 0
        while (true) {
            val feeParams = resolveFeeParams(data.size.toLong())
            // PENDING (not LATEST) so rapid successive anchors don't reuse a nonce.
            val nonceResponse =
                web3j
                    .ethGetTransactionCount(creds.address, DefaultBlockParameterName.PENDING)
                    .send()
            if (nonceResponse.hasError() || nonceResponse.result == null) {
                throw BlockchainException.TransactionFailed(
                    chainId = chainId,
                    txHash = null,
                    operation = "submitTransaction",
                    payloadSize = data.size.toLong(),
                    reason = "eth_getTransactionCount RPC error: ${nonceResponse.error?.message ?: "null result"}",
                )
            }
            val nonce = nonceResponse.transactionCount

            val gasLimit = deriveGasLimit(data, creds.address)
            requireWithinMaxFee(paymentContext, gasLimit.multiply(feeParams.effectiveMaxGasPrice))
            val hexData =
                org.web3j.utils.Numeric
                    .toHexString(data)
            val rawTransaction =
                when (feeParams) {
                    is EvmFeeParams.Eip1559 ->
                        org.web3j.crypto.RawTransaction.createTransaction(
                            chain.numericChainId,
                            nonce,
                            gasLimit,
                            creds.address, // Send to self
                            BigInteger.ZERO,
                            hexData,
                            feeParams.maxPriorityFeePerGas,
                            feeParams.maxFeePerGas,
                        )
                    is EvmFeeParams.Legacy ->
                        org.web3j.crypto.RawTransaction.createTransaction(
                            nonce,
                            feeParams.gasPrice,
                            gasLimit,
                            creds.address, // Send to self
                            BigInteger.ZERO,
                            hexData,
                        )
                }

            val signedTransaction = signWithChainId(rawTransaction, creds)
            val hexValue =
                org.web3j.utils.Numeric
                    .toHexString(signedTransaction)

            val ethSendTransaction = web3j.ethSendRawTransaction(hexValue).send()
            if (!ethSendTransaction.hasError()) return ethSendTransaction.transactionHash

            val error = ethSendTransaction.error
            if (attempt == 0 && NONCE_TOO_LOW.containsMatchIn(error?.message.orEmpty())) {
                attempt++
                continue
            }
            throw BlockchainException.TransactionFailed(
                chainId = chainId,
                txHash = null,
                operation = "submitTransaction",
                payloadSize = data.size.toLong(),
                gasUsed = gasLimit.toLong(),
                reason = "Transaction failed: ${error?.message ?: "Unknown error"}",
            )
        }
    }

    /**
     * Rejects a transaction whose maximum cost ([signedFee]: gas limit times gas price, in wei) exceeds the
     * caller's [PaymentContext.maxFee]. Checked on the values about to be signed, not on an earlier estimate.
     */
    private fun requireWithinMaxFee(
        paymentContext: PaymentContext?,
        signedFee: BigInteger,
    ) {
        val cap = paymentContext?.maxFee ?: return
        if (cap.asset != AssetRef.Native) {
            throw IllegalArgumentException("maxFee must be denominated in the native asset for ${chain.blockchainName}, got ${cap.asset}")
        }
        if (signedFee > cap.amount) {
            throw TreasuryException.CallerCapExceeded(
                correlationId = paymentContext.correlationId,
                chainId = chainId,
                estimated = TokenAmount(chainId, AssetRef.Native, signedFee),
                callerMax = cap,
            )
        }
    }

    /**
     * Signs [rawTransaction] with EIP-155 replay protection: the signature's
     * recovery value encodes [eip155ChainId] (`v = chainId * 2 + 35 + recId`),
     * so the signed bytes are valid ONLY on this chain and cannot be replayed
     * on another EVM network where the sender has funds.
     *
     * Never use the chain-agnostic legacy overload
     * `TransactionEncoder.signMessage(rawTransaction, credentials)` — its
     * signature (v = 27/28) is replayable on every EVM chain.
     */
    internal fun signWithChainId(
        rawTransaction: org.web3j.crypto.RawTransaction,
        creds: org.web3j.crypto.Credentials,
    ): ByteArray =
        org.web3j.crypto.TransactionEncoder
            .signMessage(rawTransaction, chain.numericChainId, creds)

    /**
     * Polls `eth_getTransactionReceipt` until the transaction is mined, bounded by
     * [confirmationTimeoutMs] (option [OPTION_CONFIRMATION_TIMEOUT_MS]). Throws
     * [BlockchainException.TransactionFailed] on revert or timeout.
     */
    protected suspend fun waitForReceipt(
        txHash: String,
        payloadSize: Long,
    ): TransactionReceipt =
        withContext(Dispatchers.IO) {
            val deadline = TimeSource.Monotonic.markNow() + confirmationTimeoutMs.milliseconds
            while (true) {
                val receipt =
                    web3j
                        .ethGetTransactionReceipt(txHash)
                        .send()
                        .transactionReceipt
                        .orElse(null)
                if (receipt != null) {
                    if (!receipt.isStatusOK) {
                        throw BlockchainException.TransactionFailed(
                            chainId = chainId,
                            txHash = txHash,
                            operation = "submitTransaction",
                            payloadSize = payloadSize,
                            gasUsed =
                                try {
                                    receipt.gasUsed?.toLong()
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    null
                                },
                            reason = "Transaction reverted on chain (status=${receipt.status})",
                        )
                    }
                    return@withContext receipt
                }
                if (deadline.hasPassedNow()) {
                    throw BlockchainException.TransactionFailed(
                        chainId = chainId,
                        txHash = txHash,
                        operation = "submitTransaction",
                        payloadSize = payloadSize,
                        reason =
                            "Transaction not confirmed within $confirmationTimeoutMs ms " +
                                "(configure via '$OPTION_CONFIRMATION_TIMEOUT_MS' option)",
                    )
                }
                delay(confirmationPollIntervalMs)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable: the polling loop only exits by returning or throwing")
        }

    /**
     * Computes the fee actually paid from the confirmed [receipt].
     * `effectiveGasPrice` is populated on EIP-1559 chains; falls back to the
     * transaction's gas price otherwise. Returns null when the fee cannot be
     * resolved.
     */
    protected fun computeActualFee(receipt: TransactionReceipt): TokenAmount? =
        try {
            val gasUsed = receipt.gasUsed ?: BigInteger.ZERO
            val effectivePrice =
                receipt.effectiveGasPrice
                    ?.let {
                        org.web3j.utils.Numeric
                            .decodeQuantity(it)
                    }
                    ?: web3j
                        .ethGetTransactionByHash(receipt.transactionHash)
                        .send()
                        .transaction
                        .orElse(null)
                        ?.gasPrice
                    ?: BigInteger.ZERO
            TokenAmount(chainId, AssetRef.Native, gasUsed.multiply(effectivePrice))
        } catch (_: Exception) {
            null
        }

    /**
     * Asserts the node handed back the transaction that was asked for.
     *
     * `verifyAnchor` treats whatever this read returns as what was anchored, and the answer comes
     * from one RPC endpoint. A node that is compromised, buggy, or simply pointed at a forked chain
     * can answer with a different transaction, and its payload would then be compared against the
     * caller's — so the identity is checked rather than assumed. Hex casing is not significant.
     */
    private fun requireSameTransaction(
        requested: String,
        returned: String?,
        source: String,
    ) {
        if (returned == null || !returned.equals(requested, ignoreCase = true)) {
            throw BlockchainException.TransactionFailed(
                chainId = chainId,
                txHash = requested,
                operation = "readTransaction",
                reason =
                    "RPC returned a $source for a different transaction ($returned); " +
                        "refusing to read an anchor from it",
            )
        }
    }

    /**
     * Asserts the transaction was sent by the configured anchoring account and to the expected
     * recipient.
     *
     * Anyone can put arbitrary calldata on chain, so without these checks a third party could
     * publish a transaction with the right payload and have it accepted as "the" anchor. The
     * sender must equal [OPTION_EXPECTED_SENDER], or the client's own account when it has credentials. The recipient must equal
     * [OPTION_EXPECTED_RECIPIENT] when configured; otherwise the transaction must be a self-send
     * (`to == from`), which is the only shape this client writes. Address case is not significant.
     */
    private fun requireExpectedParties(
        txHash: String,
        from: String?,
        to: String?,
    ) {
        fun reject(reason: String): Nothing =
            throw BlockchainException.TransactionFailed(
                chainId = chainId,
                txHash = txHash,
                operation = "readTransaction",
                reason = reason,
            )

        if (from.isNullOrBlank()) reject("Transaction has no sender; refusing to treat it as an anchor")
        val senderToCheck = expectedSender ?: credentials?.address
        if (senderToCheck != null) {
            if (!from.equals(senderToCheck, ignoreCase = true)) {
                reject("Transaction was sent by $from, not the expected anchoring account $senderToCheck")
            }
        } else if (!acceptAnySelfSend) {
            reject(
                "No expected sender is known: this client has no signing credentials and no " +
                    "'$OPTION_EXPECTED_SENDER' option, so it cannot tell the anchoring account's " +
                    "transactions from a third party's. Set '$OPTION_EXPECTED_SENDER' to the anchoring " +
                    "account, or set '$OPTION_ACCEPT_ANY_SELF_SEND'=true to accept any sender explicitly",
            )
        }
        val expectedTo = expectedRecipient ?: from
        if (to == null || !to.equals(expectedTo, ignoreCase = true)) {
            val what = if (expectedRecipient != null) "the expected recipient" else "a self-send from $from"
            reject("Transaction is sent to $to, not $what ($expectedTo)")
        }
    }

    private val expectedSender: String?
        get() = (options[OPTION_EXPECTED_SENDER] as? String)?.takeIf { it.isNotBlank() }

    private val acceptAnySelfSend: Boolean
        get() =
            when (val v = options[OPTION_ACCEPT_ANY_SELF_SEND]) {
                is Boolean -> v
                is String -> v.equals("true", ignoreCase = true)
                else -> false
            }

    private val expectedRecipient: String?
        get() = (options[OPTION_EXPECTED_RECIPIENT] as? String)?.takeIf { it.isNotBlank() }

    /**
     * Asserts the containing block has at least [minConfirmations] blocks on top of it.
     *
     * A transaction in the current head block is not settled — a re-org of depth one removes it,
     * and an anchor verified against it would later refer to nothing. The depth is configurable
     * via [OPTION_MIN_CONFIRMATIONS]; the default of
     * [DEFAULT_MIN_CONFIRMATIONS] only excludes the tip, which is the cheapest useful guard.
     * Deployments anchoring high-value data should raise it to their chain's usual settlement
     * depth, and may set 0 to restore the previous unchecked behaviour.
     */
    private fun requireBuried(
        txHash: String,
        receipt: TransactionReceipt,
    ) {
        val required = minConfirmations
        if (required <= 0) return

        val blockNumber =
            receipt.blockNumber
                ?: throw BlockchainException.TransactionFailed(
                    chainId = chainId,
                    txHash = txHash,
                    operation = "readTransaction",
                    reason = "Transaction is not in a block yet; cannot confirm it is settled",
                )
        val head = web3j.ethBlockNumber().send().blockNumber
        val confirmations = head.subtract(blockNumber).toLong()
        if (confirmations < required) {
            throw BlockchainException.TransactionFailed(
                chainId = chainId,
                txHash = txHash,
                operation = "readTransaction",
                reason =
                    "Transaction has $confirmations confirmation(s) at block $blockNumber " +
                        "(head $head); $required required. Configure via " +
                        "'$OPTION_MIN_CONFIRMATIONS'",
            )
        }
    }

    /**
     * Resolves the timestamp of the block containing [receipt] (one extra RPC call);
     * returns null if it cannot be resolved, rather than fabricating one.
     */
    protected fun readBlockTimestamp(receipt: TransactionReceipt): Long? =
        try {
            receipt.blockNumber?.let { blockNumber ->
                web3j
                    .ethGetBlockByNumber(DefaultBlockParameter.valueOf(blockNumber), false)
                    .send()
                    .block
                    ?.timestamp
                    ?.toLong()
            }
        } catch (_: Exception) {
            null
        }

    override fun close() {
        try {
            web3j.shutdown()
        } catch (_: Exception) {
            // Ignore errors during shutdown
        }
    }

    public companion object {
        private val NONCE_TOO_LOW = Regex("nonce.{0,16}too low", RegexOption.IGNORE_CASE)
        private val DEFAULT_EIP1559_PRIORITY_FEE_WEI: BigInteger = BigInteger.valueOf(1_500_000_000L)

        /**
         * Blocks that must sit on top of an anchor's block before [readTransactionFromBlockchain]
         * will read it. 0 disables the check.
         */
        public const val OPTION_MIN_CONFIRMATIONS: String = "minConfirmations"

        /**
         * Ceiling, in wei, for the gas price quoted by `eth_gasPrice`. A higher quote fails the
         * submission before anything is signed. Unset means no ceiling.
         */
        public const val OPTION_MAX_GAS_PRICE: String = "maxGasPrice"

        /**
         * Address (0x-hex) that must be the sender of every anchor read by this client. Set it to
         * the anchoring account when verifying anchors; unset falls back to the configured signing account
         * (see [OPTION_ACCEPT_ANY_SELF_SEND] for verify-only clients).
         */
        public const val OPTION_EXPECTED_SENDER: String = "expectedSender"

        /**
         * Explicit opt-in (`true`) for a verify-only client (no `privateKey`, no
         * [OPTION_EXPECTED_SENDER]) to accept an anchor sent by any account. Insecure: anyone can
         * self-send a transaction carrying a chosen payload. Ignored when a sender is known.
         */
        public const val OPTION_ACCEPT_ANY_SELF_SEND: String = "acceptAnySelfSend"

        /**
         * Address (0x-hex) that must be the recipient of every anchor read by this client. Unset
         * requires a self-send, which is what this client writes.
         */
        public const val OPTION_EXPECTED_RECIPIENT: String = "expectedRecipient"

        /** Excludes only the head block, where a depth-one re-org still removes the transaction. */
        public const val DEFAULT_MIN_CONFIRMATIONS: Long = 1L
    }
}
