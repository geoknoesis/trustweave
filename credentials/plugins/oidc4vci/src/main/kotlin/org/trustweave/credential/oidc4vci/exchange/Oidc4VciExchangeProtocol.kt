package org.trustweave.credential.oidc4vci.exchange

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.trustweave.credential.exchange.CredentialExchangeProtocol
import org.trustweave.credential.exchange.ExchangeOperation
import org.trustweave.credential.exchange.capability.ExchangeProtocolCapabilities
import org.trustweave.credential.exchange.model.ExchangeMessageEnvelope
import org.trustweave.credential.exchange.model.ExchangeMessageType
import org.trustweave.credential.exchange.request.ExchangeRequest
import org.trustweave.credential.exchange.request.ProofExchangeRequest
import org.trustweave.credential.identifiers.ExchangeProtocolName
import org.trustweave.credential.model.vc.VerifiableCredential
import org.trustweave.credential.model.vc.VerifiablePresentation
import org.trustweave.credential.oidc4vci.Oidc4VciService

/**
 * OIDC4VCI (OpenID Connect for Verifiable Credential Issuance) implementation
 * of CredentialExchangeProtocol.
 *
 * Provides credential exchange operations using OIDC4VCI protocol.
 * Primarily supports issuance operations (offer, request, issue).
 *
 * **OIDC4VCI Flow:**
 * 1. Issuer creates credential offer (URI or object)
 * 2. Holder requests credential using offer
 * 3. Issuer issues credential via token exchange
 *
 * **Example Usage:**
 * ```kotlin
 * val oidc4vciService = Oidc4VciService(
 *     credentialIssuerUrl = "https://issuer.example.com",
 *     kms = kms,
 *     httpClient = OkHttpClient()
 * )
 * val protocol = Oidc4VciExchangeProtocol(oidc4vciService)
 *
 * val registry = ExchangeProtocolRegistries.default()
 * registry.register(protocol)
 *
 * val envelope = registry.offer(ExchangeProtocolName.Oidc4Vci, request)
 * ```
 */
