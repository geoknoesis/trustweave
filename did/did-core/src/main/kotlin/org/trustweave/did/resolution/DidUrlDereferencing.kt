package org.trustweave.did.resolution

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import org.trustweave.did.identifiers.Did
import org.trustweave.did.identifiers.DidUrl
import org.trustweave.did.model.DidDocument
import org.trustweave.did.model.DidDocumentMetadata
import org.trustweave.did.model.DidService
import org.trustweave.did.model.ServiceEndpoint
import org.trustweave.did.model.VerificationMethod
import org.trustweave.did.model.serviceEndpointToJsonElement
import org.trustweave.did.model.toServiceTypeJsonElement
import org.trustweave.did.representation.DidDocumentJsonProducer
import org.trustweave.did.representation.DidMediaTypes
import org.trustweave.did.resolver.DidResolutionError
import org.trustweave.did.resolver.DidResolutionResult
import org.trustweave.did.resolver.DidResolver
import org.trustweave.did.resolver.error
import java.net.URI
import kotlin.time.Instant

/**
 * Input options to the DID URL dereferencing function per DID Resolution 1.0 §5.1.
 *
 * @param accept media type of the caller's preferred content representation
 * @param additional registered or method-specific options
 */
@Serializable
data class DereferencingOptions(
    val accept: String? = null,
    val additional: Map<String, String> = emptyMap(),
) {
    fun isEmpty(): Boolean = accept == null && additional.isEmpty()

    fun validate(): DidResolutionError? = null

    companion object {
        val EMPTY: DereferencingOptions = DereferencingOptions()

        private val SPEC_KEYS = setOf("accept")

        fun fromQueryParameters(params: Map<String, String>): DereferencingOptions =
            DereferencingOptions(
                accept = params["accept"],
                additional = params.filterKeys { it !in SPEC_KEYS },
            )

        fun fromJson(json: JsonObject): DereferencingOptions =
            DereferencingOptions(
                accept = (json["accept"] as? JsonPrimitive)?.contentOrNull,
                additional =
                    json.entries
                        .filter { it.key !in SPEC_KEYS }
                        .mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }
                        .toMap(),
            )
    }
}

/**
 * DID URL dereferencing metadata per DID Resolution 1.0 §5.2.
 */
@Serializable
data class DidDereferencingMetadata(
    val contentType: String = DidMediaTypes.DID,
    val error: DidResolutionError? = null,
    val properties: Map<String, String> = emptyMap(),
) {
    fun toJson(): JsonObject =
        buildJsonObject {
            put("contentType", contentType)
            error?.let { put("error", it.toJson()) }
            properties.forEach { (k, v) ->
                if (k !in KNOWN_KEYS) put(k, JsonPrimitive(v))
            }
        }

    companion object {
        private val KNOWN_KEYS = setOf("contentType", "error", "properties")

        fun fromJson(json: JsonObject): DidDereferencingMetadata =
            DidDereferencingMetadata(
                contentType = (json["contentType"] as? JsonPrimitive)?.contentOrNull ?: DidMediaTypes.DID,
                error = DidResolutionError.fromJson(json["error"]),
                properties =
                    json.entries
                        .filter { it.key !in KNOWN_KEYS }
                        .mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }
                        .toMap(),
            )
    }
}

/**
 * Typed content produced by DID URL dereferencing (§5 / CID §3.4).
 */
sealed class DidDereferencedContent {
    /** Full DID document when dereferencing a bare DID or document-level DID URL. */
    data class Document(
        val document: DidDocument,
    ) : DidDereferencedContent()

    /** Verification method dereferenced via fragment (CID §3.4). */
    data class VerificationMethodContent(
        val verificationMethod: VerificationMethod,
    ) : DidDereferencedContent()

    /** Service object dereferenced via fragment (CID §3.4). */
    data class ServiceContent(
        val service: DidService,
    ) : DidDereferencedContent()

    /** Service endpoint URI constructed via the `service` / `relativeRef` DID parameters (§5.3.1). */
    data class ServiceEndpointUri(
        val uri: String,
        val service: DidService,
    ) : DidDereferencedContent()

