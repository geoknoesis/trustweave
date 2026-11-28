package org.trustweave.credential.proof.internal.engines

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.util.Base64URL
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import org.trustweave.core.identifiers.Iri
import org.trustweave.core.identifiers.KeyId
import org.trustweave.credential.format.ProofSuiteId
import org.trustweave.credential.identifiers.CredentialId
import org.trustweave.credential.identifiers.StatusListId
import org.trustweave.credential.internal.CredentialConstants
import org.trustweave.credential.internal.RevocationChecker
import org.trustweave.credential.model.CredentialType
import org.trustweave.credential.model.StatusPurpose
import org.trustweave.credential.model.vc.CredentialProof
import org.trustweave.credential.model.vc.CredentialStatus
import org.trustweave.credential.model.vc.Issuer
import org.trustweave.credential.model.vc.VerifiableCredential
import org.trustweave.credential.model.vc.VerifiablePresentation
import org.trustweave.credential.proof.KMS_KEY_ID_OPTION
import org.trustweave.credential.requests.IssuanceRequest
import org.trustweave.credential.requests.PresentationRequest
import org.trustweave.credential.requests.VerificationOptions
import org.trustweave.credential.results.VerificationResult
import org.trustweave.credential.spi.proof.ProofEngine
import org.trustweave.credential.spi.proof.ProofEngineCapabilities
import org.trustweave.credential.spi.proof.ProofEngineConfig
import org.trustweave.credential.spi.status.CredentialStatusCheckResult
import org.trustweave.credential.spi.status.CredentialStatusChecker
import org.trustweave.kms.KeyManagementService
import org.trustweave.kms.results.SignResult
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Date
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Instant
import java.time.Instant as JavaInstant

/**
 * SD-JWT-VC (Selective Disclosure JWT Verifiable Credential) proof engine.
 *
 * Implements the IETF SD-JWT-VC specification (draft-ietf-oauth-sd-jwt-vc) with full
 * selective disclosure support. Each credential subject claim is individually disclosable:
 *
 * - **Issue**: Claims are replaced by `_sd` hashes in the JWT; the raw disclosure strings
 *   are stored in [CredentialProof.SdJwtVcProof.disclosures]. When the credential subject
 *   id is a DID, a `cnf` claim (RFC 7800, kid-style) binds the credential to that holder
 *   DID for presentation-time key binding.
 * - **Verify**: Disclosure hashes are verified against the `_sd` array in the JWT claims.
 * - **Present**: Holder selects which disclosures to reveal; a Key Binding JWT (KB-JWT)
 *   is appended when a `challenge` is provided in [ProofOptions].
 *
 * Compact format: `<Issuer-signed JWT>~<Disclosure 1>~...~<Disclosure N>~[<KB-JWT>]`
 */
