package org.trustweave.did.registrar.server

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.trustweave.did.identifiers.Did
import org.trustweave.did.representation.DidDocumentJsonProducer
import org.trustweave.did.representation.DidMediaTypes
import org.trustweave.did.resolution.DereferencingOptions
import org.trustweave.did.resolution.DidDereferencingResult
import org.trustweave.did.resolution.DidDereferencingResultJson
import org.trustweave.did.resolution.DidResolutionResultJson
import org.trustweave.did.resolution.ResolutionOptions
import org.trustweave.did.resolver.DidResolutionError
import org.trustweave.did.resolver.DidResolutionMetadata
import org.trustweave.did.resolver.DidResolutionResult
import org.trustweave.did.resolver.DidResolver
import org.trustweave.did.resolver.error
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Ktor routing configuration for the W3C DID Resolution 1.0 §12.1 HTTP(S) binding.
 *
 * Exposes:
 * - `GET /1.0/identifiers/{did}` — DID Resolution & DID URL Dereferencing
 * - `POST /1.0/identifiers/{did}` — DID Resolution with JSON options body
 * - `GET /1.0/methods` — Supported DID methods (when [supportedMethods] is supplied)
 */
fun Routing.configureDidResolverRoutes(
    resolver: DidResolver,
    supportedMethods: (() -> List<String>)? = null,
) {
    get("/1.0/identifiers/{did...}") {
        val rawSegments = call.parameters.getAll("did").orEmpty()
        val rawIdentifier = rawSegments.joinToString("/")
        val decodedIdentifier =
            runCatching { URLDecoder.decode(rawIdentifier, StandardCharsets.UTF_8) }
                .getOrDefault(rawIdentifier)
        val queryMap =
            call.request.queryParameters.entries().associate { (k, values) ->
                k to (values.firstOrNull() ?: "")
            }
        val acceptHeader = call.request.header(HttpHeaders.Accept)
        handleResolveOrDereference(call, resolver, decodedIdentifier, queryMap, acceptHeader, postBody = null)
    }

    post("/1.0/identifiers/{did...}") {
        val rawSegments = call.parameters.getAll("did").orEmpty()
        val rawIdentifier = rawSegments.joinToString("/")
        val decodedIdentifier =
            runCatching { URLDecoder.decode(rawIdentifier, StandardCharsets.UTF_8) }
                .getOrDefault(rawIdentifier)
        val acceptHeader = call.request.header(HttpHeaders.Accept)
        val bodyText = call.receiveText()
        handleResolveOrDereference(call, resolver, decodedIdentifier, emptyMap(), acceptHeader, postBody = bodyText)
    }

    if (supportedMethods != null) {
        get("/1.0/methods") {
            val methods = supportedMethods()
            val payload = JsonArray(methods.map { JsonPrimitive(it) }).toString()
            call.respondText(payload, ContentType.Application.Json, HttpStatusCode.OK)
        }
    }
}

