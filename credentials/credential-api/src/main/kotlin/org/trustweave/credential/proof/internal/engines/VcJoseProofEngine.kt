package org.trustweave.credential.proof.internal.engines

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.Payload
import com.nimbusds.jose.util.Base64URL
import com.nimbusds.jwt.SignedJWT
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.trustweave.core.identifiers.KeyId
import org.trustweave.credential.format.ProofSuiteId
import org.trustweave.credential.identifiers.CredentialId
import org.trustweave.credential.internal.CredentialConstants
import org.trustweave.credential.internal.RevocationChecker
import org.trustweave.credential.model.CredentialType
import org.trustweave.credential.model.vc.CredentialProof
import org.trustweave.credential.model.vc.EnvelopedVerifiableCredential
import org.trustweave.credential.model.vc.VerifiableCredential
import org.trustweave.credential.model.vc.VerifiablePresentation
import org.trustweave.credential.model.vc.W3cJsonCodec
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
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * W3C Securing Verifiable Credentials using JOSE (`vc-jose-cose`, W3C Recommendation May 2025).
 *
 * Implements `application/vc+jwt` and `application/vp+jwt`:
 * - Protected header: `typ = "vc+jwt"` (or `"vp+jwt"`), `cty = "vc"` (or `"vp"`), `alg`
 *   (`EdDSA`, `ES256`, `ES384`, `ES512`, `ES256K`, `RS256`, `PS256`), `kid` (verification method).
 * - Payload: VCDM 2.0 JSON directly at the JWT top level (no legacy nested `vc` claim wrapper).
 * - Verification accepts both W3C VCDM 2.0 `vc+jwt` and legacy VC-JWT (`typ: JWT`, nested `vc`)
 *   for ecosystem interoperability, verifying signatures via [ProofEngineUtils.verifyMultiAlgJws].
 * - Presentations wrap `vc+jwt` credentials as [EnvelopedVerifiableCredential] (`data:application/vc+jwt,...`)
 *   inside a signed `application/vp+jwt`.
 */