internal class SdJwtProofEngine(
    private val config: ProofEngineConfig = ProofEngineConfig(),
) : ProofEngine {
    override val format = ProofSuiteId.SD_JWT_VC
    override val formatName = "SD-JWT-VC"
    override val formatVersion = "draft-ietf-oauth-sd-jwt-vc-04"

    override val capabilities =
        ProofEngineCapabilities(
            selectiveDisclosure = true,
            zeroKnowledge = false,
            revocation = true,
            presentation = true,
            predicates = false,
        )

    private val logger = LoggerFactory.getLogger(SdJwtProofEngine::class.java)
    private val b64url = Base64.getUrlEncoder().withoutPadding()
    private val b64urlDec = Base64.getUrlDecoder()
    private val random = SecureRandom()

    // -------------------------------------------------------------------------
    // Issue
    // -------------------------------------------------------------------------

    override suspend fun issue(request: IssuanceRequest): VerifiableCredential {
        require(request.format == format) {
            "Request format ${request.format.value} does not match engine format ${format.value}"
        }

        val issuerIri =
            request.issuer.let { issuer ->
                when (issuer) {
                    is Issuer.IriIssuer -> issuer.id
                    is Issuer.ObjectIssuer -> issuer.id
                }
            }

        val verificationKeyId =
            ProofEngineUtils.extractKeyId(request.issuerKeyId?.value)
                ?: throw IllegalArgumentException("issuerKeyId is required for SD-JWT-VC signing")
        val signingKeyId =
            (request.proofOptions?.additionalOptions?.get(KMS_KEY_ID_OPTION) as? String)
                ?.takeIf { it.isNotBlank() }
                ?: verificationKeyId

        // Build per-claim disclosures
        val disclosures = mutableListOf<String>()
        val sdHashes = mutableListOf<String>()

        for ((claimName, claimValue) in request.credentialSubject.claims) {
            val (discB64, hashB64) = createDisclosure(claimName, claimValue)
            disclosures.add(discB64)
            sdHashes.add(hashB64)
        }

        val now = JavaInstant.now()
        val claimsBuilder =
            JWTClaimsSet
                .Builder()
                .issuer(issuerIri.value)
                .subject(request.credentialSubject.id?.value ?: "")
                .issueTime(Date.from(now))
                .claim("_sd_alg", "sha-256")
                .claim(
                    "vct",
                    request.type.firstOrNull { it.value != "VerifiableCredential" }?.value
                        ?: "VerifiableCredential",
                ).claim("vc", buildVcClaim(request, sdHashes))

        request.validFrom?.let {
            claimsBuilder.notBeforeTime(Date.from(JavaInstant.ofEpochSecond(it.epochSeconds)))
        }
        request.validUntil?.let {
            claimsBuilder.expirationTime(Date.from(JavaInstant.ofEpochSecond(it.epochSeconds)))
        }

        // Holder binding (RFC 7800 / SD-JWT VC): emit `cnf.jwk` when the holder's public JWK
        // is available (from proofOptions.additionalOptions["holderJwk"] or resolved from the
        // holder DID's authentication/verification method) alongside `cnf.kid` when the holder
        // is identified by a DID.
        val holderDid = request.credentialSubject.id?.takeIf { it.isDid }
        val explicitHolderJwk =
            (request.proofOptions?.additionalOptions?.get("holderJwk") as? Map<*, *>)
                ?.entries
                ?.mapNotNull { (k, v) -> if (k is String && v != null) k to v else null }
                ?.toMap()
                ?.takeIf { it.isNotEmpty() }
        if (explicitHolderJwk != null) {
            val privateParams = explicitHolderJwk.keys.filter { it in PRIVATE_JWK_PARAMS }
            require(privateParams.isEmpty()) {
                "holderJwk must be a public JWK; private key parameter(s) are forbidden: ${privateParams.sorted()}"
            }
        }
        val resolvedHolderJwk =
            explicitHolderJwk
                ?: holderDid?.let { resolveHolderPublicJwk(it) }
        val cnfClaim =
            buildMap<String, Any> {
                resolvedHolderJwk?.let { jwk ->
                    val privateParams = jwk.keys.filter { it in PRIVATE_JWK_PARAMS }
                    require(privateParams.isEmpty()) {
                        "Resolved holder JWK must be a public JWK; private key parameter(s) are forbidden: ${privateParams.sorted()}"
                    }
                    put("jwk", jwk)
                }
                holderDid?.let { put("kid", it.value) }
            }
        if (cnfClaim.isNotEmpty()) {
            claimsBuilder.claim("cnf", cnfClaim)
        }

        val jwsAlgorithm = resolveSigningAlgorithm(signingKeyId, request.proofOptions?.additionalOptions)

        // `typ` marks the token as an SD-JWT VC (draft-ietf-oauth-sd-jwt-vc); verifiers refuse
        // an issuer JWT whose typ is anything else, so a JWT minted for another purpose by the
        // same key cannot be replayed as a credential.
        val header =
            JWSHeader
                .Builder(jwsAlgorithm)
                .type(com.nimbusds.jose.JOSEObjectType(SD_JWT_TYP_DC))
                .keyID(verificationKeyId)
                .build()
        val signerFn =
            getSignerFunctionOrKms()
                ?: throw IllegalArgumentException(
                    "No signer available for key $signingKeyId. Configure KMS via ProofEngineConfig.",
                )
        val compactJwt = signJws(header, claimsBuilder.build(), signingKeyId, signerFn)

        val proof =
            CredentialProof.SdJwtVcProof(
                sdJwtVc = compactJwt,
                disclosures = disclosures.toList(),
            )

        return VerifiableCredential(
            id = request.id ?: CredentialId("urn:uuid:${UUID.randomUUID()}"),
            type = request.type,
            issuer = request.issuer,
            issuanceDate = Instant.fromEpochSeconds(now.epochSecond, now.nano),
            validFrom = request.validFrom,
            credentialSubject = request.credentialSubject,
            expirationDate = request.validUntil,
            credentialStatus = request.credentialStatus,
            credentialSchema = request.credentialSchema,
            evidence = request.evidence,
            proof = proof,
        )
    }

    // -------------------------------------------------------------------------
    // Verify
    // -------------------------------------------------------------------------

    override suspend fun verify(
        credential: VerifiableCredential,
        options: VerificationOptions,
    ): VerificationResult {
        val proof =
            credential.proof as? CredentialProof.SdJwtVcProof
                ?: return VerificationResult.Invalid.InvalidProof(
                    credential = credential,
                    reason = "SD-JWT-VC credential must have SdJwtVcProof",
                    errors = listOf("Expected SdJwtVcProof but got ${credential.proof?.javaClass?.simpleName}"),
                    warnings = emptyList(),
                )

        return try {
            // The sdJwtVc field may carry the full compact SD-JWT
            // (`<JWT>~<Disclosure 1>~...~[<KB-JWT>]`, e.g. after presentation); the
            // issuer-signed JWT is always the first '~'-separated segment.
            val signedJWT = SignedJWT.parse(proof.sdJwtVc.substringBefore("~"))
            checkIssuerJwtType(credential, signedJWT, options)?.let { return it }
            val issuerIri =
                when (val issuer = credential.issuer) {
                    is Issuer.IriIssuer -> issuer.id
                    is Issuer.ObjectIssuer -> issuer.id
                }

            val issuerVerificationMethod =
                getIssuerVerificationMethod(issuerIri, signedJWT.header.keyID)
                    ?: return VerificationResult.Invalid.InvalidIssuer(
                        credential = credential,
                        issuerIri = issuerIri,
                        reason = "Could not resolve issuer or get verification key",
                        errors = listOf("Failed to resolve issuer: ${issuerIri.value}"),
                        warnings = emptyList(),
                    )

            if (!verifyIssuerJws(signedJWT, issuerVerificationMethod)) {
                return VerificationResult.Invalid.InvalidProof(
                    credential = credential,
                    reason = "JWT signature verification failed",
                    errors = listOf("Invalid signature on SD-JWT-VC"),
                    warnings = emptyList(),
                )
            }

            val claimsSet = signedJWT.jwtClaimsSet

            // Finding 4b: the signed 'iss' claim is authoritative — the unsigned envelope
            // issuer must match it, otherwise the envelope has been re-attributed.
            if (claimsSet.issuer != issuerIri.value) {
                return VerificationResult.Invalid.InvalidIssuer(
                    credential = credential,
                    issuerIri = issuerIri,
                    reason =
                        "Signed 'iss' claim does not match the credential envelope issuer " +
                            "(possible envelope tampering)",
                    errors =
                        listOf(
                            "Signed iss '${claimsSet.issuer}' does not match envelope issuer '${issuerIri.value}'",
                        ),
                    warnings = emptyList(),
                )
            }

            // Finding 4a: signed temporal claims (exp/nbf) are authoritative. The unsigned
            // envelope dates are only metadata and can be stripped or rewritten.
            validateSignedTemporalClaims(credential, claimsSet, options)?.let { return it }

            // _sd_alg: absent means sha-256 (SD-JWT §4.1.1); only sha-256 is supported.
            val sdAlg = claimsSet.getClaim("_sd_alg")
            if (sdAlg != null && sdAlg != SD_ALG_SHA256) {
                return VerificationResult.Invalid.InvalidProof(
                    credential = credential,
                    reason = "Unsupported _sd_alg '$sdAlg'",
                    errors = listOf("Only '$SD_ALG_SHA256' is supported for _sd_alg, got '$sdAlg'"),
                    warnings = emptyList(),
                )
            }

            // Resolve disclosures against the signed payload (SD-JWT §7.1): every disclosure
            // must be referenced exactly once, digests and claim names must be unique, and
            // nested `_sd` objects / `{"...": digest}` array elements are resolved recursively.
            val disclosures = proof.disclosures ?: emptyList()
            val processedSubjectClaims =
                try {
                    processSdPayload(claimsSet, disclosures)
                } catch (e: SdJwtDisclosureException) {
                    return VerificationResult.Invalid.InvalidProof(
                        credential = credential,
                        reason = e.message ?: "Invalid SD-JWT disclosures",
                        errors = listOf("Invalid disclosures: ${e.message}"),
                        warnings = emptyList(),
                    )
                }

            // Finding 4c: every envelope credentialSubject claim must be backed by a verified
            // disclosure or a non-selectively-disclosed signed claim — name AND value.
            reconcileEnvelopeClaims(credential, signedJWT, processedSubjectClaims)?.let { return it }

            val subjectIri =
                claimsSet.subject?.takeIf { it.isNotBlank() }?.let { Iri(it) }
                    ?: credential.credentialSubject.id
            val issuedAt: kotlin.time.Instant =
                claimsSet.issueTime
                    ?.toInstant()
                    ?.let { Instant.fromEpochSeconds(it.epochSecond, it.nano) }
                    ?: credential.issuanceDate
                    ?: credential.validFrom
                    ?: kotlin.time.Clock.System
                        .now()
            val expiresAt =
                claimsSet.expirationTime
                    ?.toInstant()
                    ?.let { Instant.fromEpochSeconds(it.epochSecond, it.nano) }
                    ?: credential.expirationDate

            // The signed vc.credentialStatus is authoritative: the unsigned envelope copy can be
            // stripped (hiding a revoked credential) or repointed at a clean list entry. The
            // envelope must equal the signed value or be absent, and revocation is evaluated on
            // the signed value (carried on the Valid result so callers gate on it too).
            val signedStatus =
                try {
                    signedCredentialStatus(claimsSet)
                } catch (e: IllegalArgumentException) {
                    return VerificationResult.Invalid.InvalidProof(
                        credential = credential,
                        reason = "Signed credentialStatus is malformed: ${e.message}",
                        errors = listOf("Malformed signed credentialStatus: ${e.message}"),
                        warnings = emptyList(),
                    )
                }
            val envelopeStatus = credential.credentialStatus
            if (envelopeStatus != null && (signedStatus == null || !sameStatusEntry(envelopeStatus, signedStatus))) {
                return VerificationResult.Invalid.InvalidProof(
                    credential = credential,
                    reason = "Envelope credentialStatus does not match the signed credentialStatus (possible envelope tampering)",
                    errors = listOf("Envelope credentialStatus differs from the issuer-signed vc.credentialStatus"),
                    warnings = emptyList(),
                )
            }
            val verifiedCredential = if (signedStatus != null) credential.copy(credentialStatus = signedStatus) else credential

            // Revocation / suspension check. An undeterminable status (including a missing
            // statusChecker) is routed through the configured RevocationFailurePolicy (fail closed
            // by default).
            val statusWarnings = mutableListOf<String>()
            val checker = config.properties["statusChecker"] as? CredentialStatusChecker
            if (options.checkRevocation && verifiedCredential.credentialStatus != null) {
                val outcome =
                    RevocationChecker.checkWithStatusChecker(verifiedCredential, checker, options.revocationFailurePolicy)
                outcome.failure?.let { return it }
                statusWarnings += outcome.warnings
                when (val status = outcome.status) {
                    is CredentialStatusCheckResult.Revoked -> return VerificationResult.Invalid.Revoked(
                        credential = verifiedCredential,
                        revokedAt = null,
                        errors = listOf("Credential has been revoked: ${status.reason ?: "no reason provided"}"),
                    )
                    is CredentialStatusCheckResult.Suspended -> return VerificationResult.Invalid.Suspended(
                        credential = verifiedCredential,
                        suspendedAt = null,
                        reason = status.reason,
                        errors = listOf("Credential is suspended: ${status.reason ?: "no reason provided"}"),
                    )
                    else -> {}
                }
            }

            VerificationResult.Valid(
                credential = verifiedCredential,
                issuerIri = issuerIri,
                subjectIri = subjectIri,
                issuedAt = issuedAt,
                expiresAt = expiresAt,
                warnings = statusWarnings,
                formatMetadata =
                    buildJsonObject {
                        put("jwt_id", claimsSet.jwtid ?: "")
                        put("disclosed_claims", disclosures.size)
                        put("_sd_alg", claimsSet.getStringClaim("_sd_alg") ?: "sha-256")
                    },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            logger.error("Failed to verify SD-JWT-VC proof: credentialId={}, error={}", credential.id?.value ?: "unknown", e.message, e)
            VerificationResult.Invalid.InvalidProof(
                credential = credential,
                reason = "Failed to verify SD-JWT-VC proof",
                errors = listOf("Verification error"),
                warnings = emptyList(),
            )
        }
    }

    // -------------------------------------------------------------------------
    // Create presentation (selective disclosure + optional KB-JWT)
    // -------------------------------------------------------------------------

    override suspend fun createPresentation(
        credentials: List<VerifiableCredential>,
        request: PresentationRequest,
    ): VerifiablePresentation {
        if (credentials.isEmpty()) {
            throw IllegalArgumentException("At least one credential is required for presentation")
        }

        val holder =
            credentials.first().credentialSubject.id
                ?: throw IllegalArgumentException("Cannot create presentation: credential subject has no id")

        // For each credential, filter disclosures to requested claims only
        val presentedCredentials =
            credentials.map { credential ->
                val proof = credential.proof as? CredentialProof.SdJwtVcProof ?: return@map credential
                val allDisclosures = proof.disclosures ?: return@map credential

                val requestedClaims =
                    request.disclosedClaims
                        ?: (
                            request.proofOptions
                                ?.additionalOptions
                                ?.get("disclosedClaims") as? Set<*>
                        )?.filterIsInstance<String>()
                            ?.toSet()

                val selectedDisclosures =
                    if (requestedClaims == null) {
                        allDisclosures
                    } else {
                        allDisclosures.filter { discB64 ->
                            parseDisclosureClaimName(discB64) in requestedClaims
                        }
                    }

                // Append KB-JWT when a non-blank challenge is provided (fails closed if signer/keyId is missing)
                val challenge = request.proofOptions?.challenge?.takeIf { it.isNotBlank() }
                val kbJwt =
                    if (challenge != null) {
                        buildKbJwt(
                            proof = proof,
                            selectedDisclosures = selectedDisclosures,
                            challenge = challenge,
                            audience = request.proofOptions?.domain,
                            holderVerificationMethod = request.proofOptions?.verificationMethod,
                            additionalOptions = request.proofOptions?.additionalOptions,
                        )
                    } else {
                        null
                    }

                // When only a subset of claims is disclosed, the unsigned envelope must not leak
                // the withheld claims — and verification reconciles envelope claims against the
                // disclosures, so the envelope must only carry the selected claims.
                val presentedSubject =
                    if (requestedClaims == null) {
                        credential.credentialSubject
                    } else {
                        val selectedNames = selectedDisclosures.mapNotNull { parseDisclosureClaimName(it) }.toSet()
                        credential.credentialSubject.copy(
                            claims = credential.credentialSubject.claims.filterKeys { it in selectedNames },
                        )
                    }

                credential.copy(
                    credentialSubject = presentedSubject,
                    proof =
                        CredentialProof
                            .SdJwtVcProof(
                                sdJwtVc = proof.sdJwtVc,
                                disclosures = selectedDisclosures,
                            ).let {
                                // Annotate with KB-JWT via additionalProperties is not possible on SdJwtVcProof
                                // but we can embed it in the sdJwtVc field as the full compound token
                                if (kbJwt != null) {
                                    val compound = buildCompactSdJwt(proof.sdJwtVc, selectedDisclosures, kbJwt)
                                    CredentialProof.SdJwtVcProof(sdJwtVc = compound, disclosures = selectedDisclosures)
                                } else {
                                    it
                                }
                            },
                )
            }

        // Surface the first credential's compact SD-JWT (with KB-JWT appended) as the
        // presentation proof so verifiers can verify holder key binding.
        val presentationProof =
            (presentedCredentials.firstOrNull()?.proof as? CredentialProof.SdJwtVcProof)
                ?.takeIf { it.sdJwtVc.substringAfterLast("~", "").isNotBlank() }

        return VerifiablePresentation(
            type = listOf(CredentialType.Custom("VerifiablePresentation")),
            holder = holder,
            verifiableCredential = presentedCredentials,
            proof = presentationProof,
            challenge = request.proofOptions?.challenge,
            domain = request.proofOptions?.domain,
        )
    }

    override suspend fun initialize(config: ProofEngineConfig) {}

    override suspend fun close() {}

    override fun isReady(): Boolean = true

    // -------------------------------------------------------------------------
    // Disclosure helpers
    // -------------------------------------------------------------------------

    /**
     * Creates an SD-JWT disclosure for a single claim.
     *
     * Returns (disclosureBase64url, hashBase64url).
     *
     * Disclosure format: base64url(`["<salt>", "<name>", <value>]`)
     */
    private fun createDisclosure(
        claimName: String,
        claimValue: JsonElement,
    ): Pair<String, String> {
        val saltBytes = ByteArray(16).also { random.nextBytes(it) }
        val salt = b64url.encodeToString(saltBytes)

        val disclosureJson =
            buildJsonArray {
                add(salt)
                add(claimName)
                add(claimValue)
            }.toString()

        val discB64 = b64url.encodeToString(disclosureJson.toByteArray(Charsets.UTF_8))
        val hashB64 = sha256B64(discB64.toByteArray(Charsets.UTF_8))
        return Pair(discB64, hashB64)
    }

    private fun sha256B64(input: ByteArray): String = b64url.encodeToString(MessageDigest.getInstance("SHA-256").digest(input))

    /** A decoded disclosure: `[salt, name, value]` (object property) or `[salt, value]` (array element). */
    private data class ParsedDisclosure(
        val name: String?,
        val value: JsonElement,
    )

    private class SdJwtDisclosureException(
        message: String,
    ) : Exception(message)

    /**
     * Processes the signed payload with the presented [disclosures] (SD-JWT §7.1) and returns the
     * resulting `vc.credentialSubject` claims (without `id`).
     *
     * @throws SdJwtDisclosureException on a malformed, duplicate, unreferenced or misplaced
     *         disclosure, a duplicate digest, or a disclosed claim name that collides with an
     *         existing one.
     */
    private fun processSdPayload(
        claimsSet: JWTClaimsSet,
        disclosures: List<String>,
    ): Map<String, JsonElement> {
        val byDigest = LinkedHashMap<String, ParsedDisclosure>()
        for (discB64 in disclosures) {
            val digest = sha256B64(discB64.toByteArray(Charsets.US_ASCII))
            val parsed =
                parseDisclosureStrict(discB64)
                    ?: throw SdJwtDisclosureException("Malformed disclosure: not [salt, name, value] or [salt, value]")
            if (byDigest.put(digest, parsed) != null) {
                throw SdJwtDisclosureException("Duplicate disclosure with digest $digest")
            }
        }
        val seenDigests = HashSet<String>()
        val used = HashSet<String>()

        val processor =
            object {
                fun processValue(
                    value: JsonElement,
                    depth: Int,
                ): JsonElement {
                    if (depth > MAX_SD_NESTING_DEPTH) {
                        throw SdJwtDisclosureException(
                            "SD-JWT payload exceeds maximum nesting depth of $MAX_SD_NESTING_DEPTH",
                        )
                    }
                    return when (value) {
                        is JsonObject -> processObject(value, depth)
                        is JsonArray -> processArray(value, depth)
                        else -> value
                    }
                }

                fun processObject(
                    obj: JsonObject,
                    depth: Int,
                ): JsonObject {
                    if (depth > MAX_SD_NESTING_DEPTH) {
                        throw SdJwtDisclosureException(
                            "SD-JWT payload exceeds maximum nesting depth of $MAX_SD_NESTING_DEPTH",
                        )
                    }
                    val result = LinkedHashMap<String, JsonElement>()
                    for ((k, v) in obj) {
                        if (k != "_sd") result[k] = processValue(v, depth + 1)
                    }
                    val sd = obj["_sd"] ?: return JsonObject(result)
                    val digests =
                        (sd as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
                            ?: throw SdJwtDisclosureException("_sd must be an array of digest strings")
                    for (digest in digests) {
                        if (digest == null) throw SdJwtDisclosureException("_sd must be an array of digest strings")
                        if (!seenDigests.add(digest)) throw SdJwtDisclosureException("Digest $digest appears more than once")
                        val disclosure = byDigest[digest] ?: continue // undisclosed claim or decoy
                        val name =
                            disclosure.name
                                ?: throw SdJwtDisclosureException("Array-element disclosure referenced from an object _sd")
                        if (name == "_sd" || name == "...") {
                            throw SdJwtDisclosureException("Disclosure uses reserved claim name '$name'")
                        }
                        if (result.containsKey(name)) {
                            throw SdJwtDisclosureException("Disclosed claim name '$name' collides with an existing claim")
                        }
                        used += digest
                        result[name] = processValue(disclosure.value, depth + 1)
                    }
                    return JsonObject(result)
                }

                fun processArray(
                    arr: JsonArray,
                    depth: Int,
                ): JsonArray {
                    if (depth > MAX_SD_NESTING_DEPTH) {
                        throw SdJwtDisclosureException(
                            "SD-JWT payload exceeds maximum nesting depth of $MAX_SD_NESTING_DEPTH",
                        )
                    }
                    val out = mutableListOf<JsonElement>()
                    for (element in arr) {
                        val ref = (element as? JsonObject)?.takeIf { it.size == 1 && it.containsKey("...") }
                        if (ref == null) {
                            out += processValue(element, depth + 1)
                            continue
                        }
                        val digest =
                            (ref["..."] as? JsonPrimitive)?.takeIf { it.isString }?.content
                                ?: throw SdJwtDisclosureException("Array element digest must be a string")
                        if (!seenDigests.add(digest)) throw SdJwtDisclosureException("Digest $digest appears more than once")
                        val disclosure = byDigest[digest] ?: continue // undisclosed element or decoy: removed
                        if (disclosure.name != null) {
                            throw SdJwtDisclosureException("Object-property disclosure referenced from an array element")
                        }
                        used += digest
                        out += processValue(disclosure.value, depth + 1)
                    }
                    return JsonArray(out)
                }
            }

        val payload =
            anyToJsonElement(claimsSet.toJSONObject(), depth = 0) as? JsonObject
                ?: throw SdJwtDisclosureException("JWT payload is not a JSON object")
        val processed = processor.processObject(JsonObject(payload.filterKeys { it != "_sd_alg" }), depth = 0)

        val unreferenced = byDigest.keys - used
        if (unreferenced.isNotEmpty()) {
            throw SdJwtDisclosureException(
                "Disclosure hash not found in _sd array: ${unreferenced.first()} (tampered or misplaced disclosure)",
            )
        }

        // Merge top-level claims (conformant dc+sd-jwt tokens place disclosed and non-disclosed
        // claims at the top level) alongside vc.credentialSubject claims (W3C VC envelope shape)
        // so external dc+sd-jwt tokens do not drop claims on verification.
        val topLevelClaims = processed.filterKeys { it !in SD_JWT_RESERVED_TOP_LEVEL_CLAIMS }
        val subjectClaims =
            ((processed["vc"] as? JsonObject)?.get("credentialSubject") as? JsonObject)
                ?.filterKeys { it != "id" }
                .orEmpty()
        return topLevelClaims + subjectClaims
    }

    /** Reads the issuer-signed `vc.credentialStatus` entry; null when the signed payload has none. */
    private fun signedCredentialStatus(claimsSet: JWTClaimsSet): CredentialStatus? {
        val vc = claimsSet.getClaim("vc") as? Map<*, *> ?: return null
        val raw = vc["credentialStatus"] ?: return null
        val map = raw as? Map<*, *> ?: throw IllegalArgumentException("credentialStatus is not an object")

        fun text(key: String): String? =
            when (val v = map[key]) {
                null -> null
                is String -> v
                is Number -> v.toString()
                else -> throw IllegalArgumentException("credentialStatus.$key is not a string")
            }
        val purpose =
            text("statusPurpose")?.let { name ->
                StatusPurpose.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
                    ?: throw IllegalArgumentException("unknown statusPurpose '$name'")
            } ?: StatusPurpose.REVOCATION
        return CredentialStatus(
            id = StatusListId(text("id") ?: throw IllegalArgumentException("credentialStatus.id is missing")),
            type = text("type") ?: throw IllegalArgumentException("credentialStatus.type is missing"),
            statusPurpose = purpose,
            statusListIndex = text("statusListIndex"),
            statusListCredential = text("statusListCredential")?.let { StatusListId(it) },
        )
    }

    private fun sameStatusEntry(
        a: CredentialStatus,
        b: CredentialStatus,
    ): Boolean =
        a.id == b.id &&
            a.type == b.type &&
            a.statusPurpose == b.statusPurpose &&
            a.statusListIndex == b.statusListIndex &&
            a.statusListCredential == b.statusListCredential

    /** Strict disclosure decoding: exactly `[salt, name, value]` or `[salt, value]`. */
    private fun parseDisclosureStrict(discB64: String): ParsedDisclosure? =
        try {
            val array = Json.parseToJsonElement(String(b64urlDec.decode(discB64), Charsets.UTF_8)).jsonArray
            val salt = array.getOrNull(0) as? JsonPrimitive
            if (salt == null || !salt.isString) {
                null
            } else {
                when (array.size) {
                    3 -> {
                        val name = (array[1] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        name?.let { ParsedDisclosure(it, array[2]) }
                    }
                    2 -> ParsedDisclosure(null, array[1])
                    else -> null
                }
            }
        } catch (e: Exception) {
            null
        }

    /** Decodes a disclosure and returns the claim name, or null for array-element / malformed disclosures. */
    private fun parseDisclosureClaimName(discB64: String): String? = parseDisclosureStrict(discB64)?.name

    // -------------------------------------------------------------------------
    // Signed-claim validation (the signed JWT is authoritative; the unsigned
    // envelope is only a convenience view and must agree with it)
    // -------------------------------------------------------------------------

    /**
     * Validates the SIGNED temporal claims (`exp`, `nbf`) honoring the verifier's
     * clock-skew tolerance, and rejects credentials whose unsigned envelope expiry
     * disagrees with the signed `exp` claim (stripped or rewritten envelope dates).
     */
    private fun validateSignedTemporalClaims(
        credential: VerifiableCredential,
        claimsSet: JWTClaimsSet,
        options: VerificationOptions,
    ): VerificationResult.Invalid? {
        val now = Clock.System.now()
        val skew = options.clockSkewTolerance

        val signedExp =
            claimsSet.expirationTime
                ?.toInstant()
                ?.let { Instant.fromEpochSeconds(it.epochSecond, it.nano) }
        val signedNbf =
            claimsSet.notBeforeTime
                ?.toInstant()
                ?.let { Instant.fromEpochSeconds(it.epochSecond, it.nano) }

        if (options.checkExpiration && signedExp != null && now >= signedExp.plus(skew)) {
            return VerificationResult.Invalid.Expired(
                credential = credential,
                expiredAt = signedExp,
                errors =
                    listOf(
                        "Signed 'exp' claim has passed: $signedExp (current time: $now, " +
                            "accounting for $skew clock skew tolerance)",
                    ),
            )
        }

        if (options.checkNotBefore && signedNbf != null && now < signedNbf.minus(skew)) {
            return VerificationResult.Invalid.NotYetValid(
                credential = credential,
                validFrom = signedNbf,
                errors =
                    listOf(
                        "Signed 'nbf' claim is in the future: $signedNbf (current time: $now, " +
                            "accounting for $skew clock skew tolerance)",
                    ),
            )
        }

        // The unsigned envelope expiry must agree with the signed exp claim. A stripped
        // envelope expirationDate would otherwise bypass the format-agnostic expiry check.
        val envelopeExpiry =
            if (credential.isVc2 && !credential.isVc1) {
                credential.validUntil
            } else {
                credential.validUntil ?: credential.expirationDate
            }
        val expiryMismatch =
            when {
                signedExp == null && envelopeExpiry == null -> false
                signedExp == null || envelopeExpiry == null -> true
                // JWT exp has second precision; compare at that granularity.
                else -> signedExp.epochSeconds != envelopeExpiry.epochSeconds
            }
        if (expiryMismatch) {
            return VerificationResult.Invalid.InvalidProof(
                credential = credential,
                reason =
                    "Credential envelope expiration does not match the signed 'exp' claim " +
                        "(possible envelope tampering)",
                errors =
                    listOf(
                        "Envelope expiry '$envelopeExpiry' does not match signed exp '$signedExp'",
                    ),
                warnings = emptyList(),
            )
        }
        return null
    }

    /**
     * Reconciles every unsigned envelope `credentialSubject` claim against the verified
     * disclosures and the non-selectively-disclosed signed claims. An envelope claim whose
     * name or value is not backed by signed/disclosed data is rejected as tampered.
     */
    private fun reconcileEnvelopeClaims(
        credential: VerifiableCredential,
        signedJWT: SignedJWT,
        verifiedSubjectClaims: Map<String, JsonElement>,
    ): VerificationResult.Invalid.InvalidProof? {
        // Subject identifier: the signed 'sub' claim is authoritative (issuance writes
        // the subject id, or "" when absent, into 'sub').
        val signedSubject = signedJWT.jwtClaimsSet.subject.orEmpty()
        val envelopeSubject =
            credential.credentialSubject.id
                ?.value
                .orEmpty()
        if (signedSubject != envelopeSubject) {
            return VerificationResult.Invalid.InvalidProof(
                credential = credential,
                reason =
                    "Envelope credentialSubject.id does not match the signed 'sub' claim " +
                        "(possible envelope tampering)",
                errors = listOf("Envelope subject '$envelopeSubject' != signed sub '$signedSubject'"),
                warnings = emptyList(),
            )
        }

        for ((name, envelopeValue) in credential.credentialSubject.claims) {
            val backedValue =
                verifiedSubjectClaims[name]
                    ?: return VerificationResult.Invalid.InvalidProof(
                        credential = credential,
                        reason =
                            "Envelope claim '$name' is not backed by a verified disclosure " +
                                "or signed claim",
                        errors = listOf("Unbacked envelope claim: $name"),
                        warnings = emptyList(),
                    )
            if (backedValue != envelopeValue) {
                return VerificationResult.Invalid.InvalidProof(
                    credential = credential,
                    reason =
                        "Envelope claim '$name' does not match the verified disclosure value " +
                            "(possible envelope tampering)",
                    errors =
                        listOf(
                            "Envelope claim '$name' value '$envelopeValue' != verified value '$backedValue'",
                        ),
                    warnings = emptyList(),
                )
            }
        }
        return null
    }

    /** Converts Nimbus' untyped JSON values to kotlinx [JsonElement] for comparison. */
    private fun anyToJsonElement(
        value: Any?,
        depth: Int = 0,
    ): JsonElement {
        if (depth > MAX_SD_NESTING_DEPTH) {
            throw SdJwtDisclosureException(
                "SD-JWT payload exceeds maximum nesting depth of $MAX_SD_NESTING_DEPTH",
            )
        }
        return when (value) {
            null -> JsonNull
            is JsonElement -> value
            is Boolean -> JsonPrimitive(value)
            is Number -> JsonPrimitive(value)
            is String -> JsonPrimitive(value)
            is Map<*, *> ->
                buildJsonObject {
                    value.forEach { (k, v) -> if (k is String) put(k, anyToJsonElement(v, depth + 1)) }
                }
            is Collection<*> -> buildJsonArray { value.forEach { add(anyToJsonElement(it, depth + 1)) } }
            else -> JsonPrimitive(value.toString())
        }
    }

    private fun buildCompactSdJwt(
        jwt: String,
        disclosures: List<String>,
        kbJwt: String?,
    ): String {
        val sb = StringBuilder(jwt.substringBefore("~"))
        for (disc in disclosures) sb.append("~").append(disc)
        sb.append("~")
        if (kbJwt != null) sb.append(kbJwt)
        return sb.toString()
    }

    // -------------------------------------------------------------------------
    // Key Binding JWT
    // -------------------------------------------------------------------------

    private suspend fun buildKbJwt(
        proof: CredentialProof.SdJwtVcProof,
        selectedDisclosures: List<String>,
        challenge: String,
        audience: String?,
        holderVerificationMethod: String?,
        additionalOptions: Map<String, Any?>? = null,
    ): String {
        val signer =
            getSignerFunctionOrKms()
                ?: throw IllegalStateException(
                    "KMS or signer function is required to construct a Key Binding JWT (KB-JWT) " +
                        "when a presentation challenge is requested",
                )
        // Prefer the holder's verification method (proofOptions.verificationMethod); the
        // KB-JWT proves possession of the HOLDER's key. Fall back to the issuer JWT's kid
        // for self-issued credentials where holder and issuer keys coincide.
        val verificationKeyId =
            ProofEngineUtils.extractKeyId(holderVerificationMethod)
                ?: proof.sdJwtVc.let {
                    try {
                        SignedJWT.parse(it.substringBefore("~")).header.keyID
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        null
                    }
                }
                ?: throw IllegalStateException(
                    "Holder verification method or key ID is required to construct a Key Binding JWT (KB-JWT) " +
                        "when a presentation challenge is requested",
                )
        val signingKeyId =
            (additionalOptions?.get(KMS_KEY_ID_OPTION) as? String)
                ?.takeIf { it.isNotBlank() }
                ?: verificationKeyId
        val headerKeyId = holderVerificationMethod ?: verificationKeyId

        val requiredAudience =
            audience?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException(
                    "audience (proofOptions.domain) is required when constructing a Key Binding JWT (KB-JWT)",
                )

        val compactForHash = buildCompactSdJwt(proof.sdJwtVc, selectedDisclosures, null)
        val sdHash = sha256B64(compactForHash.toByteArray(Charsets.UTF_8))
        val kbAlgorithm = resolveSigningAlgorithm(signingKeyId, additionalOptions)

        val header =
            JWSHeader
                .Builder(kbAlgorithm)
                .keyID(headerKeyId)
                .type(
                    com.nimbusds.jose.JOSEObjectType("kb+jwt"),
                ).build()

        val claimsBuilder =
            JWTClaimsSet
                .Builder()
                .issueTime(Date.from(JavaInstant.now()))
                .audience(requiredAudience)
                .claim("nonce", challenge)
                .claim("sd_hash", sdHash)

        return signJws(header, claimsBuilder.build(), signingKeyId, signer)
    }

    // -------------------------------------------------------------------------
    // VC claim builder
    // -------------------------------------------------------------------------

    private fun buildVcClaim(
        request: IssuanceRequest,
        sdHashes: List<String>,
    ): Map<String, Any> =
        buildMap {
            put("@context", listOf("https://www.w3.org/2018/credentials/v1"))
            put("type", request.type.map { it.value })
            put(
                "credentialSubject",
                buildMap {
                    request.credentialSubject.id?.let { put("id", it.value) }
                    put("_sd", sdHashes)
                },
            )
            request.credentialStatus?.let { status ->
                put(
                    "credentialStatus",
                    buildMap {
                        put("id", status.id.value)
                        put("type", status.type)
                        put("statusPurpose", status.statusPurpose.name.lowercase())
                        status.statusListIndex?.let { put("statusListIndex", it) }
                        status.statusListCredential?.let { put("statusListCredential", it.value) }
                    },
                )
            }
            request.credentialSchema?.let { schema ->
                put(
                    "credentialSchema",
                    buildMap {
                        put("id", schema.id.value)
                        put("type", schema.type)
                    },
                )
            }
        }

    // -------------------------------------------------------------------------
    // KMS / Signer helpers
    // -------------------------------------------------------------------------

    private fun getKms(): KeyManagementService? = config.properties["kms"] as? KeyManagementService

    @Suppress("UNCHECKED_CAST")
    private fun getSignerFunction(): (suspend (ByteArray, String) -> ByteArray)? =
        config.properties["signer"] as? (suspend (ByteArray, String) -> ByteArray)

    private fun createKmsSigner(kms: KeyManagementService): suspend (ByteArray, String) -> ByteArray =
        { data: ByteArray, kid: String ->
            when (val result = kms.sign(KeyId(kid), data)) {
                is SignResult.Success -> result.signature
                is SignResult.Failure.KeyNotFound ->
                    throw IllegalStateException("SD-JWT sign failed: key not found: ${result.keyId.value}")
                is SignResult.Failure.UnsupportedAlgorithm ->
                    throw IllegalStateException("SD-JWT sign failed: unsupported algorithm")
                is SignResult.Failure.Error ->
                    throw IllegalStateException("SD-JWT sign failed: ${result.reason}", result.cause)
            }
        }

    private fun getSignerFunctionOrKms(): (suspend (ByteArray, String) -> ByteArray)? =
        getSignerFunction() ?: getKms()?.let { createKmsSigner(it) }

    /**
     * Produces a compact JWS without blocking: the JWS signing input is computed up front, the
     * (suspending) KMS signature is awaited in the caller's coroutine, and the compact form is
     * assembled by hand. Nimbus' synchronous [com.nimbusds.jose.JWSSigner] is deliberately not
     * used — bridging it to the suspending KMS would need `runBlocking` on the caller's thread.
     */
    private suspend fun signJws(
        header: JWSHeader,
        claims: JWTClaimsSet,
        keyId: String,
        signer: suspend (ByteArray, String) -> ByteArray,
    ): String {
        val signingInput = SignedJWT(header, claims).signingInput
        val rawSignature = signer(signingInput, keyId)
        val signature =
            if (ProofEngineUtils.isEcdsaJwsAlgorithm(header.algorithm)) {
                ProofEngineUtils.ensureP1363EcdsaJwsSignature(rawSignature, header.algorithm)
            } else {
                rawSignature
            }
        return String(signingInput, Charsets.US_ASCII) + "." + b64url.encodeToString(signature)
    }

    private suspend fun resolveSigningAlgorithm(
        keyId: String,
        additionalOptions: Map<String, Any?>?,
    ): JWSAlgorithm {
        val explicit =
            additionalOptions
                ?.get("jwsAlgorithm")
                ?.toString()
                ?.removeSurrounding("\"")
                ?.takeIf { it.isNotBlank() }
        if (explicit != null) {
            return when (explicit.uppercase()) {
                "EDDSA", "ED25519" -> JWSAlgorithm.EdDSA
                "ES256" -> JWSAlgorithm.ES256
                "ES384" -> JWSAlgorithm.ES384
                "ES512" -> JWSAlgorithm.ES512
                else -> throw IllegalArgumentException("Unsupported SD-JWT JWS algorithm: '$explicit'")
            }
        }
        val kms = getKms() ?: return JWSAlgorithm.EdDSA
        return when (val pub = kms.getPublicKey(KeyId(keyId))) {
            is org.trustweave.kms.results.GetPublicKeyResult.Success ->
                when (pub.keyHandle.algorithm.uppercase()) {
                    "ED25519", "EDDSA" -> JWSAlgorithm.EdDSA
                    "P-256", "P256", "ES256" -> JWSAlgorithm.ES256
                    "P-384", "P384", "ES384" -> JWSAlgorithm.ES384
                    "P-521", "P521", "ES512" -> JWSAlgorithm.ES512
                    else ->
                        throw IllegalArgumentException(
                            "Unsupported key algorithm '${pub.keyHandle.algorithm}' for SD-JWT signing (key '$keyId')",
                        )
                }
            else -> JWSAlgorithm.EdDSA
        }
    }

    private suspend fun resolveHolderPublicJwk(holderDid: Iri): Map<String, Any>? {
        val didResolver = config.getDidResolver() ?: return null
        val vm =
            ProofEngineUtils.resolveVerificationMethod(
                issuerIri = holderDid,
                verificationMethodId = null,
                didResolver = didResolver,
                expectedProofPurpose = CredentialConstants.ProofPurposes.AUTHENTICATION,
            ) ?: ProofEngineUtils.resolveVerificationMethod(
                issuerIri = holderDid,
                verificationMethodId = null,
                didResolver = didResolver,
                expectedProofPurpose = null,
            ) ?: return null
        val jwk = vm.publicKeyJwk ?: return null
        return jwk.entries
            .mapNotNull { (k, v) -> if (v != null) k to v else null }
            .toMap()
            .takeIf { it.isNotEmpty() }
    }

    private fun verifyIssuerJws(
        signedJwt: SignedJWT,
        verificationMethod: org.trustweave.did.model.VerificationMethod,
    ): Boolean =
        when (val alg = signedJwt.header.algorithm) {
            JWSAlgorithm.EdDSA -> ProofEngineUtils.verifyEd25519Jws(signedJwt, verificationMethod)
            JWSAlgorithm.ES256, JWSAlgorithm.ES384, JWSAlgorithm.ES512 ->
                verifyEcdsaJws(signedJwt, alg, verificationMethod)
            else -> false
        }

    private fun verifyEcdsaJws(
        signedJwt: SignedJWT,
        algorithm: JWSAlgorithm,
        verificationMethod: org.trustweave.did.model.VerificationMethod,
    ): Boolean {
        val expectedCurve =
            when (algorithm) {
                JWSAlgorithm.ES256 -> Curve.P_256
                JWSAlgorithm.ES384 -> Curve.P_384
                JWSAlgorithm.ES512 -> Curve.P_521
                else -> return false
            }
        val jwkMap = verificationMethod.publicKeyJwk ?: return false
        if (jwkMap["kty"] as? String != "EC") return false
        val crv = (jwkMap["crv"] as? String)?.let { runCatching { Curve.parse(it) }.getOrNull() }
        if (crv != expectedCurve) return false
        val x = jwkMap["x"] as? String ?: return false
        val y = jwkMap["y"] as? String ?: return false
        return try {
            val ecKey = ECKey.Builder(expectedCurve, Base64URL(x), Base64URL(y)).build()
            signedJwt.verify(ECDSAVerifier(ecKey.toECPublicKey()))
        } catch (e: Exception) {
            false
        }
    }

    private suspend fun getIssuerVerificationMethod(
        issuerIri: Iri,
        keyIdFromJwt: String?,
    ): org.trustweave.did.model.VerificationMethod? {
        if (!issuerIri.isDid) return null
        val didResolver = config.getDidResolver() ?: return null
        // The issuer key signs assertions (credentials): it must be authorized under the
        // DID document's `assertionMethod` relationship, not merely present in
        // `verificationMethod` (fail closed on purpose mismatch).
        return ProofEngineUtils.resolveVerificationMethod(
            issuerIri = issuerIri,
            verificationMethodId = keyIdFromJwt,
            didResolver = didResolver,
            expectedProofPurpose = CredentialConstants.ProofPurposes.ASSERTION_METHOD,
        )
    }

    /**
     * The issuer-signed JWT must declare `typ` `dc+sd-jwt` or `vc+sd-jwt`. A token without `typ`
     * (issued before this engine set it) is refused unless the verifier opts in with
     * `additionalOptions["allowLegacySdJwtTyp"] = true`; any other `typ` is always refused.
     */
    private fun checkIssuerJwtType(
        credential: VerifiableCredential,
        jwt: SignedJWT,
        options: VerificationOptions,
    ): VerificationResult.Invalid.InvalidProof? {
        val typ = jwt.header.type?.toString()
        val acceptable =
            when {
                typ == null -> options.additionalOptions[ALLOW_LEGACY_TYP_OPTION] == true
                else -> SD_JWT_TYPS.any { it.equals(typ, ignoreCase = true) }
            }
        if (acceptable) return null
        return VerificationResult.Invalid.InvalidProof(
            credential = credential,
            reason =
                if (typ == null) {
                    "SD-JWT-VC issuer JWT has no 'typ' header (expected one of $SD_JWT_TYPS)"
                } else {
                    "SD-JWT-VC issuer JWT 'typ' is '$typ' (expected one of $SD_JWT_TYPS)"
                },
            errors =
                listOf(
                    "Unexpected issuer JWT typ: $typ. Credentials issued before typ was emitted can be " +
                        "accepted with VerificationOptions.additionalOptions[\"$ALLOW_LEGACY_TYP_OPTION\"] = true",
                ),
            warnings = emptyList(),
        )
    }

    companion object {
        const val SD_JWT_TYP_DC = "dc+sd-jwt"
        const val SD_JWT_TYP_VC = "vc+sd-jwt"

        /** `additionalOptions` key; set to `true` to accept issuer JWTs that carry no `typ` header. */
        const val ALLOW_LEGACY_TYP_OPTION = "allowLegacySdJwtTyp"

        private val SD_JWT_TYPS = listOf(SD_JWT_TYP_DC, SD_JWT_TYP_VC)
        private const val SD_ALG_SHA256 = "sha-256"
        private const val MAX_SD_NESTING_DEPTH = 64
        private val PRIVATE_JWK_PARAMS = setOf("d", "p", "q", "dp", "dq", "qi", "oth", "k")
        private val SD_JWT_RESERVED_TOP_LEVEL_CLAIMS =
            setOf("iss", "sub", "aud", "exp", "nbf", "iat", "jti", "vct", "cnf", "status", "vc", "_sd", "_sd_alg")
    }
}
