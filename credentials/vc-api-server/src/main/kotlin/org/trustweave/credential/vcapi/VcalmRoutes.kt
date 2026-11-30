package org.trustweave.credential.vcapi

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.trustweave.credential.CredentialService
import org.trustweave.credential.identifiers.StatusListId
import org.trustweave.credential.revocation.CredentialRevocationManager
import org.trustweave.credential.revocation.StatusUpdate
import org.trustweave.credential.vcapi.dto.VcApiErrorResponse
import org.trustweave.did.identifiers.Did
import org.trustweave.did.representation.DidDocumentJsonProducer
import org.trustweave.did.resolution.DidDereferencingResult
import org.trustweave.did.resolution.DidUrlDereferencer
import org.trustweave.did.resolver.DidResolutionResult
import org.trustweave.did.resolver.DidResolver
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * Standard VCALM v1.0 OAuth2 / ZCAP-LD scopes.
 */
object VcalmScopes {
    const val MANAGE_WORKFLOWS = "manage:workflows"
    const val PARTICIPATE_EXCHANGES = "participate:exchanges"
    const val UPDATE_STATUS = "update:status"
    const val RESOLVE_IDENTIFIERS = "resolve:identifiers"
}

/**
 * Authorization hook for VCALM v1.0 OAuth2 Bearer / ZCAP-LD `Capability-Invocation` headers.
 */
fun interface VcalmAuthorizer {
    /**
     * Returns `true` if the incoming HTTP call is authorized for [requiredScope].
     */
    suspend fun authorize(
        call: ApplicationCall,
        requiredScope: String,
    ): Boolean

    companion object {
        /**
         * Reference authorizer validating OAuth2 Bearer tokens mapped to verified scopes.
         *
         * Raw `Capability-Invocation` HTTP headers are never trusted without cryptographic HTTP
         * signature and ZCAP-LD capability chain verification; supply a custom [VcalmAuthorizer]
         * implementation to verify ZCAP-LD invocations cryptographically.
         */
        fun fromTokenScopes(tokenToScopes: Map<String, Set<String>>): VcalmAuthorizer =
            VcalmAuthorizer { call, requiredScope ->
                val auth = call.request.headers["Authorization"] ?: return@VcalmAuthorizer false
                if (!auth.startsWith("Bearer ", ignoreCase = true)) return@VcalmAuthorizer false
                val token = auth.substring(7).trim()
                if (token.isEmpty()) return@VcalmAuthorizer false
                val scopes = tokenToScopes[token] ?: return@VcalmAuthorizer false
                requiredScope in scopes || "*" in scopes
            }
    }
}

@Serializable
data class VcalmWorkflowDefinition(
    val id: String,
    val name: String,
    val type: String = "issuance",
    val steps: List<String> = listOf("initiate", "complete"),
    val oid4vciBaseUrl: String? = null,
    val oid4vpBaseUrl: String? = null,
)

@Serializable
data class CreateExchangeRequest(
    val ttlSeconds: Long = 600,
    val variables: Map<String, JsonElement> = emptyMap(),
)

@Serializable
data class VcalmExchangeState(
    val id: String,
    val workflowId: String,
    val state: String,
    val stepIndex: Int = 0,
    val createdAt: String,
    val expires: String,
    val variables: Map<String, JsonElement> = emptyMap(),
    val lastSubmission: JsonObject? = null,
)

@Serializable
data class VcalmProtocolsResponse(
    val protocols: Map<String, String>,
)

@Serializable
data class UpdateCredentialStatusRequest(
    val credentialStatusId: String,
    val statusListId: String,
    val statusListIndex: Int,
    val revoked: Boolean = false,
    val suspended: Boolean = false,
)

/**
 * In-memory store for VCALM v1.0 workflows and stateful exchanges with TTL expiry.
 */