internal class VcJoseProofEngine(
    private val config: ProofEngineConfig = ProofEngineConfig(),
    private val statusChecker: CredentialStatusChecker? = null,
) : ProofEngine {
    private val vmResolver: DidVerificationMethodResolver by lazy {
        DidVerificationMethodResolver(config.getDidResolver())
    }

    override val format: ProofSuiteId = ProofSuiteId.VC_JWT
    override val formatName: String = "W3C Securing Verifiable Credentials using JOSE (vc+jwt)"
    override val formatVersion: String = "1.0"

    override val capabilities: ProofEngineCapabilities =
        ProofEngineCapabilities(
            selectiveDisclosure = false,
            zeroKnowledge = false,
            revocation = true,
            presentation = true,
            predicates = false,
        )

    companion object {
        const val TYP_VC_JWT = "vc+jwt"
        const val TYP_VP_JWT = "vp+jwt"
        const val CTY_VC = "vc"
        const val CTY_VP = "vp"
        const val JWS_ALGORITHM_OPTION = "jwsAlgorithm"

        private val ACCEPTED_VC_TYPS = setOf("vc+jwt", "application/vc+jwt", "jwt")
        private val ACCEPTED_VP_TYPS = setOf("vp+jwt", "application/vp+jwt", "jwt")
    }

    override suspend fun issue(request: IssuanceRequest): VerifiableCredential {
        require(request.format == format) {
            "Request format ${request.format.value} does not match engine format ${format.value}"
        }

        val issuerIri = request.issuer.id
        val vmIdStr =
            request.issuerKeyId?.value
                ?: throw IllegalArgumentException("issuerKeyId is required for vc+jwt signing")
        val keyId =
            ProofEngineUtils.extractKeyId(vmIdStr)
                ?: throw IllegalArgumentException("Could not extract keyId from '$vmIdStr'")
        val verificationMethod =
            if (vmIdStr.contains("#") && vmIdStr.startsWith("did:")) {
                vmIdStr
            } else {
                vmResolver.buildVerificationMethodId(issuerIri.value, vmIdStr)
            }

        val credentialId = request.id ?: CredentialId("urn:uuid:${UUID.randomUUID()}")
        val contexts = JsonLdDocumentBuilder.resolveContexts(request, proofSuiteContext = null, defaultToVc2 = true)
        val isVc2 = JsonLdDocumentBuilder.isPureVc2(contexts)

        val unsignedVc =
            VerifiableCredential(
                context = contexts,
                id = credentialId,
                type = request.type,
                issuer = request.issuer,
                issuanceDate = if (isVc2) null else request.issuedAt,
                validFrom = if (isVc2) request.validFrom ?: request.issuedAt else request.validFrom,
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
                proof = null,
                additionalSubjects = request.additionalSubjects,
                additionalStatuses = request.additionalStatuses,
                additionalSchemas = request.additionalSchemas,
                localizedName = request.localizedName,
                localizedDescription = request.localizedDescription,
                relatedResource = request.relatedResource,
                renderMethod = request.renderMethod,
                confidenceMethod = request.confidenceMethod,
            )

        val payloadJson = W3cJsonCodec.toW3cJson(unsignedVc, includeProof = false)
        val jwsAlg =
            resolveJwsAlgorithm(
                request.proofOptions
                    ?.additionalOptions
                    ?.get(JWS_ALGORITHM_OPTION)
                    ?.toString(),
                keyId,
            )
        val header =
            JWSHeader
                .Builder(jwsAlg)
                .type(JOSEObjectType(TYP_VC_JWT))
                .contentType(CTY_VC)
                .keyID(verificationMethod)
                .build()

        val compactJwt = signCompactJws(header, payloadJson.toString(), keyId, jwsAlg)
        return unsignedVc.copy(
            proof =
                CredentialProof.JwtProof(
                    jwt = compactJwt,
                    mediaType = CredentialConstants.MediaTypes.VC_JWT,
                ),
        )
    }

    override suspend fun verify(
        credential: VerifiableCredential,
        options: VerificationOptions,
    ): VerificationResult {
        val proof =
            credential.proof as? CredentialProof.JwtProof
                ?: return VerificationResult.Invalid.InvalidProof(
                    credential = credential,
                    reason = "VC-JWT credential must have JwtProof",
                    errors = listOf("Expected JwtProof"),
                )

        return try {
            val signedJwt = SignedJWT.parse(proof.jwt)
            val typ =
                signedJwt.header.type
                    ?.toString()
                    ?.lowercase()
            if (typ != null && typ !in ACCEPTED_VC_TYPS) {
                return VerificationResult.Invalid.InvalidProof(
                    credential = credential,
                    reason = "Unexpected vc+jwt 'typ' header '$typ'",
                    errors = listOf("Expected typ in $ACCEPTED_VC_TYPS, got '$typ'"),
                )
            }

            val payloadObj = Json.parseToJsonElement(signedJwt.payload.toString()).jsonObject
            val vcBody = (payloadObj["vc"] as? JsonObject) ?: payloadObj

            // Authoritative issuer from signed payload
            val signedIssuer =
                when (val iss = vcBody["issuer"] ?: payloadObj["iss"]) {
                    is kotlinx.serialization.json.JsonPrimitive -> iss.contentOrNull
                    is JsonObject -> iss["id"]?.jsonPrimitive?.contentOrNull
                    else -> null
                }
            val issuerIri = credential.issuer.id
            if (signedIssuer != null && signedIssuer != issuerIri.value) {
                return VerificationResult.Invalid.InvalidIssuer(
                    credential = credential,
                    issuerIri = issuerIri,
                    reason = "Signed issuer '$signedIssuer' does not match envelope issuer '${issuerIri.value}'",
                    errors = listOf("Issuer mismatch between JWT payload and credential envelope"),
                )
            }

            val kid = signedJwt.header.keyID
            val vm =
                ProofEngineUtils.resolveVerificationMethod(
                    issuerIri = issuerIri,
                    verificationMethodId = kid,
                    didResolver = config.getDidResolver(),
                    expectedProofPurpose = CredentialConstants.ProofPurposes.ASSERTION_METHOD,
                ) ?: return VerificationResult.Invalid.InvalidIssuer(
                    credential = credential,
                    issuerIri = issuerIri,
                    reason = "Could not resolve issuer verification method '$kid'",
                    errors = listOf("Failed to resolve issuer '${issuerIri.value}' key '$kid'"),
                )

            if (!ProofEngineUtils.verifyMultiAlgJws(signedJwt, vm)) {
                return VerificationResult.Invalid.InvalidProof(
                    credential = credential,
                    reason = "vc+jwt signature verification failed",
                    errors = listOf("Invalid JWS signature (${signedJwt.header.algorithm})"),
                )
            }

            // Temporal checks from signed payload
            val now = Clock.System.now()
            val skew = options.clockSkewTolerance
            val signedValidFrom =
                vcBody["validFrom"]?.jsonPrimitive?.contentOrNull?.let { runCatching { Instant.parse(it) }.getOrNull() }
                    ?: signedJwt.jwtClaimsSet.notBeforeTime?.let { Instant.fromEpochMilliseconds(it.time) }
            val signedValidUntil =
                vcBody["validUntil"]?.jsonPrimitive?.contentOrNull?.let { runCatching { Instant.parse(it) }.getOrNull() }
                    ?: vcBody["expirationDate"]?.jsonPrimitive?.contentOrNull?.let { runCatching { Instant.parse(it) }.getOrNull() }
                    ?: signedJwt.jwtClaimsSet.expirationTime?.let { Instant.fromEpochMilliseconds(it.time) }

            if (options.checkNotBefore && signedValidFrom != null && now + skew < signedValidFrom) {
                return VerificationResult.Invalid.NotYetValid(credential = credential, validFrom = signedValidFrom)
            }
            if (options.checkExpiration && signedValidUntil != null && now - skew > signedValidUntil) {
                return VerificationResult.Invalid.Expired(credential = credential, expiredAt = signedValidUntil)
            }
            val envelopeExpiries = listOfNotNull(credential.validUntil, credential.expirationDate)
            if (signedValidUntil != null && envelopeExpiries.any { it.epochSeconds != signedValidUntil.epochSeconds }) {
                return VerificationResult.Invalid.InvalidProof(
                    credential = credential,
                    reason = "Credential envelope expiration does not match signed vc+jwt validUntil/exp",
                    errors = listOf("Envelope expiry '$envelopeExpiries' != signed '$signedValidUntil'"),
                )
            }

            // Revocation check
            val effectiveChecker = statusChecker ?: (config.properties["statusChecker"] as? CredentialStatusChecker)
            val warnings = mutableListOf<String>()
            if (options.checkRevocation && effectiveChecker != null && credential.credentialStatus != null) {
                val outcome =
                    RevocationChecker.checkWithStatusChecker(
                        credential,
                        effectiveChecker,
                        options.revocationFailurePolicy,
                    )
                outcome.failure?.let { return it }
                warnings += outcome.warnings
                when (val status = outcome.status) {
                    is CredentialStatusCheckResult.Revoked ->
                        return VerificationResult.Invalid.Revoked(
                            credential = credential,
                            revokedAt = null,
                            errors = listOf("Credential revoked: ${status.reason ?: "no reason"}"),
                        )
                    is CredentialStatusCheckResult.Suspended ->
                        return VerificationResult.Invalid.InvalidProof(
                            credential = credential,
                            reason = "Credential suspended: ${status.reason ?: "no reason"}",
                            errors = listOf("Credential suspended"),
                        )
                    else -> Unit
                }
            }

            VerificationResult.Valid(
                credential = credential,
                issuerIri = issuerIri,
                subjectIri = credential.credentialSubject.id,
                issuedAt = signedValidFrom ?: credential.validFrom ?: credential.issuanceDate ?: now,
                expiresAt = signedValidUntil ?: credential.validUntil ?: credential.expirationDate,
                warnings = warnings,
                formatMetadata =
                    buildJsonObject {
                        put("alg", signedJwt.header.algorithm.name)
                        put("typ", signedJwt.header.type?.toString() ?: TYP_VC_JWT)
                        signedJwt.header.contentType?.let { put("cty", it) }
                        kid?.let { put("kid", it) }
                    },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            VerificationResult.Invalid.InvalidProof(
                credential = credential,
                reason = "Failed to verify vc+jwt: ${e.message}",
                errors = listOf("vc+jwt verification error: ${e.message}"),
            )
        }
    }

    override suspend fun createPresentation(
        credentials: List<VerifiableCredential>,
        request: PresentationRequest,
    ): VerifiablePresentation {
        require(credentials.isNotEmpty()) { "At least one credential is required for presentation" }
        val holder = credentials.first().credentialSubject.id
        val enveloped =
            credentials.mapNotNull { cred ->
                (cred.proof as? CredentialProof.JwtProof)?.let { EnvelopedVerifiableCredential.fromJwt(it.jwt) }
            }

        val unsignedVp =
            VerifiablePresentation(
                context = listOf(CredentialConstants.VcContexts.VC_2_0),
                type = listOf(CredentialType.Custom("VerifiablePresentation")),
                holder = holder,
                verifiableCredential = credentials,
                envelopedCredentials = enveloped,
                challenge = request.proofOptions?.challenge,
                domain = request.proofOptions?.domain,
            )

        val proofOptions = request.proofOptions ?: return unsignedVp
        val vmIdStr =
            proofOptions.verificationMethod?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException("proofOptions.verificationMethod is required to sign vp+jwt")
        val keyId =
            ProofEngineUtils.extractKeyId(vmIdStr)
                ?: throw IllegalArgumentException("Could not extract keyId from '$vmIdStr'")
        val verificationMethod =
            if (vmIdStr.contains("#") && vmIdStr.startsWith("did:")) {
                vmIdStr
            } else {
                val h = holder ?: throw IllegalArgumentException("Holder IRI required for relative verificationMethod")
                vmResolver.buildVerificationMethodId(h.value, vmIdStr)
            }

        val vpPayload =
            buildJsonObject {
                W3cJsonCodec.toW3cJson(unsignedVp, includeProof = false).forEach { (k, v) -> put(k, v) }
                proofOptions.challenge?.let { put("nonce", it) }
                proofOptions.domain?.let { put("aud", it) }
                put("iat", Clock.System.now().epochSeconds)
            }
        val jwsAlg = resolveJwsAlgorithm(proofOptions.additionalOptions[JWS_ALGORITHM_OPTION]?.toString(), keyId)
        val header =
            JWSHeader
                .Builder(jwsAlg)
                .type(JOSEObjectType(TYP_VP_JWT))
                .contentType(CTY_VP)
                .keyID(verificationMethod)
                .build()
        val compactVpJwt = signCompactJws(header, vpPayload.toString(), keyId, jwsAlg)
        return unsignedVp.copy(
            proof =
                CredentialProof.JwtProof(
                    jwt = compactVpJwt,
                    mediaType = CredentialConstants.MediaTypes.VP_JWT,
                ),
        )
    }

    /** Verifies a `vp+jwt` presentation proof (invoked by [org.trustweave.credential.internal.DefaultCredentialService]). */
    internal suspend fun verifyPresentationJwt(
        presentation: VerifiablePresentation,
        proof: CredentialProof.JwtProof,
        didResolver: org.trustweave.did.resolver.DidResolver,
    ): VerificationResult.Invalid.InvalidProof? {
        val firstCred = presentation.verifiableCredential.firstOrNull()
        val signedJwt =
            try {
                SignedJWT.parse(proof.jwt)
            } catch (e: Exception) {
                return VerificationResult.Invalid.InvalidProof(
                    credential = firstCred,
                    reason = "Malformed vp+jwt: ${e.message}",
                    errors = listOf("Invalid vp+jwt"),
                )
            }
        val typ =
            signedJwt.header.type
                ?.toString()
                ?.lowercase()
        if (typ != null && typ !in ACCEPTED_VP_TYPS) {
            return VerificationResult.Invalid.InvalidProof(
                credential = firstCred,
                reason = "Unexpected vp+jwt typ '$typ'",
                errors = listOf("Expected vp+jwt typ, got '$typ'"),
            )
        }
        val holderIri =
            presentation.holder
                ?: return VerificationResult.Invalid.InvalidProof(
                    credential = firstCred,
                    reason = "vp+jwt presentation missing holder IRI for key resolution",
                    errors = listOf("Missing holder IRI"),
                )
        val vm =
            ProofEngineUtils.resolveVerificationMethod(
                issuerIri = holderIri,
                verificationMethodId = signedJwt.header.keyID,
                didResolver = didResolver,
                expectedProofPurpose = CredentialConstants.ProofPurposes.AUTHENTICATION,
            ) ?: return VerificationResult.Invalid.InvalidProof(
                credential = firstCred,
                reason = "Could not resolve authentication key '${signedJwt.header.keyID}' for holder '${holderIri.value}'",
                errors = listOf("Unresolvable holder authentication key"),
            )
        if (!ProofEngineUtils.verifyMultiAlgJws(signedJwt, vm)) {
            return VerificationResult.Invalid.InvalidProof(
                credential = firstCred,
                reason = "vp+jwt signature verification failed",
                errors = listOf("Invalid vp+jwt signature"),
            )
        }
        return null
    }

    override suspend fun initialize(config: ProofEngineConfig) {}

    override suspend fun close() {}

    override fun isReady(): Boolean = true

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
                "RS256" -> JWSAlgorithm.RS256
                "PS256" -> JWSAlgorithm.PS256
                else -> throw IllegalArgumentException("Unsupported JWS algorithm '$requested'")
            }
        }
        val kms = getKms()
        if (kms != null) {
            val res = kms.getPublicKey(KeyId(keyId))
            if (res is GetPublicKeyResult.Success) {
                val algUpper = res.keyHandle.algorithm.uppercase()
                return when {
                    algUpper == "ED25519" || algUpper == "EDDSA" -> JWSAlgorithm.EdDSA
                    algUpper == "P-256" || algUpper == "P256" || algUpper == "ES256" -> JWSAlgorithm.ES256
                    algUpper == "P-384" || algUpper == "P384" || algUpper == "ES384" -> JWSAlgorithm.ES384
                    algUpper == "P-521" || algUpper == "P521" || algUpper == "ES512" -> JWSAlgorithm.ES512
                    algUpper == "SECP256K1" || algUpper == "ES256K" -> JWSAlgorithm.ES256K
                    algUpper.startsWith("RSA") -> JWSAlgorithm.RS256
                    else -> JWSAlgorithm.EdDSA
                }
            }
        }
        return JWSAlgorithm.EdDSA
    }

    private suspend fun signCompactJws(
        header: JWSHeader,
        payloadJson: String,
        keyId: String,
        jwsAlg: JWSAlgorithm,
    ): String {
        val headerB64 = header.toBase64URL().toString()
        val payloadB64 = Base64URL.encode(Payload(payloadJson).toBytes()).toString()
        val signingInput = "$headerB64.$payloadB64".toByteArray(Charsets.US_ASCII)
        val signer =
            getSignerFunction() ?: run {
                val kms = getKms() ?: throw IllegalStateException("KMS or signer required for vc+jwt signing")
                createKmsSigner(kms)
            }
        val rawSig = signer(signingInput, keyId)
        val sigBytes =
            if (ProofEngineUtils.isEcdsaJwsAlgorithm(jwsAlg)) {
                ProofEngineUtils.ensureP1363EcdsaJwsSignature(rawSig, jwsAlg)
            } else {
                rawSig
            }
        return "$headerB64.$payloadB64.${Base64URL.encode(sigBytes)}"
    }

    private fun getKms(): KeyManagementService? = config.properties["kms"] as? KeyManagementService

    @Suppress("UNCHECKED_CAST")
    private fun getSignerFunction(): (suspend (ByteArray, String) -> ByteArray)? =
        config.properties["signer"] as? (suspend (ByteArray, String) -> ByteArray)

    private fun createKmsSigner(kms: KeyManagementService): suspend (ByteArray, String) -> ByteArray =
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
