package org.trustweave.hashicorpkms

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.trustweave.core.net.readBodyBounded
import java.io.IOException

/**
 * Exception raised when a HashiCorp Vault HTTP API call fails.
 *
 * @property httpStatusCode HTTP status code returned by Vault, or `0` for transport/parse errors.
 */
class VaultHttpException(
    message: String,
    val httpStatusCode: Int = 0,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * Structured response from a Vault HTTP API logical operation (`GET` / `POST` / `DELETE`).
 */
class VaultLogicalResponse(
    val statusCode: Int,
    val data: Map<String, Any?>,
    val dataNode: JsonNode?,
    val rawBody: String = "",
) {
    /** Reads a string field directly from the structured `data` JSON object. */
    fun getString(key: String): String? = dataNode?.get(key)?.takeIf { it.isTextual }?.asText()
}

/**
 * Response from a Vault authentication endpoint (e.g. AppRole login).
 */
class VaultAuthResponse(
    val clientToken: String,
    val leaseDurationSeconds: Long,
    val renewable: Boolean,
)

/**
 * Logical operations facade on [VaultHttpClient] (`read`, `write`, `delete`), preserving the
 * `client.logical().write/read/delete(...)` ergonomics for callers and integration tests.
 */
class VaultLogicalOperations(
    private val client: VaultHttpClient,
) {
    fun read(path: String): VaultLogicalResponse = client.read(path)

    fun write(
        path: String,
        params: Map<String, Any?> = emptyMap(),
    ): VaultLogicalResponse = client.write(path, params)

    fun delete(path: String): VaultLogicalResponse = client.delete(path)
}

/**
 * Pooled OkHttp + Jackson HTTP client for HashiCorp Vault v1 APIs (Transit and AppRole).
 *
 * Uses unversioned `/v1/<path>` routing directly without KV-v2 rewriting, supports Vault
 * Enterprise namespaces (`X-Vault-Namespace`), token authentication (`X-Vault-Token`),
 * AppRole authentication, configurable timeouts, and TLS via OkHttp.
 */
class VaultHttpClient(
    val address: String,
    val token: String?,
    val namespace: String? = null,
    internal val httpClient: OkHttpClient,
    private val ownsHttpClient: Boolean = false,
) : AutoCloseable {
    private val baseUrl: String = address.trimEnd('/')
    private val logicalOps: VaultLogicalOperations = VaultLogicalOperations(this)

    /** Returns the logical operations facade (`read`, `write`, `delete`). */
    fun logical(): VaultLogicalOperations = logicalOps

    /** Sends `GET /v1/<path>` to Vault. */
    fun read(path: String): VaultLogicalResponse = execute("GET", path, null)

    /** Sends `POST /v1/<path>` with a JSON body to Vault. */
    fun write(
        path: String,
        params: Map<String, Any?> = emptyMap(),
    ): VaultLogicalResponse = execute("POST", path, params)

    /** Sends `DELETE /v1/<path>` to Vault. */
    fun delete(path: String): VaultLogicalResponse = execute("DELETE", path, null)

    /**
     * Authenticates with Vault AppRole at `POST /v1/auth/<appRolePath>/login` and returns the
     * issued client token and lease duration.
     */
    fun loginByAppRole(
        appRolePath: String,
        roleId: String,
        secretId: String,
    ): VaultAuthResponse {
        val cleanMount = appRolePath.trim('/')
        val url = "$baseUrl/v1/auth/$cleanMount/login"
        val jsonBody =
            objectMapper.writeValueAsString(
                mapOf(
                    "role_id" to roleId,
                    "secret_id" to secretId,
                ),
            )
        val request =
            newRequestBuilder(url, includeToken = false)
                .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
                .build()

        val (statusCode, body) = executeRaw(request)
        if (statusCode !in 200..299) {
            throw VaultHttpException(
                message = buildVaultErrorMessage(statusCode, body),
                httpStatusCode = statusCode,
            )
        }
        val root = parseJsonTree(body, statusCode)
        val auth =
            root?.get("auth")?.takeIf { it.isObject }
                ?: throw VaultHttpException(
                    message = "Vault AppRole login response missing 'auth' object",
                    httpStatusCode = statusCode,
                )
        val clientToken =
            auth.get("client_token")?.takeIf { it.isTextual }?.asText()?.takeIf { it.isNotBlank() }
                ?: throw VaultHttpException(
                    message = "Vault AppRole login response missing 'auth.client_token'",
                    httpStatusCode = statusCode,
                )
        val leaseDuration = auth.get("lease_duration")?.takeIf { it.isNumber }?.asLong() ?: 0L
        val renewable = auth.get("renewable")?.takeIf { it.isBoolean }?.asBoolean() ?: false
        return VaultAuthResponse(
            clientToken = clientToken,
            leaseDurationSeconds = leaseDuration,
            renewable = renewable,
        )
    }

    private fun execute(
        method: String,
        path: String,
        params: Map<String, Any?>?,
    ): VaultLogicalResponse {
        val normalizedPath = path.trimStart('/')
        val url = "$baseUrl/v1/$normalizedPath"
        val builder = newRequestBuilder(url, includeToken = true)
        when (method) {
            "GET" -> builder.get()
            "DELETE" -> builder.delete()
            "POST" -> {
                val payload = objectMapper.writeValueAsString(params ?: emptyMap<String, Any?>())
                builder.post(payload.toRequestBody(JSON_MEDIA_TYPE))
            }
            else -> throw IllegalArgumentException("Unsupported HTTP method: $method")
        }

        val (statusCode, body) = executeRaw(builder.build())
        if (statusCode !in 200..299) {
            throw VaultHttpException(
                message = buildVaultErrorMessage(statusCode, body),
                httpStatusCode = statusCode,
            )
        }
        if (statusCode == 204 || body.isBlank()) {
            return VaultLogicalResponse(
                statusCode = statusCode,
                data = emptyMap(),
                dataNode = null,
                rawBody = body,
            )
        }
        val root = parseJsonTree(body, statusCode)
        val dataNode = root?.get("data")?.takeIf { it.isObject }
        val dataMap: Map<String, Any?> =
            if (dataNode != null) {
                @Suppress("UNCHECKED_CAST")
                objectMapper.convertValue(dataNode, Map::class.java) as Map<String, Any?>
            } else {
                emptyMap()
            }
        return VaultLogicalResponse(
            statusCode = statusCode,
            data = dataMap,
            dataNode = dataNode,
            rawBody = body,
        )
    }

    private fun newRequestBuilder(
        url: String,
        includeToken: Boolean,
    ): Request.Builder =
        Request
            .Builder()
            .url(url)
            .apply {
                if (includeToken && !token.isNullOrBlank()) {
                    header("X-Vault-Token", token)
                }
                if (!namespace.isNullOrBlank()) {
                    header("X-Vault-Namespace", namespace)
                }
            }

    private fun executeRaw(request: Request): Pair<Int, String> =
        try {
            httpClient.newCall(request).execute().use { response ->
                val body = response.readBodyBounded(MAX_RESPONSE_BYTES).orEmpty()
                response.code to body
            }
        } catch (e: IOException) {
            throw VaultHttpException(
                message = "Vault HTTP request failed: ${e.message ?: e::class.simpleName}",
                httpStatusCode = 0,
                cause = e,
            )
        }

    private fun parseJsonTree(
        body: String,
        statusCode: Int,
    ): JsonNode? =
        try {
            objectMapper.readTree(body)
        } catch (e: Exception) {
            throw VaultHttpException(
                message = "Failed to parse Vault JSON response (HTTP $statusCode): ${e.message}",
                httpStatusCode = statusCode,
                cause = e,
            )
        }

    private fun buildVaultErrorMessage(
        statusCode: Int,
        body: String,
    ): String {
        val errors =
            runCatching {
                val node = objectMapper.readTree(body)
                val arr = node?.get("errors")
                if (arr != null && arr.isArray && arr.size() > 0) {
                    arr.mapNotNull { it.takeIf { n -> n.isTextual }?.asText() }.joinToString("; ")
                } else {
                    null
                }
            }.getOrNull()
        return if (!errors.isNullOrBlank()) {
            "Vault returned HTTP $statusCode: $errors"
        } else {
            "Vault returned HTTP $statusCode"
        }
    }

    override fun close() {
        if (ownsHttpClient) {
            httpClient.dispatcher.executorService.shutdown()
            httpClient.connectionPool.evictAll()
            httpClient.cache?.close()
        }
    }

    internal companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val MAX_RESPONSE_BYTES: Long = 4L * 1024L * 1024L

        internal val objectMapper: ObjectMapper = ObjectMapper().registerKotlinModule()
    }
}
