package org.trustweave.credential.proof.internal.engines

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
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
import org.trustweave.core.identifiers.Iri
import org.trustweave.core.identifiers.KeyId
import org.trustweave.credential.format.ProofSuiteId
import org.trustweave.credential.identifiers.CredentialId
import org.trustweave.credential.internal.CredentialConstants
import org.trustweave.credential.internal.RevocationChecker
import org.trustweave.credential.model.CredentialType
import org.trustweave.credential.model.vc.CredentialProof
import org.trustweave.credential.model.vc.SdJwtProfile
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
import org.trustweave.kms.results.GetPublicKeyResult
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
 * Dual-profile SD-JWT Verifiable Credential proof engine.
 *
 * Supports **both**:
 * - [SdJwtProfile.IETF_DC_SD_JWT] (`ProofSuiteId.SD_JWT_VC`): IETF SD-JWT-based Verifiable
 *   Credentials (`typ: dc+sd-jwt`), emitting flat top-level claims, `vct` (plus optional
 *   `vct#integrity`), `_sd` with optional decoy digests, `cnf` (`kid` or `jwk`), and IETF `status`.
 * - [SdJwtProfile.W3C_VC_SD_JWT] (`ProofSuiteId.VC_SD_JWT`): W3C Securing VCs using JOSE and COSE
 *   (`typ: vc+sd-jwt`, `cty: vc`), emitting VCDM 2.0 JSON directly at the top level with
 *   `credentialSubject._sd`.
 *
 * Also supports multi-algorithm JWS (`EdDSA`, `ES256`, `ES384`, `ES512`, `ES256K`) for both the
 * issuer-signed JWT and the holder Key Binding JWT (`kb+jwt`), non-blocking coroutine signing,
 * and backward-compatible verification of legacy nested-`vc` SD-JWT credentials.
 */