class VcalmWorkflowStore(
    private val clock: Clock = Clock.System,
) {
    private val workflows = ConcurrentHashMap<String, VcalmWorkflowDefinition>()
    private val exchanges = ConcurrentHashMap<String, Pair<VcalmExchangeState, Instant>>()

    fun registerWorkflow(workflow: VcalmWorkflowDefinition): VcalmWorkflowDefinition {
        workflows[workflow.id] = workflow
        return workflow
    }

    fun getWorkflow(id: String): VcalmWorkflowDefinition? = workflows[id]

    fun createExchange(
        workflowId: String,
        ttl: Duration = 10.minutes,
        variables: Map<String, JsonElement> = emptyMap(),
    ): VcalmExchangeState? {
        if (!workflows.containsKey(workflowId)) return null
        val now = clock.now()
        val expiresAt = now + ttl
        val exchangeId = UUID.randomUUID().toString()
        val state =
            VcalmExchangeState(
                id = exchangeId,
                workflowId = workflowId,
                state = "pending",
                stepIndex = 0,
                createdAt = now.toString(),
                expires = expiresAt.toString(),
                variables = variables,
            )
        exchanges["$workflowId/$exchangeId"] = state to expiresAt
        return state
    }

    fun getExchange(
        workflowId: String,
        exchangeId: String,
    ): Pair<VcalmExchangeState?, Boolean> {
        val pair = exchanges["$workflowId/$exchangeId"] ?: return null to false
        val (state, expiresAt) = pair
        if (clock.now() > expiresAt) {
            return state.copy(state = "expired") to true
        }
        return state to false
    }

    fun advanceExchange(
        workflowId: String,
        exchangeId: String,
        submission: JsonObject,
    ): Pair<VcalmExchangeState?, Boolean> {
        val workflow = workflows[workflowId] ?: return null to false
        val pair = exchanges["$workflowId/$exchangeId"] ?: return null to false
        val (current, expiresAt) = pair
        if (clock.now() > expiresAt) {
            return current.copy(state = "expired") to true
        }
        val nextIndex = current.stepIndex + 1
        val nextStateName = if (nextIndex >= workflow.steps.size) "complete" else "active"
        val updated =
            current.copy(
                state = nextStateName,
                stepIndex = nextIndex,
                lastSubmission = submission,
            )
        exchanges["$workflowId/$exchangeId"] = updated to expiresAt
        return updated to false
    }
}

/**
 * Configures W3C VCALM v1.0 (VC API Lifecycle Management) routes on [Routing]:
 * - `POST /workflows`, `GET /workflows/{workflowId}`
 * - `POST /workflows/{workflowId}/exchanges`
 * - `GET /workflows/{workflowId}/exchanges/{exchangeId}`
 * - `POST /workflows/{workflowId}/exchanges/{exchangeId}`
 * - `GET /workflows/{workflowId}/exchanges/{exchangeId}/protocols` (multi-protocol discovery: `vcapi`, `OID4VCI`, `OID4VP`)
 * - `POST /credentials/status`
 * - `GET /vc-api/resolve/{did}` & `GET /vc-api/dereference`
 *
 * Protected endpoints fail closed with HTTP `401 Unauthorized` when [authorizer] is `null`, unless
 * [allowUnauthenticatedForTesting] is explicitly set to `true` in local test harnesses.
 */