    /** Arbitrary JSON resource. */
    data class RawJson(
        val element: JsonElement,
    ) : DidDereferencedContent()

    fun toJsonElement(): JsonElement =
        when (this) {
            is Document -> DidDocumentJsonProducer.toJsonObject(document)
            is VerificationMethodContent ->
                buildJsonObject {
                    put("id", verificationMethod.id.value)
                    put("type", verificationMethod.type)
                    put("controller", verificationMethod.controller.value)
                    verificationMethod.publicKeyJwk?.let { jwk ->
                        put("publicKeyJwk", mapToJsonObject(jwk))
                    }
                    verificationMethod.publicKeyMultibase?.let { put("publicKeyMultibase", it) }
                }
            is ServiceContent ->
                buildJsonObject {
                    put("id", service.id)
                    put("type", service.type.toServiceTypeJsonElement())
                    put("serviceEndpoint", serviceEndpointToJsonElement(service.serviceEndpoint))
                }
            is ServiceEndpointUri -> JsonPrimitive(uri)
            is RawJson -> element
        }

    private fun mapToJsonObject(map: Map<*, *>): JsonObject =
        buildJsonObject {
            map.forEach { (k, v) ->
                if (k != null) put(k.toString(), anyToJsonElement(v))
            }
        }

    private fun anyToJsonElement(value: Any?): JsonElement =
        when (value) {
            null -> JsonNull
            is String -> JsonPrimitive(value)
            is Number -> JsonPrimitive(value)
            is Boolean -> JsonPrimitive(value)
            is Map<*, *> -> mapToJsonObject(value)
            is List<*> -> JsonArray(value.map { anyToJsonElement(it) })
            else -> JsonPrimitive(value.toString())
        }
}

/**
 * Result of the DID URL dereferencing function per DID Resolution 1.0 §5.
 */
sealed class DidDereferencingResult {
    data class Success(
        val content: DidDereferencedContent,
        val contentMetadata: DidDocumentMetadata = DidDocumentMetadata(),
        val dereferencingMetadata: DidDereferencingMetadata = DidDereferencingMetadata(),
    ) : DidDereferencingResult()

    data class Failure(
        val didUrl: String,
        val error: DidResolutionError,
        val dereferencingMetadata: DidDereferencingMetadata = DidDereferencingMetadata(error = error),
    ) : DidDereferencingResult()
}

/**
 * Serializes a [DidDereferencingResult] to the DID URL Dereferencing Result JSON structure of
 * DID Resolution 1.0 §10 (`application/did-url-dereferencing`).
 */
object DidDereferencingResultJson {
    const val MEDIA_TYPE: String = DidMediaTypes.DID_URL_DEREFERENCING

    fun toJson(result: DidDereferencingResult): JsonObject =
        when (result) {
            is DidDereferencingResult.Success ->
                buildJsonObject {
                    put("dereferencingMetadata", result.dereferencingMetadata.toJson())
                    put("contentStream", result.content.toJsonElement())
                    put("contentMetadata", result.contentMetadata.toJson())
                }
            is DidDereferencingResult.Failure ->
                buildJsonObject {
                    put("dereferencingMetadata", result.dereferencingMetadata.toJson())
                    put("contentStream", JsonNull)
                    put("contentMetadata", buildJsonObject {})
                }
        }
}

/**
 * Implements DID Resolution 1.0 §5 (`dereference`) and Controlled Identifiers 1.0 §3.4
 * fragment/service dereferencing with cycle protection.
 */
object DidUrlDereferencer {
    const val DEFAULT_MAX_DEPTH: Int = 8

    suspend fun dereference(
        resolver: DidResolver,
        didUrl: String,
        options: DereferencingOptions = DereferencingOptions.EMPTY,
        maxDepth: Int = DEFAULT_MAX_DEPTH,
    ): DidDereferencingResult = dereferenceInternal(resolver, didUrl, options, visited = emptySet(), maxDepth = maxDepth)