internal class SdJwtProofEngine(
    private val config: ProofEngineConfig = ProofEngineConfig(),
    private val profile: SdJwtProfile = SdJwtProfile.IETF_DC_SD_JWT,
) : ProofEngine {
    override val format: ProofSuiteId =
        if (profile == SdJwtProfile.W3C_VC_SD_JWT) ProofSuiteId.VC_SD_JWT else ProofSuiteId.SD_JWT_VC

    override val formatName: String =
        if (profile == SdJwtProfile.W3C_VC_SD_JWT) "W3C VC SD-JWT (vc+sd-jwt)" else "IETF SD-JWT-VC (dc+sd-jwt)"

    override val formatVersion: String =
        if (profile == SdJwtProfile.W3C_VC_SD_JWT) "vc-jose-cose-1.0" else "draft-ietf-oauth-sd-jwt-vc-09"

    override val capabilities: ProofEngineCapabilities =
        ProofEngineCapabilities(
            selectiveDisclosure = true,
            zeroKnowledge = false,
            revocation = true,
            presentation = true,
            predicates = false,
        )

    private val b64url = Base64.getUrlEncoder().withoutPadding()
    private val b64urlDec = Base64.getUrlDecoder()
    private val random = SecureRandom()

    companion object {
        const val SD_JWT_TYP_DC = "dc+sd-jwt"
        const val SD_JWT_TYP_VC = "vc+sd-jwt"
        const val JWS_ALGORITHM_OPTION = "jwsAlgorithm"
        const val DECOY_DIGESTS_OPTION = "decoyDigests"
        const val HOLDER_JWK_OPTION = "holderJwk"
        const val VCT_INTEGRITY_OPTION = "vctIntegrity"
        const val ALLOW_LEGACY_TYP_OPTION = "allowLegacySdJwtTyp"

        private val SD_JWT_TYPS = setOf(SD_JWT_TYP_DC, SD_JWT_TYP_VC)
        private const val SD_ALG_SHA256 = "sha-256"
        private val PRIVATE_JWK_PARAMS = setOf("d", "p", "q", "dp", "dq", "qi", "oth", "k")
    }

    // -------------------------------------------------------------------------
    // Issue
    // -------------------------------------------------------------------------

    override suspend fun issue(request: IssuanceRequest): VerifiableCredential {
        require(request.format == format) {
            "Request format ${request.format.value} does not match engine format ${format.value}"
        }

        val issuerIri = request.issuer.id
        val verificationKeyId =
            ProofEngineUtils.extractKeyId(request.issuerKeyId?.value)
                ?: throw IllegalArgumentException("issuerKeyId is required for SD-JWT signing")
        val keyId =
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

        // Optional decoy digests (RFC 9901 / SD-JWT §4.2.5)
        val decoyCount = (request.proofOptions?.additionalOptions?.get(DECOY_DIGESTS_OPTION) as? Number)?.toInt() ?: 0
        repeat(decoyCount.coerceIn(0, 32)) {
            val decoyBytes = ByteArray(32).also { random.nextBytes(it) }
            sdHashes.add(sha256B64(decoyBytes))
        }
        if (decoyCount > 0) sdHashes.shuffle(random)

        val now = JavaInstant.now()
        val credentialId = request.id ?: CredentialId("urn:uuid:${UUID.randomUUID()}")
        val contexts = JsonLdDocumentBuilder.resolveContexts(request, proofSuiteContext = null, defaultToVc2 = true)

        val claimsBuilder = JWTClaimsSet.Builder()
        if (profile == SdJwtProfile.W3C_VC_SD_JWT) {
            // W3C VC-JOSE-COSE §3.2: VCDM 2.0 JSON directly at JWT top level
            claimsBuilder
                .claim("@context", contexts)
                .claim("id", credentialId.value)
                .claim("type", request.type.map { it.value })
                .claim("issuer", issuerIri.value)
                .claim("validFrom", (request.validFrom ?: Instant.fromEpochSeconds(now.epochSecond, now.nano)).toString())
                .claim("_sd_alg", SD_ALG_SHA256)
                .claim(
                    "credentialSubject",
                    buildMap<String, Any> {
                        request.credentialSubject.id?.let { put("id", it.value) }
                        put("_sd", sdHashes)
                    },
                )
            request.validUntil?.let {
                claimsBuilder.claim("validUntil", it.toString())
                claimsBuilder.expirationTime(Date.from(JavaInstant.ofEpochSecond(it.epochSeconds)))
            }
            request.validFrom?.let {
                claimsBuilder.notBeforeTime(Date.from(JavaInstant.ofEpochSecond(it.epochSeconds)))
            }
            request.credentialStatus?.let { status ->
                claimsBuilder.claim("credentialStatus", statusToPlainMap(status))
            }
            request.credentialSchema?.let { schema ->
                claimsBuilder.claim("credentialSchema", mapOf("id" to schema.id.value, "type" to schema.type))
            }
            // Also include standard JWT iss/sub/iat for interoperability
            claimsBuilder.issuer(issuerIri.value)
            request.credentialSubject.id?.let { claimsBuilder.subject(it.value) }
            claimsBuilder.issueTime(Date.from(now))
        } else {
            // IETF SD-JWT-VC (draft-ietf-oauth-sd-jwt-vc): flat top-level claims + vct
            claimsBuilder
                .issuer(issuerIri.value)
                .subject(request.credentialSubject.id?.value ?: "")
                .issueTime(Date.from(now))
                .claim("_sd_alg", SD_ALG_SHA256)
                .claim("_sd", sdHashes)
                .claim(
                    "vct",
                    request.type.firstOrNull { it.value != "VerifiableCredential" }?.value
                        ?: "VerifiableCredential",
                )
            request.proofOptions?.additionalOptions?.get(VCT_INTEGRITY_OPTION)?.toString()?.let {
                claimsBuilder.claim("vct#integrity", it)
            }
            request.validFrom?.let {
                claimsBuilder.notBeforeTime(Date.from(JavaInstant.ofEpochSecond(it.epochSeconds)))
            }
            request.validUntil?.let {
                claimsBuilder.expirationTime(Date.from(JavaInstant.ofEpochSecond(it.epochSeconds)))
            }
            request.credentialStatus?.let { status ->
                claimsBuilder.claim(
                    "status",
                    buildMap<String, Any> {
                        status.statusListCredential?.let { listUri ->
                            status.statusListIndex?.toIntOrNull()?.let { idx ->
                                put("status_list", mapOf("idx" to idx, "uri" to listUri.value))
                            }
                        }
                        put("credentialStatus", statusToPlainMap(status))
                    },
                )
            }
        }

        // Holder binding (RFC 7800): prefer explicit holderJwk (cnf.jwk), else DID kid (cnf.kid)
        @Suppress("UNCHECKED_CAST")
        val holderJwk = request.proofOptions?.additionalOptions?.get(HOLDER_JWK_OPTION) as? Map<String, Any?>
        if (holderJwk != null) {
            val privateParams = holderJwk.keys.filter { it in PRIVATE_JWK_PARAMS }
            require(privateParams.isEmpty()) {
                "holderJwk must be a public JWK; private key parameter(s) are forbidden: ${privateParams.sorted()}"
            }
            val cnfMap =
                buildMap<String, Any> {
                    put("jwk", holderJwk)
                    request.credentialSubject.id
                        ?.takeIf { it.isDid }
                        ?.let { put("kid", it.value) }
                }
            claimsBuilder.claim("cnf", cnfMap)
        } else {
            request.credentialSubject.id?.takeIf { it.isDid }?.let { holder ->
                claimsBuilder.claim("cnf", mapOf("kid" to holder.value))
            }
        }

        val jwsAlg =
            resolveJwsAlgorithm(
                request.proofOptions
                    ?.additionalOptions
                    ?.get(JWS_ALGORITHM_OPTION)
                    ?.toString(),
                keyId,
            )
        val headerBuilder =
            JWSHeader
                .Builder(jwsAlg)
                .type(JOSEObjectType(profile.typHeader))
                .keyID(request.issuerKeyId?.value ?: keyId)
        if (profile == SdJwtProfile.W3C_VC_SD_JWT) {
            headerBuilder.contentType(VcJoseProofEngine.CTY_VC)
        }
        val header = headerBuilder.build()

        val signerFn =
            getSignerFunctionOrKms()
                ?: throw IllegalArgumentException(
                    "No signer available for key $keyId. Configure KMS via ProofEngineConfig.",
                )
        val compactJwt = signJws(header, claimsBuilder.build(), keyId, jwsAlg, signerFn)

        val proof =
            CredentialProof.SdJwtVcProof(
                sdJwtVc = compactJwt,
                disclosures = disclosures.toList(),
                profile = profile,
            )

        val issuedAtInstant = Instant.fromEpochSeconds(now.epochSecond, now.nano)
        val isVc2 = JsonLdDocumentBuilder.isPureVc2(contexts)
        return VerifiableCredential(
            context = contexts,
            id = credentialId,
            type = request.type,
            issuer = request.issuer,
            issuanceDate = if (isVc2) null else issuedAtInstant,
            validFrom = request.validFrom ?: if (isVc2) issuedAtInstant else null,
            credentialSubject = request.credentialSubject,
            expirationDate = if (isVc2) null else request.validUntil,
            validUntil = if (isVc2) request.validUntil else null,
            name = request.name,
            description = request.description,
            credentialStatus = request.credentialStatus,
            credentialSchema = request.credentialSchema,
            evidence = request.evidence,
            termsOfUse = request.termsOfUse,
            refreshService = request.refreshService,
            proof = proof,
            relatedResource = request.relatedResource,
            renderMethod = request.renderMethod,
            confidenceMethod = request.confidenceMethod,
        )
    }

    // -------------------------------------------------------------------------
    // Verify (accepts IETF dc+sd-jwt, W3C vc+sd-jwt, and legacy nested-vc SD-JWT)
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
                )

        return try {
            val signedJWT = SignedJWT.parse(proof.sdJwtVc.substringBefore("~"))
            checkIssuerJwtType(credential, signedJWT, options)?.let { return it }

            val issuerIri = credential.issuer.id
            val issuerVerificationMethod =
                getIssuerVerificationMethod(issuerIri, proof.sdJwtVc)
                    ?: return VerificationResult.Invalid.InvalidIssuer(
                        credential = credential,
                        issuerIri = issuerIri,
                        reason = "Could not resolve issuer or get verification key",
                        errors = listOf("Failed to resolve issuer: ${issuerIri.value}"),
                    )

            if (!ProofEngineUtils.verifyMultiAlgJws(signedJWT, issuerVerificationMethod)) {
                return VerificationResult.Invalid.InvalidProof(
                    credential = credential,
                    reason = "JWT signature verification failed",
                    errors = listOf("Invalid signature on SD-JWT (${signedJWT.header.algorithm})"),
                )
            }

            val claimsSet = signedJWT.jwtClaimsSet
            val signedIssuer =
                claimsSet.issuer
                    ?: (claimsSet.getClaim("issuer") as? String)
                    ?: ((claimsSet.getClaim("issuer") as? Map<*, *>)?.get("id") as? String)
            if (signedIssuer != issuerIri.value) {
                return VerificationResult.Invalid.InvalidIssuer(
                    credential = credential,
                    issuerIri = issuerIri,
                    reason = "Signed issuer '$signedIssuer' does not match envelope issuer '${issuerIri.value}'",
                    errors = listOf("Signed iss '$signedIssuer' != envelope issuer '${issuerIri.value}'"),
                )
            }

            validateSignedTemporalClaims(credential, claimsSet, options)?.let { return it }

            val sdAlg = claimsSet.getClaim("_sd_alg")
            if (sdAlg != null && sdAlg != SD_ALG_SHA256) {
                return VerificationResult.Invalid.InvalidProof(
                    credential = credential,
                    reason = "Unsupported _sd_alg '$sdAlg'",
                    errors = listOf("Only '$SD_ALG_SHA256' is supported"),
                )
            }

            // Collect disclosures either from proof.disclosures or inline '~'-separated segments
            val inlineDisclosures =
                if (proof.sdJwtVc.contains("~")) {
                    val parts = proof.sdJwtVc.split("~")
                    // Drop issuer JWT (first) and trailing KB-JWT / empty string (last)
                    if (parts.size > 2) parts.subList(1, parts.size - 1).filter { it.isNotBlank() } else emptyList()
                } else {
                    emptyList()
                }
            val disclosures = proof.disclosures ?: inlineDisclosures

            val verifiedClaims =
                try {
                    processSdPayload(claimsSet, disclosures)
                } catch (e: SdJwtDisclosureException) {
                    return VerificationResult.Invalid.InvalidProof(
                        credential = credential,
                        reason = e.message ?: "Invalid SD-JWT disclosures",
                        errors = listOf("Invalid disclosures: ${e.message}"),
                    )
                }

            reconcileEnvelopeClaims(credential, claimsSet, verifiedClaims)?.let { return it }

            // Reconcile signed credentialStatus with envelope credentialStatus (fail closed on tampering or stripping)
            val signedStatus = extractSignedStatus(claimsSet)
            if (signedStatus != null && credential.credentialStatus != null && signedStatus != credential.credentialStatus) {
                return VerificationResult.Invalid.InvalidProof(
                    credential = credential,
                    reason = "Envelope credentialStatus does not match issuer-signed credentialStatus",
                    errors = listOf("Tampered credentialStatus on SD-JWT envelope"),
                )
            }
            val effectiveCredential =
                if (signedStatus != null && credential.credentialStatus == null) {
                    credential.copy(credentialStatus = signedStatus)
                } else {
                    credential
                }

            // Revocation check (fail-closed even when statusChecker is null)
            val statusWarnings = mutableListOf<String>()
            val checker = config.properties["statusChecker"] as? CredentialStatusChecker
            if (options.checkRevocation && effectiveCredential.credentialStatus != null) {
                val outcome =
                    RevocationChecker.checkWithStatusChecker(
                        effectiveCredential,
                        checker,
                        options.revocationFailurePolicy,
                    )
                outcome.failure?.let { return it }
                statusWarnings += outcome.warnings
                when (val status = outcome.status) {
                    is CredentialStatusCheckResult.Revoked ->
                        return VerificationResult.Invalid.Revoked(
                            credential = effectiveCredential,
                            revokedAt = null,
                            errors = listOf("Credential revoked: ${status.reason ?: "no reason"}"),
                        )
                    is CredentialStatusCheckResult.Suspended ->
                        return VerificationResult.Invalid.Suspended(
                            credential = effectiveCredential,
                            suspendedAt = null,
                            reason = status.reason,
                            errors = listOf("Credential suspended: ${status.reason ?: "no reason"}"),
                        )
                    else -> Unit
                }
            }

            val subjectIri =
                claimsSet.subject?.takeIf { it.isNotBlank() }?.let { Iri(it) }
                    ?: effectiveCredential.credentialSubject.id
            val issuedAt =
                claimsSet.issueTime?.toInstant()?.let { Instant.fromEpochSeconds(it.epochSecond, it.nano) }
                    ?: effectiveCredential.validFrom
                    ?: effectiveCredential.issuanceDate
                    ?: Clock.System.now()
            val expiresAt =
                claimsSet.expirationTime?.toInstant()?.let { Instant.fromEpochSeconds(it.epochSecond, it.nano) }
                    ?: effectiveCredential.validUntil
                    ?: effectiveCredential.expirationDate

            VerificationResult.Valid(
                credential = effectiveCredential,
                issuerIri = issuerIri,
                subjectIri = subjectIri,
                issuedAt = issuedAt,
                expiresAt = expiresAt,
                warnings = statusWarnings,
                formatMetadata =
                    buildJsonObject {
                        put("alg", signedJWT.header.algorithm.name)
                        put("typ", signedJWT.header.type?.toString() ?: profile.typHeader)
                        put("disclosed_claims", disclosures.size)
                        put("_sd_alg", claimsSet.getStringClaim("_sd_alg") ?: SD_ALG_SHA256)
                    },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            VerificationResult.Invalid.InvalidProof(
                credential = credential,
                reason = "Failed to parse or verify SD-JWT: ${e.message}",
                errors = listOf("SD-JWT error: ${e.message}"),
            )
        }
    }

    // -------------------------------------------------------------------------
    // Create Presentation (selective disclosure + multi-alg KB-JWT)
    // -------------------------------------------------------------------------

    override suspend fun createPresentation(
        credentials: List<VerifiableCredential>,
        request: PresentationRequest,
    ): VerifiablePresentation {
        require(credentials.isNotEmpty()) { "At least one credential is required for presentation" }
        val holder = credentials.first().credentialSubject.id

        val presentedCredentials =
            credentials.map { credential ->
                val proof = credential.proof as? CredentialProof.SdJwtVcProof ?: return@map credential
                val allDisclosures = proof.disclosures ?: return@map credential

                val requestedClaims =
                    request.disclosedClaims?.takeIf { it.isNotEmpty() }
                        ?: (request.proofOptions?.additionalOptions?.get("disclosedClaims") as? Set<*>)
                            ?.filterIsInstance<String>()
                            ?.toSet()

                val selectedDisclosures =
                    if (requestedClaims.isNullOrEmpty()) {
                        allDisclosures
                    } else {
                        allDisclosures.filter { discB64 -> parseDisclosureClaimName(discB64) in requestedClaims }
                    }

                val challenge = request.proofOptions?.challenge
                val kbJwt =
                    if (challenge != null) {
                        buildKbJwt(
                            proof = proof,
                            selectedDisclosures = selectedDisclosures,
                            challenge = challenge,
                            audience = request.proofOptions?.domain,
                            holderVerificationMethod = request.proofOptions?.verificationMethod,
                            requestedAlg =
                                request.proofOptions
                                    ?.additionalOptions
                                    ?.get(JWS_ALGORITHM_OPTION)
                                    ?.toString(),
                        )
                    } else {
                        null
                    }

                val presentedSubject =
                    if (requestedClaims.isNullOrEmpty()) {
                        credential.credentialSubject
                    } else {
                        val selectedNames = selectedDisclosures.mapNotNull { parseDisclosureClaimName(it) }.toSet()
                        credential.credentialSubject.copy(
                            claims = credential.credentialSubject.claims.filterKeys { it in selectedNames },
                        )
                    }

                val updatedProof =
                    if (kbJwt != null) {
                        CredentialProof.SdJwtVcProof(
                            sdJwtVc = buildCompactSdJwt(proof.sdJwtVc, selectedDisclosures, kbJwt),
                            disclosures = selectedDisclosures,
                            profile = proof.profile,
                        )
                    } else {
                        CredentialProof.SdJwtVcProof(
                            sdJwtVc = buildCompactSdJwt(proof.sdJwtVc, selectedDisclosures, null),
                            disclosures = selectedDisclosures,
                            profile = proof.profile,
                        )
                    }

                credential.copy(credentialSubject = presentedSubject, proof = updatedProof)
            }

        val presentationProof =
            (presentedCredentials.firstOrNull()?.proof as? CredentialProof.SdJwtVcProof)
                ?.takeIf { it.sdJwtVc.substringAfterLast("~", "").isNotBlank() }

        return VerifiablePresentation(
            context = listOf(CredentialConstants.VcContexts.VC_2_0),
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
    // Disclosure Processing (handles IETF flat, W3C top-level, and legacy nested vc)
    // -------------------------------------------------------------------------

    private data class ParsedDisclosure(
        val name: String?,
        val value: JsonElement,
    )

    private class SdJwtDisclosureException(
        message: String,
    ) : Exception(message)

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
        val hashB64 = sha256B64(discB64.toByteArray(Charsets.US_ASCII))
        return discB64 to hashB64
    }

    private fun processSdPayload(
        claimsSet: JWTClaimsSet,
        disclosures: List<String>,
    ): Map<String, JsonElement> {
        val byDigest = LinkedHashMap<String, ParsedDisclosure>()
        for (discB64 in disclosures) {
            val digest = sha256B64(discB64.toByteArray(Charsets.US_ASCII))
            val parsed =
                parseDisclosureStrict(discB64)
                    ?: throw SdJwtDisclosureException("Malformed disclosure")
            if (byDigest.put(digest, parsed) != null) {
                throw SdJwtDisclosureException("Duplicate disclosure digest $digest")
            }
        }
        val seenDigests = HashSet<String>()
        val used = HashSet<String>()

        fun processValue(v: JsonElement): JsonElement =
            when (v) {
                is JsonObject -> {
                    val out = LinkedHashMap<String, JsonElement>()
                    for ((k, child) in v) {
                        if (k != "_sd") out[k] = processValue(child)
                    }
                    val sd = v["_sd"]
                    if (sd != null) {
                        val digests =
                            (sd as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
                                ?: throw SdJwtDisclosureException("_sd must be an array of digest strings")
                        for (d in digests) {
                            if (d == null) throw SdJwtDisclosureException("_sd contains non-string entry")
                            if (!seenDigests.add(d)) throw SdJwtDisclosureException("Duplicate _sd digest $d")
                            val disc = byDigest[d] ?: continue
                            val name = disc.name ?: throw SdJwtDisclosureException("Array disclosure in object _sd")
                            if (name == "_sd" || name == "...") throw SdJwtDisclosureException("Reserved claim '$name'")
                            if (out.containsKey(
                                    name,
                                )
                            ) {
                                throw SdJwtDisclosureException("Disclosed claim '$name' collides with an existing claim")
                            }
                            used += d
                            out[name] = processValue(disc.value)
                        }
                    }
                    JsonObject(out)
                }
                is JsonArray -> {
                    val out = mutableListOf<JsonElement>()
                    for (el in v) {
                        val ref = (el as? JsonObject)?.takeIf { it.size == 1 && it.containsKey("...") }
                        if (ref == null) {
                            out += processValue(el)
                        } else {
                            val d =
                                (ref["..."] as? JsonPrimitive)?.takeIf { it.isString }?.content
                                    ?: throw SdJwtDisclosureException("Array digest must be a string")
                            if (!seenDigests.add(d)) throw SdJwtDisclosureException("Duplicate array digest $d")
                            val disc = byDigest[d] ?: continue
                            if (disc.name != null) throw SdJwtDisclosureException("Object disclosure in array")
                            used += d
                            out += processValue(disc.value)
                        }
                    }
                    JsonArray(out)
                }
                else -> v
            }

        val payload =
            anyToJsonElement(claimsSet.toJSONObject()) as? JsonObject
                ?: throw SdJwtDisclosureException("JWT payload is not a JSON object")
        val processed = processValue(JsonObject(payload.filterKeys { it != "_sd_alg" })) as JsonObject

        val unreferenced = byDigest.keys - used
        if (unreferenced.isNotEmpty()) {
            throw SdJwtDisclosureException("Unreferenced disclosure digest: ${unreferenced.first()}")
        }

        // Extract subject claims depending on payload layout:
        // 1. W3C vc+sd-jwt: top-level credentialSubject
        // 2. Legacy nested vc.credentialSubject
        // 3. IETF dc+sd-jwt: flat top-level claims (excluding reserved JWT/SD-JWT claims)
        val topLevelSubject = processed["credentialSubject"] as? JsonObject
        if (topLevelSubject != null) {
            return topLevelSubject.filterKeys { it != "id" }
        }
        val legacySubject = (processed["vc"] as? JsonObject)?.get("credentialSubject") as? JsonObject
        if (legacySubject != null) {
            return legacySubject.filterKeys { it != "id" }
        }
        val reserved = setOf("iss", "sub", "aud", "exp", "nbf", "iat", "jti", "vct", "vct#integrity", "cnf", "status")
        return processed.filterKeys { it !in reserved }
    }

    private fun validateSignedTemporalClaims(
        credential: VerifiableCredential,
        claimsSet: JWTClaimsSet,
        options: VerificationOptions,
    ): VerificationResult.Invalid? {
        val now = Clock.System.now()
        val skew = options.clockSkewTolerance
        val signedExp =
            claimsSet.expirationTime?.toInstant()?.let { Instant.fromEpochSeconds(it.epochSecond, it.nano) }
                ?: (claimsSet.getClaim("validUntil") as? String)?.let { runCatching { Instant.parse(it) }.getOrNull() }
        val signedNbf =
            claimsSet.notBeforeTime?.toInstant()?.let { Instant.fromEpochSeconds(it.epochSecond, it.nano) }
                ?: (claimsSet.getClaim("validFrom") as? String)?.let { runCatching { Instant.parse(it) }.getOrNull() }

        if (options.checkExpiration && signedExp != null && now > signedExp.plus(skew)) {
            return VerificationResult.Invalid.Expired(credential = credential, expiredAt = signedExp)
        }
        if (options.checkNotBefore && signedNbf != null && now < signedNbf.minus(skew)) {
            return VerificationResult.Invalid.NotYetValid(credential = credential, validFrom = signedNbf)
        }
        val envelopeExpiries = listOfNotNull(credential.validUntil, credential.expirationDate)
        val expiryMismatch =
            when {
                signedExp == null && envelopeExpiries.isEmpty() -> false
                signedExp == null || envelopeExpiries.isEmpty() -> true
                else -> envelopeExpiries.any { it.epochSeconds != signedExp.epochSeconds }
            }
        if (expiryMismatch) {
            return VerificationResult.Invalid.InvalidProof(
                credential = credential,
                reason = "Credential envelope expiration does not match signed 'exp'/'validUntil'",
                errors = listOf("Envelope expiry '$envelopeExpiries' != signed '$signedExp'"),
            )
        }
        return null
    }

    private fun reconcileEnvelopeClaims(
        credential: VerifiableCredential,
        claimsSet: JWTClaimsSet,
        verifiedSubjectClaims: Map<String, JsonElement>,
    ): VerificationResult.Invalid.InvalidProof? {
        val signedSubject =
            claimsSet.subject?.takeIf { it.isNotBlank() }
                ?: ((claimsSet.getClaim("credentialSubject") as? Map<*, *>)?.get("id") as? String)
                ?: ""
        val envelopeSubject =
            credential.credentialSubject.id
                ?.value
                .orEmpty()
        if (signedSubject.isNotEmpty() && signedSubject != envelopeSubject) {
            return VerificationResult.Invalid.InvalidProof(
                credential = credential,
                reason = "Envelope credentialSubject.id does not match signed 'sub'",
                errors = listOf("Envelope subject '$envelopeSubject' != signed '$signedSubject'"),
            )
        }
        for ((name, envelopeValue) in credential.credentialSubject.claims) {
            val backed =
                verifiedSubjectClaims[name]
                    ?: return VerificationResult.Invalid.InvalidProof(
                        credential = credential,
                        reason = "Envelope claim '$name' is not backed by a verified disclosure or signed claim",
                        errors = listOf("Unbacked envelope claim: $name"),
                    )
            if (backed != envelopeValue) {
                return VerificationResult.Invalid.InvalidProof(
                    credential = credential,
                    reason = "Envelope claim '$name' value mismatch with verified disclosure",
                    errors = listOf("Envelope '$envelopeValue' != verified '$backed'"),
                )
            }
        }
        return null
    }

    private fun extractSignedStatus(claimsSet: JWTClaimsSet): org.trustweave.credential.model.vc.CredentialStatus? {
        val rawStatus =
            (claimsSet.getClaim("credentialStatus") as? Map<*, *>)
                ?: ((claimsSet.getClaim("status") as? Map<*, *>)?.get("credentialStatus") as? Map<*, *>)
                ?: ((claimsSet.getClaim("vc") as? Map<*, *>)?.get("credentialStatus") as? Map<*, *>)
                ?: return null
        val idStr = rawStatus["id"] as? String ?: return null
        val typeStr = rawStatus["type"] as? String ?: return null
        val purposeStr = (rawStatus["statusPurpose"] as? String)?.lowercase()
        val purpose =
            org.trustweave.credential.model.StatusPurpose.entries
                .firstOrNull { it.name.equals(purposeStr, ignoreCase = true) }
                ?: org.trustweave.credential.model.StatusPurpose.REVOCATION
        return org.trustweave.credential.model.vc.CredentialStatus(
            id =
                org.trustweave.credential.identifiers
                    .StatusListId(idStr),
            type = typeStr,
            statusPurpose = purpose,
            statusListIndex = rawStatus["statusListIndex"]?.toString(),
            statusListCredential =
                (rawStatus["statusListCredential"] as? String)?.let {
                    org.trustweave.credential.identifiers.StatusListId(
                        it,
                    )
                },
        )
    }

    private fun checkIssuerJwtType(
        credential: VerifiableCredential,
        jwt: SignedJWT,
        options: VerificationOptions,
    ): VerificationResult.Invalid.InvalidProof? {
        val typ =
            jwt.header.type
                ?.toString()
                ?.lowercase()
        if (typ == null) {
            if (options.additionalOptions[ALLOW_LEGACY_TYP_OPTION] == true) return null
            return VerificationResult.Invalid.InvalidProof(
                credential = credential,
                reason = "Issuer JWT has no 'typ' header (expected one of $SD_JWT_TYPS)",
                errors = listOf("Missing 'typ' header on SD-JWT issuer JWT"),
            )
        }
        if (typ in SD_JWT_TYPS) return null
        return VerificationResult.Invalid.InvalidProof(
            credential = credential,
            reason = "Unexpected SD-JWT issuer JWT typ '$typ'",
            errors = listOf("Expected typ in $SD_JWT_TYPS, got '$typ'"),
        )
    }

    private suspend fun buildKbJwt(
        proof: CredentialProof.SdJwtVcProof,
        selectedDisclosures: List<String>,
        challenge: String,
        audience: String?,
        holderVerificationMethod: String?,
        requestedAlg: String?,
    ): String {
        val signerFn =
            getSignerFunctionOrKms()
                ?: throw IllegalStateException(
                    "Cannot create KB-JWT for challenge '$challenge': no signer or KMS configured on SdJwtProofEngine",
                )
        val keyId =
            ProofEngineUtils.extractKeyId(holderVerificationMethod)
                ?: runCatching { SignedJWT.parse(proof.sdJwtVc.substringBefore("~")).header.keyID }.getOrNull()
                ?: throw IllegalStateException("Cannot determine holder keyId for KB-JWT signing")
        val headerKeyId = holderVerificationMethod ?: keyId
        val compactForHash = buildCompactSdJwt(proof.sdJwtVc, selectedDisclosures, null)
        val sdHash = sha256B64(compactForHash.toByteArray(Charsets.US_ASCII))
        val jwsAlg = resolveJwsAlgorithm(requestedAlg, keyId)

        val header =
            JWSHeader
                .Builder(jwsAlg)
                .keyID(headerKeyId)
                .type(JOSEObjectType("kb+jwt"))
                .build()
        val claimsBuilder =
            JWTClaimsSet
                .Builder()
                .issueTime(Date.from(JavaInstant.now()))
                .claim("nonce", challenge)
                .claim("sd_hash", sdHash)
        audience?.let { claimsBuilder.audience(it) }
        return signJws(header, claimsBuilder.build(), keyId, jwsAlg, signerFn)
    }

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
        } catch (_: Exception) {
            null
        }

    private fun parseDisclosureClaimName(discB64: String): String? = parseDisclosureStrict(discB64)?.name

    private fun buildCompactSdJwt(
        jwt: String,
        disclosures: List<String>,
        kbJwt: String?,
    ): String {
        val sb = StringBuilder(jwt.substringBefore("~"))
        for (d in disclosures) sb.append("~").append(d)
        sb.append("~")
        if (kbJwt != null) sb.append(kbJwt)
        return sb.toString()
    }

    private fun statusToPlainMap(status: org.trustweave.credential.model.vc.CredentialStatus): Map<String, Any> =
        buildMap {
            put("id", status.id.value)
            put("type", status.type)
            put("statusPurpose", status.statusPurpose.stringValue)
            status.statusListIndex?.let { put("statusListIndex", it) }
            status.statusListCredential?.let { put("statusListCredential", it.value) }
            status.statusSize?.let { put("statusSize", it) }
        }

    private fun sha256B64(input: ByteArray): String = b64url.encodeToString(MessageDigest.getInstance("SHA-256").digest(input))

    private fun anyToJsonElement(value: Any?): JsonElement =
        when (value) {
            null -> JsonNull
            is JsonElement -> value
            is Boolean -> JsonPrimitive(value)
            is Number -> JsonPrimitive(value)
            is String -> JsonPrimitive(value)
            is Map<*, *> ->
                buildJsonObject {
                    value.forEach { (k, v) -> if (k is String) put(k, anyToJsonElement(v)) }
                }
            is Collection<*> -> buildJsonArray { value.forEach { add(anyToJsonElement(it)) } }
            else -> JsonPrimitive(value.toString())
        }

    private suspend fun resolveJwsAlgorithm(
        requested: String?,
        keyId: String,
    ): JWSAlgorithm {
        requested?.removeSurrounding("\"")?.uppercase()?.let {
            return when (it) {
                "EDDSA", "ED25519" -> JWSAlgorithm.EdDSA
                "ES256", "P-256", "P256" -> JWSAlgorithm.ES256
                "ES384", "P-384", "P384" -> JWSAlgorithm.ES384
                "ES512", "P-521", "P521" -> JWSAlgorithm.ES512
                "ES256K", "SECP256K1" -> JWSAlgorithm.ES256K
                else -> throw IllegalArgumentException("Unsupported SD-JWT algorithm '$requested'")
            }
        }
        val kms = getKms()
        if (kms != null) {
            val res = kms.getPublicKey(KeyId(keyId))
            if (res is GetPublicKeyResult.Success) {
                return when (res.keyHandle.algorithm.uppercase()) {
                    "ED25519", "EDDSA" -> JWSAlgorithm.EdDSA
                    "P-256", "P256", "ES256" -> JWSAlgorithm.ES256
                    "P-384", "P384", "ES384" -> JWSAlgorithm.ES384
                    "P-521", "P521", "ES512" -> JWSAlgorithm.ES512
                    "SECP256K1", "ES256K" -> JWSAlgorithm.ES256K
                    else -> JWSAlgorithm.EdDSA
                }
            }
        }
        return JWSAlgorithm.EdDSA
    }

    private suspend fun signJws(
        header: JWSHeader,
        claims: JWTClaimsSet,
        keyId: String,
        jwsAlg: JWSAlgorithm,
        signer: suspend (ByteArray, String) -> ByteArray,
    ): String {
        val signingInput = SignedJWT(header, claims).signingInput
        val rawSig = signer(signingInput, keyId)
        val sigBytes =
            if (ProofEngineUtils.isEcdsaJwsAlgorithm(jwsAlg)) {
                ProofEngineUtils.ensureP1363EcdsaJwsSignature(rawSig, jwsAlg)
            } else {
                rawSig
            }
        return String(signingInput, Charsets.US_ASCII) + "." + b64url.encodeToString(sigBytes)
    }

    private suspend fun getIssuerVerificationMethod(
        issuerIri: Iri,
        jwtString: String,
    ): org.trustweave.did.model.VerificationMethod? {
        if (!issuerIri.isDid) return null
        val didResolver = config.getDidResolver() ?: return null
        val kid = runCatching { SignedJWT.parse(jwtString.substringBefore("~")).header.keyID }.getOrNull()
        return ProofEngineUtils.resolveVerificationMethod(
            issuerIri = issuerIri,
            verificationMethodId = kid,
            didResolver = didResolver,
            expectedProofPurpose = CredentialConstants.ProofPurposes.ASSERTION_METHOD,
        )
    }

    private fun getKms(): KeyManagementService? = config.properties["kms"] as? KeyManagementService

    @Suppress("UNCHECKED_CAST")
    private fun getSignerFunction(): (suspend (ByteArray, String) -> ByteArray)? =
        config.properties["signer"] as? (suspend (ByteArray, String) -> ByteArray)

    private fun getSignerFunctionOrKms(): (suspend (ByteArray, String) -> ByteArray)? =
        getSignerFunction() ?: getKms()?.let { kms ->
            { data, kid ->
                when (val res = kms.sign(KeyId(kid), data)) {
                    is SignResult.Success -> res.signature
                    is SignResult.Failure.KeyNotFound -> throw IllegalStateException("Key not found: ${res.keyId.value}")
                    is SignResult.Failure.UnsupportedAlgorithm ->
                        throw IllegalStateException("Unsupported algorithm: ${res.reason}")
                    is SignResult.Failure.Error -> throw IllegalStateException("Sign error: ${res.reason}", res.cause)
                }
            }
        }
}
