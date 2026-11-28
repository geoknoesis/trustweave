package org.trustweave.did.registrar.server

import io.ktor.server.application.Application
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.routing.routing
import org.trustweave.did.resolver.DidResolver
import org.trustweave.observability.HostKind
import org.trustweave.observability.HostObservability
import org.trustweave.observability.RequestBodyLimit

/**
 * Embedded Ktor HTTP(S) server implementing the W3C DID Resolution 1.0 §12.1 HTTP binding:
 * - `GET /1.0/identifiers/{did}`
 * - `POST /1.0/identifiers/{did}`
 * - `GET /1.0/methods`
 */
class DidResolverServer(
    private val resolver: DidResolver,
    private val port: Int = 8081,
    private val host: String = "127.0.0.1",
    private val supportedMethods: (() -> List<String>)? = null,
) {
    private var server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>? = null
    private var observability: HostObservability? = null
    private var maxRequestBytes: Long = RequestBodyLimit.DEFAULT_MAX_BYTES

    fun withObservability(configuration: HostObservability): DidResolverServer {
        check(server == null) { "Configure observability before starting the server" }
        observability = configuration
        return this
    }

    fun withMaxRequestBytes(bytes: Long): DidResolverServer {
        check(server == null) { "Configure the request limit before starting the server" }
        require(bytes > 0) { "maxRequestBytes must be positive" }
        maxRequestBytes = bytes
        return this
    }

    fun start(wait: Boolean = false) {
        server =
            embeddedServer(Netty, port = port, host = host) {
                configureApplication()
            }.start(wait = wait)
    }

    fun stop() {
        server?.stop(1000, 2000)
        server = null
    }

    internal fun Application.configureApplication() {
        observability?.install(this, HostKind.DID_REGISTRAR)
        RequestBodyLimit.install(this, maxRequestBytes)
        routing {
            configureDidResolverRoutes(resolver, supportedMethods)
        }
    }
}
