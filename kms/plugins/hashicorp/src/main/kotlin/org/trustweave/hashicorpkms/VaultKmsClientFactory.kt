package org.trustweave.hashicorpkms

import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

internal data class AuthenticatedVaultClient(
    val client: VaultHttpClient,
    val leaseRefreshAtMs: Long?,
)

/**
 * Factory for creating pooled OkHttp + Jackson HashiCorp Vault clients.
 *
 * Handles authentication (token or AppRole), namespaces, TLS, and configurable timeouts.
 */
object VaultKmsClientFactory {
    private const val DEFAULT_CONNECT_TIMEOUT_SECONDS = 5L
    private const val DEFAULT_READ_TIMEOUT_SECONDS = 15L
    private const val DEFAULT_WRITE_TIMEOUT_SECONDS = 15L

    private val sharedHttpClient: OkHttpClient by lazy {
        OkHttpClient
            .Builder()
            .connectTimeout(DEFAULT_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(DEFAULT_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(DEFAULT_WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val initialLeaseRefreshByClient =
        Collections.synchronizedMap(WeakHashMap<VaultHttpClient, Long>())

    /**
     * Creates a pooled Vault HTTP client from configuration.
     *
     * @param config Vault configuration
     * @return Configured [VaultHttpClient]
     */
    fun createClient(config: VaultKmsConfig): VaultHttpClient = createClientWithLease(config).client

    /**
     * Creates a Vault HTTP client sharing the factory connection pool with custom timeouts and/or TLS configuration.
     */
    fun createClient(
        config: VaultKmsConfig,
        connectTimeoutSeconds: Long = DEFAULT_CONNECT_TIMEOUT_SECONDS,
        readTimeoutSeconds: Long = DEFAULT_READ_TIMEOUT_SECONDS,
        writeTimeoutSeconds: Long = DEFAULT_WRITE_TIMEOUT_SECONDS,
        sslSocketFactory: SSLSocketFactory? = null,
        trustManager: X509TrustManager? = null,
    ): VaultHttpClient {
        require(connectTimeoutSeconds > 0 && readTimeoutSeconds > 0 && writeTimeoutSeconds > 0) {
            "Vault timeouts must be positive"
        }
        require((sslSocketFactory == null) == (trustManager == null)) {
            "sslSocketFactory and trustManager must either both be provided or both be null"
        }
        val customizedHttp =
            sharedHttpClient
                .newBuilder()
                .connectTimeout(connectTimeoutSeconds, TimeUnit.SECONDS)
                .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
                .writeTimeout(writeTimeoutSeconds, TimeUnit.SECONDS)
                .apply {
                    if (sslSocketFactory != null && trustManager != null) {
                        sslSocketFactory(sslSocketFactory, trustManager)
                    }
                }.build()
        return createClientWithLease(config, customizedHttp).client
    }

    internal fun consumeInitialLeaseRefresh(client: VaultHttpClient): Long? = initialLeaseRefreshByClient.remove(client)

    internal fun createClientWithLease(
        config: VaultKmsConfig,
        httpClient: OkHttpClient = sharedHttpClient,
    ): AuthenticatedVaultClient {
        var leaseRefreshAtMs: Long? = null
        val resolvedToken: String =
            if (config.token != null) {
                config.token
            } else if (config.roleId != null && config.secretId != null) {
                val appRolePath = config.appRolePath ?: "approle"
                val authClient =
                    VaultHttpClient(
                        address = config.address,
                        token = null,
                        namespace = config.namespace,
                        httpClient = httpClient,
                    )
                val authResponse = authClient.loginByAppRole(appRolePath, config.roleId, config.secretId)
                if (authResponse.leaseDurationSeconds > 0L) {
                    // Proactively refresh at 80% of the lease duration before expiry
                    leaseRefreshAtMs = System.currentTimeMillis() + (authResponse.leaseDurationSeconds * 800L)
                }
                authResponse.clientToken
            } else {
                throw IllegalArgumentException(
                    "Vault authentication requires either 'token' or 'roleId' + 'secretId' (AppRole)",
                )
            }

        val client =
            VaultHttpClient(
                address = config.address,
                token = resolvedToken,
                namespace = config.namespace,
                httpClient = httpClient,
            )
        if (leaseRefreshAtMs != null) {
            initialLeaseRefreshByClient[client] = leaseRefreshAtMs
        }
        return AuthenticatedVaultClient(
            client = client,
            leaseRefreshAtMs = leaseRefreshAtMs,
        )
    }
}
