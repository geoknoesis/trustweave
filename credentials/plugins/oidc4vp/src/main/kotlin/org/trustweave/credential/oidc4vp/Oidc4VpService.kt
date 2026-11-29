package org.trustweave.credential.oidc4vp

import com.nimbusds.jose.EncryptionMethod
import com.nimbusds.jose.JWEAlgorithm
import com.nimbusds.jose.JWEEncrypter
import com.nimbusds.jose.JWEHeader
import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSVerifier
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.ECDHEncrypter
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.crypto.RSAEncrypter
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jose.jca.JCAContext
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.JWK
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.OctetKeyPair
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.util.Base64URL
import com.nimbusds.jwt.JWTParser
import com.nimbusds.jwt.PlainJWT
import com.nimbusds.jwt.SignedJWT
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.trustweave.core.identifiers.KeyId
import org.trustweave.core.net.readBodyBounded
import org.trustweave.core.util.decodeBase58
import org.trustweave.credential.exchange.exception.ExchangeException
import org.trustweave.credential.model.vc.CredentialProof
import org.trustweave.credential.model.vc.VerifiableCredential
import org.trustweave.credential.model.vc.VerifiablePresentation
import org.trustweave.credential.oidc4vp.exception.Oidc4VpException
import org.trustweave.credential.oidc4vp.haip.HaipProfileValidator
import org.trustweave.credential.oidc4vp.haip.HaipViolation
import org.trustweave.credential.oidc4vp.models.AuthorizationRequest
import org.trustweave.credential.oidc4vp.models.ClientIdScheme
import org.trustweave.credential.oidc4vp.models.DcqlQuery
import org.trustweave.credential.oidc4vp.models.PermissionRequest
import org.trustweave.credential.oidc4vp.models.PermissionResponse
import org.trustweave.credential.oidc4vp.models.PresentableCredential
import org.trustweave.credential.oidc4vp.models.VerifierMetadata
import org.trustweave.credential.oidc4vp.session.InMemorySessionStore
import org.trustweave.credential.oidc4vp.session.SessionStore
import org.trustweave.credential.pex.DescriptorMap
import org.trustweave.credential.pex.PresentationDefinition
import org.trustweave.credential.pex.PresentationDefinitionMatcher
import org.trustweave.credential.pex.PresentationSubmission
import org.trustweave.did.identifiers.Did
import org.trustweave.did.model.VerificationMethod
import org.trustweave.did.resolver.DidResolutionResult
import org.trustweave.did.resolver.DidResolver
import org.trustweave.kms.KeyManagementService
import org.trustweave.kms.results.SignResult
import java.io.ByteArrayInputStream
import java.net.URLDecoder
import java.security.KeyFactory
import java.security.PublicKey
import java.security.cert.CertPathValidator
import java.security.cert.CertificateFactory
import java.security.cert.PKIXParameters
import java.security.cert.TrustAnchor
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Locale
import java.util.UUID

/**
 * OIDC4VP (OpenID Connect for Verifiable Presentations) service.
 *
 * Implements the OIDC4VP protocol with full HTTP integration for wallet/holder operations.
 *
 * **OIDC4VP Flow (Holder/Wallet Side):**
 * 1. Holder receives authorization request URL (e.g., from QR code)
 * 2. Holder fetches authorization request from request_uri
 * 3. Holder creates PermissionRequest from authorization request
 * 4. User selects credentials and fields to share
 * 5. Holder creates PermissionResponse with VP token
 * 6. Holder submits PermissionResponse to verifier
 *
 * **Example Usage:**
 * ```kotlin
 * val service = Oidc4VpService(
 *     kms = kms,
 *     httpClient = OkHttpClient()
 * )
 *
 * // Parse authorization URL from QR code
 * val permissionRequest = service.parseAuthorizationUrl(authorizationUrl)
 *
 * // User selects credentials
 * val selectedCredentials = listOf(...)
 * val selectedFields = listOf(listOf("name", "email"))
 *
 * // Create and submit response
 * val permissionResponse = service.createPermissionResponse(
 *     permissionRequest = permissionRequest,
 *     selectedCredentials = selectedCredentials,
 *     selectedFields = selectedFields,
 *     holderDid = holderDid,
 *     keyId = keyId
 * )
 * service.submitPermissionResponse(permissionResponse)
 * ```
 */
private val lenientJson = Json { ignoreUnknownKeys = true }

private const val W3C_CREDENTIALS_V1_CONTEXT = "https://www.w3.org/2018/credentials/v1"

/** Raw Ed25519 public key length in bytes (RFC 8032). */
private const val ED25519_RAW_PUBLIC_KEY_LENGTH_BYTES = 32

/** Ed25519 signature length in bytes (RFC 8032). */
private const val ED25519_SIGNATURE_LENGTH_BYTES = 64

/**
 * Fixed DER prefix of an Ed25519 SubjectPublicKeyInfo (RFC 8410):
 * `SEQUENCE(SEQUENCE(OID 1.3.101.112), BIT STRING(0x00 || raw 32-byte key))`.
 * Appending the raw key bytes yields an X.509-encoded public key consumable by JCA.
 */
private val ED25519_SPKI_PREFIX =
    byteArrayOf(
        0x30,
        0x2A,
        0x30,
        0x05,
        0x06,
        0x03,
        0x2B,
        0x65,
        0x70,
        0x03,
        0x21,
        0x00,
    )

/**
 * Json configuration for serializing credential/presentation models into vp_token JSON.
 *
 * `encodeDefaults = true` keeps required W3C fields with default values (e.g. `@context`);
 * `explicitNulls = false` omits absent optional fields.
 */
private val vpJson =
    Json {
        prettyPrint = false
        encodeDefaults = true
        explicitNulls = false
        ignoreUnknownKeys = true
        classDiscriminator = "@type" // avoid conflict with LinkedDataProof.type
    }

private val compactJwtJson =
    Json {
        prettyPrint = false
        encodeDefaults = false
    }

private const val MAX_ERROR_BODY_BYTES: Long = 8L * 1024
private const val MAX_ERROR_BODY_CHARS: Int = 512
private const val JARM_RESPONSE_TTL_SECONDS: Long = 300L
private const val SAN_DNS_NAME_TAG: Int = 2
private const val SAN_URI_TAG: Int = 6

/** NIST P-256 (secp256r1) curve parameters for SEC1 compressed point decompression. */
private val P256_PRIME =
    java.math.BigInteger("FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF", 16)
private val P256_A = P256_PRIME.subtract(java.math.BigInteger.valueOf(3))
private val P256_B =
    java.math.BigInteger("5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B", 16)
private val P256_SQRT_EXPONENT = P256_PRIME.add(java.math.BigInteger.ONE).shiftRight(2)