fun Routing.configureVcalmRoutes(
    service: CredentialService,
    store: VcalmWorkflowStore = VcalmWorkflowStore(),
    revocationManager: CredentialRevocationManager? = null,
    didResolver: DidResolver? = null,
    authorizer: VcalmAuthorizer? = null,
    baseUrl: String = "https://vcapi.example",
    allowUnauthenticatedForTesting: Boolean = false,
) {
    suspend fun requireScope(
        call: ApplicationCall,
        scope: String,
    ): Boolean {
        if (authorizer == null) {
            if (allowUnauthenticatedForTesting) return true
            call.respond(
                HttpStatusCode.Unauthorized,
                VcApiErrorResponse(
                    "UNAUTHORIZED",
                    "VCALM authentication is not configured; provide a VcalmAuthorizer",
                ),
            )
            return false
        }
        if (!authorizer.authorize(call, scope)) {
            call.respond(HttpStatusCode.Forbidden, VcApiErrorResponse("FORBIDDEN", "Missing required VCALM scope '$scope'"))
            return false
        }
        return true
    }

    post("/workflows") {
        if (!requireScope(call, VcalmScopes.MANAGE_WORKFLOWS)) return@post
        val def = call.receive<VcalmWorkflowDefinition>()
        store.registerWorkflow(def)
        call.respond(HttpStatusCode.Created, def)
    }

    get("/workflows/{workflowId}") {
        if (!requireScope(call, VcalmScopes.MANAGE_WORKFLOWS)) return@get
        val wfId = call.parameters["workflowId"] ?: return@get call.respond(HttpStatusCode.BadRequest)
        val wf =
            store.getWorkflow(wfId)
                ?: return@get call.respond(HttpStatusCode.NotFound, VcApiErrorResponse("NOT_FOUND", "Workflow '$wfId' not found"))
        call.respond(HttpStatusCode.OK, wf)
    }

    post("/workflows/{workflowId}/exchanges") {
        if (!requireScope(call, VcalmScopes.MANAGE_WORKFLOWS)) return@post
        val wfId = call.parameters["workflowId"] ?: return@post call.respond(HttpStatusCode.BadRequest)
        val req = runCatching { call.receive<CreateExchangeRequest>() }.getOrDefault(CreateExchangeRequest())
        val exchange =
            store.createExchange(
                workflowId = wfId,
                ttl = kotlin.time.Duration.parse("${req.ttlSeconds.coerceIn(10, 86400)}s"),
                variables = req.variables,
            ) ?: return@post call.respond(HttpStatusCode.NotFound, VcApiErrorResponse("NOT_FOUND", "Workflow '$wfId' not found"))
        call.respond(HttpStatusCode.Created, exchange)
    }

    get("/workflows/{workflowId}/exchanges/{exchangeId}") {
        if (!requireScope(call, VcalmScopes.PARTICIPATE_EXCHANGES)) return@get
        val wfId = call.parameters["workflowId"] ?: return@get call.respond(HttpStatusCode.BadRequest)
        val exId = call.parameters["exchangeId"] ?: return@get call.respond(HttpStatusCode.BadRequest)
        val (state, expired) = store.getExchange(wfId, exId)
        if (state == null) {
            call.respond(HttpStatusCode.NotFound, VcApiErrorResponse("NOT_FOUND", "Exchange '$exId' not found"))
            return@get
        }
        if (expired) {
            call.respond(HttpStatusCode.Gone, state)
            return@get
        }
        call.respond(HttpStatusCode.OK, state)
    }

    post("/workflows/{workflowId}/exchanges/{exchangeId}") {
        if (!requireScope(call, VcalmScopes.PARTICIPATE_EXCHANGES)) return@post
        val wfId = call.parameters["workflowId"] ?: return@post call.respond(HttpStatusCode.BadRequest)
        val exId = call.parameters["exchangeId"] ?: return@post call.respond(HttpStatusCode.BadRequest)
        val submission = runCatching { call.receive<JsonObject>() }.getOrDefault(JsonObject(emptyMap()))
        val (updated, expired) = store.advanceExchange(wfId, exId, submission)
        if (updated == null) {
            call.respond(HttpStatusCode.NotFound, VcApiErrorResponse("NOT_FOUND", "Exchange '$exId' not found"))
            return@post
        }
        if (expired) {
            call.respond(HttpStatusCode.Gone, updated)
            return@post
        }
        call.respond(HttpStatusCode.OK, updated)
    }

    get("/workflows/{workflowId}/exchanges/{exchangeId}/protocols") {
        val wfId = call.parameters["workflowId"] ?: return@get call.respond(HttpStatusCode.BadRequest)
        val exId = call.parameters["exchangeId"] ?: return@get call.respond(HttpStatusCode.BadRequest)
        val wf =
            store.getWorkflow(wfId)
                ?: return@get call.respond(HttpStatusCode.NotFound, VcApiErrorResponse("NOT_FOUND", "Workflow '$wfId' not found"))
        val (state, expired) = store.getExchange(wfId, exId)
        if (state == null) return@get call.respond(HttpStatusCode.NotFound, VcApiErrorResponse("NOT_FOUND", "Exchange '$exId' not found"))
        if (expired) return@get call.respond(HttpStatusCode.Gone, VcApiErrorResponse("EXPIRED", "Exchange '$exId' expired"))

        val cleanBase = baseUrl.trimEnd('/')
        val protocols =
            buildMap {
                put("vcapi", "$cleanBase/workflows/$wfId/exchanges/$exId")
                put("OID4VCI", "${wf.oid4vciBaseUrl?.trimEnd('/') ?: cleanBase}/oid4vci/offer/$exId")
                put("OID4VP", "${wf.oid4vpBaseUrl?.trimEnd('/') ?: cleanBase}/oid4vp/request/$exId")
            }
        call.respond(HttpStatusCode.OK, VcalmProtocolsResponse(protocols))
    }

    post("/credentials/status") {
        if (!requireScope(call, VcalmScopes.UPDATE_STATUS)) return@post
        val mgr =
            revocationManager
                ?: return@post call.respond(
                    HttpStatusCode.NotImplemented,
                    VcApiErrorResponse("NOT_CONFIGURED", "No revocationManager configured"),
                )
        val req = call.receive<UpdateCredentialStatusRequest>()
        mgr.updateStatusListBatch(
            StatusListId(req.statusListId),
            listOf(StatusUpdate(index = req.statusListIndex, revoked = req.revoked, suspended = req.suspended)),
        )
        call.respond(
            HttpStatusCode.OK,
            buildJsonObject {
                put("updated", true)
                put("statusListIndex", req.statusListIndex)
            },
        )
    }

    get("/vc-api/resolve/{did}") {
        if (!requireScope(call, VcalmScopes.RESOLVE_IDENTIFIERS)) return@get
        val resolver =
            didResolver
                ?: return@get call.respond(HttpStatusCode.NotImplemented, VcApiErrorResponse("NOT_CONFIGURED", "No didResolver configured"))
        val didStr = call.parameters["did"] ?: return@get call.respond(HttpStatusCode.BadRequest)
        when (val res = resolver.resolve(Did(didStr))) {
            is DidResolutionResult.Success ->
                call.respond(
                    HttpStatusCode.OK,
                    buildJsonObject {
                        put("didDocument", DidDocumentJsonProducer.toJsonObject(res.document))
                        put("didDocumentMetadata", res.documentMetadata.toJson())
                    },
                )
            is DidResolutionResult.Deactivated ->
                call.respond(HttpStatusCode.Gone, buildJsonObject { put("didDocumentMetadata", res.documentMetadata.toJson()) })
            is DidResolutionResult.Failure ->
                call.respond(HttpStatusCode.NotFound, VcApiErrorResponse("RESOLUTION_FAILED", res.toString()))
        }
    }

    get("/vc-api/dereference") {
        if (!requireScope(call, VcalmScopes.RESOLVE_IDENTIFIERS)) return@get
        val resolver =
            didResolver
                ?: return@get call.respond(HttpStatusCode.NotImplemented, VcApiErrorResponse("NOT_CONFIGURED", "No didResolver configured"))
        val didUrl =
            call.request.queryParameters["didUrl"]
                ?: return@get call.respond(
                    HttpStatusCode.BadRequest,
                    VcApiErrorResponse("MISSING_PARAM", "Query parameter 'didUrl' is required"),
                )
        when (val res = DidUrlDereferencer.dereference(resolver, didUrl)) {
            is DidDereferencingResult.Success ->
                call.respond(
                    HttpStatusCode.OK,
                    buildJsonObject {
                        put("contentType", res.dereferencingMetadata.contentType ?: "application/json")
                        put("content", res.content.toJsonElement())
                    },
                )
            is DidDereferencingResult.Failure ->
                call.respond(
                    HttpStatusCode.NotFound,
                    VcApiErrorResponse("DEREFERENCE_FAILED", res.error.detail ?: res.error.type.toString()),
                )
        }
    }

    // Keep reference to service for future exchange auto-issuance/verification hooks
    @Suppress("UNUSED_EXPRESSION")
    service
}
