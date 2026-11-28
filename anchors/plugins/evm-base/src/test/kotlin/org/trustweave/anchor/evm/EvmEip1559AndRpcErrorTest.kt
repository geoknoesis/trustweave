package org.trustweave.anchor.evm

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.trustweave.anchor.AbstractBlockchainAnchorClient
import org.trustweave.anchor.exceptions.BlockchainException
import org.trustweave.anchor.exceptions.TreasuryException
import org.trustweave.anchor.payment.AssetRef
import org.trustweave.anchor.payment.FeeStrategy
import org.trustweave.anchor.payment.PaymentContext
import org.trustweave.anchor.payment.TokenAmount
import org.web3j.crypto.Credentials
import org.web3j.crypto.SignedRawTransaction
import org.web3j.crypto.TransactionDecoder
import org.web3j.crypto.transaction.type.Transaction1559
import org.web3j.crypto.transaction.type.TransactionType
import java.math.BigInteger
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class EvmEip1559AndRpcErrorTest {
    private val txHash = "0x" + "cd".repeat(32)
    private val key = "ac0974bec39a17e36ba4a6b4d238ff944bacb478cbed5efcae784d7bf4f2ff80"
    private val account = Credentials.create(key).address
    private val chain = EvmChainConfig(1337L, "http://localhost:18545", "TestEvm", "test-evm-local")

    private class Client(
        chain: EvmChainConfig,
        options: Map<String, Any?>,
    ) : AbstractEvmAnchorClient("eip155:${chain.numericChainId}", options, chain) {
        suspend fun submit(
            data: ByteArray,
            ctx: PaymentContext? = null,
        ) = submitTransaction(data, ctx)
    }

    private class ScriptedEvmRpc(
        var baseFeePerGasHex: String? = "0x3b9aca00", // 1 gwei
        var maxPriorityFeePerGasHex: String? = "0x77359400", // 2 gwei
        var failGasPrice: Boolean = false,
        var failNonce: Boolean = false,
    ) : AutoCloseable {
        val rawTransactions = CopyOnWriteArrayList<String>()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val url: String

        init {
            server.createContext("/") { exchange ->
                val req = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8)
                val id = Regex("\"id\"\\s*:\\s*(\\d+)").find(req)?.groupValues?.get(1) ?: "1"
                val method = Regex("\"method\"\\s*:\\s*\"([^\"]+)\"").find(req)?.groupValues?.get(1) ?: ""
                val response =
                    when (method) {
                        "eth_chainId" -> """{"jsonrpc":"2.0","id":$id,"result":"0x539"}"""
                        "eth_getBlockByNumber" -> {
                            val baseFeeField = baseFeePerGasHex?.let { ""","baseFeePerGas":"$it"""" } ?: ""
                            val zero32 = "0x" + "00".repeat(32)
                            """{"jsonrpc":"2.0","id":$id,"result":{"number":"0x10","hash":"$zero32","parentHash":"$zero32","nonce":"0x0","sha3Uncles":"$zero32","logsBloom":"0x0","transactionsRoot":"$zero32","stateRoot":"$zero32","receiptsRoot":"$zero32","miner":"0x2222222222222222222222222222222222222222","difficulty":"0x0","totalDifficulty":"0x0","extraData":"0x","size":"0x1","gasLimit":"0x1c9c380","gasUsed":"0x5208","timestamp":"0x64000000","transactions":[],"uncles":[]$baseFeeField}}"""
                        }
                        "eth_maxPriorityFeePerGas" ->
                            if (maxPriorityFeePerGasHex != null) {
                                """{"jsonrpc":"2.0","id":$id,"result":"$maxPriorityFeePerGasHex"}"""
                            } else {
                                """{"jsonrpc":"2.0","id":$id,"error":{"code":-32601,"message":"method not found"}}"""
                            }
                        "eth_gasPrice" ->
                            if (failGasPrice) {
                                """{"jsonrpc":"2.0","id":$id,"error":{"code":-32000,"message":"gas oracle offline"}}"""
                            } else {
                                """{"jsonrpc":"2.0","id":$id,"result":"0x3b9aca00"}"""
                            }
                        "eth_getTransactionCount" ->
                            if (failNonce) {
                                """{"jsonrpc":"2.0","id":$id,"error":{"code":-32000,"message":"nonce backend unavailable"}}"""
                            } else {
                                """{"jsonrpc":"2.0","id":$id,"result":"0x5"}"""
                            }
                        "eth_estimateGas" -> """{"jsonrpc":"2.0","id":$id,"result":"0x5208"}"""
                        "eth_sendRawTransaction" -> {
                            Regex("\"params\"\\s*:\\s*\\[\\s*\"(0x[0-9a-fA-F]+)\"").find(req)?.groupValues?.get(1)?.let {
                                rawTransactions.add(it)
                            }
                            """{"jsonrpc":"2.0","id":$id,"result":"0x${"cd".repeat(32)}"}"""
                        }
                        "eth_getTransactionReceipt" ->
                            """{"jsonrpc":"2.0","id":$id,"result":{"transactionHash":"0x${"cd".repeat(32)}","transactionIndex":"0x0","blockHash":"0x${"11".repeat(32)}","blockNumber":"0x11","cumulativeGasUsed":"0x5208","gasUsed":"0x5208","status":"0x1","from":"0x2222222222222222222222222222222222222222","to":"0x2222222222222222222222222222222222222222","logs":[],"logsBloom":"0x0"}}"""
                        else -> """{"jsonrpc":"2.0","id":$id,"result":null}"""
                    }
                val bytes = response.toByteArray(StandardCharsets.UTF_8)
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()
            url = "http://127.0.0.1:${server.address.port}"
        }

        override fun close() = server.stop(0)
    }

    private fun opts(
        rpcUrl: String,
        extra: Map<String, Any?> = emptyMap(),
    ): Map<String, Any?> =
        mapOf(
            "rpcUrl" to rpcUrl,
            "privateKey" to key,
            AbstractBlockchainAnchorClient.OPTION_CONFIRMATION_TIMEOUT_MS to 5_000L,
            AbstractBlockchainAnchorClient.OPTION_CONFIRMATION_POLL_INTERVAL_MS to 10L,
        ) + extra

    @Test
    fun `submits EIP-1559 Type-2 transaction when latest block exposes baseFeePerGas`() =
        runBlocking<Unit> {
            val baseFee = BigInteger.valueOf(1_000_000_000L) // 1 gwei
            val tip = BigInteger.valueOf(2_000_000_000L) // 2 gwei
            val expectedMaxFee = baseFee.multiply(BigInteger.TWO).add(tip) // 4 gwei

            ScriptedEvmRpc(baseFeePerGasHex = "0x3b9aca00", maxPriorityFeePerGasHex = "0x77359400").use { rpc ->
                Client(chain, opts(rpc.url)).use { client ->
                    client.submit("""{"anchor":"eip1559"}""".toByteArray())
                    val rawHex = rpc.rawTransactions.single()
                    assertTrue(rawHex.startsWith("0x02"), "EIP-1559 Type-2 tx must start with 0x02, got ${rawHex.take(10)}")
                    val decoded = TransactionDecoder.decode(rawHex)
                    assertEquals(TransactionType.EIP1559, decoded.type)
                    assertIs<SignedRawTransaction>(decoded)
                    assertEquals(account.lowercase(), decoded.from.lowercase())
                    val tx1559 = assertIs<Transaction1559>(decoded.transaction)
                    assertEquals(1337L, tx1559.chainId)
                    assertEquals(BigInteger.valueOf(5), tx1559.nonce)
                    assertEquals(tip, tx1559.maxPriorityFeePerGas)
                    assertEquals(expectedMaxFee, tx1559.maxFeePerGas)
                }
            }
        }

    @Test
    fun `EIP-1559 respects maxGasPrice and PaymentContext maxFee caps before signing`() =
        runBlocking<Unit> {
            // baseFee = 1 gwei, tip = 2 gwei => maxFeePerGas = 4 gwei
            ScriptedEvmRpc(baseFeePerGasHex = "0x3b9aca00", maxPriorityFeePerGasHex = "0x77359400").use { rpc ->
                Client(chain, opts(rpc.url, mapOf(AbstractEvmAnchorClient.OPTION_MAX_GAS_PRICE to 3_999_999_999L))).use { client ->
                    val ex = assertFailsWith<BlockchainException.TransactionFailed> { client.submit("{}".toByteArray()) }
                    assertTrue(ex.message.contains("maxGasPrice"))
                    assertTrue(rpc.rawTransactions.isEmpty())
                }
                val tinyCtx =
                    PaymentContext(
                        domainId = "d",
                        payerDid = "did:key:p",
                        chainId = "eip155:1337",
                        feeStrategy = FeeStrategy.SelfPay,
                        maxFee = TokenAmount("eip155:1337", AssetRef.Native, BigInteger.ONE),
                    )
                Client(chain, opts(rpc.url)).use { client ->
                    assertFailsWith<TreasuryException.CallerCapExceeded> { client.submit("{}".toByteArray(), tinyCtx) }
                    assertTrue(rpc.rawTransactions.isEmpty())
                }
            }
        }

    @Test
    fun `falls back to Type-0 on legacy chains and surfaces eth_gasPrice and eth_getTransactionCount RPC errors`() =
        runBlocking<Unit> {
            // Legacy fallback (no baseFeePerGas)
            ScriptedEvmRpc(baseFeePerGasHex = null).use { rpc ->
                Client(chain, opts(rpc.url)).use { client ->
                    client.submit("{}".toByteArray())
                    val decoded = TransactionDecoder.decode(rpc.rawTransactions.single())
                    assertEquals(TransactionType.LEGACY, decoded.type)
                }
            }

            // eth_gasPrice RPC error
            ScriptedEvmRpc(baseFeePerGasHex = null, failGasPrice = true).use { rpc ->
                Client(chain, opts(rpc.url)).use { client ->
                    val ex = assertFailsWith<BlockchainException.TransactionFailed> { client.submit("{}".toByteArray()) }
                    assertTrue(ex.message.contains("gas oracle offline"))
                }
            }

            // eth_getTransactionCount RPC error
            ScriptedEvmRpc(failNonce = true).use { rpc ->
                Client(chain, opts(rpc.url)).use { client ->
                    val ex = assertFailsWith<BlockchainException.TransactionFailed> { client.submit("{}".toByteArray()) }
                    assertTrue(ex.message.contains("nonce backend unavailable"))
                }
            }
        }
}