    suspend fun dereference(
        resolver: DidResolver,
        didUrl: DidUrl,
        options: DereferencingOptions = DereferencingOptions.EMPTY,
        maxDepth: Int = DEFAULT_MAX_DEPTH,
    ): DidDereferencingResult = dereference(resolver, didUrl.value, options, maxDepth)

    private suspend fun dereferenceInternal(
        resolver: DidResolver,
        rawDidUrl: String,
        options: DereferencingOptions,
        visited: Set<String>,
        maxDepth: Int,
    ): DidDereferencingResult {
        if (rawDidUrl.isBlank() || !rawDidUrl.startsWith("did:")) {
            return failure(rawDidUrl, DidResolutionError.invalidDidUrl("Invalid DID URL: '$rawDidUrl'"))
        }

        if (rawDidUrl in visited) {
            return failure(
                rawDidUrl,
                DidResolutionError.invalidDidUrl("Dereferencing cycle detected at '$rawDidUrl'"),
            )
        }
        if (visited.size >= maxDepth) {
            return failure(
                rawDidUrl,
                DidResolutionError.invalidDidUrl(
                    "Maximum dereferencing depth ($maxDepth) exceeded at '$rawDidUrl'",
                ),
            )
        }
        val nextVisited = visited + rawDidUrl

        val parsed = DidUrl(rawDidUrl)
        val did =
            try {
                parsed.did
            } catch (e: IllegalArgumentException) {
                return failure(
                    rawDidUrl,
                    DidResolutionError.invalidDidUrl(e.message ?: "Invalid DID in DID URL: '$rawDidUrl'"),
                )
            }

        if (parsed.hasDuplicateParameters) {
            return failure(
                rawDidUrl,
                DidResolutionError.invalidDidUrl("Duplicate DID URL parameters are not permitted (§3.2.2)"),
            )
        }

        options.validate()?.let { err ->
            return failure(rawDidUrl, err)
        }

        // Build resolution options from DID URL parameters (§5.3 step 1)
        val resolutionOptions = buildResolutionOptions(parsed, options)
        resolutionOptions.validate()?.let { err ->
            return failure(rawDidUrl, err)
        }

        val resolutionResult =
            if (resolutionOptions.isEmpty()) {
                resolver.resolve(did)
            } else {
                resolver.resolve(did, resolutionOptions)
            }

        val (document, documentMetadata, resolvedContentType) =
            when (resolutionResult) {
                is DidResolutionResult.Success ->
                    Triple(
                        resolutionResult.document,
                        resolutionResult.documentMetadata,
                        resolutionResult.resolutionMetadata.contentType,
                    )
                is DidResolutionResult.Deactivated ->
                    return failure(
                        rawDidUrl,
                        DidResolutionError.notFound("DID '${did.value}' is deactivated"),
                    )
                is DidResolutionResult.Failure ->
                    return failure(
                        rawDidUrl,
                        resolutionResult.error
                            ?: DidResolutionError.internalError("DID resolution failed for '${did.value}'"),
                    )
            }

        // §5.3.1: Service endpoint dereferencing (`service` or `serviceType` parameter)
        val serviceParam = parsed.service
        val serviceTypeParam = parsed.serviceType
        if (serviceParam != null || serviceTypeParam != null) {
            return dereferenceService(
                resolver = resolver,
                rawDidUrl = rawDidUrl,
                parsed = parsed,
                document = document,
                documentMetadata = documentMetadata,
                serviceParam = serviceParam,
                serviceTypeParam = serviceTypeParam,
                options = options,
                visited = nextVisited,
                maxDepth = maxDepth,
            )
        }

        // CID §3.4 / DID Resolution §5.3.2: Secondary resource (fragment) dereferencing
        val fragment = parsed.fragment
        if (fragment != null) {
            return dereferenceFragment(
                resolver = resolver,
                rawDidUrl = rawDidUrl,
                did = did,
                fragment = fragment,
                document = document,
                documentMetadata = documentMetadata,
                options = options,
                visited = nextVisited,
                maxDepth = maxDepth,
            )
        }

        // No service parameter and no fragment: return the resolved DID document
        if (parsed.path != null) {
            return failure(
                rawDidUrl,
                DidResolutionError.notFound("DID URL path '/${parsed.path}' is not supported without a service parameter"),
            )
        }

        return DidDereferencingResult.Success(
            content = DidDereferencedContent.Document(document),
            contentMetadata = documentMetadata,
            dereferencingMetadata =
                DidDereferencingMetadata(
                    contentType = options.accept ?: resolvedContentType,
                ),
        )
    }