class Oidc4VciExchangeProtocol(
    private val oidc4vciService: Oidc4VciService,
) : CredentialExchangeProtocol {
    override val protocolName = ExchangeProtocolName.Oidc4Vci

    override val capabilities =
        ExchangeProtocolCapabilities(
            supportedOperations =
                setOf(
                    ExchangeOperation.OFFER_CREDENTIAL,
                    ExchangeOperation.REQUEST_CREDENTIAL,
                    ExchangeOperation.ISSUE_CREDENTIAL,
                    // Note: OIDC4VCI doesn't typically support proof operations
                    // Use DIDComm or OIDC4VP for proof presentations
                ),
            supportsAsync = false, // OIDC4VCI is synchronous HTTP-based
            supportsMultipleCredentials = true,
            supportsSelectiveDisclosure = false,
            requiresTransportSecurity = true,
        )

    override suspend fun offer(request: ExchangeRequest.Offer): ExchangeMessageEnvelope {
        // Extract DID strings from typed DIDs
        val issuerDid = request.issuerDid.value

        // Extract credential types from preview or options
        val credentialTypes =
            request.options.metadata["credentialTypes"]
                ?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.content }
                ?: request.credentialPreview.attributes.map { it.name }

        val credentialIssuer =
            request.options.metadata["credentialIssuer"]
                ?.jsonPrimitive
                ?.content
                ?: throw IllegalArgumentException("credentialIssuer required in options.metadata for OIDC4VCI offer")

        val grants =
            request.options.metadata["grants"]
                ?.jsonObject
                ?.mapValues { it.value }

        // Create OIDC4VCI credential offer
        val offer =
            oidc4vciService.createCredentialOffer(
                issuerDid = issuerDid,
                credentialTypes = credentialTypes,
                credentialIssuer = credentialIssuer,
                grants = grants ?: emptyMap(),
            )

        // The model classes are not @Serializable (grants is Map<String, Any?>), so the wire form
        // is built explicitly.
        val offerJson =
            buildJsonObject {
                put("offerId", offer.offerId)
                put("credentialIssuer", offer.credentialIssuer)
                put("credentialTypes", JsonArray(offer.credentialTypes.map { JsonPrimitive(it) }))
                put("offerUri", offer.offerUri)
                put("grants", anyToJson(offer.grants))
                offer.txCode?.let { tx ->
                    put(
                        "txCode",
                        buildJsonObject {
                            put("input_mode", tx.inputMode)
                            tx.length?.let { put("length", it) }
                            tx.description?.let { put("description", it) }
                        },
                    )
                }
            }

        return ExchangeMessageEnvelope(
            protocolName = protocolName,
            messageType = ExchangeMessageType.Offer,
            messageData = offerJson,
            metadata =
                mapOf(
                    "offerId" to JsonPrimitive(offer.offerId),
                    "offerUri" to JsonPrimitive(offer.offerUri),
                ),
        )
    }

    override suspend fun request(request: ExchangeRequest.Request): ExchangeMessageEnvelope {
        // Extract DID string from typed DID
        val holderDid = request.holderDid.value

        // Extract offer ID
        val offerId = request.offerId.value

        val redirectUri =
            request.options.metadata["redirectUri"]
                ?.jsonPrimitive
                ?.content
        val authorizationCode =
            request.options.metadata["authorizationCode"]
                ?.jsonPrimitive
                ?.content
        val codeVerifier =
            request.options.metadata["codeVerifier"]
                ?.jsonPrimitive
                ?.content
        val txCodeValue =
            (request.options.metadata["txCodeValue"] ?: request.options.metadata["txCode"])
                ?.jsonPrimitive
                ?.content

        // Create OIDC4VCI credential request
        val credentialRequest =
            oidc4vciService.createCredentialRequest(
                holderDid = holderDid,
                offerId = offerId,
                redirectUri = redirectUri,
                authorizationCode = authorizationCode,
                codeVerifier = codeVerifier,
                txCodeValue = txCodeValue,
            )

        // The access token and tx_code are secrets and are deliberately NOT copied into the
        // envelope; only whether they are present is reported.
        val requestJson =
            buildJsonObject {
                put("requestId", credentialRequest.requestId)
                put("holderDid", credentialRequest.holderDid)
                put("offerId", credentialRequest.offerId)
                put("credentialIssuer", credentialRequest.credentialIssuer)
                put("credentialTypes", JsonArray(credentialRequest.credentialTypes.map { JsonPrimitive(it) }))
                credentialRequest.redirectUri?.let { put("redirectUri", it) }
                put("hasAccessToken", credentialRequest.accessToken != null)
                put("hasTxCode", credentialRequest.txCodeValue != null)
            }

        return ExchangeMessageEnvelope(
            protocolName = protocolName,
            messageType = ExchangeMessageType.Request,
            messageData = requestJson,
            metadata =
                mapOf(
                    "requestId" to JsonPrimitive(credentialRequest.requestId),
                ),
        )
    }

    override suspend fun issue(request: ExchangeRequest.Issue): Pair<VerifiableCredential, ExchangeMessageEnvelope> {
        // Extract DID strings from typed DIDs
        val issuerDid = request.issuerDid.value
        val holderDid = request.holderDid.value

        // Extract request ID
        val requestId = request.requestId.value

        // Issue via OIDC4VCI. The returned credential is the issuer's own, parsed and
        // cryptographically verified by the service - not the caller's request envelope.
        val issueResult =
            oidc4vciService.issueCredential(
                issuerDid = issuerDid,
                holderDid = holderDid,
                requestId = requestId,
            )

        // Convert issue result to JSON
        val issueJson = anyToJson(issueResult.credentialResponse)

        val envelope =
            ExchangeMessageEnvelope(
                protocolName = protocolName,
                messageType = ExchangeMessageType.Issue,
                messageData = issueJson,
                metadata =
                    mapOf(
                        "issueId" to JsonPrimitive(issueResult.issueId),
                    ),
            )

        // Return the VerifiableCredential from the issue result
        // If transactionId is present the issuer deferred — callers must use pollDeferredCredential
        return Pair(
            issueResult.credential ?: throw IllegalStateException(
                "Credential not immediately available — deferred issuance " +
                    "(transactionId=${issueResult.transactionId}). " +
                    "Use Oidc4VciService.pollDeferredCredential() to retrieve.",
            ),
            envelope,
        )
    }

    override suspend fun requestProof(request: ProofExchangeRequest.Request): ExchangeMessageEnvelope =
        throw org.trustweave.core.exception.TrustWeaveException.InvalidOperation(
            code = "OPERATION_NOT_SUPPORTED",
            message = "Operation REQUEST_PROOF not supported for protocol ${protocolName.value}",
            context =
                mapOf(
                    "protocolName" to protocolName.value,
                    "operation" to "REQUEST_PROOF",
                    "supportedOperations" to capabilities.supportedOperations.map { it.name },
                ),
        )

    override suspend fun presentProof(request: ProofExchangeRequest.Presentation): Pair<VerifiablePresentation, ExchangeMessageEnvelope> =
        throw org.trustweave.core.exception.TrustWeaveException.InvalidOperation(
            code = "OPERATION_NOT_SUPPORTED",
            message = "Operation PRESENT_PROOF not supported for protocol ${protocolName.value}",
            context =
                mapOf(
                    "protocolName" to protocolName.value,
                    "operation" to "PRESENT_PROOF",
                    "supportedOperations" to capabilities.supportedOperations.map { it.name },
                ),
        )
}

/** Converts the loosely-typed maps the OID4VCI service returns into JSON, recursively. */
private fun anyToJson(value: Any?): JsonElement =
    when (value) {
        null -> JsonNull
        is JsonElement -> value
        is String -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is Map<*, *> -> JsonObject(value.entries.associate { (k, v) -> k.toString() to anyToJson(v) })
        is Iterable<*> -> JsonArray(value.map { anyToJson(it) })
        else -> JsonPrimitive(value.toString())
    }