class Oidc4VpService private constructor(
    private val kms: KeyManagementService,
    private val httpClient: OkHttpClient,
    private val ownsHttpClient: Boolean,
    /**
     * When `true`, [parseAuthorizationUrl] enforces HAIP constraints:
     * - `client_id_scheme` must be `did`, `x509_san_dns`, or `verifier_attestation`
     * - `response_mode` must be `direct_post` or `direct_post.jwt`
     * - `response_uri` is required for direct_post modes
     * - `nonce` is required
     * - Either `presentation_definition` or `dcql_query` must be present
     *
     * Throws [org.trustweave.credential.oidc4vp.exception.Oidc4VpException.HaipViolationException]
     * on violation.
     */
    val haipMode: Boolean,
    /**
     * Store for in-flight [PermissionRequest] objects.
     *
     * Defaults to [InMemorySessionStore]. Inject a DB-backed implementation to survive
     * restarts or share state across nodes.
     */
    val sessionStore: SessionStore,
    /**
     * Resolver used to pin request-object signing keys to the verifier's DID document
     * when the `client_id` scheme is `did` (or the `client_id` itself is a DID).
     *
     * When a signed JWT request object is received for a DID `client_id`, the JWS
     * signature MUST verify against a key from the independently resolved DID document —
     * the self-attested `client_metadata.jwks` embedded in the request is ignored.
     *
     * Fail-closed: a signed request object with a DID `client_id` is REJECTED when this
     * resolver is `null`, because the verifier identity cannot be authenticated.
     */
    val didResolver: DidResolver?,
    /**
     * Trusted X.509 root CA certificates used as PKIX trust anchors when verifying signed
     * request objects under `x509_san_dns` or `x509_san_uri` `client_id` schemes.
     *
     * Fail-closed: when empty, `x509_san_dns` and `x509_san_uri` request objects are refused.
     */
    val trustedRootCertificates: List<X509Certificate>,
    /**
     * Trusted verifier attester public keys (as JWK maps), keyed by attester `iss`, used to
     * verify the `jwt` header attestation on signed request objects under the
     * `verifier_attestation` `client_id` scheme.
     *
     * Fail-closed: when empty (or when an attestation's `iss` is not present),
     * `verifier_attestation` request objects are refused.
     */
    val trustedAttesterKeys: Map<String, Map<String, Any>>,
) : AutoCloseable {
    constructor(
        kms: KeyManagementService,
        httpClient: OkHttpClient? = null,
        haipMode: Boolean = false,
        sessionStore: SessionStore = InMemorySessionStore(),
        didResolver: DidResolver? = null,
        trustedRootCertificates: List<X509Certificate> = emptyList(),
        trustedAttesterKeys: Map<String, Map<String, Any>> = emptyMap(),
    ) : this(
        kms = kms,
        httpClient =
            httpClient
                ?: org.trustweave.core.net
                    .ssrfGuardedOkHttpClient(),
        ownsHttpClient = httpClient == null,
        haipMode = haipMode,
        sessionStore = sessionStore,
        didResolver = didResolver,
        trustedRootCertificates = trustedRootCertificates.toList(),
        trustedAttesterKeys = trustedAttesterKeys.toMap(),
    )

    constructor(
        kms: KeyManagementService,
        httpClient: OkHttpClient?,
        haipMode: Boolean,
        sessionStore: SessionStore,
        didResolver: DidResolver?,
    ) : this(
        kms = kms,
        httpClient = httpClient,
        haipMode = haipMode,
        sessionStore = sessionStore,
        didResolver = didResolver,
        trustedRootCertificates = emptyList(),
        trustedAttesterKeys = emptyMap(),
    )

    override fun close() {
        if (ownsHttpClient) {
            httpClient.dispatcher.executorService.shutdown()
            httpClient.connectionPool.evictAll()
            httpClient.cache?.close()
        }
    }

    @Volatile private var metadata: VerifierMetadata? = null

    /**
     * Parses an OIDC4VP authorization URL and creates a PermissionRequest.
     *
     * The URL typically comes from a QR code scanned by the wallet app.
     * Format: openid4vp://authorize?client_id=...&request_uri=...
     *
     * @param authorizationUrl The authorization URL to parse
     * @return PermissionRequest for user interaction
     */
    suspend fun parseAuthorizationUrl(authorizationUrl: String): PermissionRequest =
        withContext(Dispatchers.IO) {
            try {
                // Parse URL manually since openid4vp:// is not a standard scheme
                val queryString =
                    if (authorizationUrl.contains("?")) {
                        authorizationUrl.substringAfter("?")
                    } else {
                        ""
                    }

                // Parse query parameters
                val queryParams = parseQueryParameters(queryString)

                val clientId = queryParams["client_id"]
                val clientIdScheme = resolveClientIdScheme(queryParams["client_id_scheme"], clientId)
                val requestUri = queryParams["request_uri"]
                val responseUri = queryParams["response_uri"]
                val redirectUri = queryParams["redirect_uri"]
                val responseMode = queryParams["response_mode"]
                val nonce = queryParams["nonce"]
                val state = queryParams["state"]

                // Parse dcql_query into typed DcqlQuery if present
                val dcqlQuery =
                    queryParams["dcql_query"]?.let { raw ->
                        try {
                            lenientJson.decodeFromString<DcqlQuery>(raw)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            null
                        }
                    }

                // presentation_definition may be a JSON string embedded directly in the URL param
                val urlPresentationDefinition =
                    queryParams["presentation_definition"]?.let { raw ->
                        try {
                            Json.parseToJsonElement(raw).jsonObject
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            null
                        }
                    }

                // client_metadata may be a JSON string embedded directly in the URL param
                val urlClientMetadata =
                    queryParams["client_metadata"]?.let { raw ->
                        try {
                            Json.parseToJsonElement(raw).jsonObject
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            null
                        }
                    }

                // Build base AuthorizationRequest from URL params
                val urlRequest =
                    AuthorizationRequest(
                        responseUri = responseUri,
                        redirectUri = redirectUri,
                        clientId = clientId,
                        clientIdScheme = clientIdScheme,
                        requestUri = requestUri,
                        presentationDefinition = urlPresentationDefinition,
                        nonce = nonce,
                        state = state,
                        responseMode = responseMode,
                        dcqlQuery = dcqlQuery,
                        clientMetadata = urlClientMetadata,
                    )

                // If request_uri is present, fetch the request object.
                // - Signed JWT request object (JAR / OID4VP §5.10): its claims are authoritative —
                //   URL query parameters MUST NOT override or fill in request parameters.
                // - Plain JSON request: fetched values take precedence, URL params fill gaps.
                var fromSignedRequestObject = false
                val authorizationRequest =
                    if (requestUri != null) {
                        val (fetched, signed) =
                            fetchAuthorizationRequest(
                                requestUri = requestUri,
                                urlClientId = urlRequest.clientId,
                                urlClientIdScheme = urlRequest.clientIdScheme,
                            )
                        fromSignedRequestObject = signed
                        if (signed) {
                            fetched.copy(requestUri = requestUri)
                        } else {
                            AuthorizationRequest(
                                responseUri = fetched.responseUri ?: urlRequest.responseUri,
                                redirectUri = fetched.redirectUri ?: urlRequest.redirectUri,
                                clientId = fetched.clientId ?: urlRequest.clientId,
                                clientIdScheme =
                                    if (fetched.clientIdScheme != ClientIdScheme.PRE_REGISTERED) {
                                        fetched.clientIdScheme
                                    } else {
                                        urlRequest.clientIdScheme
                                    },
                                requestUri = requestUri,
                                presentationDefinition = fetched.presentationDefinition ?: urlRequest.presentationDefinition,
                                nonce = fetched.nonce ?: urlRequest.nonce,
                                state = fetched.state ?: urlRequest.state,
                                responseMode = fetched.responseMode ?: urlRequest.responseMode,
                                dcqlQuery = fetched.dcqlQuery ?: urlRequest.dcqlQuery,
                                clientMetadata = fetched.clientMetadata ?: urlRequest.clientMetadata,
                            )
                        }
                    } else {
                        // No request_uri: all data must come from URL params directly
                        if (isDidClientSignal(urlRequest.clientId, urlRequest.clientIdScheme)) {
                            throw Oidc4VpException.UrlParseFailed(
                                url = authorizationUrl,
                                reason =
                                    "Unsigned authorization request refused for a DID client_id / " +
                                        "client_id_scheme=did: pass a request_uri serving a signed request object",
                            )
                        }
                        if (isTrustAnchoredScheme(urlRequest.clientIdScheme)) {
                            throw Oidc4VpException.UrlParseFailed(
                                url = authorizationUrl,
                                reason =
                                    "Unsigned authorization request refused for client_id_scheme " +
                                        "'${urlRequest.clientIdScheme.name.lowercase()}': pass a request_uri " +
                                        "serving a signed request object with configured trust anchors (fail-closed).",
                            )
                        }
                        if (urlRequest.responseUri == null && urlRequest.redirectUri == null) {
                            throw Oidc4VpException.UrlParseFailed(
                                url = authorizationUrl,
                                reason = "Missing both 'request_uri' and response endpoint ('response_uri' / 'redirect_uri')",
                            )
                        }
                        urlRequest
                    }

                // Defense-in-depth on the final merged authorizationRequest before HAIP validation
                val mergedPrefixedScheme = resolveClientIdScheme(null, authorizationRequest.clientId)
                val alwaysUnsupportedMergedScheme =
                    listOf(authorizationRequest.clientIdScheme, mergedPrefixedScheme)
                        .firstOrNull { isAlwaysUnsupportedTrustAnchoredScheme(it) }
                if (alwaysUnsupportedMergedScheme != null) {
                    throw Oidc4VpException.UrlParseFailed(
                        url = authorizationUrl,
                        reason =
                            "Authorization request for client_id_scheme '${alwaysUnsupportedMergedScheme.name.lowercase()}' " +
                                "is refused: trust-anchor verification is not configured (fail-closed).",
                    )
                }
                if (!fromSignedRequestObject) {
                    val unsignedTrustAnchoredScheme =
                        listOf(authorizationRequest.clientIdScheme, mergedPrefixedScheme)
                            .firstOrNull { isTrustAnchoredScheme(it) }
                    if (unsignedTrustAnchoredScheme != null) {
                        throw Oidc4VpException.UrlParseFailed(
                            url = authorizationUrl,
                            reason =
                                "Unsigned authorization request refused for client_id_scheme " +
                                    "'${unsignedTrustAnchoredScheme.name.lowercase()}': pass a request_uri " +
                                    "serving a signed request object.",
                        )
                    }
                }
                if (!fromSignedRequestObject && isDidClientSignal(authorizationRequest.clientId, authorizationRequest.clientIdScheme)) {
                    throw Oidc4VpException.UrlParseFailed(
                        url = authorizationUrl,
                        reason =
                            "Unsigned authorization request refused for a DID client_id / " +
                                "client_id_scheme=did: pass a request_uri serving a signed request object",
                    )
                }

                // HAIP compliance check — runs before any further processing
                if (haipMode) {
                    if (!fromSignedRequestObject) {
                        throw Oidc4VpException.HaipViolationException(
                            listOf(
                                HaipViolation(
                                    field = "request_uri",
                                    message =
                                        "HAIP requires a signed JWT request object " +
                                            "(plain JSON and unsigned URL requests are refused)",
                                ),
                            ),
                        )
                    }
                    val violations = HaipProfileValidator.validateAuthorizationRequest(authorizationRequest)
                    if (violations.isNotEmpty()) {
                        throw Oidc4VpException.HaipViolationException(violations)
                    }
                }

                val requestId = UUID.randomUUID().toString()

                // Extract requested credential types and claims from presentation_definition
                val requestedCredentialTypes = extractCredentialTypes(authorizationRequest.presentationDefinition)
                val requestedClaims =
                    RequestedClaimsExtractor.extract(
                        authorizationRequest.presentationDefinition,
                        authorizationRequest.dcqlQuery,
                    )

                val verifierUrl =
                    requestUri?.let { extractVerifierUrl(it) }
                        ?: authorizationRequest.responseUri?.let { extractVerifierUrl(it) }
                        ?: authorizationRequest.redirectUri?.let { extractVerifierUrl(it) }

                val permissionRequest =
                    PermissionRequest(
                        requestId = requestId,
                        authorizationRequest = authorizationRequest,
                        verifierUrl = verifierUrl,
                        requestedCredentialTypes = requestedCredentialTypes,
                        requestedClaims = requestedClaims,
                    )

                sessionStore.put(requestId, permissionRequest)
                permissionRequest
            } catch (e: Oidc4VpException) {
                throw e
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                throw Oidc4VpException.UrlParseFailed(
                    url = authorizationUrl,
                    reason = "Failed to parse URL: ${e.message ?: "Unknown error"}",
                )
            }
        }

    /**
     * Creates a PermissionResponse from a PermissionRequest with selected credentials.
     *
     * @param permissionRequest The permission request to respond to
     * @param selectedCredentials List of credentials to include in presentation
     * @param selectedFields List of field selections per credential (matching credential order)
     * @param holderDid Holder DID
     * @param keyId Key ID for signing the VP token
     * @param presentation The VerifiablePresentation (if already created)
     * @return PermissionResponse ready for submission
     */
    suspend fun createPermissionResponse(
        permissionRequest: PermissionRequest,
        selectedCredentials: List<PresentableCredential>,
        selectedFields: List<List<String>> = emptyList(),
        holderDid: String,
        keyId: String,
        presentation: VerifiablePresentation? = null,
    ): PermissionResponse =
        withContext(Dispatchers.IO) {
            // Field-level selective disclosure (selectedFields) is NOT implemented: the credential is
            // embedded whole in the vp_token (see credentialToW3cJson). Honoring a field subset would
            // require SD-JWT/BBS derivation, and simply dropping claims from an embedded VC-LD credential
            // would invalidate its data-integrity proof. So when a caller requests minimization, refuse
            // rather than silently disclose the entire credential.
            // OpenID4VP requires `nonce` on the authorization request for every flow, not only under
            // HAIP. It is the only thing tying this vp_token to this verifier's session — without it a
            // signed presentation is replayable to any other verifier that accepts the same credential.
            if (permissionRequest.authorizationRequest.nonce.isNullOrBlank()) {
                throw Oidc4VpException.MissingReplayBinding(requestId = permissionRequest.requestId)
            }

            if (selectedFields.any { it.isNotEmpty() }) {
                throw UnsupportedOperationException(
                    "Field-level selective disclosure (selectedFields) is not supported: the full " +
                        "credential would be disclosed. Omit selectedFields to disclose the full " +
                        "credential explicitly, or present an SD-JWT credential. Refusing to silently " +
                        "over-disclose.",
                )
            }
            val authorizationRequest = permissionRequest.authorizationRequest

            // Credentials embedded in the vp_token, in array order — presentation_submission
            // descriptor paths are aligned with this order.
            val vpCredentials =
                presentation?.verifiableCredential
                    ?: selectedCredentials.map { it.credential }

            if (haipMode) {
                val formatViolations =
                    vpCredentials.mapNotNull { credential ->
                        HaipProfileValidator.validateFormat(credentialFormatOf(credential))
                    }
                if (formatViolations.isNotEmpty()) {
                    throw Oidc4VpException.HaipViolationException(formatViolations)
                }
            }

            val vpToken =
                if (presentation != null) {
                    createVpTokenJwt(presentation, holderDid, keyId, authorizationRequest)
                } else {
                    createVpTokenJwtFromCredentials(
                        credentials = vpCredentials,
                        holderDid = holderDid,
                        keyId = keyId,
                        authorizationRequest = authorizationRequest,
                    )
                }

            PermissionResponse(
                responseId = UUID.randomUUID().toString(),
                requestId = permissionRequest.requestId,
                vpToken = vpToken,
                presentationSubmission =
                    buildPresentationSubmission(
                        presentationDefinition = authorizationRequest.presentationDefinition,
                        credentials = vpCredentials,
                    ),
                state = authorizationRequest.state,
            )
        }

    /**
     * Submits a PermissionResponse to the verifier.
     *
     * @param permissionResponse The permission response to submit
     */
    suspend fun submitPermissionResponse(permissionResponse: PermissionResponse) =
        withContext(Dispatchers.IO) {
            val request =
                sessionStore.get(permissionResponse.requestId)
                    ?: throw ExchangeException.RequestNotFound(requestId = permissionResponse.requestId)

            val responseUri =
                request.authorizationRequest.effectiveResponseEndpoint
                    ?: throw Oidc4VpException.PresentationSubmissionFailed(
                        reason = "No response endpoint available (neither response_uri nor redirect_uri)",
                        verifierUrl = request.verifierUrl ?: "unknown",
                    )

            requireHttpsOrLoopback(responseUri)

            val formBody =
                if (request.authorizationRequest.responseMode.equals("direct_post.jwt", ignoreCase = true)) {
                    val encryptedResponseJwt =
                        encryptJarmResponse(
                            authorizationRequest = request.authorizationRequest,
                            permissionResponse = permissionResponse,
                            responseUri = responseUri,
                        )
                    FormBody
                        .Builder()
                        .add("response", encryptedResponseJwt)
                        .build()
                } else {
                    // OID4VP direct_post response mode (v1.0 §7.2): the Authorization Response is
                    // posted as application/x-www-form-urlencoded form parameters. vp_token and state
                    // are plain form values; presentation_submission is its JSON serialization.
                    FormBody
                        .Builder()
                        .add("vp_token", permissionResponse.vpToken)
                        .apply {
                            permissionResponse.presentationSubmission?.let {
                                add("presentation_submission", it.toString())
                            }
                            permissionResponse.state?.let { add("state", it) }
                        }.build()
                }

            val httpRequest =
                Request
                    .Builder()
                    .url(responseUri)
                    .post(formBody)
                    .build()

            // Response is closed and its body bounded (readBodyBounded) on every path.
            httpClient.newCall(httpRequest).execute().use { response ->
                val code = response.code
                val successful = response.isSuccessful
                if (!successful) {
                    val body = runCatching { response.readBodyBounded(MAX_ERROR_BODY_BYTES) }.getOrNull()
                    throw Oidc4VpException.PresentationSubmissionFailed(
                        reason = "HTTP $code: ${body.orEmpty().take(MAX_ERROR_BODY_CHARS)}",
                        verifierUrl = responseUri,
                    )
                }
            }
        }

    private fun encryptJarmResponse(
        authorizationRequest: AuthorizationRequest,
        permissionResponse: PermissionResponse,
        responseUri: String,
    ): String {
        val (encJwk, jweAlg, encrypter) = selectJarmEncrypter(authorizationRequest.clientMetadata, responseUri)
        val requestedEnc =
            (authorizationRequest.clientMetadata?.get("authorization_encrypted_response_enc") as? JsonPrimitive)
                ?.contentOrNull
        val encMethod =
            when (requestedEnc) {
                null, "A256GCM" -> EncryptionMethod.A256GCM
                "A128GCM" -> EncryptionMethod.A128GCM
                "A192GCM" -> EncryptionMethod.A192GCM
                "A128CBC-HS256" -> EncryptionMethod.A128CBC_HS256
                "A192CBC-HS384" -> EncryptionMethod.A192CBC_HS384
                "A256CBC-HS512" -> EncryptionMethod.A256CBC_HS512
                else ->
                    throw Oidc4VpException.PresentationSubmissionFailed(
                        reason =
                            "response_mode 'direct_post.jwt' requires JWE encryption, " +
                                "but unsupported authorization_encrypted_response_enc '$requestedEnc' was requested",
                        verifierUrl = responseUri,
                    )
            }

        val nowSeconds = System.currentTimeMillis() / 1000L
        val vpIssuer = extractIssuerFromJwt(permissionResponse.vpToken) ?: "https://self-issued.me/v2"
        val audience = authorizationRequest.audience ?: responseUri
        val payloadJson =
            buildJsonObject {
                put("vp_token", permissionResponse.vpToken)
                permissionResponse.presentationSubmission?.let {
                    put("presentation_submission", it)
                }
                permissionResponse.state?.let { put("state", it) }
                put("iss", vpIssuer)
                put("aud", audience)
                put("iat", nowSeconds)
                put("exp", nowSeconds + JARM_RESPONSE_TTL_SECONDS)
            }

        val header =
            JWEHeader
                .Builder(jweAlg, encMethod)
                .apply {
                    encJwk.keyID?.let { keyID(it) }
                }.build()

        return try {
            val jweObject = JWEObject(header, Payload(compactJwtJson.encodeToString(JsonObject.serializer(), payloadJson)))
            jweObject.encrypt(encrypter)
            jweObject.serialize()
        } catch (e: Exception) {
            throw Oidc4VpException.PresentationSubmissionFailed(
                reason = "response_mode 'direct_post.jwt' JWE encryption failed: ${e.message ?: e::class.simpleName}",
                verifierUrl = responseUri,
                cause = e,
            )
        }
    }

    private fun selectJarmEncrypter(
        clientMetadata: JsonObject?,
        responseUri: String,
    ): Triple<JWK, JWEAlgorithm, JWEEncrypter> {
        fun failClosed(detail: String): Nothing =
            throw Oidc4VpException.PresentationSubmissionFailed(
                reason = "response_mode 'direct_post.jwt' requires JWE encryption, but $detail",
                verifierUrl = responseUri,
            )

        val jwksElement =
            clientMetadata?.get("jwks")
                ?: failClosed("no verifier 'client_metadata.jwks' was provided")

        val jwkSet =
            try {
                JWKSet.parse(jwksElement.toString())
            } catch (e: Exception) {
                failClosed("failed to parse 'client_metadata.jwks': ${e.message}")
            }

        val requestedAlg = (clientMetadata["authorization_encrypted_response_alg"] as? JsonPrimitive)?.contentOrNull

        val candidates =
            jwkSet.keys
                .filter { it.keyUse != KeyUse.SIGNATURE }
                .sortedByDescending { it.keyUse == KeyUse.ENCRYPTION }

        for (jwk in candidates) {
            val hasEncIntent =
                jwk.keyUse == KeyUse.ENCRYPTION ||
                    (jwk.keyUse == null && requestedAlg != null) ||
                    (jwk.keyUse == null && jwk.algorithm != null)
            if (!hasEncIntent) continue
            if (requestedAlg != null && jwk.algorithm != null && jwk.algorithm.name != requestedAlg) {
                continue
            }

            val algName = requestedAlg ?: jwk.algorithm?.name
            val resolved = buildEncrypterForJwk(jwk, algName)
            if (resolved != null) {
                return Triple(jwk, resolved.first, resolved.second)
            }
        }

        failClosed("no suitable verifier encryption JWK (RSA-OAEP-256 or ECDH-ES) was found in client_metadata.jwks")
    }

    private fun buildEncrypterForJwk(
        jwk: JWK,
        algName: String?,
    ): Pair<JWEAlgorithm, JWEEncrypter>? =
        try {
            when (jwk) {
                is RSAKey -> {
                    val jweAlg =
                        when (algName) {
                            null, "RSA-OAEP-256" -> JWEAlgorithm.RSA_OAEP_256
                            "RSA-OAEP-384" -> JWEAlgorithm.RSA_OAEP_384
                            "RSA-OAEP-512" -> JWEAlgorithm.RSA_OAEP_512
                            else -> return null
                        }
                    jweAlg to RSAEncrypter(jwk.toRSAPublicKey())
                }
                is ECKey -> {
                    if (jwk.curve !in setOf(Curve.P_256, Curve.P_384, Curve.P_521)) return null
                    val jweAlg =
                        when (algName) {
                            null, "ECDH-ES" -> JWEAlgorithm.ECDH_ES
                            "ECDH-ES+A128KW" -> JWEAlgorithm.ECDH_ES_A128KW
                            "ECDH-ES+A192KW" -> JWEAlgorithm.ECDH_ES_A192KW
                            "ECDH-ES+A256KW" -> JWEAlgorithm.ECDH_ES_A256KW
                            else -> return null
                        }
                    jweAlg to ECDHEncrypter(jwk.toECPublicKey())
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }

    private fun extractIssuerFromJwt(token: String): String? =
        runCatching {
            JWTParser
                .parse(token)
                .jwtClaimsSet
                ?.issuer
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()

    private fun isDidScheme(scheme: ClientIdScheme?): Boolean =
        scheme == ClientIdScheme.DID || scheme == ClientIdScheme.DECENTRALIZED_IDENTIFIER

    private fun isDidClientSignal(
        clientId: String?,
        scheme: ClientIdScheme?,
    ): Boolean =
        isDidScheme(scheme) ||
            isDidScheme(resolveClientIdScheme(null, clientId)) ||
            clientId?.removePrefix("decentralized_identifier:")?.startsWith("did:") == true

    private fun isTrustAnchoredScheme(scheme: ClientIdScheme?): Boolean =
        scheme == ClientIdScheme.X509_SAN_DNS ||
            scheme == ClientIdScheme.X509_SAN_URI ||
            scheme == ClientIdScheme.X509_HASH ||
            scheme == ClientIdScheme.VERIFIER_ATTESTATION ||
            scheme == ClientIdScheme.OPENID_FEDERATION

    private fun isAlwaysUnsupportedTrustAnchoredScheme(scheme: ClientIdScheme?): Boolean =
        scheme == ClientIdScheme.X509_HASH ||
            scheme == ClientIdScheme.OPENID_FEDERATION

    /** The presentation (and its credentials) may only be posted over https; plain http only to loopback. */
    private fun requireHttpsOrLoopback(responseUri: String) {
        val uri =
            runCatching { java.net.URI(responseUri) }.getOrNull()
                ?: throw Oidc4VpException.PresentationSubmissionFailed(
                    reason = "response endpoint is not a valid URI",
                    verifierUrl = responseUri,
                )
        if (org.trustweave.core.net.HttpUrlPolicy
                .isHttpsOrLoopbackHttp(uri.toString())
        ) {
            return
        }
        throw Oidc4VpException.PresentationSubmissionFailed(
            reason = "response endpoint must use https (plain http is only allowed for loopback hosts)",
            verifierUrl = responseUri,
        )
    }

    /** Result of fetching a request_uri: the parsed request and whether it was a signed JWT request object. */
    private data class FetchedAuthorizationRequest(
        val request: AuthorizationRequest,
        val fromSignedRequestObject: Boolean,
    )

    /**
     * Fetches the authorization request from request_uri.
     *
     * The response may be a plain JSON document or a JWT request object
     * (`application/oauth-authz-req+jwt`). JWT request objects must be signed —
     * unsigned (`alg: none`) request objects are rejected, and the signature is
     * verified per the request's `client_id` scheme (see [parseRequestObjectJwt]).
     *
     * @param urlClientId `client_id` from the authorization URL query parameters, used as
     *   an additional DID-scheme signal (the signed request object's claims remain
     *   authoritative for the resulting [AuthorizationRequest])
     * @param urlClientIdScheme `client_id_scheme` from the authorization URL query
     *   parameters, used as an additional DID-scheme signal
     */
    private suspend fun fetchAuthorizationRequest(
        requestUri: String,
        urlClientId: String? = null,
        urlClientIdScheme: ClientIdScheme? = null,
    ): FetchedAuthorizationRequest {
        if (!org.trustweave.core.net.HttpUrlPolicy
                .isHttpsOrLoopbackHttp(requestUri)
        ) {
            throw Oidc4VpException.AuthorizationRequestFetchFailed(
                requestUri = requestUri,
                reason = "request_uri must use https (plain http is only allowed for loopback hosts)",
            )
        }
        val request =
            Request
                .Builder()
                .url(requestUri)
                .get()
                .build()

        val body =
            httpClient.newCall(request).execute().use { response ->
                val code = response.code
                val successful = response.isSuccessful
                val rawBody =
                    try {
                        response.readBodyBounded()
                    } catch (e: java.io.IOException) {
                        throw Oidc4VpException.AuthorizationRequestFetchFailed(
                            requestUri = requestUri,
                            reason = "Response body unreadable or too large: ${e.message}",
                        )
                    } ?: throw Oidc4VpException.AuthorizationRequestFetchFailed(
                        requestUri = requestUri,
                        reason = "Empty response body",
                    )

                if (!successful) {
                    throw Oidc4VpException.AuthorizationRequestFetchFailed(
                        requestUri = requestUri,
                        reason = "HTTP $code: ${rawBody.take(MAX_ERROR_BODY_CHARS)}",
                    )
                }
                rawBody
            }

        val trimmed = body.trim()
        return if (trimmed.startsWith("{")) {
            val jsonElement = lenientJson.parseToJsonElement(trimmed).jsonObject
            val unsigned = buildAuthorizationRequestFromJson(jsonElement)
            // A DID client_id promises a verifier identity pinned to its DID document, which only a
            // signed request object can prove; a plain JSON document would let anyone claim the DID
            // and choose the response_uri the presentation is posted to.
            val urlPrefixedScheme = resolveClientIdScheme(null, urlClientId)
            val unsignedPrefixedScheme = resolveClientIdScheme(null, unsigned.clientId)
            if (
                isDidClientSignal(urlClientId, urlClientIdScheme) ||
                isDidClientSignal(unsigned.clientId, unsigned.clientIdScheme)
            ) {
                throw Oidc4VpException.AuthorizationRequestFetchFailed(
                    requestUri = requestUri,
                    reason =
                        "Unsigned request object refused for a DID client_id / client_id_scheme=did: " +
                            "the request must be a signed JWT verified against the client's DID document",
                )
            }
            val unsignedTrustAnchoredScheme =
                listOfNotNull(
                    urlClientIdScheme,
                    urlPrefixedScheme,
                    unsigned.clientIdScheme,
                    unsignedPrefixedScheme,
                ).firstOrNull { isTrustAnchoredScheme(it) }
            if (unsignedTrustAnchoredScheme != null) {
                throw Oidc4VpException.AuthorizationRequestFetchFailed(
                    requestUri = requestUri,
                    reason =
                        "Unsigned request object refused for client_id_scheme '${unsignedTrustAnchoredScheme.name.lowercase()}': " +
                            "a signed JWT request object verified against configured trust anchors is required (fail-closed).",
                )
            }
            FetchedAuthorizationRequest(
                request = unsigned,
                fromSignedRequestObject = false,
            )
        } else {
            FetchedAuthorizationRequest(
                request = parseRequestObjectJwt(trimmed, requestUri, urlClientId, urlClientIdScheme),
                fromSignedRequestObject = true,
            )
        }
    }

    /**
     * Parses (and verifies) a JWT request object fetched from request_uri.
     *
     * Security:
     * - `alg: none` (unsigned) request objects are refused.
     * - Encrypted request objects are not supported and refused.
     * - **DID client_id scheme — key resolution is pinned.** When `client_id_scheme` is
     *   `did` or the `client_id` is a DID (either signal, from the request object claims
     *   or the authorization URL), the JWS signature MUST verify against a verification
     *   method from the CLIENT's DID document, resolved independently via [didResolver].
     *   The self-attested `client_metadata.jwks` is NOT consulted. If no [didResolver] is
     *   configured, the request is rejected (fail closed). Supported key material:
     *   Ed25519 (`publicKeyJwk` OKP or `publicKeyMultibase`, verified via JCA) and
     *   EC P-256 (`publicKeyJwk`, verified via Nimbus).
     * - For non-DID client_ids: when the request object carries verifier keys
     *   (`client_metadata.jwks`), the JWS signature MUST verify against one of them;
     *   otherwise the request is rejected. Without resolvable keys the claims are
     *   accepted unverified (best effort) — trust then rests on the TLS channel to the
     *   request_uri host.
     *
     * **Known limitation — non-DID schemes still rely on self-attested keys.** For
     * non-DID client_ids the JWK Set used for signature verification is carried inside
     * the request object itself, so a successful verification only proves internal
     * consistency: whoever minted the request object controls both the keys and the
     * signature. It does NOT authenticate the verifier. The DID scheme is now pinned via
     * independent DID resolution (see above); X.509 SAN/chain validation for
     * `x509_san_dns` / `x509_san_uri` / `verifier_attestation` remains unsupported. For
     * those schemes, trust in the request content ultimately rests on the TLS channel to
     * the request_uri host.
     */
    private suspend fun parseRequestObjectJwt(
        jwtString: String,
        requestUri: String,
        urlClientId: String? = null,
        urlClientIdScheme: ClientIdScheme? = null,
    ): AuthorizationRequest {
        val jwt =
            try {
                JWTParser.parse(jwtString)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                throw Oidc4VpException.AuthorizationRequestFetchFailed(
                    requestUri = requestUri,
                    reason = "Request object is neither a JSON document nor a valid JWT: ${e.message}",
                )
            }

        val signedJwt =
            when (jwt) {
                is PlainJWT -> throw Oidc4VpException.AuthorizationRequestFetchFailed(
                    requestUri = requestUri,
                    reason = "Unsigned request object (alg=none) is not accepted",
                )
                is SignedJWT -> jwt
                else -> throw Oidc4VpException.AuthorizationRequestFetchFailed(
                    requestUri = requestUri,
                    reason = "Unsupported request object type: ${jwt.javaClass.simpleName}",
                )
            }

        val claimsJson = lenientJson.parseToJsonElement(signedJwt.payload.toString()).jsonObject

        // RFC 9101 (JAR) header & temporal/issuer claim validation
        val headerTyp = signedJwt.header.type?.type
        if (headerTyp == null) {
            if (haipMode) {
                throw Oidc4VpException.AuthorizationRequestFetchFailed(
                    requestUri = requestUri,
                    reason = "Missing request object JWT typ header; HAIP requires 'oauth-authz-req+jwt'",
                )
            }
        } else if (!headerTyp.equals("oauth-authz-req+jwt", ignoreCase = true)) {
            throw Oidc4VpException.AuthorizationRequestFetchFailed(
                requestUri = requestUri,
                reason = "Invalid request object JWT typ '$headerTyp'; expected 'oauth-authz-req+jwt'",
            )
        }
        val nowSeconds = System.currentTimeMillis() / 1000L
        val clockSkewSeconds = 60L
        (claimsJson["exp"] as? JsonPrimitive)?.longOrNull?.let { exp ->
            if (nowSeconds > exp + clockSkewSeconds) {
                throw Oidc4VpException.AuthorizationRequestFetchFailed(
                    requestUri = requestUri,
                    reason = "Request object JWT is expired (exp=$exp)",
                )
            }
        }
        (claimsJson["nbf"] as? JsonPrimitive)?.longOrNull?.let { nbf ->
            if (nowSeconds + clockSkewSeconds < nbf) {
                throw Oidc4VpException.AuthorizationRequestFetchFailed(
                    requestUri = requestUri,
                    reason = "Request object JWT is not yet valid (nbf=$nbf)",
                )
            }
        }

        val claimClientId = (claimsJson["client_id"] as? JsonPrimitive)?.contentOrNull
        val claimExplicitScheme = (claimsJson["client_id_scheme"] as? JsonPrimitive)?.contentOrNull
        val claimClientIdScheme =
            claimExplicitScheme?.let {
                try {
                    ClientIdScheme.fromString(it)
                } catch (e: IllegalArgumentException) {
                    throw Oidc4VpException.AuthorizationRequestFetchFailed(
                        requestUri = requestUri,
                        reason = e.message ?: "Unsupported client_id_scheme '$it'",
                    )
                }
            }

        // RFC 9101 §10.2 / OID4VP 1.0 §5.10: when client_id is supplied in both the authorization
        // URL query and the signed request object, they must match exactly.
        if (urlClientId != null && claimClientId != null && urlClientId != claimClientId) {
            throw Oidc4VpException.AuthorizationRequestFetchFailed(
                requestUri = requestUri,
                reason = "Request object JWT 'client_id' ('$claimClientId') does not match URL 'client_id' ('$urlClientId')",
            )
        }

        // DID-scheme signals: an explicit client_id_scheme=did/decentralized_identifier (claims or
        // URL) or a client_id that is itself a DID (claims, or URL when the claims carry none).
        val effectiveClientId = claimClientId ?: urlClientId
        val claimIss = (claimsJson["iss"] as? JsonPrimitive)?.contentOrNull
        if (claimIss != null && effectiveClientId != null && claimIss != effectiveClientId) {
            throw Oidc4VpException.AuthorizationRequestFetchFailed(
                requestUri = requestUri,
                reason = "Request object JWT 'iss' ('$claimIss') does not match 'client_id' ('$effectiveClientId')",
            )
        }
        val effectivePrefixedScheme = resolveClientIdScheme(null, effectiveClientId)
        val urlPrefixedScheme = resolveClientIdScheme(null, urlClientId)
        val didPinned =
            isDidScheme(claimClientIdScheme) ||
                isDidScheme(urlClientIdScheme) ||
                isDidScheme(effectivePrefixedScheme) ||
                isDidScheme(urlPrefixedScheme) ||
                effectiveClientId?.removePrefix("decentralized_identifier:")?.startsWith("did:") == true
        val candidateSchemes =
            listOfNotNull(claimClientIdScheme, urlClientIdScheme, effectivePrefixedScheme, urlPrefixedScheme)
        val x509Scheme =
            candidateSchemes.firstOrNull {
                it == ClientIdScheme.X509_SAN_DNS || it == ClientIdScheme.X509_SAN_URI
            }
        val verifierAttestation = candidateSchemes.any { it == ClientIdScheme.VERIFIER_ATTESTATION }
        val unsupportedTrustAnchoredScheme =
            candidateSchemes.firstOrNull { isAlwaysUnsupportedTrustAnchoredScheme(it) }

        if (didPinned) {
            // Keys MUST come from the client's independently resolved DID document.
            // The self-attested client_metadata.jwks is intentionally NOT consulted.
            verifyRequestObjectAgainstClientDid(signedJwt, effectiveClientId, requestUri)
        } else if (x509Scheme != null) {
            verifyRequestObjectAgainstX509(signedJwt, effectiveClientId, x509Scheme, requestUri)
        } else if (verifierAttestation) {
            verifyRequestObjectAgainstVerifierAttestation(signedJwt, effectiveClientId, requestUri)
        } else if (unsupportedTrustAnchoredScheme != null) {
            // Fail closed: never verify unsupported trust-anchored schemes against
            // attacker-supplied client_metadata.jwks.
            throw Oidc4VpException.AuthorizationRequestFetchFailed(
                requestUri = requestUri,
                reason =
                    "Request object verification for client_id_scheme " +
                        "'${unsupportedTrustAnchoredScheme.name.lowercase()}' is refused without configured " +
                        "trust anchors (never falling back to self-attested client_metadata.jwks). " +
                        "Use client_id_scheme=did, x509_san_dns, x509_san_uri, or verifier_attestation.",
            )
        } else {
            val jwks =
                (claimsJson["client_metadata"] as? JsonObject)
                    ?.get("jwks")
                    ?.let { runCatching { JWKSet.parse(it.toString()) }.getOrNull() }

            // A signed request object that cannot be checked against any key is worth no more
            // than an unsigned one: client_id, response_uri and nonce would all be taken on the
            // sender's word. The embedded client_metadata.jwks is self-attested and proves no
            // identity, but it is at least the key the verifier committed to for this exchange, so
            // it is required. Establishing verifier identity for non-DID schemes needs
            // x509_san_dns chain validation or pre-registered client keys, neither of which exists
            // here — client_id_scheme=did is the only scheme that authenticates today.
            if (jwks == null || jwks.keys.isEmpty()) {
                throw Oidc4VpException.UrlParseFailed(
                    url = requestUri ?: effectiveClientId.orEmpty(),
                    reason =
                        "Signed request object for client_id_scheme " +
                            "'${claimClientIdScheme ?: urlClientIdScheme ?: "pre_registered"}' carries " +
                            "no client_metadata.jwks, so its signature cannot be checked against " +
                            "anything. Use client_id_scheme=did to pin the verifier's keys.",
                )
            }
            verifyRequestObjectSignature(signedJwt, jwks, requestUri)
        }

        return buildAuthorizationRequestFromJson(claimsJson)
    }

    /**
     * Verifies a signed request object under `x509_san_dns` or `x509_san_uri` (OID4VP 1.0 §5.9).
     *
     * Fail-closed at every step:
     * - no [trustedRootCertificates] configured → refuse;
     * - missing or malformed `x5c` header → refuse;
     * - full PKIX `CertPath` validation against [trustedRootCertificates] fails (untrusted root,
     *   broken signature chain, expired/not-yet-valid cert, invalid constraints) → refuse;
     * - leaf certificate SAN (`dNSName` type 2 with exact & single-label RFC 6125 wildcard matching
     *   for `x509_san_dns`, or `uniformResourceIdentifier` type 6 for `x509_san_uri`) does not
     *   match `client_id` (with scheme prefix stripped) → refuse;
     * - request-object JWS signature does not verify under the leaf certificate's public key → refuse.
     */
    private fun verifyRequestObjectAgainstX509(
        jwt: SignedJWT,
        clientId: String?,
        scheme: ClientIdScheme,
        requestUri: String,
    ) {
        fun reject(reason: String): Nothing =
            throw Oidc4VpException.AuthorizationRequestFetchFailed(
                requestUri = requestUri,
                reason = reason,
            )

        val schemeName = scheme.name.lowercase(Locale.ROOT)
        if (trustedRootCertificates.isEmpty()) {
            reject(
                "Request object verification for client_id_scheme '$schemeName' is refused " +
                    "without configured trust anchors (trustedRootCertificates is empty).",
            )
        }

        val prefix = "$schemeName:"
        val expectedSan =
            clientId
                ?.let { if (it.startsWith(prefix, ignoreCase = true)) it.substring(prefix.length) else it }
                ?.takeIf { it.isNotBlank() }
                ?: reject("client_id_scheme is '$schemeName' but client_id is absent or empty")

        val x5cChain =
            jwt.header.x509CertChain
                ?.takeIf { it.isNotEmpty() }
                ?: reject("Request object for client_id_scheme '$schemeName' is missing required 'x5c' JWS header")

        val certFactory = CertificateFactory.getInstance("X.509")
        val certs =
            try {
                x5cChain.map { entry ->
                    certFactory.generateCertificate(ByteArrayInputStream(entry.decode())) as X509Certificate
                }
            } catch (e: Exception) {
                reject("Failed to parse X.509 certificate in 'x5c' header: ${e.message}")
            }

        try {
            certs.forEach { it.checkValidity() }
            val pathCerts = certs.dropLastWhile { cert -> trustedRootCertificates.any { it == cert } }
            if (pathCerts.isNotEmpty()) {
                val certPath = certFactory.generateCertPath(pathCerts)
                val trustAnchors = trustedRootCertificates.map { TrustAnchor(it, null) }.toSet()
                val pkixParams =
                    PKIXParameters(trustAnchors).apply {
                        isRevocationEnabled = false
                    }
                CertPathValidator.getInstance("PKIX").validate(certPath, pkixParams)
            }
        } catch (e: Exception) {
            reject("PKIX certificate path validation failed for '$schemeName': ${e.message}")
        }

        val leafCert = certs.first()
        val sans =
            try {
                leafCert.subjectAlternativeNames
            } catch (e: Exception) {
                reject("Failed to read Subject Alternative Names from leaf certificate: ${e.message}")
            } ?: reject("Leaf X.509 certificate has no Subject Alternative Names extension")

        val expectedTag = if (scheme == ClientIdScheme.X509_SAN_DNS) SAN_DNS_NAME_TAG else SAN_URI_TAG
        val sanMatched =
            sans.any { entry ->
                val tag = (entry.getOrNull(0) as? Int) ?: return@any false
                if (tag != expectedTag) return@any false
                val value = (entry.getOrNull(1) as? String) ?: return@any false
                if (scheme == ClientIdScheme.X509_SAN_DNS) {
                    matchesDnsSan(value, expectedSan)
                } else {
                    value == expectedSan
                }
            }
        if (!sanMatched) {
            reject(
                "Leaf X.509 certificate SAN does not match client_id '$expectedSan' " +
                    "for client_id_scheme '$schemeName'",
            )
        }

        if (!verifyJwsWithPublicKey(jwt, leafCert.publicKey)) {
            reject(
                "Request object JWS signature verification failed against leaf X.509 certificate " +
                    "for client_id '$clientId'",
            )
        }
    }

    /**
     * Matches an X.509 `dNSName` SAN against [hostname] using case-insensitive exact matching and
     * single-label RFC 6125 §6.4.3 wildcard matching (e.g., `*.example.com` matches
     * `verifier.example.com`, but not `example.com` or `a.b.example.com`).
     */
    private fun matchesDnsSan(
        dnsSan: String,
        hostname: String,
    ): Boolean {
        val pattern = dnsSan.lowercase(Locale.ROOT)
        val target = hostname.lowercase(Locale.ROOT)
        if (pattern.isEmpty() || target.isEmpty()) return false
        if (!pattern.contains('*')) return pattern == target
        // RFC 6125 §6.4.3: wildcard must be the entire leftmost label only, with at least two
        // remaining labels (never matching a bare TLD like `*.com`).
        if (!pattern.startsWith("*.") || pattern.indexOf('*', startIndex = 1) != -1) return false
        val suffix = pattern.substring(2)
        if (suffix.isEmpty() || !suffix.contains('.')) return false
        val firstDot = target.indexOf('.')
        if (firstDot <= 0) return false
        val leftLabel = target.substring(0, firstDot)
        val targetSuffix = target.substring(firstDot + 1)
        if (leftLabel.isEmpty() || leftLabel.any { it.isWhitespace() || it == '*' }) return false
        return targetSuffix == suffix
    }

    /**
     * Verifies a JWS signature against a JCA [PublicKey] while rejecting algorithm/key-type
     * confusion. Returns `false` on any mismatch or failure (fail-closed).
     */
    private fun verifyJwsWithPublicKey(
        jwt: SignedJWT,
        publicKey: PublicKey,
    ): Boolean =
        try {
            when (jwt.header.algorithm) {
                JWSAlgorithm.ES256, JWSAlgorithm.ES384, JWSAlgorithm.ES512 -> {
                    val ecPub = publicKey as? ECPublicKey ?: return false
                    jwt.verify(ECDSAVerifier(ecPub))
                }
                JWSAlgorithm.RS256, JWSAlgorithm.RS384, JWSAlgorithm.RS512,
                JWSAlgorithm.PS256, JWSAlgorithm.PS384, JWSAlgorithm.PS512,
                -> {
                    val rsaPub = publicKey as? RSAPublicKey ?: return false
                    jwt.verify(RSASSAVerifier(rsaPub))
                }
                JWSAlgorithm.EdDSA -> {
                    val alg = publicKey.algorithm
                    if (!alg.equals("Ed25519", ignoreCase = true) && !alg.equals("EdDSA", ignoreCase = true)) {
                        return false
                    }
                    val sigBytes = jwt.signature.decode()
                    if (sigBytes.size != ED25519_SIGNATURE_LENGTH_BYTES) return false
                    val sig = java.security.Signature.getInstance("Ed25519")
                    sig.initVerify(publicKey)
                    sig.update(jwt.signingInput)
                    sig.verify(sigBytes)
                }
                else -> false
            }
        } catch (_: Exception) {
            false
        }

    /**
     * Verifies a signed request object under `verifier_attestation` (OID4VP 1.0 §10.1).
     *
     * Fail-closed at every step:
     * - no [trustedAttesterKeys] configured → refuse;
     * - missing or malformed `jwt` header carrying the verifier attestation JWT → refuse;
     * - attestation `iss` missing or absent from [trustedAttesterKeys] → refuse;
     * - attestation signature fails against `trustedAttesterKeys[iss]` → refuse;
     * - attestation `exp` missing/expired or `nbf` in the future → refuse;
     * - attestation `sub` does not match `client_id` (stripping `verifier_attestation:` prefix) → refuse;
     * - attestation `cnf.jwk` missing/invalid or outer request-object JWS fails verification under `cnf.jwk` → refuse.
     */
    private fun verifyRequestObjectAgainstVerifierAttestation(
        jwt: SignedJWT,
        clientId: String?,
        requestUri: String,
    ) {
        fun reject(reason: String): Nothing =
            throw Oidc4VpException.AuthorizationRequestFetchFailed(
                requestUri = requestUri,
                reason = reason,
            )

        if (trustedAttesterKeys.isEmpty()) {
            reject(
                "Request object verification for client_id_scheme 'verifier_attestation' is refused " +
                    "without configured trust anchors (trustedAttesterKeys is empty).",
            )
        }

        val normalizedClientId =
            clientId
                ?.let {
                    if (it.startsWith("verifier_attestation:", ignoreCase = true)) {
                        it.substring("verifier_attestation:".length)
                    } else {
                        it
                    }
                }?.takeIf { it.isNotBlank() }
                ?: reject("client_id_scheme is 'verifier_attestation' but client_id is absent or empty")

        val attestationJwtRaw =
            (jwt.header.getCustomParam("jwt") as? String)?.takeIf { it.isNotBlank() }
                ?: reject("Request object for 'verifier_attestation' is missing required 'jwt' header")

        val attestationParsed =
            try {
                JWTParser.parse(attestationJwtRaw)
            } catch (e: Exception) {
                reject("Invalid verifier attestation JWT in 'jwt' header: ${e.message}")
            }
        val attestationJwt =
            attestationParsed as? SignedJWT
                ?: reject("Verifier attestation in 'jwt' header must be a signed JWS (got ${attestationParsed.javaClass.simpleName})")

        val attTyp = attestationJwt.header.type?.type
        if (attTyp == null) {
            if (haipMode) {
                reject("Missing verifier attestation JWT typ header; HAIP requires 'verifier-attestation+jwt'")
            }
        } else if (!attTyp.equals("verifier-attestation+jwt", ignoreCase = true)) {
            reject("Invalid verifier attestation JWT typ '$attTyp'; expected 'verifier-attestation+jwt'")
        }

        val attClaims =
            try {
                lenientJson.parseToJsonElement(attestationJwt.payload.toString()).jsonObject
            } catch (e: Exception) {
                reject("Invalid verifier attestation JWT payload: ${e.message}")
            }

        val attIss =
            (attClaims["iss"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: reject("Verifier attestation JWT is missing required 'iss' claim")

        val attesterKeyMap =
            trustedAttesterKeys[attIss]
                ?: reject("Verifier attestation issuer '$attIss' is not in trustedAttesterKeys (untrusted attester)")

        val attesterJwk =
            try {
                JWK.parse(attesterKeyMap)
            } catch (e: Exception) {
                reject("Configured trusted attester JWK for '$attIss' is invalid: ${e.message}")
            }
        val attesterVerifier =
            verifierFor(attesterJwk)
                ?: reject("Configured trusted attester JWK for '$attIss' has unsupported key type")

        val attVerified = runCatching { attestationJwt.verify(attesterVerifier) }.getOrDefault(false)
        if (!attVerified) {
            reject("Verifier attestation JWT signature verification failed for issuer '$attIss'")
        }

        val nowSeconds = System.currentTimeMillis() / 1000L
        val clockSkewSeconds = 60L
        val exp =
            (attClaims["exp"] as? JsonPrimitive)?.longOrNull
                ?: reject("Verifier attestation JWT is missing required 'exp' claim")
        if (nowSeconds > exp + clockSkewSeconds) {
            reject("Verifier attestation JWT is expired (exp=$exp)")
        }
        (attClaims["nbf"] as? JsonPrimitive)?.longOrNull?.let { nbf ->
            if (nowSeconds + clockSkewSeconds < nbf) {
                reject("Verifier attestation JWT is not yet valid (nbf=$nbf)")
            }
        }

        val attSub =
            (attClaims["sub"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: reject("Verifier attestation JWT is missing required 'sub' claim")
        if (attSub != normalizedClientId) {
            reject(
                "Verifier attestation 'sub' ('$attSub') does not match client_id ('$normalizedClientId')",
            )
        }

        val cnfJwkObj =
            (attClaims["cnf"] as? JsonObject)?.get("jwk") as? JsonObject
                ?: reject("Verifier attestation JWT is missing required 'cnf.jwk'")
        val cnfJwk =
            try {
                JWK.parse(cnfJwkObj.toString())
            } catch (e: Exception) {
                reject("Invalid 'cnf.jwk' in verifier attestation JWT: ${e.message}")
            }
        if (jwt.header.keyID != null && cnfJwk.keyID != null && jwt.header.keyID != cnfJwk.keyID) {
            reject("Request object 'kid' ('${jwt.header.keyID}') does not match attestation 'cnf.jwk.kid' ('${cnfJwk.keyID}')")
        }
        val outerVerifier =
            verifierFor(cnfJwk)
                ?: reject("Unsupported key type in verifier attestation 'cnf.jwk'")
        val outerVerified = runCatching { jwt.verify(outerVerifier) }.getOrDefault(false)
        if (!outerVerified) {
            reject(
                "Request object JWS signature verification failed against verifier attestation 'cnf.jwk' " +
                    "for client_id '$clientId'",
            )
        }
    }

    /**
     * Verifies a signed request object against the client's DID document
     * (OID4VP `client_id_scheme=did`).
     *
     * Fail-closed at every step:
     * - no [didResolver] configured → reject (the verifier identity cannot be pinned);
     * - `client_id` absent or not a valid DID → reject;
     * - DID resolution fails → reject;
     * - no verification method matches the JWS `kid` (or, when `kid` is absent, no
     *   `authentication`-authorized verification method) → reject;
     * - signature does not verify against any candidate key → reject.
     *
     * @throws Oidc4VpException.AuthorizationRequestFetchFailed on any of the above
     */
    private suspend fun verifyRequestObjectAgainstClientDid(
        jwt: SignedJWT,
        clientId: String?,
        requestUri: String,
    ) {
        fun reject(reason: String): Nothing =
            throw Oidc4VpException.AuthorizationRequestFetchFailed(
                requestUri = requestUri,
                reason = reason,
            )

        val normalizedDid = clientId?.removePrefix("decentralized_identifier:")
        if (normalizedDid == null || !normalizedDid.startsWith("did:")) {
            reject("client_id_scheme is 'did' but client_id '${clientId ?: "<absent>"}' is not a DID")
        }

        val resolver =
            didResolver
                ?: reject(
                    "Signed request object with DID client_id '$clientId' cannot be verified: " +
                        "no DidResolver is configured on Oidc4VpService. Configure a DidResolver " +
                        "to pin request-object signing keys to the verifier's DID document " +
                        "(rejecting per fail-closed policy).",
                )

        val did =
            try {
                Did(normalizedDid)
            } catch (e: IllegalArgumentException) {
                reject("client_id '$clientId' is not a valid DID: ${e.message}")
            }

        val document =
            when (val result = resolver.resolve(did)) {
                is DidResolutionResult.Success -> result.document
                // §4.4: a deactivated DID resolves to no document. The request object's signing
                // key can no longer be pinned to a revoked verifier identity, so reject rather
                // than treating this as an ordinary "not found".
                is DidResolutionResult.Deactivated ->
                    reject(
                        "client_id '$clientId' is deactivated — request object signing key cannot be " +
                            "pinned to a revoked verifier identity",
                    )
                else ->
                    reject(
                        "DID resolution of client_id '$clientId' failed (${result.javaClass.simpleName}) — " +
                            "request object signing key cannot be pinned",
                    )
            }

        // Request-object signing is an authentication act: regardless of how the key is
        // selected (kid or not), it must be authorized under the DID document's
        // `authentication` relationship — a key listed only under e.g. assertionMethod
        // or keyAgreement must not authenticate the verifier.
        val authenticationAuthorized =
            document.verificationMethod
                .filter { vm -> document.authentication.any { it.value == vm.id.value } }
        val kid = jwt.header.keyID
        val candidates =
            if (kid != null) {
                authenticationAuthorized
                    .filter { vm -> verificationMethodMatchesKid(vm, kid) }
                    .ifEmpty {
                        reject(
                            "No authentication-authorized verification method matching kid '$kid' " +
                                "found in DID document of client_id '$clientId'",
                        )
                    }
            } else {
                authenticationAuthorized.ifEmpty {
                    reject(
                        "Request object has no kid and DID document of client_id '$clientId' " +
                            "has no authentication-authorized verification method",
                    )
                }
            }

        val verified =
            candidates.any { vm ->
                runCatching { verifyJwsWithVerificationMethod(jwt, vm) }.getOrDefault(false)
            }
        if (!verified) {
            reject(
                "Request object signature verification failed against the DID document keys " +
                    "of client_id '$clientId'",
            )
        }
    }

    /**
     * Matches a DID document verification method against a JWS `kid`, which may be a full
     * DID URL (`did:ex:123#key-1`), a relative fragment (`#key-1`), or a bare key id
     * (`key-1`).
     */
    private fun verificationMethodMatchesKid(
        vm: VerificationMethod,
        kid: String,
    ): Boolean {
        val vmId = vm.id.value
        return when {
            kid.startsWith("did:") -> vmId == kid
            kid.startsWith("#") -> vmId.endsWith(kid)
            else -> vmId.endsWith("#$kid")
        }
    }

    /**
     * Verifies the JWS of a request object against a DID document verification method.
     *
     * Algorithm/key-type confusion is rejected:
     * - `EdDSA` → Ed25519 key from `publicKeyJwk` (OKP/Ed25519) or `publicKeyMultibase`,
     *   verified via JCA (avoids Nimbus' optional Tink dependency for Ed25519);
     * - `ES256` → EC P-256 key from `publicKeyJwk` or `publicKeyMultibase`, verified via Nimbus [ECDSAVerifier];
     * - `ES384` → EC P-384 key from `publicKeyJwk`, verified via Nimbus [ECDSAVerifier];
     * - `ES512` → EC P-521 key from `publicKeyJwk`, verified via Nimbus [ECDSAVerifier];
     * - `RS256` → RSA key from `publicKeyJwk`, verified via Nimbus [RSASSAVerifier].
     *
     * Any other algorithm, missing/unsupported key material, or verification error yields
     * `false` (fail-closed).
     */
    private fun verifyJwsWithVerificationMethod(
        jwt: SignedJWT,
        vm: VerificationMethod,
    ): Boolean =
        when (jwt.header.algorithm) {
            JWSAlgorithm.EdDSA -> {
                val publicKey = extractEd25519PublicKey(vm)
                if (publicKey == null) {
                    false
                } else {
                    try {
                        val signatureBytes = jwt.signature.decode()
                        if (signatureBytes.size != ED25519_SIGNATURE_LENGTH_BYTES) {
                            false
                        } else {
                            val signature = java.security.Signature.getInstance("Ed25519")
                            signature.initVerify(publicKey)
                            signature.update(jwt.signingInput)
                            signature.verify(signatureBytes)
                        }
                    } catch (_: Exception) {
                        false
                    }
                }
            }
            JWSAlgorithm.ES256 -> verifyEcJwsWithVerificationMethod(jwt, vm, Curve.P_256)
            JWSAlgorithm.ES384 -> verifyEcJwsWithVerificationMethod(jwt, vm, Curve.P_384)
            JWSAlgorithm.ES512 -> verifyEcJwsWithVerificationMethod(jwt, vm, Curve.P_521)
            JWSAlgorithm.RS256 -> {
                try {
                    val jwkMap =
                        vm.publicKeyJwk
                            ?.filterValues { it != null }
                            ?.mapValues { (_, value) -> value as Any }
                            ?: return false
                    val rsaKey = JWK.parse(jwkMap) as? RSAKey ?: return false
                    jwt.verify(RSASSAVerifier(rsaKey.toPublicJWK()))
                } catch (_: Exception) {
                    false
                }
            }
            else -> false
        }

    private fun verifyEcJwsWithVerificationMethod(
        jwt: SignedJWT,
        vm: VerificationMethod,
        expectedCurve: Curve,
    ): Boolean =
        try {
            val ecKey =
                extractEcKeyFromJwk(vm, expectedCurve)
                    ?: if (expectedCurve == Curve.P_256) extractP256KeyFromMultibase(vm) else null
            if (ecKey == null) {
                false
            } else {
                jwt.verify(ECDSAVerifier(ecKey.toPublicJWK()))
            }
        } catch (_: Exception) {
            false
        }

    private fun extractEcKeyFromJwk(
        vm: VerificationMethod,
        expectedCurve: Curve,
    ): ECKey? {
        val jwkMap =
            vm.publicKeyJwk
                ?.filterValues { it != null }
                ?.mapValues { (_, value) -> value as Any }
                ?: return null
        val ecKey = JWK.parse(jwkMap) as? ECKey ?: return null
        return if (ecKey.curve == expectedCurve) ecKey else null
    }

    /**
     * Extracts a NIST P-256 [ECKey] from a verification method's `publicKeyMultibase`
     * (multicodec `p256-pub` `0x80 0x24` followed by a 33-byte SEC1 compressed point or a
     * 65-byte SEC1 uncompressed point). Returns `null` on any failure (fail-closed).
     */
    private fun extractP256KeyFromMultibase(vm: VerificationMethod): ECKey? {
        val multibase = vm.publicKeyMultibase ?: return null
        if (multibase.length < 2) return null
        val decoded =
            try {
                when (multibase[0]) {
                    'z' -> multibase.substring(1).decodeBase58()
                    'u' -> Base64.getUrlDecoder().decode(multibase.substring(1))
                    else -> return null
                }
            } catch (_: Exception) {
                return null
            }
        if (decoded.size < 3 || decoded[0] != 0x80.toByte() || decoded[1] != 0x24.toByte()) {
            return null
        }
        val sec1 = decoded.copyOfRange(2, decoded.size)
        val (x, y) =
            when {
                sec1.size == 33 && (sec1[0] == 0x02.toByte() || sec1[0] == 0x03.toByte()) -> {
                    val xVal = java.math.BigInteger(1, sec1.copyOfRange(1, 33))
                    if (xVal >= P256_PRIME) return null
                    val rhs =
                        xVal
                            .modPow(java.math.BigInteger.valueOf(3), P256_PRIME)
                            .add(P256_A.multiply(xVal))
                            .add(P256_B)
                            .mod(P256_PRIME)
                    var yVal = rhs.modPow(P256_SQRT_EXPONENT, P256_PRIME)
                    if (yVal.multiply(yVal).mod(P256_PRIME) != rhs) return null
                    val wantOdd = sec1[0] == 0x03.toByte()
                    if (yVal.testBit(0) != wantOdd) {
                        yVal = P256_PRIME.subtract(yVal)
                    }
                    xVal to yVal
                }
                sec1.size == 65 && sec1[0] == 0x04.toByte() -> {
                    val xVal = java.math.BigInteger(1, sec1.copyOfRange(1, 33))
                    val yVal = java.math.BigInteger(1, sec1.copyOfRange(33, 65))
                    if (xVal >= P256_PRIME || yVal >= P256_PRIME) return null
                    val rhs =
                        xVal
                            .modPow(java.math.BigInteger.valueOf(3), P256_PRIME)
                            .add(P256_A.multiply(xVal))
                            .add(P256_B)
                            .mod(P256_PRIME)
                    if (yVal.multiply(yVal).mod(P256_PRIME) != rhs) return null
                    xVal to yVal
                }
                else -> return null
            }
        return ECKey
            .Builder(
                Curve.P_256,
                Base64URL.encode(toUnsignedFixedBytes(x, 32)),
                Base64URL.encode(toUnsignedFixedBytes(y, 32)),
            ).build()
    }

    private fun toUnsignedFixedBytes(
        value: java.math.BigInteger,
        width: Int,
    ): ByteArray {
        val raw = value.toByteArray()
        val start = if (raw.size > 1 && raw[0] == 0.toByte()) 1 else 0
        val len = raw.size - start
        val out = ByteArray(width)
        System.arraycopy(raw, start, out, width - len, len)
        return out
    }

    /**
     * Extracts an Ed25519 [PublicKey] from a verification method's `publicKeyJwk`
     * (OKP/Ed25519) or `publicKeyMultibase` (base58btc `z` prefix; multicodec
     * `ed25519-pub` `0xED 0x01` + 32 bytes, or raw 32 bytes).
     *
     * Mirrors `ProofEngineUtils` in credential-api, but constructs the key via the
     * standard RFC 8410 SubjectPublicKeyInfo prefix + JCA `KeyFactory` (no BouncyCastle
     * dependency in this module). Returns `null` on any failure (fail-closed).
     */
    private fun extractEd25519PublicKey(vm: VerificationMethod): PublicKey? {
        vm.publicKeyJwk?.let { jwkMap ->
            val kty = jwkMap["kty"] as? String ?: return null
            if (kty != "OKP" || jwkMap["crv"] as? String != "Ed25519") return null
            val x = jwkMap["x"] as? String ?: return null
            val raw =
                try {
                    Base64.getUrlDecoder().decode(x)
                } catch (_: IllegalArgumentException) {
                    return null
                }
            return createEd25519PublicKey(raw)
        }

        vm.publicKeyMultibase?.let { multibase ->
            if (multibase.length < 2) return null
            val decoded =
                try {
                    when (multibase[0]) {
                        'z' -> multibase.substring(1).decodeBase58()
                        'u' -> Base64.getUrlDecoder().decode(multibase.substring(1))
                        else -> return null
                    }
                } catch (_: Exception) {
                    return null
                }
            val raw =
                when {
                    decoded.size == ED25519_RAW_PUBLIC_KEY_LENGTH_BYTES + 2 &&
                        decoded[0] == 0xED.toByte() &&
                        decoded[1] == 0x01.toByte() ->
                        decoded.copyOfRange(2, decoded.size)
                    decoded.size == ED25519_RAW_PUBLIC_KEY_LENGTH_BYTES -> decoded
                    else -> return null
                }
            return createEd25519PublicKey(raw)
        }

        return null
    }

    /**
     * Constructs an Ed25519 [PublicKey] from raw 32-byte key material by prepending the
     * fixed RFC 8410 SubjectPublicKeyInfo DER prefix and going through the JCA
     * `KeyFactory`. Returns `null` on failure (fail-closed).
     */
    private fun createEd25519PublicKey(rawKeyBytes: ByteArray): PublicKey? {
        if (rawKeyBytes.size != ED25519_RAW_PUBLIC_KEY_LENGTH_BYTES) return null
        return try {
            val spki = ED25519_SPKI_PREFIX + rawKeyBytes
            KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(spki))
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Verifies the JWS signature of a request object against the verifier's JWK Set.
     *
     * @throws Oidc4VpException.AuthorizationRequestFetchFailed when no key verifies the signature
     */
    private fun verifyRequestObjectSignature(
        jwt: SignedJWT,
        jwks: JWKSet,
        requestUri: String,
    ) {
        val kid = jwt.header.keyID
        val candidates = jwks.keys.filter { kid == null || it.keyID == null || it.keyID == kid }

        val verified =
            candidates.any { jwk ->
                val verifier = verifierFor(jwk) ?: return@any false
                runCatching { jwt.verify(verifier) }.getOrDefault(false)
            }

        if (!verified) {
            throw Oidc4VpException.AuthorizationRequestFetchFailed(
                requestUri = requestUri,
                reason = "Request object signature verification failed against client_metadata jwks",
            )
        }
    }

    /** Builds a [JWSVerifier] for the given JWK, or `null` if the key type is unsupported. */
    private fun verifierFor(jwk: JWK): JWSVerifier? =
        try {
            when (jwk) {
                is ECKey -> ECDSAVerifier(jwk.toPublicJWK())
                is RSAKey -> RSASSAVerifier(jwk)
                is OctetKeyPair -> jcaEd25519Verifier(jwk)
                else -> null
            }
        } catch (_: Throwable) {
            null
        }

    /**
     * Builds a JCA `Signature.getInstance("Ed25519")` [JWSVerifier] without requiring
     * Nimbus' optional `com.google.crypto.tink` dependency.
     */
    private fun jcaEd25519Verifier(jwk: OctetKeyPair): JWSVerifier? {
        if (jwk.curve != Curve.Ed25519) return null
        val publicKey = createEd25519PublicKey(jwk.decodedX ?: return null) ?: return null
        return object : JWSVerifier {
            private val jcaContext = JCAContext()

            override fun supportedJWSAlgorithms(): Set<JWSAlgorithm> = setOf(JWSAlgorithm.EdDSA)

            override fun getJCAContext(): JCAContext = jcaContext

            override fun verify(
                header: JWSHeader,
                signingInput: ByteArray,
                signature: Base64URL,
            ): Boolean {
                if (header.algorithm != JWSAlgorithm.EdDSA) return false
                val sigBytes = signature.decode()
                if (sigBytes.size != ED25519_SIGNATURE_LENGTH_BYTES) return false
                return try {
                    val sig = java.security.Signature.getInstance("Ed25519")
                    sig.initVerify(publicKey)
                    sig.update(signingInput)
                    sig.verify(sigBytes)
                } catch (_: Exception) {
                    false
                }
            }
        }
    }

    /**
     * Resolves [ClientIdScheme] from either the explicit `client_id_scheme` parameter
     * (OID4VP Drafts) or an OID4VP 1.0 Client Identifier Prefix (`<prefix>:<value>` in `client_id`).
     */
    private fun resolveClientIdScheme(
        explicitScheme: String?,
        clientId: String?,
    ): ClientIdScheme {
        if (!explicitScheme.isNullOrBlank()) {
            return ClientIdScheme.fromString(explicitScheme)
        }
        val id = clientId?.takeIf { it.isNotBlank() } ?: return ClientIdScheme.PRE_REGISTERED
        val prefix = id.substringBefore(':', missingDelimiterValue = "").lowercase()
        return when (prefix) {
            "redirect_uri" -> ClientIdScheme.REDIRECT_URI
            "entity_id" -> ClientIdScheme.ENTITY_ID
            "openid_federation" -> ClientIdScheme.OPENID_FEDERATION
            "did" -> ClientIdScheme.DID
            "decentralized_identifier" -> ClientIdScheme.DECENTRALIZED_IDENTIFIER
            "x509_san_dns" -> ClientIdScheme.X509_SAN_DNS
            "x509_san_uri" -> ClientIdScheme.X509_SAN_URI
            "x509_hash" -> ClientIdScheme.X509_HASH
            "origin" -> ClientIdScheme.ORIGIN
            "verifier_attestation" -> ClientIdScheme.VERIFIER_ATTESTATION
            else -> ClientIdScheme.PRE_REGISTERED
        }
    }

    /**
     * Builds an [AuthorizationRequest] from a JSON document (plain JSON request or
     * JWT request object claims).
     */
    private fun buildAuthorizationRequestFromJson(jsonElement: JsonObject): AuthorizationRequest {
        // presentation_definition may be a nested JsonObject or an embedded JSON string
        val presentationDefinition =
            jsonElement["presentation_definition"]?.let { elem ->
                when {
                    elem is JsonObject -> elem
                    elem is JsonPrimitive && elem.isString ->
                        try {
                            Json.parseToJsonElement(elem.content).jsonObject
                        } catch (_: Exception) {
                            null
                        }
                    else -> null
                }
            }

        val dcqlQuery =
            jsonElement["dcql_query"]?.let { elem ->
                try {
                    when {
                        elem is JsonObject -> lenientJson.decodeFromJsonElement<DcqlQuery>(elem)
                        elem is JsonPrimitive && elem.isString -> lenientJson.decodeFromString<DcqlQuery>(elem.content)
                        else -> null
                    }
                } catch (_: Exception) {
                    null
                }
            }

        val clientId = jsonElement["client_id"]?.jsonPrimitive?.contentOrNull
        val explicitScheme = jsonElement["client_id_scheme"]?.jsonPrimitive?.contentOrNull

        return AuthorizationRequest(
            responseUri = jsonElement["response_uri"]?.jsonPrimitive?.contentOrNull,
            redirectUri = jsonElement["redirect_uri"]?.jsonPrimitive?.contentOrNull,
            clientId = clientId,
            clientIdScheme = resolveClientIdScheme(explicitScheme, clientId),
            requestUri = jsonElement["request_uri"]?.jsonPrimitive?.contentOrNull,
            presentationDefinition = presentationDefinition,
            nonce = jsonElement["nonce"]?.jsonPrimitive?.contentOrNull,
            state = jsonElement["state"]?.jsonPrimitive?.contentOrNull,
            responseMode = jsonElement["response_mode"]?.jsonPrimitive?.contentOrNull,
            dcqlQuery = dcqlQuery,
            clientMetadata = jsonElement["client_metadata"] as? JsonObject,
        )
    }

    /**
     * Fetches verifier metadata.
     *
     * @param verifierUrl Verifier URL
     * @return Verifier metadata
     */
    suspend fun fetchVerifierMetadata(verifierUrl: String): VerifierMetadata =
        withContext(Dispatchers.IO) {
            if (!org.trustweave.core.net.HttpUrlPolicy
                    .isHttpsOrLoopbackHttp(verifierUrl)
            ) {
                throw Oidc4VpException.MetadataFetchFailed(
                    verifierUrl = verifierUrl,
                    reason = "verifierUrl must use https (plain http is only allowed for loopback hosts)",
                )
            }
            val request =
                Request
                    .Builder()
                    .url("$verifierUrl/.well-known/openid-credential-verifier")
                    .get()
                    .build()

            val body =
                httpClient.newCall(request).execute().use { response ->
                    val code = response.code
                    val successful = response.isSuccessful
                    val rawBody =
                        try {
                            response.readBodyBounded()
                        } catch (e: java.io.IOException) {
                            throw Oidc4VpException.MetadataFetchFailed(
                                verifierUrl = verifierUrl,
                                reason = "Response body unreadable or too large: ${e.message}",
                            )
                        } ?: throw Oidc4VpException.MetadataFetchFailed(
                            verifierUrl = verifierUrl,
                            reason = "Empty response body",
                        )

                    if (!successful) {
                        throw Oidc4VpException.MetadataFetchFailed(
                            verifierUrl = verifierUrl,
                            reason = "HTTP $code: ${rawBody.take(MAX_ERROR_BODY_CHARS)}",
                        )
                    }
                    rawBody
                }

            lenientJson.decodeFromString<VerifierMetadata>(body)
        }

    /**
     * Creates a VP token JWT from a VerifiablePresentation.
     *
     * The presentation envelope is serialized with the module's kotlinx-serialization models,
     * but the embedded `verifiableCredential` array is replaced with verifier-consumable W3C
     * credential JSON produced by [credentialToW3cJson].
     */
    private suspend fun createVpTokenJwt(
        presentation: VerifiablePresentation,
        holderDid: String,
        keyId: String,
        authorizationRequest: AuthorizationRequest,
    ): String {
        val encoded = vpJson.encodeToJsonElement(VerifiablePresentation.serializer(), presentation).jsonObject
        val vp =
            JsonObject(
                encoded + (
                    "verifiableCredential" to
                        JsonArray(presentation.verifiableCredential.map { credentialToW3cJson(it) })
                ),
            )
        return signVpTokenJwt(vp, holderDid, keyId, authorizationRequest)
    }

    /**
     * Creates a VP token JWT wrapping the selected credentials in a W3C Verifiable Presentation.
     */
    private suspend fun createVpTokenJwtFromCredentials(
        credentials: List<VerifiableCredential>,
        holderDid: String,
        keyId: String,
        authorizationRequest: AuthorizationRequest,
    ): String {
        val vpContext =
            if (credentials.any { it.isVc2 }) {
                "https://www.w3.org/ns/credentials/v2"
            } else {
                W3C_CREDENTIALS_V1_CONTEXT
            }
        val vp =
            buildJsonObject {
                put("@context", JsonArray(listOf(JsonPrimitive(vpContext))))
                put("type", JsonArray(listOf(JsonPrimitive("VerifiablePresentation"))))
                put("holder", holderDid)
                put("verifiableCredential", JsonArray(credentials.map { credentialToW3cJson(it) }))
            }
        return signVpTokenJwt(vp, holderDid, keyId, authorizationRequest)
    }

    /** Serializes a credential into the verifier-consumable W3C JSON used in a vp_token. */
    private fun credentialToW3cJson(credential: VerifiableCredential): JsonObject =
        org.trustweave.credential.pex.W3cCredentialJson
            .toJson(credential)

    /**
     * Signs a VP token JWT embedding [vp] under the `vp` claim.
     *
     * The `aud` claim is the verifier's `client_id` (or, when absent, the response endpoint)
     * from the authorization request; the `nonce` claim echoes the request nonce.
     */
    private suspend fun signVpTokenJwt(
        vp: JsonObject,
        holderDid: String,
        keyId: String,
        authorizationRequest: AuthorizationRequest,
    ): String {
        val alg = resolveJwsAlgorithm(keyId)
        val header =
            buildJsonObject {
                put("alg", alg)
                put("typ", "JWT")
                put("kid", keyId)
            }

        val now = System.currentTimeMillis() / 1000
        val payload =
            buildJsonObject {
                put("iss", holderDid)
                authorizationRequest.audience?.let { put("aud", it) }
                put("iat", now)
                put("exp", now + 3600) // 1 hour expiration
                authorizationRequest.nonce?.let { put("nonce", it) }
                put("vp", vp)
            }

        return signJwt(header, payload, keyId)
    }

    private suspend fun resolveJwsAlgorithm(keyId: String): String =
        when (val pub = kms.getPublicKey(KeyId(keyId))) {
            is org.trustweave.kms.results.GetPublicKeyResult.Success ->
                when (pub.keyHandle.algorithm.uppercase()) {
                    "ED25519", "EDDSA" -> "EdDSA"
                    "P-256", "P256", "ES256" -> "ES256"
                    "P-384", "P384", "ES384" -> "ES384"
                    "P-521", "P521", "ES512" -> "ES512"
                    "SECP256K1", "ES256K" -> "ES256K"
                    "RSA-2048", "RSA2048", "RS256" -> "RS256"
                    "RSA-3072", "RSA3072", "RS384" -> "RS384"
                    "RSA-4096", "RSA4096", "RS512" -> "RS512"
                    else -> "EdDSA"
                }
            else -> "EdDSA"
        }

    /**
     * Builds the DIF `presentation_submission` for the given presentation definition,
     * mapping each input descriptor to the satisfying credential's position in the
     * vp_token's `verifiableCredential` array.
     *
     * Returns `null` when there is no presentation definition or it cannot be decoded.
     *
     * Per DIF PEX v2.0, when a presentation definition carries no `submission_requirements`
     * every input descriptor is required. If any descriptor is not satisfied by the
     * supplied credentials, a [Oidc4VpException.RequiredCredentialMissing] is thrown so
     * the holder gets a clear error instead of a silently partial submission. When
     * `submission_requirements` are present, unmatched descriptors are tolerated (the
     * requirements may only demand a subset) and simply omitted from the descriptor map.
     */
    private fun buildPresentationSubmission(
        presentationDefinition: JsonObject?,
        credentials: List<VerifiableCredential>,
    ): JsonObject? {
        if (presentationDefinition == null) return null

        val definition =
            try {
                lenientJson.decodeFromJsonElement<PresentationDefinition>(presentationDefinition)
            } catch (_: Exception) {
                return null
            }

        val matches = PresentationDefinitionMatcher.match(definition, credentials)

        // submission_requirements absent → all input descriptors are required (PEX v2.0 §4.2)
        if (definition.submissionRequirements.isNullOrEmpty()) {
            val unmatched =
                definition.inputDescriptors
                    .filter { matches[it.id].isNullOrEmpty() }
                    .map { it.id }
            if (unmatched.isNotEmpty()) {
                throw Oidc4VpException.RequiredCredentialMissing(
                    definitionId = definition.id,
                    descriptorIds = unmatched,
                )
            }
        }

        val descriptorMap =
            definition.inputDescriptors.mapNotNull { descriptor ->
                val matched = matches[descriptor.id]?.firstOrNull() ?: return@mapNotNull null
                val index = credentials.indexOf(matched)
                if (index < 0) return@mapNotNull null
                DescriptorMap(
                    id = descriptor.id,
                    format = credentialFormatOf(matched),
                    path = "$.verifiableCredential[$index]",
                )
            }
        if (descriptorMap.isEmpty()) return null

        val submission =
            PresentationSubmission(
                id = UUID.randomUUID().toString(),
                definitionId = definition.id,
                descriptorMap = descriptorMap,
            )
        return lenientJson.encodeToJsonElement(PresentationSubmission.serializer(), submission).jsonObject
    }

    /**
     * Maps a credential's proof type to its registered OID4VP format identifier
     * (OID4VP v1.0 Appendix B): `jwt_vc_json`, `ldp_vc`, `vc+sd-jwt`, `mso_mdoc`.
     */
    private fun credentialFormatOf(credential: VerifiableCredential): String =
        when (val proof = credential.proof) {
            is CredentialProof.SdJwtVcProof -> "vc+sd-jwt"
            is CredentialProof.MdocProof -> "mso_mdoc"
            is CredentialProof.JwtProof -> "jwt_vc_json"
            is CredentialProof.CoseProof -> "vc+cose"
            is CredentialProof.DataIntegrityProof -> "ldp_vc"
            else -> "ldp_vc"
        }

    /**
     * Signs a JWT.
     */
    private suspend fun signJwt(
        header: JsonObject,
        payload: JsonObject,
        keyId: String,
    ): String {
        val headerBase64 =
            Base64
                .getUrlEncoder()
                .withoutPadding()
                .encodeToString(compactJwtJson.encodeToString(JsonObject.serializer(), header).toByteArray(Charsets.UTF_8))
        val payloadBase64 =
            Base64
                .getUrlEncoder()
                .withoutPadding()
                .encodeToString(compactJwtJson.encodeToString(JsonObject.serializer(), payload).toByteArray(Charsets.UTF_8))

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
        val jwsAlg = (header["alg"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val signature = ensureJwsSignatureFormat(rawSignature, jwsAlg)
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
     * Parses query parameters from URL query string.
     */
    private fun parseQueryParameters(query: String?): Map<String, String> {
        if (query.isNullOrBlank()) return emptyMap()

        return query.split("&").associate { param ->
            val parts = param.split("=", limit = 2)
            val key = URLDecoder.decode(parts[0], "UTF-8")
            val value = if (parts.size > 1) URLDecoder.decode(parts[1], "UTF-8") else ""
            key to value
        }
    }

    /**
     * Extracts verifier URL from request URI.
     */
    private fun extractVerifierUrl(requestUri: String): String? =
        try {
            val uri = java.net.URI(requestUri)
            val scheme = uri.scheme
            val authority = uri.authority
            if (scheme != null && authority != null) {
                "$scheme://$authority"
            } else {
                null
            }
        } catch (e: Exception) {
            null
        }

    /**
     * Extracts requested credential types from presentation definition.
     */
    private fun extractCredentialTypes(presentationDefinition: JsonObject?): List<String> {
        if (presentationDefinition == null) return emptyList()

        // Extract from input_descriptors
        val inputDescriptors = presentationDefinition["input_descriptors"]?.jsonArray ?: return emptyList()
        return inputDescriptors.mapNotNull { descriptor ->
            descriptor.jsonObject["constraints"]
                ?.jsonObject
                ?.get("fields")
                ?.jsonArray
                ?.firstOrNull()
                ?.jsonObject
                ?.get("path")
                ?.jsonArray
                ?.firstOrNull()
                ?.jsonPrimitive
                ?.content
        }
    }
}