    private fun buildResolutionOptions(
        parsed: DidUrl,
        options: DereferencingOptions,
    ): ResolutionOptions {
        val params = parsed.parameters
        val versionTimeStr = parsed.versionTime
        val versionTime =
            if (versionTimeStr != null) {
                runCatching { Instant.parse(versionTimeStr) }.getOrNull()
            } else {
                null
            }
        val queryMap =
            buildMap {
                parsed.versionId?.let { put("versionId", it) }
                if (versionTimeStr != null) put("versionTime", versionTimeStr)
                params["noCache"]?.let { put("noCache", it) }
                options.accept?.let { put("accept", it) }
            }
        if (queryMap.isEmpty() && versionTime == null) return ResolutionOptions.EMPTY
        return ResolutionOptions.fromQueryParameters(queryMap)
    }

    private suspend fun dereferenceService(
        resolver: DidResolver,
        rawDidUrl: String,
        parsed: DidUrl,
        document: DidDocument,
        documentMetadata: DidDocumentMetadata,
        serviceParam: String?,
        serviceTypeParam: String?,
        options: DereferencingOptions,
        visited: Set<String>,
        maxDepth: Int,
    ): DidDereferencingResult {
        val didValue = document.id.value
        val matchedService =
            document.service.firstOrNull { svc ->
                val idMatches =
                    serviceParam == null ||
                        svc.id == serviceParam ||
                        svc.id == "#$serviceParam" ||
                        svc.id == "$didValue#$serviceParam" ||
                        svc.id.substringAfterLast('#', "") == serviceParam
                val typeMatches =
                    serviceTypeParam == null ||
                        svc.type.any { it == serviceTypeParam }
                idMatches && typeMatches
            }
                ?: return failure(
                    rawDidUrl,
                    DidResolutionError.notFound(
                        "Service not found in '${document.id.value}' (service=$serviceParam, serviceType=$serviceTypeParam)",
                    ),
                )

        val baseEndpointUri =
            extractPrimaryEndpointUri(matchedService.serviceEndpoint)
                ?: return failure(
                    rawDidUrl,
                    DidResolutionError.invalidDidUrl(
                        "Service '${matchedService.id}' does not have a resolvable URI serviceEndpoint",
                    ),
                )

        val targetUri = constructServiceEndpointUri(baseEndpointUri, parsed)

        // If the resolved service endpoint URI is itself a DID URL, dereference recursively with cycle guard
        if (targetUri.startsWith("did:")) {
            return dereferenceInternal(
                resolver = resolver,
                rawDidUrl = targetUri,
                options = options,
                visited = visited,
                maxDepth = maxDepth,
            )
        }

        return DidDereferencingResult.Success(
            content = DidDereferencedContent.ServiceEndpointUri(uri = targetUri, service = matchedService),
            contentMetadata = documentMetadata,
            dereferencingMetadata =
                DidDereferencingMetadata(
                    contentType = options.accept ?: "text/uri-list",
                    properties = mapOf("serviceId" to matchedService.id),
                ),
        )
    }