private suspend fun handleResolveOrDereference(
    call: ApplicationCall,
    resolver: DidResolver,
    identifier: String,
    queryParams: Map<String, String>,
    acceptHeader: String?,
    postBody: String?,
) {
    val wantsDereferencingMediaType =
        acceptHeader?.contains(DidMediaTypes.DID_URL_DEREFERENCING, ignoreCase = true) == true
    val isDidUrl =
        identifier.contains('#') ||
            identifier.contains('?') ||
            identifier.contains('/') ||
            queryParams.containsKey("service") ||
            queryParams.containsKey("serviceType") ||
            queryParams.containsKey("relativeRef")

    if (wantsDereferencingMediaType || isDidUrl) {
        val fullDidUrl =
            if (queryParams.isNotEmpty() && !identifier.contains('?')) {
                val qs = queryParams.entries.joinToString("&") { (k, v) -> "$k=$v" }
                "$identifier?$qs"
            } else {
                identifier
            }
        val derefOptions =
            DereferencingOptions(
                accept = acceptHeader?.takeUnless { it == "*/*" || it.contains(DidMediaTypes.DID_URL_DEREFERENCING) },
                additional = queryParams,
            )
        val derefResult = resolver.dereference(fullDidUrl, derefOptions)
        val status =
            when (derefResult) {
                is DidDereferencingResult.Success -> HttpStatusCode.OK
                is DidDereferencingResult.Failure -> HttpStatusCode.fromValue(derefResult.error.httpStatus)
            }
        call.respondText(
            text = DidDereferencingResultJson.toJson(derefResult).toString(),
            contentType = ContentType.parse(DidMediaTypes.DID_URL_DEREFERENCING),
            status = status,
        )
        return
    }

    // Parse DID
    val did =
        try {
            Did(identifier)
        } catch (e: IllegalArgumentException) {
            val invalidResult =
                DidResolutionResult.Failure.InvalidFormat(
                    did = identifier,
                    reason = e.message ?: "Invalid DID format: '$identifier'",
                )
            respondResolutionResult(call, invalidResult, acceptHeader)
            return
        }

    // Parse ResolutionOptions (POST JSON body or GET query params)
    val options =
        if (postBody != null && postBody.isNotBlank()) {
            val jsonObj =
                try {
                    Json.parseToJsonElement(postBody) as? JsonObject
                } catch (_: Exception) {
                    null
                }
            if (jsonObj == null) {
                val errResult =
                    DidResolutionResult.Failure.OptionsError(
                        did = did,
                        reason = "Request body must be a JSON object",
                        errorType = org.trustweave.did.resolver.DidErrorType.INVALID_OPTIONS,
                    )
                respondResolutionResult(call, errResult, acceptHeader)
                return
            }
            ResolutionOptions.fromJson(jsonObj)
        } else {
            ResolutionOptions.fromQueryParameters(queryParams)
        }

    // Check explicit Accept header if caller requested a specific representation
    val effectiveOptions =
        if (options.accept == null && acceptHeader != null &&
            acceptHeader != "*/*" &&
            !acceptHeader.contains(DidMediaTypes.DID_RESOLUTION, ignoreCase = true)
        ) {
            val primaryAccept = acceptHeader.substringBefore(',').trim()
            options.copy(accept = primaryAccept)
        } else {
            options
        }

    val result =
        if (effectiveOptions.isEmpty()) {
            resolver.resolve(did)
        } else {
            resolver.resolve(did, effectiveOptions)
        }
    respondResolutionResult(call, result, acceptHeader)
}

private suspend fun respondResolutionResult(
    call: ApplicationCall,
    result: DidResolutionResult,
    acceptHeader: String?,
) {
    val wantsBareDocument =
        acceptHeader != null &&
            !acceptHeader.contains("*/*") &&
            !acceptHeader.contains(DidMediaTypes.DID_RESOLUTION, ignoreCase = true) &&
            DidMediaTypes.isSupportedDocumentType(acceptHeader.substringBefore(',').trim())

    when (result) {
        is DidResolutionResult.Success -> {
            if (wantsBareDocument) {
                val mediaType = DidMediaTypes.normalize(acceptHeader!!.substringBefore(',').trim())
                call.respondText(
                    text = DidDocumentJsonProducer.toJsonObject(result.document).toString(),
                    contentType = ContentType.parse(mediaType),
                    status = HttpStatusCode.OK,
                )
            } else {
                call.respondText(
                    text = DidResolutionResultJson.toJson(result).toString(),
                    contentType = ContentType.parse(DidMediaTypes.DID_RESOLUTION),
                    status = HttpStatusCode.OK,
                )
            }
        }
        is DidResolutionResult.Deactivated -> {
            call.respondText(
                text = DidResolutionResultJson.toJson(result).toString(),
                contentType = ContentType.parse(DidMediaTypes.DID_RESOLUTION),
                status = HttpStatusCode.Gone,
            )
        }
        is DidResolutionResult.Failure -> {
            val statusCode = result.error?.httpStatus ?: 500
            call.respondText(
                text = DidResolutionResultJson.toJson(result).toString(),
                contentType = ContentType.parse(DidMediaTypes.DID_RESOLUTION),
                status = HttpStatusCode.fromValue(statusCode),
            )
        }
    }
}
