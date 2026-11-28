package org.trustweave.hashicorpkms

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Test
import org.trustweave.core.identifiers.KeyId
import org.trustweave.kms.Algorithm
import org.trustweave.kms.results.SignResult
import java.net.InetSocketAddress
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class VaultHttpClientTest {
    @Test
    fun `pooled OkHttp client sends namespace and token headers and parses errors cleanly`() {
        val namespaces = CopyOnWriteArrayList<String?>()
        val tokens = CopyOnWriteArrayList<String?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.readAllBytes()
            namespaces.add(exchange.requestHeaders.getFirst("X-Vault-Namespace"))
            tokens.add(exchange.requestHeaders.getFirst("X-Vault-Token"))
            val (status, body) =
                when (exchange.requestURI.path) {
                    "/v1/transit/keys/ns-key" -> 200 to """{"data":{"type":"ed25519","latest_version":1,"keys":{"1":{"public_key":"pem-value"}}}}"""
                    "/v1/transit/keys/missing" -> 404 to """{"errors":["key not found"]}"""
                    else -> 500 to """{"errors":["internal error"]}"""
                }
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val config =
                VaultKmsConfig(
                    address = "http://127.0.0.1:${server.address.port}",
                    token = "tok-ns",
                    namespace = "tenant/prod",
                )
            val client = VaultKmsClientFactory.createClient(config, connectTimeoutSeconds = 3, readTimeoutSeconds = 10, writeTimeoutSeconds = 10)
            val resp = client.logical().read("transit/keys/ns-key")
            assertEquals("ed25519", resp.getString("type"))
            assertEquals("pem-value", VaultPublicKeyResponse.extract(resp))

            val ex = assertFailsWith<VaultHttpException> { client.logical().read("transit/keys/missing") }
            assertEquals(404, ex.httpStatusCode)
            assertTrue(ex.message!!.contains("key not found"))

            assertEquals(listOf("tenant/prod", "tenant/prod"), namespaces.toList())
            assertEquals(listOf("tok-ns", "tok-ns"), tokens.toList())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `AppRole client proactively refreshes token past 80 percent of lease duration`() =
        runBlocking<Unit> {
            val logins = AtomicInteger(0)
            val seenTokens = CopyOnWriteArrayList<String?>()
            val sig = Base64.getEncoder().encodeToString(ByteArray(64))
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/") { exchange ->
                exchange.requestBody.readAllBytes()
                val path = exchange.requestURI.path
                val tok = exchange.requestHeaders.getFirst("X-Vault-Token")
                val (status, body) =
                    when (path) {
                        "/v1/auth/custom-approle/login" -> {
                            val n = logins.incrementAndGet()
                            // 1s lease -> proactive refresh at 800ms
                            200 to """{"auth":{"client_token":"tok-$n","lease_duration":1,"renewable":true}}"""
                        }
                        "/v1/transit/keys/k1" -> {
                            seenTokens.add(tok)
                            200 to """{"data":{"type":"ed25519"}}"""
                        }
                        "/v1/transit/sign/k1" -> {
                            seenTokens.add(tok)
                            200 to """{"data":{"signature":"vault:v1:$sig"}}"""
                        }
                        else -> 404 to """{"errors":[]}"""
                    }
                val bytes = body.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()
            try {
                val config =
                    VaultKmsConfig(
                        address = "http://127.0.0.1:${server.address.port}",
                        appRolePath = "custom-approle",
                        roleId = "r1",
                        secretId = "s1",
                    )
                VaultKeyManagementService(config).use { kms ->
                    assertIs<SignResult.Success>(kms.sign(KeyId("k1"), "first".toByteArray(), Algorithm.Ed25519))
                    assertEquals(1, logins.get())
                    Thread.sleep(900)
                    assertIs<SignResult.Success>(kms.sign(KeyId("k1"), "second".toByteArray(), Algorithm.Ed25519))
                    assertEquals(2, logins.get(), "Expected proactive AppRole refresh after 80% of lease elapsed")
                    assertTrue("tok-1" in seenTokens && "tok-2" in seenTokens, "seenTokens=$seenTokens")
                }
            } finally {
                server.stop(0)
            }
        }

    @Test
    fun `AppRole refresh preserves custom OkHttpClient across proactive and 401 refreshes`() =
        runBlocking<Unit> {
            val logins = AtomicInteger(0)
            val signCalls = AtomicInteger(0)
            val customClientMarkers = CopyOnWriteArrayList<String?>()
            val sig = Base64.getEncoder().encodeToString(ByteArray(64))

            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/") { exchange ->
                exchange.requestBody.readAllBytes()
                customClientMarkers.add(exchange.requestHeaders.getFirst("X-Custom-Transport"))
                val path = exchange.requestURI.path
                val (status, body) =
                    when (path) {
                        "/v1/auth/custom-tls-approle/login" -> {
                            val n = logins.incrementAndGet()
                            // 1s lease -> proactive refresh after 800ms
                            200 to """{"auth":{"client_token":"custom-tok-$n","lease_duration":1,"renewable":true}}"""
                        }
                        "/v1/transit/keys/k1" ->
                            200 to """{"data":{"type":"ed25519"}}"""
                        "/v1/transit/sign/k1" -> {
                            val call = signCalls.incrementAndGet()
                            // Force reactive 401 refresh on 2nd sign attempt
                            if (call == 2) {
                                401 to """{"errors":["permission denied"]}"""
                            } else {
                                200 to """{"data":{"signature":"vault:v1:$sig"}}"""
                            }
                        }
                        else -> 404 to """{"errors":[]}"""
                    }
                val bytes = body.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()
            try {
                val config =
                    VaultKmsConfig(
                        address = "http://127.0.0.1:${server.address.port}",
                        appRolePath = "custom-tls-approle",
                        roleId = "r-custom",
                        secretId = "s-custom",
                    )
                val customOkHttp =
                    OkHttpClient
                        .Builder()
                        .connectTimeout(7, TimeUnit.SECONDS)
                        .readTimeout(21, TimeUnit.SECONDS)
                        .writeTimeout(21, TimeUnit.SECONDS)
                        .addInterceptor { chain ->
                            val req =
                                chain
                                    .request()
                                    .newBuilder()
                                    .header("X-Custom-Transport", "preserved-ok-http")
                                    .build()
                            chain.proceed(req)
                        }.build()

                val initialClient = VaultKmsClientFactory.createClientWithLease(config, customOkHttp).client
                VaultKeyManagementService(config, initialClient).use { kms ->
                    // 1. Initial sign
                    assertIs<SignResult.Success>(kms.sign(KeyId("k1"), "first".toByteArray(), Algorithm.Ed25519))
                    assertEquals(1, logins.get())

                    // 2. Reactive 401 refresh + retry must keep custom OkHttpClient
                    assertIs<SignResult.Success>(kms.sign(KeyId("k1"), "second".toByteArray(), Algorithm.Ed25519))
                    assertEquals(2, logins.get())

                    // 3. Proactive lease-expiry refresh must also keep custom OkHttpClient
                    Thread.sleep(900)
                    assertIs<SignResult.Success>(kms.sign(KeyId("k1"), "third".toByteArray(), Algorithm.Ed25519))
                    assertEquals(3, logins.get())
                }

                assertTrue(customClientMarkers.isNotEmpty())
                assertTrue(
                    customClientMarkers.all { it == "preserved-ok-http" },
                    "Every Vault request (including AppRole refreshes) must use the custom OkHttpClient; markers=$customClientMarkers",
                )
            } finally {
                server.stop(0)
            }
        }
}