    private suspend fun dereferenceFragment(
        resolver: DidResolver,
        rawDidUrl: String,
        did: Did,
        fragment: String,
        document: DidDocument,
        documentMetadata: DidDocumentMetadata,
        options: DereferencingOptions,
        visited: Set<String>,
        maxDepth: Int,
    ): DidDereferencingResult {
        val fullTarget = "${did.value}#$fragment"
        val relativeTarget = "#$fragment"

        // 1. Check verificationMethod array
        document.verificationMethod
            .firstOrNull { vm ->
                vm.id.value == fullTarget ||
                    vm.id.keyId.value == relativeTarget ||
                    vm.id.keyId.value == fragment
            }?.let { vm ->
                return DidDereferencingResult.Success(
                    content = DidDereferencedContent.VerificationMethodContent(vm),
                    contentMetadata = documentMetadata,
                    dereferencingMetadata =
                        DidDereferencingMetadata(
                            contentType = options.accept ?: DidMediaTypes.DID_JSON,
                        ),
                )
            }

        // 2. Check service array
        document.service
            .firstOrNull { svc ->
                svc.id == fullTarget ||
                    svc.id == relativeTarget ||
                    svc.id == fragment
            }?.let { svc ->
                return DidDereferencingResult.Success(
                    content = DidDereferencedContent.ServiceContent(svc),
                    contentMetadata = documentMetadata,
                    dereferencingMetadata =
                        DidDereferencingMetadata(
                            contentType = options.accept ?: DidMediaTypes.DID_JSON,
                        ),
                )
            }

        // 3. Check verification relationships for external DID URL references matching the fragment
        val allRelationships =
            document.authentication +
                document.assertionMethod +
                document.keyAgreement +
                document.capabilityInvocation +
                document.capabilityDelegation
        allRelationships
            .firstOrNull { ref ->
                ref.did != did && (ref.keyId.value == relativeTarget || ref.keyId.value == fragment)
            }?.let { externalRef ->
                return dereferenceInternal(
                    resolver = resolver,
                    rawDidUrl = externalRef.value,
                    options = options,
                    visited = visited,
                    maxDepth = maxDepth,
                )
            }

        return failure(
            rawDidUrl,
            DidResolutionError.notFound("Fragment '#$fragment' not found in DID document '${did.value}'"),
        )
    }

    private fun extractPrimaryEndpointUri(endpoint: ServiceEndpoint): String? =
        when (endpoint) {
            is ServiceEndpoint.Url -> endpoint.url
            is ServiceEndpoint.ArrayEndpoint -> endpoint.endpoints.firstNotNullOfOrNull { extractPrimaryEndpointUri(it) }
            is ServiceEndpoint.ObjectEndpoint ->
                (endpoint.data["uri"] as? String)
                    ?: (endpoint.data["url"] as? String)
                    ?: (endpoint.data["uri"] as? JsonPrimitive)?.contentOrNull
                    ?: (endpoint.data["url"] as? JsonPrimitive)?.contentOrNull
        }

    /**
     * Constructs the target URI per DID Resolution 1.0 §5.3.1 (RFC 3986 resolution of relativeRef/path/query/fragment).
     */
    private fun constructServiceEndpointUri(
        baseUri: String,
        parsed: DidUrl,
    ): String {
        val relativeRef = parsed.relativeRef
        val resolved =
            if (relativeRef != null) {
                if (relativeRef.startsWith("did:")) {
                    relativeRef
                } else {
                    runCatching { URI.create(baseUri).resolve(relativeRef).toString() }
                        .getOrElse {
                            val sep = if (baseUri.endsWith("/") || relativeRef.startsWith("/")) "" else "/"
                            "$baseUri$sep$relativeRef"
                        }
                }
            } else if (parsed.path != null) {
                val cleanBase = baseUri.trimEnd('/')
                "$cleanBase/${parsed.path}"
            } else {
                baseUri
            }

        val fragment = parsed.fragment
        return if (fragment != null && '#' !in resolved) {
            "$resolved#$fragment"
        } else {
            resolved
        }
    }

    private fun failure(
        didUrl: String,
        error: DidResolutionError,
    ): DidDereferencingResult.Failure =
        DidDereferencingResult.Failure(
            didUrl = didUrl,
            error = error,
            dereferencingMetadata = DidDereferencingMetadata(error = error),
        )
}
