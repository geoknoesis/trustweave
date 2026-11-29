package org.trustweave.credential.oidc4vci

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.double
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.trustweave.core.exception.TrustWeaveException
import org.trustweave.core.identifiers.KeyId
import org.trustweave.credential.CredentialService
import org.trustweave.credential.credentialService
import org.trustweave.credential.exchange.exception.ExchangeException
import org.trustweave.credential.model.vc.VerifiableCredential
import org.trustweave.credential.oidc4vci.exception.Oidc4VciException
import org.trustweave.credential.oidc4vci.models.AuthorizationServerMetadata
import org.trustweave.credential.oidc4vci.models.BatchCredentialRequest
import org.trustweave.credential.oidc4vci.models.BatchCredentialResponse
import org.trustweave.credential.oidc4vci.models.BatchCredentialResponseItem
import org.trustweave.credential.oidc4vci.models.CredentialIssuerMetadata
import org.trustweave.credential.oidc4vci.models.DeferredCredentialRequest
import org.trustweave.credential.oidc4vci.models.Oidc4VciCredentialRequest
import org.trustweave.credential.oidc4vci.models.Oidc4VciIssueResult
import org.trustweave.credential.oidc4vci.models.Oidc4VciNotification
import org.trustweave.credential.oidc4vci.models.Oidc4VciOffer
import org.trustweave.credential.oidc4vci.models.TxCode
import org.trustweave.credential.requests.RevocationFailurePolicy
import org.trustweave.credential.requests.VerificationOptions
import org.trustweave.credential.results.VerificationResult
import org.trustweave.credential.transform.fromJwt
import org.trustweave.credential.transform.toCredential
import org.trustweave.did.resolver.DidResolver
import org.trustweave.kms.KeyManagementService
import org.trustweave.kms.results.SignResult
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64
import java.util.UUID

/**
 * OIDC4VCI (OpenID Connect for Verifiable Credential Issuance) service.
 *
 * Implements the OIDC4VCI protocol with full HTTP integration.
 *
 * **OIDC4VCI Flow:**
 * 1. Issuer creates credential offer
 * 2. Holder requests credential using offer
 * 3. Holder exchanges authorization code for access token
 * 4. Holder requests credential with proof of possession
 * 5. Issuer issues credential via credential endpoint
 * 6. If deferred, poll via [pollDeferredCredential]
 * 7. Optionally send [sendNotification] to the issuer's notification endpoint
 *
 * **Example Usage:**
 * ```kotlin
 * val service = Oidc4VciService(
 *     credentialIssuerUrl = "https://issuer.example.com",
 *     kms = kms,
 *     httpClient = OkHttpClient()
 * )
 *
 * val offer = service.createCredentialOffer(
 *     issuerDid = "did:key:issuer",
 *     credentialTypes = listOf("PersonCredential"),
 *     credentialIssuer = "https://issuer.example.com"
 * )
 * ```
 */
class Oidc4VciService private constructor(
    private val credentialIssuerUrl: String,
    private val kms: KeyManagementService,
    private val httpClient: OkHttpClient,
    private val ownsHttpClient: Boolean,
    private val didResolver: DidResolver?,
    private val exchangeClock: java.time.Clock,
    private val exchangeTtlMillis: Long,
    private val maxPendingExchanges: Int,
) : AutoCloseable {
    constructor(
        credentialIssuerUrl: String,
        kms: KeyManagementService,
        httpClient: OkHttpClient? = null,
        didResolver: DidResolver? = null,
        exchangeClock: java.time.Clock = java.time.Clock.systemUTC(),
        exchangeTtlMillis: Long = 15 * 60 * 1000L,
        maxPendingExchanges: Int = 1000,
    ) : this(
        credentialIssuerUrl = credentialIssuerUrl,
        kms = kms,
        httpClient =
            httpClient
                ?: org.trustweave.core.net
                    .ssrfGuardedOkHttpClient(),
        ownsHttpClient = httpClient == null,
        didResolver = didResolver,
        exchangeClock = exchangeClock,
        exchangeTtlMillis = exchangeTtlMillis,
        maxPendingExchanges = maxPendingExchanges,
    )
    companion object {
        /** Pre-authorized code grant type — OID4VCI v1.0 §4.1.1. */
        const val PRE_AUTHORIZED_CODE_GRANT_TYPE = "urn:ietf:params:oauth:grant-type:pre-authorized_code"

        /** Maximum HTTP response body size read into memory (2 MiB) to guard against OOM DoS. */
        private const val MAX_RESPONSE_BODY_BYTES = 2L * 1024 * 1024
    }

    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    /**
     * Holder-side verifier for issuer-returned credentials, built from `didResolver`.
     *
     * Null when no resolver was supplied — in that case issuance **fails closed**: a credential
     * that cannot be verified is never handed back to the wallet.
     */
    private val verifier: CredentialService? = didResolver?.let { credentialService(it) }

    private val offers = ExpiringExchangeStore<Oidc4VciOffer>(exchangeClock, exchangeTtlMillis, maxPendingExchanges)
    private val requests = ExpiringExchangeStore<Oidc4VciCredentialRequest>(exchangeClock, exchangeTtlMillis, maxPendingExchanges)

    // requestId -> accessToken
    private val accessTokens = ExpiringExchangeStore<String>(exchangeClock, exchangeTtlMillis, maxPendingExchanges)
    private val cNonces = ExpiringExchangeStore<String>(exchangeClock, exchangeTtlMillis, maxPendingExchanges)

    /** Receiver capabilities: unsupported formats are rejected before token exchange. */
    fun supportedReceiveFormats(): Set<String> = setOf("ldp_vc")

    fun compatibleConfigurations(metadata: CredentialIssuerMetadata): Set<String> =
        metadata.credentialConfigurationsSupported.filterValues { it.format in supportedReceiveFormats() }.keys

    fun cancelExchange(requestId: String) {
        requests[requestId]?.let { offers.remove(it.offerId) }
        requests.remove(requestId)
        accessTokens.remove(requestId)
        cNonces.remove(requestId)
    }

    fun purgeExpiredExchanges() {
        offers.purge()
        requests.purge()
        accessTokens.purge()
        cNonces.purge()
    }

    override fun close() {
        offers.close()
        requests.close()
        accessTokens.close()
        cNonces.close()
        if (ownsHttpClient) {
            httpClient.dispatcher.executorService.shutdown()
            httpClient.connectionPool.evictAll()
            httpClient.cache?.close()
        }
    }

    // requestId -> c_nonce from token/credential endpoint
    @Volatile private var metadata: CredentialIssuerMetadata? = null

    /** Token endpoint resolved from the authorization server's RFC 8414 metadata (cached). */
    @Volatile private var resolvedTokenEndpoint: String? = null

    /** Access token + proof-of-possession nonce returned by the token endpoint (OID4VCI v1.0 §6.2). */
    private data class TokenResponse(
        val accessToken: String,
        val cNonce: String?,
    ) {
        override fun toString(): String = "TokenResponse(accessToken=[REDACTED], cNonce=${if (cNonce != null) "[REDACTED]" else "null"})"
    }

    /**
     * Internal signal: credential endpoint rejected the proof and supplied a fresh `c_nonce`
     * (OID4VCI v1.0 §7.3.1 `invalid_proof`). The caller retries once with the new nonce.
     */
    private class FreshNonceRequired(
        val cNonce: String,
        reason: String,
    ) : RuntimeException(reason)

    init {
        // Fetch metadata on initialization
        // In production, this could be cached with TTL
    }

    /**
     * Creates a credential offer URI.
     *
     * The offer URI can be shared with the holder (e.g., via QR code, deep link).
     *
     * @param issuerDid Issuer DID
     * @param credentialTypes List of credential types to offer
     * @param credentialIssuer Credential issuer URL
     * @param grants Optional grants (e.g., authorization code)
     * @param txCode Optional transaction code (PIN) for pre-authorized code grant (OID4VCI v1.0 §4.1.1)
     * @return OIDC4VCI offer
     */
    suspend fun createCredentialOffer(
        issuerDid: String,
        credentialTypes: List<String>,
        credentialIssuer: String,
        grants: Map<String, Any?> = emptyMap(),
        txCode: TxCode? = null,
    ): Oidc4VciOffer =
        withContext(Dispatchers.IO) {
            val offerId = UUID.randomUUID().toString()

            // Create credential offer URI (OID4VCI v1.0 §4.1)
            // Format: openid-credential-offer://?credential_offer=<url-encoded JSON>
            val offerUri =
                buildCredentialOfferUri(
                    credentialIssuer = credentialIssuer,
                    credentialTypes = credentialTypes,
                    grants = grants,
                    txCode = txCode,
                )

            val offer =
                Oidc4VciOffer(
                    offerId = offerId,
                    credentialIssuer = credentialIssuer,
                    credentialTypes = credentialTypes,
                    offerUri = offerUri,
                    grants = grants,
                    txCode = txCode,
                )

            offers[offerId] = offer
            offer
        }

    /**
     * Creates a credential request from an offer.
     *
     * The holder uses this to request the credential from the issuer.
     * This performs the full OIDC4VCI flow:
     * 1. Exchange authorization code for access token (if using auth code flow)
     * 2. Create credential request with proof of possession
     * 3. Send request to credential endpoint
     *
     * @param holderDid Holder DID
     * @param offerId Offer ID
     * @param redirectUri Optional redirect URI for authorization code flow
     * @param authorizationCode Optional authorization code (if using auth code flow)
     * @param txCodeValue Optional transaction code value supplied by the holder (OID4VCI v1.0 §4.1.1)
     * @return Credential request
     */
    suspend fun createCredentialRequest(
        holderDid: String,
        offerId: String,
        redirectUri: String? = null,
        authorizationCode: String? = null,
        codeVerifier: String? = null,
        txCodeValue: String? = null,
    ): Oidc4VciCredentialRequest =
        withContext(Dispatchers.IO) {
            val offer =
                offers[offerId]
                    ?: throw TrustWeaveException.NotFound(resource = "OIDC4VCI offer: $offerId")

            // PKCE is mandatory for the authorization_code flow (OAuth 2.1 / OID4VCI §3.4): the caller
            // must supply the code_verifier whose code_challenge bound the authorization request, so an
            // intercepted authorization code cannot be replayed by another client. Fail closed.
            if (authorizationCode != null && redirectUri != null && codeVerifier.isNullOrBlank()) {
                throw IllegalArgumentException(
                    "PKCE code_verifier is required for the authorization_code flow (OAuth 2.1 / OID4VCI). " +
                        "Generate it with Pkce.generateCodeVerifier(), send Pkce.codeChallengeS256(verifier) " +
                        "as code_challenge (code_challenge_method=S256) on the authorization request, then " +
                        "pass the same verifier here.",
                )
            }

            // Fetch credential issuer metadata if not cached
            if (metadata == null) {
                metadata = fetchCredentialIssuerMetadata(offer.credentialIssuer)
            }
            val issuerMetadata =
                metadata ?: throw Oidc4VciException.MetadataFetchFailed(
                    credentialIssuer = offer.credentialIssuer,
                    reason = "Metadata fetch returned null",
                )

            if (issuerMetadata.credentialConfigurationsSupported.isNotEmpty()) {
                require(offer.credentialTypes.all { it in compatibleConfigurations(issuerMetadata) }) {
                    "Offer requests an unsupported receive format; supported formats: ${supportedReceiveFormats()}"
                }
            }
            val requestId = UUID.randomUUID().toString()

            // Step 1: Exchange the grant for an access token.
            // - Authorization code flow: requires authorizationCode + redirectUri
            // - Pre-authorized code flow: the pre-authorized code comes from the offer's grants
            //   (OID4VCI v1.0 §6.1), optionally accompanied by the holder-supplied tx_code value.
            val preAuthorizedCode = extractPreAuthorizedCode(offer.grants)
            val tokenResponse =
                when {
                    authorizationCode != null && redirectUri != null ->
                        exchangeAuthorizationCodeForToken(
                            authorizationCode = authorizationCode,
                            redirectUri = redirectUri,
                            codeVerifier = codeVerifier,
                            tokenEndpoint = resolveTokenEndpoint(issuerMetadata),
                        )
                    preAuthorizedCode != null ->
                        exchangePreAuthorizedCodeForToken(
                            preAuthorizedCode = preAuthorizedCode,
                            txCodeValue = txCodeValue,
                            tokenEndpoint = resolveTokenEndpoint(issuerMetadata),
                        )
                    else -> null
                }

            if (tokenResponse != null) {
                accessTokens[requestId] = tokenResponse.accessToken
                tokenResponse.cNonce?.let { cNonces[requestId] = it }
            }
            val accessToken = tokenResponse?.accessToken

            val request =
                Oidc4VciCredentialRequest(
                    requestId = requestId,
                    holderDid = holderDid,
                    offerId = offerId,
                    credentialIssuer = offer.credentialIssuer,
                    credentialTypes = offer.credentialTypes,
                    redirectUri = redirectUri,
                    accessToken = accessToken,
                    txCodeValue = txCodeValue,
                )

            requests[requestId] = request
            request
        }

    /**
     * Issues a credential via OIDC4VCI.
     *
     * This performs the actual credential issuance after the holder has
     * requested the credential. It makes HTTP calls to the credential issuer endpoint.
     *
     * If the issuer responds with a `transaction_id` the issuance is deferred — the
     * returned [Oidc4VciIssueResult] will have `credential = null` and `transactionId`
     * set. Call [pollDeferredCredential] to retrieve the credential once it is ready.
     *
     * @param issuerDid Issuer DID
     * @param holderDid Holder DID
     * @param requestId Credential request ID
     * @return Issue result (may be deferred)
     */
    suspend fun issueCredential(
        issuerDid: String,
        holderDid: String,
        requestId: String,
    ): Oidc4VciIssueResult =
        withContext(Dispatchers.IO) {
            val request =
                requests[requestId]
                    ?: throw ExchangeException.RequestNotFound(requestId = requestId)

            // Fetch metadata if not cached
            if (metadata == null) {
                metadata = fetchCredentialIssuerMetadata(request.credentialIssuer)
            }
            val issuerMetadata =
                metadata ?: throw Oidc4VciException.MetadataFetchFailed(
                    credentialIssuer = request.credentialIssuer,
                    reason = "Metadata fetch returned null",
                )

            // Get or obtain access token
            val accessToken =
                accessTokens[requestId]
                    ?: throw Oidc4VciException.TokenExchangeFailed(
                        reason = "Access token not available for request: $requestId",
                        credentialIssuer = request.credentialIssuer,
                    )

            val keyId = resolveHolderKeyId(holderDid)
            // aud of the proof-of-possession JWT is the credential issuer identifier (OID4VCI v1.0 §7.2.1.1)
            val proofAudience = issuerMetadata.credentialIssuer

            // Step 1: Create credential request with proof of possession using the c_nonce
            // returned by the token endpoint (OID4VCI v1.0 §7.2.1.1).
            // Step 2: Send credential request to credential endpoint. If the issuer rejects the
            // proof and supplies a fresh c_nonce (§7.3.1 invalid_proof), retry once with it.
            val credentialResponse =
                try {
                    requestCredentialFromIssuer(
                        credentialEndpoint = issuerMetadata.credentialEndpoint,
                        accessToken = accessToken,
                        credentialRequest =
                            createCredentialRequestPayload(
                                credentialTypes = request.credentialTypes,
                                holderDid = holderDid,
                                keyId = keyId,
                                audience = proofAudience,
                                cNonce = cNonces[requestId],
                            ),
                    )
                } catch (e: FreshNonceRequired) {
                    cNonces[requestId] = e.cNonce
                    try {
                        requestCredentialFromIssuer(
                            credentialEndpoint = issuerMetadata.credentialEndpoint,
                            accessToken = accessToken,
                            credentialRequest =
                                createCredentialRequestPayload(
                                    credentialTypes = request.credentialTypes,
                                    holderDid = holderDid,
                                    keyId = keyId,
                                    audience = proofAudience,
                                    cNonce = e.cNonce,
                                ),
                        )
                    } catch (retry: FreshNonceRequired) {
                        // The retry is attempted exactly once. A second invalid_proof must surface as
                        // a public typed exception — FreshNonceRequired is a private signal and must
                        // never escape issueCredential.
                        throw Oidc4VciException.CredentialRequestFailed(
                            reason =
                                "Credential endpoint rejected the proof of possession again " +
                                    "after retrying with a fresh c_nonce: ${retry.message}",
                            credentialIssuer = issuerMetadata.credentialEndpoint,
                            cause = retry,
                        )
                    }
                }

            // Issuer may rotate the c_nonce in a successful response (OID4VCI v1.0 §7.3)
            (credentialResponse.native["c_nonce"] as? String)?.let { cNonces[requestId] = it }

            val issueId = UUID.randomUUID().toString()

            // Deferred issuance: issuer returns transaction_id instead of credential (OID4VCI v1.0 §9)
            val transactionId = credentialResponse.native["transaction_id"] as? String
            val result =
                if (transactionId != null) {
                    Oidc4VciIssueResult(
                        issueId = issueId,
                        credential = null,
                        transactionId = transactionId,
                        credentialResponse = credentialResponse.native,
                    )
                } else {
                    // Immediate issuance — parse and cryptographically verify the credential the
                    // issuer actually returned before handing it to the wallet (fails closed).
                    Oidc4VciIssueResult(
                        issueId = issueId,
                        credential =
                            verifyIssuedCredential(
                                response = credentialResponse.raw,
                                expectedIssuer = issuerDid,
                                holderDid = holderDid,
                            ),
                        transactionId = null,
                        credentialResponse = credentialResponse.native,
                    )
                }
            // Deferred callers carry their own token in DeferredCredentialRequest. Retaining
            // another copy in the completed exchange is unnecessary.
            cancelExchange(requestId)
            result
        }

    /**
     * Parses and cryptographically verifies the credential the issuer actually returned.
     *
     * Fails closed: a missing resolver, an unparseable payload, a failed proof/issuer/revocation
     * check, or an issuer/holder mismatch all raise
     * [Oidc4VciException.CredentialVerificationFailed] rather than returning an unverified
     * credential.
     *
     * @param response The raw issuer credential-endpoint response JSON
     * @param expectedIssuer The issuer DID the offer was pinned to
     * @param holderDid The holder DID the credential must be bound to
     * @return The verified credential
     */
    private suspend fun verifyIssuedCredential(
        response: JsonObject,
        expectedIssuer: String,
        holderDid: String,
    ): VerifiableCredential {
        val service =
            verifier ?: throw Oidc4VciException.CredentialVerificationFailed(
                reason = "no DID resolver configured; cannot verify the issued credential",
                credentialIssuer = expectedIssuer,
            )
        val parsed = parseIssuedCredential(response, expectedIssuer)

        val result =
            service.verify(
                parsed,
                options =
                    VerificationOptions(
                        checkExpiration = true,
                        checkNotBefore = true,
                        resolveIssuerDid = true,
                        revocationFailurePolicy = RevocationFailurePolicy.FAIL_CLOSED,
                    ),
            )
        if (result !is VerificationResult.Valid) {
            throw Oidc4VciException.CredentialVerificationFailed(
                reason = "issuer credential failed verification: ${result::class.simpleName}",
                credentialIssuer = expectedIssuer,
            )
        }
        if (parsed.issuer.id.value != expectedIssuer) {
            throw Oidc4VciException.CredentialVerificationFailed(
                reason =
                    "credential issuer ${parsed.issuer.id.value} does not match " +
                        "the offer issuer $expectedIssuer",
                credentialIssuer = expectedIssuer,
            )
        }
        if (parsed.credentialSubject.id?.value != holderDid) {
            throw Oidc4VciException.CredentialVerificationFailed(
                reason =
                    "credential subject ${parsed.credentialSubject.id?.value} " +
                        "is not the holder $holderDid",
                credentialIssuer = expectedIssuer,
            )
        }
        return parsed
    }

    /**
     * Parses the `credential` member of an issuer response into a [VerifiableCredential].
     *
     * Only VC-LD (JSON-LD) is supported today. Compact representations (JWT / SD-JWT-VC) have no
     * compact-to-model parser in `credential-api`, so they are rejected rather than trusted.
     */
    private suspend fun parseIssuedCredential(
        response: JsonObject,
        expectedIssuer: String,
    ): VerifiableCredential {
        val raw = response["credential"]
        if (raw == null || raw is JsonNull) {
            throw Oidc4VciException.CredentialVerificationFailed(
                reason = "issuer response contained no 'credential'",
                credentialIssuer = expectedIssuer,
            )
        }
        return try {
            when (raw) {
                is JsonObject -> raw.toCredential()
                is JsonPrimitive -> {
                    if (!raw.isString || raw.content.isBlank()) {
                        throw Oidc4VciException.CredentialVerificationFailed(
                            reason = "compact 'credential' value must be a non-empty string",
                            credentialIssuer = expectedIssuer,
                        )
                    }
                    val compactBytes = raw.content.toByteArray(Charsets.UTF_8).size
                    if (compactBytes > org.trustweave.credential.internal.SecurityConstants.MAX_CREDENTIAL_SIZE_BYTES) {
                        throw Oidc4VciException.CredentialVerificationFailed(
                            reason = "compact credential exceeds maximum size limit ($compactBytes bytes)",
                            credentialIssuer = expectedIssuer,
                        )
                    }
                    raw.content.fromJwt()
                }
                else -> throw Oidc4VciException.CredentialVerificationFailed(
                    reason = "unsupported 'credential' representation: ${raw::class.simpleName}",
                    credentialIssuer = expectedIssuer,
                )
            }
        } catch (e: Oidc4VciException) {
            throw e
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            throw Oidc4VciException.CredentialVerificationFailed(
                reason = "failed to parse issued credential: ${e.message}",
                credentialIssuer = expectedIssuer,
                cause = e,
            )
        }
    }

    /**
     * Polls the deferred credential endpoint to retrieve a credential whose issuance
     * was deferred by the issuer.
     *
     * OID4VCI v1.0 §9 — POST `{"transaction_id": "..."}` to `deferredCredentialEndpoint`.
     *
     * @param request Deferred credential request containing the transaction ID and access token
     * @return Issue result (credential will be non-null if the issuer has completed issuance)
     */
    suspend fun pollDeferredCredential(request: DeferredCredentialRequest): Oidc4VciIssueResult =
        withContext(Dispatchers.IO) {
            val issuerMetadata =
                metadata ?: throw Oidc4VciException.MetadataFetchFailed(
                    credentialIssuer = credentialIssuerUrl,
                    reason = "Issuer metadata not loaded — call fetchCredentialIssuerMetadata first",
                )

            val deferredEndpoint =
                issuerMetadata.deferredCredentialEndpoint
                    ?: throw Oidc4VciException.CredentialRequestFailed(
                        reason = "Issuer does not support deferred credential endpoint",
                        credentialIssuer = credentialIssuerUrl,
                    )

            val requestBody =
                buildJsonObject {
                    put("transaction_id", request.transactionId)
                }
            val body =
                json
                    .encodeToString(JsonObject.serializer(), requestBody)
                    .toRequestBody("application/json".toMediaType())

            val httpRequest =
                Request
                    .Builder()
                    .url(deferredEndpoint)
                    .post(body)
                    .addHeader("Authorization", "Bearer ${request.accessToken}")
                    .addHeader("Content-Type", "application/json")
                    .build()

            val responseBody =
                httpClient.newCall(httpRequest).execute().use { response ->
                    val rawBody =
                        readBoundedBody(response) { reason ->
                            Oidc4VciException.CredentialRequestFailed(
                                reason = reason,
                                credentialIssuer = deferredEndpoint,
                            )
                        } ?: throw Oidc4VciException.CredentialRequestFailed(
                            reason = "Empty response body from deferred credential endpoint",
                            credentialIssuer = deferredEndpoint,
                        )

                    if (!response.isSuccessful) {
                        throw Oidc4VciException.CredentialRequestFailed(
                            reason = "HTTP ${response.code}: ${summarizeUpstreamBody(rawBody)}",
                            credentialIssuer = deferredEndpoint,
                        )
                    }
                    rawBody
                }

            val rawResponse = json.parseToJsonElement(responseBody).jsonObject
            val credentialResponse = rawResponse.toMap()
            val newTransactionId = credentialResponse["transaction_id"] as? String

            // The issuer either keeps deferring (transaction_id echoed back) or has now returned the
            // credential. A returned credential goes through the same fail-closed verification as
            // immediate issuance - it is never handed back unverified.
            val rawCredential = rawResponse["credential"]
            val verifiedCredential =
                if (rawCredential == null || rawCredential is JsonNull) {
                    null
                } else {
                    val expectedIssuer =
                        request.issuerDid
                            ?: throw Oidc4VciException.CredentialVerificationFailed(
                                reason =
                                    "deferred endpoint returned a credential but the request carries " +
                                        "no issuerDid to verify it against",
                                credentialIssuer = deferredEndpoint,
                            )
                    val expectedHolder =
                        request.holderDid
                            ?: throw Oidc4VciException.CredentialVerificationFailed(
                                reason =
                                    "deferred endpoint returned a credential but the request carries " +
                                        "no holderDid to verify it against",
                                credentialIssuer = deferredEndpoint,
                            )
                    verifyIssuedCredential(
                        response = rawResponse,
                        expectedIssuer = expectedIssuer,
                        holderDid = expectedHolder,
                    )
                }

            Oidc4VciIssueResult(
                issueId = UUID.randomUUID().toString(),
                credential = verifiedCredential,
                transactionId = newTransactionId,
                credentialResponse = credentialResponse,
            )
        }

    /**
     * Sends a credential lifecycle notification to the issuer's notification endpoint.
     *
     * OID4VCI v1.0 §10 — POST notification JSON with `Authorization: Bearer <token>`.
     *
     * @param accessToken Bearer token for the notification request
     * @param notification Notification payload
     */
    suspend fun sendNotification(
        accessToken: String,
        notification: Oidc4VciNotification,
    ): Unit =
        withContext(Dispatchers.IO) {
            val issuerMetadata =
                metadata ?: throw Oidc4VciException.MetadataFetchFailed(
                    credentialIssuer = credentialIssuerUrl,
                    reason = "Issuer metadata not loaded — call fetchCredentialIssuerMetadata first",
                )

            val notificationEndpoint =
                issuerMetadata.notificationEndpoint
                    ?: throw Oidc4VciException.CredentialRequestFailed(
                        reason = "Issuer does not support notification endpoint",
                        credentialIssuer = credentialIssuerUrl,
                    )

            val notificationJson = json.encodeToString(Oidc4VciNotification.serializer(), notification)
            val body = notificationJson.toRequestBody("application/json".toMediaType())

            val request =
                Request
                    .Builder()
                    .url(notificationEndpoint)
                    .post(body)
                    .addHeader("Authorization", "Bearer $accessToken")
                    .addHeader("Content-Type", "application/json")
                    .build()

            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val responseBody =
                        readBoundedBody(response) { reason ->
                            Oidc4VciException.CredentialRequestFailed(
                                reason = reason,
                                credentialIssuer = notificationEndpoint,
                            )
                        } ?: ""
                    throw Oidc4VciException.CredentialRequestFailed(
                        reason = "Notification endpoint returned HTTP ${response.code}: ${summarizeUpstreamBody(responseBody)}",
                        credentialIssuer = notificationEndpoint,
                    )
                }
            }
        }

    /**
     * Issues multiple credentials in a single request via the batch credential endpoint.
     *
     * OID4VCI v1.0 §8 — POST `{"credential_requests": [...]}` to `batchCredentialEndpoint`.
     * Each entry in the response is either an immediate credential or a deferred `transaction_id`.
     *
     * @param request Batch credential request with per-credential request payloads and an access token
     * @return Batch credential response; inspect each item to determine immediate vs deferred
     */
    suspend fun issueBatchCredentials(request: BatchCredentialRequest): BatchCredentialResponse =
        withContext(Dispatchers.IO) {
            val issuerMetadata =
                metadata ?: throw Oidc4VciException.MetadataFetchFailed(
                    credentialIssuer = credentialIssuerUrl,
                    reason = "Issuer metadata not loaded — call fetchCredentialIssuerMetadata first",
                )

            val batchEndpoint =
                issuerMetadata.batchCredentialEndpoint
                    ?: throw Oidc4VciException.CredentialRequestFailed(
                        reason = "Issuer does not advertise a batch_credential_endpoint",
                        credentialIssuer = credentialIssuerUrl,
                    )

            // Build the batch request body: {"credential_requests": [...]}
            val credentialRequestsJson =
                JsonArray(
                    request.credentialRequests.map { credRequest ->
                        buildJsonObject {
                            put("format", "vc+sd-jwt")
                            put(
                                "credential_definition",
                                buildJsonObject {
                                    put("type", JsonArray(credRequest.credentialTypes.map { JsonPrimitive(it) }))
                                },
                            )
                        }
                    },
                )
            val batchBody =
                buildJsonObject {
                    put("credential_requests", credentialRequestsJson)
                }

            val requestBody =
                json
                    .encodeToString(JsonObject.serializer(), batchBody)
                    .toRequestBody("application/json".toMediaType())

            val httpRequest =
                Request
                    .Builder()
                    .url(batchEndpoint)
                    .post(requestBody)
                    .addHeader("Authorization", "Bearer ${request.accessToken}")
                    .addHeader("Content-Type", "application/json")
                    .build()

            val responseBody =
                httpClient.newCall(httpRequest).execute().use { response ->
                    val rawBody =
                        readBoundedBody(response) { reason ->
                            Oidc4VciException.CredentialRequestFailed(
                                reason = reason,
                                credentialIssuer = batchEndpoint,
                            )
                        } ?: throw Oidc4VciException.CredentialRequestFailed(
                            reason = "Empty response body from batch credential endpoint",
                            credentialIssuer = batchEndpoint,
                        )

                    if (!response.isSuccessful) {
                        throw Oidc4VciException.CredentialRequestFailed(
                            reason = "HTTP ${response.code}: ${summarizeUpstreamBody(rawBody)}",
                            credentialIssuer = batchEndpoint,
                        )
                    }
                    rawBody
                }

            val batchResponse = json.parseToJsonElement(responseBody).jsonObject
            val credentialResponsesArray =
                batchResponse["credential_responses"]?.jsonArray
                    ?: throw Oidc4VciException.CredentialRequestFailed(
                        reason = "Missing credential_responses in batch response",
                        credentialIssuer = batchEndpoint,
                    )

            val items =
                credentialResponsesArray.map { element ->
                    val obj = element.jsonObject
                    val transactionId = obj["transaction_id"]?.jsonPrimitive?.contentOrNull
                    BatchCredentialResponseItem(
                        credential = null, // caller is responsible for parsing the credential JWT/JSON
                        transactionId = transactionId,
                    )
                }

            BatchCredentialResponse(credentialResponses = items)
        }

    /**
     * Resolves the token endpoint for a credential issuer (OID4VCI v1.0 §6).
     *
     * Resolution order:
     * 1. Inline `token_endpoint` in the credential issuer metadata — non-standard but kept
     *    for backward compatibility with issuers that advertise it directly.
     * 2. The first entry of `authorization_servers` (falling back to the legacy singular
     *    `authorization_server`): fetch its RFC 8414 metadata from
     *    `{as}/.well-known/oauth-authorization-server` and use its `token_endpoint`.
     * 3. Neither available → [Oidc4VciException.TokenEndpointResolutionFailed].
     *
     * **Security:** both the authorization-server URL and any token endpoint (inline or
     * AS-resolved) must satisfy the https-or-loopback policy — the token request carries
     * the pre-authorized code and the holder's `tx_code` PIN, so it must never be steered
     * to a cleartext or link-local/metadata endpoint by attacker-supplied metadata.
     * The AS-resolved endpoint is validated *before* it is cached.
     */
    private fun resolveTokenEndpoint(issuerMetadata: CredentialIssuerMetadata): String {
        issuerMetadata.tokenEndpoint?.let { inlineEndpoint ->
            requireHttpsOrLoopback(inlineEndpoint) { reason ->
                Oidc4VciException.TokenEndpointResolutionFailed(
                    credentialIssuer = issuerMetadata.credentialIssuer,
                    reason = "Inline token_endpoint '$inlineEndpoint' $reason",
                )
            }
            return inlineEndpoint
        }
        resolvedTokenEndpoint?.let { return it }

        val authorizationServer =
            issuerMetadata.authorizationServers?.firstOrNull()
                ?: issuerMetadata.authorizationServer
                ?: throw Oidc4VciException.TokenEndpointResolutionFailed(
                    credentialIssuer = issuerMetadata.credentialIssuer,
                    reason = "Issuer metadata carries neither 'token_endpoint' nor 'authorization_servers'",
                )

        val asMetadata = fetchAuthorizationServerMetadata(authorizationServer)
        val tokenEndpoint =
            asMetadata.tokenEndpoint
                ?: throw Oidc4VciException.TokenEndpointResolutionFailed(
                    credentialIssuer = issuerMetadata.credentialIssuer,
                    reason = "Authorization server metadata at '$authorizationServer' has no 'token_endpoint'",
                )

        requireHttpsOrLoopback(tokenEndpoint) { reason ->
            Oidc4VciException.TokenEndpointResolutionFailed(
                credentialIssuer = issuerMetadata.credentialIssuer,
                reason =
                    "token_endpoint '$tokenEndpoint' resolved from authorization server " +
                        "'$authorizationServer' $reason",
            )
        }

        resolvedTokenEndpoint = tokenEndpoint
        return tokenEndpoint
    }

    /**
     * Fetches OAuth 2.0 Authorization Server Metadata (RFC 8414) for [authorizationServer].
     *
     * **Security:**
     * - The authorization-server URL must satisfy the https-or-loopback policy *before*
     *   any network call — `authorization_servers` is attacker-suppliable via offer QR codes.
     * - The returned metadata's `issuer` MUST equal the URL the metadata was requested for
     *   (RFC 8414 §3.3, modulo trailing-slash normalization) — the standard defense against
     *   authorization-server mix-up attacks.
     */
    private fun fetchAuthorizationServerMetadata(authorizationServer: String): AuthorizationServerMetadata {
        requireHttpsOrLoopback(authorizationServer) { reason ->
            Oidc4VciException.TokenEndpointResolutionFailed(
                credentialIssuer = authorizationServer,
                reason = "Authorization server URL $reason",
            )
        }

        val request =
            Request
                .Builder()
                .url(authorizationServerMetadataUrl(authorizationServer))
                .get()
                .build()

        val body =
            httpClient.newCall(request).execute().use { response ->
                val rawBody =
                    readBoundedBody(response) { reason ->
                        Oidc4VciException.TokenEndpointResolutionFailed(
                            credentialIssuer = authorizationServer,
                            reason = reason,
                        )
                    } ?: throw Oidc4VciException.TokenEndpointResolutionFailed(
                        credentialIssuer = authorizationServer,
                        reason = "Empty response body from authorization server metadata endpoint",
                    )

                if (!response.isSuccessful) {
                    throw Oidc4VciException.TokenEndpointResolutionFailed(
                        credentialIssuer = authorizationServer,
                        reason = "Authorization server metadata fetch failed: HTTP ${response.code}: ${summarizeUpstreamBody(rawBody)}",
                    )
                }
                rawBody
            }

        val asMetadata =
            try {
                json.decodeFromString<AuthorizationServerMetadata>(body)
            } catch (e: Exception) {
                throw Oidc4VciException.TokenEndpointResolutionFailed(
                    credentialIssuer = authorizationServer,
                    reason = "Authorization server metadata is not valid JSON: ${e.message}",
                    cause = e,
                )
            }

        // RFC 8414 §3.3: the metadata's issuer must be identical to the authorization
        // server URL the metadata was retrieved for (mix-up attack defense).
        if (asMetadata.issuer?.trimEnd('/') != authorizationServer.trimEnd('/')) {
            throw Oidc4VciException.TokenEndpointResolutionFailed(
                credentialIssuer = authorizationServer,
                reason =
                    "RFC 8414 issuer mismatch: metadata 'issuer' is " +
                        "'${asMetadata.issuer ?: "absent"}' but the metadata was requested for " +
                        "'$authorizationServer'",
            )
        }

        return asMetadata
    }

    /**
     * Builds the RFC 8414 §3.1 well-known metadata URL for [authorizationServer]:
     * the well-known segment is inserted *between host and path*, e.g. issuer
     * `https://host/tenant` → `https://host/.well-known/oauth-authorization-server/tenant`
     * (NOT appended after the path).
     */
    private fun authorizationServerMetadataUrl(authorizationServer: String): String {
        val uri = java.net.URI(authorizationServer)
        val pathSuffix = uri.rawPath?.trimEnd('/').orEmpty()
        return "${uri.scheme}://${uri.rawAuthority}/.well-known/oauth-authorization-server$pathSuffix"
    }

    /**
     * Exchanges authorization code for access token.
     */
    private suspend fun exchangeAuthorizationCodeForToken(
        authorizationCode: String,
        redirectUri: String,
        codeVerifier: String?,
        tokenEndpoint: String,
    ): TokenResponse {
        val requestBody =
            FormBody
                .Builder()
                .add("grant_type", "authorization_code")
                .add("code", authorizationCode)
                .add("redirect_uri", redirectUri)
                .apply { codeVerifier?.let { add("code_verifier", it) } }
                .build()

        return executeTokenRequest(tokenEndpoint, requestBody)
    }

    /**
     * Exchanges a pre-authorized code for an access token (OID4VCI v1.0 §6.1).
     *
     * Sends `grant_type=urn:ietf:params:oauth:grant-type:pre-authorized_code` with the
     * `pre-authorized_code` from the credential offer and the holder-supplied `tx_code`
     * value when the offer required one (§4.1.1).
     */
    private suspend fun exchangePreAuthorizedCodeForToken(
        preAuthorizedCode: String,
        txCodeValue: String?,
        tokenEndpoint: String,
    ): TokenResponse {
        val requestBody =
            FormBody
                .Builder()
                .add("grant_type", PRE_AUTHORIZED_CODE_GRANT_TYPE)
                .add("pre-authorized_code", preAuthorizedCode)
                .apply { txCodeValue?.let { add("tx_code", it) } }
                .build()

        return executeTokenRequest(tokenEndpoint, requestBody)
    }

    /**
     * POSTs a token request and parses `access_token` + optional `c_nonce` from the response.
     */
    private fun executeTokenRequest(
        tokenEndpoint: String,
        requestBody: FormBody,
    ): TokenResponse {
        val request =
            Request
                .Builder()
                .url(tokenEndpoint)
                .post(requestBody)
                .addHeader("Content-Type", "application/x-www-form-urlencoded")
                .build()

        val body =
            httpClient.newCall(request).execute().use { response ->
                val rawBody =
                    readBoundedBody(response) { reason ->
                        Oidc4VciException.TokenExchangeFailed(
                            reason = reason,
                            credentialIssuer = tokenEndpoint,
                        )
                    } ?: throw Oidc4VciException.TokenExchangeFailed(
                        reason = "Empty response body",
                        credentialIssuer = tokenEndpoint,
                    )

                if (!response.isSuccessful) {
                    throw Oidc4VciException.TokenExchangeFailed(
                        reason = "HTTP ${response.code}: ${summarizeUpstreamBody(rawBody)}",
                        credentialIssuer = tokenEndpoint,
                        cause = null,
                    )
                }
                rawBody
            }

        val tokenResponse = json.parseToJsonElement(body).jsonObject

        val accessToken =
            tokenResponse["access_token"]?.jsonPrimitive?.content
                ?: throw Oidc4VciException.TokenExchangeFailed(
                    reason = "Missing access_token in token response",
                    credentialIssuer = tokenEndpoint,
                )

        return TokenResponse(
            accessToken = accessToken,
            cNonce = tokenResponse["c_nonce"]?.jsonPrimitive?.contentOrNull,
        )
    }

    /**
     * Extracts the pre-authorized code from a credential offer's grants map
     * (`grants["urn:ietf:params:oauth:grant-type:pre-authorized_code"]["pre-authorized_code"]`).
     */
    private fun extractPreAuthorizedCode(grants: Map<String, Any?>): String? =
        when (val grant = grants[PRE_AUTHORIZED_CODE_GRANT_TYPE]) {
            is String -> grant
            is Map<*, *> -> grant["pre-authorized_code"] as? String
            is JsonObject -> (grant["pre-authorized_code"] as? JsonPrimitive)?.contentOrNull
            is JsonPrimitive -> grant.contentOrNull
            else -> null
        }

    /**
     * Creates credential request payload with proof of possession.
     */
    private suspend fun createCredentialRequestPayload(
        credentialTypes: List<String>,
        holderDid: String,
        keyId: String,
        audience: String,
        cNonce: String?,
    ): JsonObject {
        // Create proof of possession (JWT) signed with the holder's key
        val proofJwt = createProofOfPossessionJwt(holderDid, keyId, audience, cNonce)

        return buildJsonObject {
            put("format", "ldp_vc")
            put(
                "credential_definition",
                buildJsonObject {
                    put("type", JsonArray(credentialTypes.map { JsonPrimitive(it) }))
                },
            )
            put(
                "proof",
                buildJsonObject {
                    put("proof_type", "jwt")
                    put("jwt", proofJwt)
                },
            )
        }
    }

    /**
     * Creates a proof of possession JWT (OID4VCI v1.0 §7.2.1.1).
     *
     * The `nonce` claim carries the `c_nonce` issued by the token endpoint (or the most recent
     * one returned by the credential endpoint); the `aud` claim is the credential issuer
     * identifier. The JOSE `alg` is `EdDSA` (RFC 8037) for Ed25519 keys.
     */
    private suspend fun createProofOfPossessionJwt(
        holderDid: String,
        keyId: String,
        audience: String,
        cNonce: String?,
    ): String {
        val alg =
            when (val pub = kms.getPublicKey(KeyId(keyId))) {
                is org.trustweave.kms.results.GetPublicKeyResult.Success ->
                    when (pub.keyHandle.algorithm.uppercase()) {
                        "ED25519", "EDDSA" -> "EdDSA"
                        "P-256", "P256", "ES256" -> "ES256"
                        "P-384", "P384", "ES384" -> "ES384"
                        "P-521", "P521", "ES512" -> "ES512"
                        "SECP256K1", "ES256K" -> "ES256K"
                        else -> "EdDSA"
                    }
                else -> "EdDSA"
            }
        val kid =
            if (keyId.contains("#") || !holderDid.startsWith("did:")) {
                keyId
            } else {
                "$holderDid#$keyId"
            }
        // Create JWT header
        val header =
            buildJsonObject {
                put("alg", alg)
                put("typ", "openid4vci-proof+jwt")
                put("kid", kid)
            }

        // Create JWT payload
        val now = System.currentTimeMillis() / 1000
        val payload =
            buildJsonObject {
                put("iss", holderDid)
                put("aud", audience)
                put("iat", now)
                put("exp", now + 3600) // 1 hour expiration
                cNonce?.let { put("nonce", it) }
            }

        // Encode header and payload
        val headerBase64 =
            Base64
                .getUrlEncoder()
                .withoutPadding()
                .encodeToString(json.encodeToString(JsonObject.serializer(), header).toByteArray(Charsets.UTF_8))
        val payloadBase64 =
            Base64
                .getUrlEncoder()
                .withoutPadding()
                .encodeToString(json.encodeToString(JsonObject.serializer(), payload).toByteArray(Charsets.UTF_8))

        // Sign JWT (in production, use KMS to sign)
        val signingInput = "$headerBase64.$payloadBase64".toByteArray(Charsets.UTF_8)
        val signResult = kms.sign(KeyId(keyId), signingInput)
        val rawSignature =
            when (signResult) {
                is SignResult.Success -> signResult.signature
                is SignResult.Failure.KeyNotFound -> throw IllegalStateException("KMS signing failed: Key not found: ${signResult.keyId}")
                is SignResult.Failure.UnsupportedAlgorithm -> throw IllegalStateException(
                    "KMS signing failed: Unsupported algorithm: ${signResult.reason ?: "Algorithm ${signResult.requestedAlgorithm} not compatible with ${signResult.keyAlgorithm}"}",
                )
                is SignResult.Failure.Error -> throw IllegalStateException("KMS signing failed: ${signResult.reason}")
            }
        val signature = ensureJwsSignatureFormat(rawSignature, alg)
        val signatureBase64 =
            Base64
                .getUrlEncoder()
                .withoutPadding()
                .encodeToString(signature)

        return "$headerBase64.$payloadBase64.$signatureBase64"
    }

    /**
     * Transcodes ECDSA ASN.1 DER signatures to IEEE P1363 (`r || s`) as required by RFC 7518 §3.4.
     * Signatures already in P1363 form (and non-ECDSA algorithms such as EdDSA/RS256) pass through.
     */
    private fun ensureJwsSignatureFormat(
        signature: ByteArray,
        jwsAlg: String,
    ): ByteArray {
        val fieldSize =
            when (jwsAlg.uppercase()) {
                "ES256", "ES256K" -> 32
                "ES384" -> 48
                "ES512" -> 66
                else -> return signature
            }
        val expectedLength = fieldSize * 2
        return when {
            signature.size == expectedLength -> signature
            org.trustweave.kms.util.EcdsaSignatureCodec
                .isDer(signature) ->
                org.trustweave.kms.util.EcdsaSignatureCodec
                    .derToP1363(signature, fieldSize)
            else ->
                throw IllegalStateException(
                    "ECDSA signature for $jwsAlg is neither IEEE P1363 ($expectedLength bytes) " +
                        "nor ASN.1 DER (got ${signature.size} bytes)",
                )
        }
    }

    /**
     * Requests credential from issuer endpoint.
     */
    private suspend fun requestCredentialFromIssuer(
        credentialEndpoint: String,
        accessToken: String,
        credentialRequest: JsonObject,
    ): IssuerResponse {
        val requestBody =
            json
                .encodeToString(JsonObject.serializer(), credentialRequest)
                .toRequestBody("application/json".toMediaType())

        val request =
            Request
                .Builder()
                .url(credentialEndpoint)
                .post(requestBody)
                .addHeader("Authorization", "Bearer $accessToken")
                .addHeader("Content-Type", "application/json")
                .build()

        val body =
            httpClient.newCall(request).execute().use { response ->
                val rawBody =
                    readBoundedBody(response) { reason ->
                        Oidc4VciException.CredentialRequestFailed(
                            reason = reason,
                            credentialIssuer = credentialEndpoint,
                        )
                    } ?: throw Oidc4VciException.CredentialRequestFailed(
                        reason = "Empty response body",
                        credentialIssuer = credentialEndpoint,
                    )

                if (!response.isSuccessful) {
                    // OID4VCI v1.0 §7.3.1: an invalid_proof error may carry a fresh c_nonce the
                    // wallet must use for its next proof of possession. Only that specific error
                    // code triggers a retry — a stray c_nonce in an unrelated error response
                    // (e.g. HTTP 500) must not.
                    val errorJson = runCatching { json.parseToJsonElement(rawBody).jsonObject }.getOrNull()
                    val errorCode = errorJson?.get("error")?.jsonPrimitive?.contentOrNull
                    val freshNonce = errorJson?.get("c_nonce")?.jsonPrimitive?.contentOrNull
                    if (errorCode == "invalid_proof" && freshNonce != null) {
                        throw FreshNonceRequired(freshNonce, "HTTP ${response.code}: ${summarizeUpstreamBody(rawBody)}")
                    }
                    throw Oidc4VciException.CredentialRequestFailed(
                        reason = "HTTP ${response.code}: ${summarizeUpstreamBody(rawBody)}",
                        credentialIssuer = credentialEndpoint,
                    )
                }
                rawBody
            }

        val credentialResponse = json.parseToJsonElement(body).jsonObject

        return IssuerResponse(raw = credentialResponse, native = credentialResponse.toMap())
    }

    /**
     * Builds a credential offer URI (OID4VCI v1.0 §4.1).
     *
     * The offer is a single URL-encoded JSON object carried in the `credential_offer`
     * query parameter:
     * `openid-credential-offer://?credential_offer=%7B%22credential_issuer%22...%7D`
     *
     * When [txCode] is non-null it is embedded in the pre-authorized code grant object
     * (`grants["urn:ietf:params:oauth:grant-type:pre-authorized_code"].tx_code`, §4.1.1).
     */
    private fun buildCredentialOfferUri(
        credentialIssuer: String,
        credentialTypes: List<String>,
        grants: Map<String, Any?>,
        txCode: TxCode? = null,
    ): String {
        val grantsJson =
            buildMap<String, JsonElement> {
                grants.forEach { (key, value) -> put(key, anyToJsonElement(value)) }
                if (txCode != null) {
                    val txCodeJson = json.encodeToJsonElement(TxCode.serializer(), txCode)
                    val preAuthGrant = (get(PRE_AUTHORIZED_CODE_GRANT_TYPE) as? JsonObject) ?: JsonObject(emptyMap())
                    put(PRE_AUTHORIZED_CODE_GRANT_TYPE, JsonObject(preAuthGrant + ("tx_code" to txCodeJson)))
                }
            }

        val offerJson =
            buildJsonObject {
                put("credential_issuer", credentialIssuer)
                put("credential_configuration_ids", JsonArray(credentialTypes.map { JsonPrimitive(it) }))
                if (grantsJson.isNotEmpty()) {
                    put("grants", JsonObject(grantsJson))
                }
            }

        val encodedOffer =
            URLEncoder.encode(
                Json.encodeToString(JsonObject.serializer(), offerJson),
                "UTF-8",
            )
        return "openid-credential-offer://?credential_offer=$encodedOffer"
    }

    /**
     * Parses a credential offer URI (OID4VCI v1.0 §4.1) — the symmetric counterpart of
     * [createCredentialOffer]'s URI generation.
     *
     * Supports both offer-by-value (`credential_offer=<url-encoded JSON>`) and
     * offer-by-reference (`credential_offer_uri=<https URL>`, fetched via HTTP GET).
     *
     * The parsed offer is registered so it can be used with [createCredentialRequest].
     *
     * **Security:** one service instance is bound to one credential issuer
     * ([credentialIssuerUrl]). An offer whose `credential_issuer` names a *different*
     * issuer is rejected (modulo trailing-slash normalization) — otherwise an
     * attacker-supplied QR code could poison this instance's pinned metadata and
     * token-endpoint caches with endpoints belonging to another issuer.
     *
     * @param offerUri Offer URI, e.g. from a scanned QR code
     * @return The parsed (and registered) [Oidc4VciOffer]
     */
    suspend fun parseCredentialOfferUri(offerUri: String): Oidc4VciOffer =
        withContext(Dispatchers.IO) {
            val queryParams = parseQueryParameters(offerUri.substringAfter("?", ""))

            val offerJsonString =
                queryParams["credential_offer"]
                    ?: queryParams["credential_offer_uri"]?.let { fetchCredentialOfferByReference(it) }
                    ?: throw Oidc4VciException.OfferParseFailed(
                        offerUri = offerUri,
                        reason = "Missing 'credential_offer' or 'credential_offer_uri' query parameter",
                    )

            val offerJson =
                runCatching {
                    Json.parseToJsonElement(offerJsonString).jsonObject
                }.getOrElse {
                    throw Oidc4VciException.OfferParseFailed(
                        offerUri = offerUri,
                        reason = "credential_offer is not a valid JSON object: ${it.message}",
                    )
                }

            val credentialIssuer =
                offerJson["credential_issuer"]?.jsonPrimitive?.contentOrNull
                    ?: throw Oidc4VciException.OfferParseFailed(
                        offerUri = offerUri,
                        reason = "Missing 'credential_issuer' in credential_offer",
                    )

            // Cross-issuer cache guard: this instance's metadata / resolvedTokenEndpoint
            // caches are pinned to credentialIssuerUrl. Registering an offer for another
            // issuer would let those pinned caches serve the wrong issuer's endpoints
            // (token-endpoint confusion). One service instance == one issuer.
            if (credentialIssuer.trimEnd('/') != credentialIssuerUrl.trimEnd('/')) {
                throw Oidc4VciException.OfferParseFailed(
                    offerUri = offerUri,
                    reason =
                        "credential_offer is for issuer '$credentialIssuer' but this service " +
                            "instance is configured for '$credentialIssuerUrl'; cross-issuer offers " +
                            "are rejected",
                )
            }

            val credentialConfigurationIds =
                offerJson["credential_configuration_ids"]
                    ?.jsonArray
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    ?: emptyList()

            val grantsJson = offerJson["grants"] as? JsonObject
            val txCode =
                (grantsJson?.get(PRE_AUTHORIZED_CODE_GRANT_TYPE) as? JsonObject)
                    ?.get("tx_code")
                    ?.let { element ->
                        runCatching {
                            json.decodeFromJsonElement(TxCode.serializer(), element)
                        }.getOrNull()
                    }

            val offer =
                Oidc4VciOffer(
                    offerId = UUID.randomUUID().toString(),
                    credentialIssuer = credentialIssuer,
                    credentialTypes = credentialConfigurationIds,
                    offerUri = offerUri,
                    grants = grantsJson?.toMap() ?: emptyMap(),
                    txCode = txCode,
                )

            offers[offer.offerId] = offer
            offer
        }

    /**
     * Fetches a credential offer JSON document by reference (`credential_offer_uri`).
     *
     * Only `https` URIs are accepted; plain `http` is allowed exclusively for loopback
     * hosts (`localhost`, `127.0.0.1`, `::1`) to support local development and tests.
     * This prevents a malicious offer from steering the wallet to cleartext or
     * link-local/metadata endpoints (e.g. `http://169.254.169.254/...`).
     */
    private fun fetchCredentialOfferByReference(credentialOfferUri: String): String {
        requireHttpsOfferUri(credentialOfferUri)

        val request =
            try {
                Request
                    .Builder()
                    .url(credentialOfferUri)
                    .get()
                    .build()
            } catch (e: IllegalArgumentException) {
                // OkHttp rejects non-HTTP(S) or otherwise malformed URLs with an IAE —
                // surface it as a typed parse failure instead of a raw runtime exception.
                throw Oidc4VciException.OfferParseFailed(
                    offerUri = credentialOfferUri,
                    reason = "Invalid credential_offer_uri: ${e.message}",
                    cause = e,
                )
            }

        return httpClient.newCall(request).execute().use { response ->
            val body =
                readBoundedBody(response) { reason ->
                    Oidc4VciException.OfferParseFailed(
                        offerUri = credentialOfferUri,
                        reason = reason,
                    )
                } ?: throw Oidc4VciException.OfferParseFailed(
                    offerUri = credentialOfferUri,
                    reason = "Empty response body from credential_offer_uri",
                )

            if (!response.isSuccessful) {
                throw Oidc4VciException.OfferParseFailed(
                    offerUri = credentialOfferUri,
                    reason = "HTTP ${response.code}: ${summarizeUpstreamBody(body)}",
                )
            }

            body
        }
    }

    /**
     * Enforces the https-only policy for `credential_offer_uri` (http allowed for loopback).
     *
     * @throws Oidc4VciException.OfferParseFailed when the URI is malformed, uses a
     *   non-http(s) scheme, or uses http against a non-loopback host
     */
    private fun requireHttpsOfferUri(credentialOfferUri: String) =
        requireHttpsOrLoopback(credentialOfferUri) { reason ->
            Oidc4VciException.OfferParseFailed(
                offerUri = credentialOfferUri,
                reason = "credential_offer_uri $reason",
            )
        }

    /**
     * Enforces the https-or-loopback URL policy: `https` is always allowed; plain `http`
     * is allowed exclusively for loopback hosts (`localhost`, `127.0.0.1`, `::1`) to
     * support local development and tests. Everything else — including non-http(s)
     * schemes and malformed URIs — is a violation.
     *
     * This protects every URL an attacker can steer via offer QR codes or fetched
     * metadata (credential_offer_uri, authorization server URLs, token endpoints) from
     * pointing at cleartext or link-local/metadata endpoints (e.g. `http://169.254.169.254/`).
     *
     * @param onViolation builds the *typed* exception to throw; receives a human-readable
     *   reason fragment (e.g. "must use https (got scheme 'http'); ...")
     */
    private inline fun requireHttpsOrLoopback(
        url: String,
        onViolation: (reason: String) -> Oidc4VciException,
    ) {
        val violation = httpsOrLoopbackViolation(url) ?: return
        throw onViolation(violation)
    }

    /**
     * Returns the policy-violation reason for [url], or `null` when the URL satisfies
     * the https-or-loopback policy. Performs no network I/O (IP literals are checked
     * without DNS resolution).
     */
    private fun httpsOrLoopbackViolation(url: String): String? {
        val uri =
            runCatching { java.net.URI(url) }.getOrElse {
                return "is not a valid URI: ${it.message}"
            }
        val scheme = uri.scheme?.lowercase()
        if (scheme == "https") return null
        if (scheme == "http" && isLoopbackHost(uri.host?.lowercase())) return null
        return "must use https (got scheme '${scheme ?: "none"}'); " +
            "plain http is only allowed for localhost/127.0.0.1"
    }

    /** `true` only for `localhost` or a loopback IP *literal*; never resolves DNS. */
    private fun isLoopbackHost(host: String?): Boolean =
        org.trustweave.core.net.HttpUrlPolicy
            .isLoopbackHost(host)

    /**
     * Parses query parameters from a URL query string.
     */
    private fun parseQueryParameters(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()

        return query.split("&").associate { param ->
            val parts = param.split("=", limit = 2)
            val key = URLDecoder.decode(parts[0], "UTF-8")
            val value = if (parts.size > 1) URLDecoder.decode(parts[1], "UTF-8") else ""
            key to value
        }
    }

    /**
     * Converts an arbitrary grants value into a [JsonElement] for offer serialization.
     */
    private fun anyToJsonElement(value: Any?): JsonElement =
        when (value) {
            null -> JsonNull
            is JsonElement -> value
            is String -> JsonPrimitive(value)
            is Number -> JsonPrimitive(value)
            is Boolean -> JsonPrimitive(value)
            is Map<*, *> -> JsonObject(value.entries.associate { (k, v) -> k.toString() to anyToJsonElement(v) })
            is List<*> -> JsonArray(value.map { anyToJsonElement(it) })
            else -> JsonPrimitive(value.toString())
        }

    /**
     * Fetches credential issuer metadata.
     *
     * @param credentialIssuerUrl Credential issuer URL
     * @return Credential issuer metadata
     */
    suspend fun fetchCredentialIssuerMetadata(credentialIssuerUrl: String): CredentialIssuerMetadata =
        withContext(Dispatchers.IO) {
            requireHttpsOrLoopback(credentialIssuerUrl) { reason ->
                Oidc4VciException.MetadataFetchFailed(
                    credentialIssuer = credentialIssuerUrl,
                    reason = "credential_issuer $reason",
                )
            }
            val metadataUrl = credentialIssuerMetadataUrl(credentialIssuerUrl)
            val request =
                Request
                    .Builder()
                    .url(metadataUrl)
                    .get()
                    .build()

            val body =
                httpClient.newCall(request).execute().use { response ->
                    val rawBody =
                        readBoundedBody(response) { reason ->
                            Oidc4VciException.MetadataFetchFailed(
                                credentialIssuer = credentialIssuerUrl,
                                reason = reason,
                            )
                        } ?: throw Oidc4VciException.MetadataFetchFailed(
                            credentialIssuer = credentialIssuerUrl,
                            reason = "Empty response body",
                        )

                    if (!response.isSuccessful) {
                        throw Oidc4VciException.MetadataFetchFailed(
                            credentialIssuer = credentialIssuerUrl,
                            reason = "HTTP ${response.code}: ${summarizeUpstreamBody(rawBody)}",
                        )
                    }
                    rawBody
                }

            json.decodeFromString<CredentialIssuerMetadata>(body)
        }

    /**
     * Builds the RFC 8615 / OID4VCI v1.0 §11.2.2 well-known credential issuer metadata URL:
     * inserts `/.well-known/openid-credential-issuer` between host and path when the issuer URL
     * has a path component (e.g. `https://host/tenant` → `https://host/.well-known/openid-credential-issuer/tenant`).
     */
    private fun credentialIssuerMetadataUrl(credentialIssuerUrl: String): String {
        val uri = java.net.URI(credentialIssuerUrl)
        val pathSuffix = uri.rawPath?.trimEnd('/').orEmpty()
        return "${uri.scheme}://${uri.rawAuthority}/.well-known/openid-credential-issuer$pathSuffix"
    }

    /**
     * Resolves the holder's signing key ID from [didResolver] / [kms] when available,
     * falling back to `"$holderDid#key-1"` when no DID document or KMS key match is found.
     */
    private suspend fun resolveHolderKeyId(holderDid: String): String {
        val resolved =
            didResolver?.let { resolver ->
                runCatching {
                    val did = org.trustweave.did.identifiers.Did(holderDid)
                    when (val res = resolver.resolve(did)) {
                        is org.trustweave.did.resolver.DidResolutionResult.Success -> {
                            val doc = res.document
                            val candidateIds =
                                buildList {
                                    doc.authentication.forEach { add(it.value) }
                                    doc.assertionMethod.forEach { add(it.value) }
                                    doc.verificationMethod.forEach { add(it.id.value) }
                                }.distinct()
                            candidateIds.firstOrNull { id ->
                                kms.getPublicKey(KeyId(id)) is org.trustweave.kms.results.GetPublicKeyResult.Success
                            }
                        }
                        else -> null
                    }
                }.getOrNull()
            }
        return resolved ?: "$holderDid#key-1"
    }

    /**
     * Reads an OkHttp response body up to [maxBytes] to guard against OOM DoS from
     * unbounded or maliciously large upstream responses.
     */
    private inline fun readBoundedBody(
        response: okhttp3.Response,
        maxBytes: Long = MAX_RESPONSE_BODY_BYTES,
        onTooLarge: (String) -> Oidc4VciException,
    ): String? {
        val body = response.body ?: return null
        val contentLength = body.contentLength()
        if (contentLength > maxBytes) {
            throw onTooLarge(
                "Response body exceeds maximum allowed size of $maxBytes bytes (Content-Length: $contentLength)",
            )
        }
        val source = body.source()
        if (source.request(maxBytes + 1)) {
            throw onTooLarge("Response body exceeds maximum allowed size of $maxBytes bytes")
        }
        return source.readUtf8()
    }

    /**
     * An issuer response in both shapes it is needed in.
     *
     * [native] is what [Oidc4VciIssueResult.credentialResponse] exposes, but [toMap] unwraps
     * JSON to Kotlin natives and cannot round-trip back byte-identically — so proof
     * verification must read [raw], never the map.
     */
    private data class IssuerResponse(
        val raw: JsonObject,
        val native: Map<String, Any?>,
    )

    /**
     * Summarizes an upstream error body for an exception message.
     *
     * These messages are logged. An OID4VCI/OAuth error response legitimately carries a fresh
     * `c_nonce`, and a misbehaving issuer can echo back the access token it was sent, so the raw
     * body must not travel into the log. The `error` code is what a caller acts on and comes from
     * a fixed vocabulary, so it is kept; everything else is reduced to a length.
     */
    private fun summarizeUpstreamBody(body: String?): String {
        if (body.isNullOrBlank()) return "<empty body>"
        val errorCode =
            runCatching {
                json
                    .parseToJsonElement(body)
                    .jsonObject["error"]
                    ?.jsonPrimitive
                    ?.contentOrNull
            }.getOrNull()
        return errorCode?.let { "error=$it" } ?: "<${body.length}-char body redacted>"
    }

    /**
     * Converts JsonObject to Map for credential response.
     */
    private fun JsonObject.toMap(): Map<String, Any?> =
        entries.associate { (key, value) ->
            key to
                when (value) {
                    is JsonPrimitive -> {
                        when {
                            value.isString -> value.content
                            value.booleanOrNull != null -> value.boolean
                            value.longOrNull != null -> value.long
                            value.doubleOrNull != null -> value.double
                            else -> value.content
                        }
                    }
                    is JsonObject -> value.toMap()
                    is JsonArray ->
                        value.map { element ->
                            when (element) {
                                is JsonPrimitive -> element.content
                                is JsonObject -> element.toMap()
                                else -> element.toString()
                            }
                        }
                    else -> value.toString()
                }
        }
}
