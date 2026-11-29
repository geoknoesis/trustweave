package org.trustweave.credential.proof.internal.engines

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.util.Base64URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import org.trustweave.core.identifiers.Iri
import org.trustweave.core.identifiers.KeyId
import org.trustweave.core.serialization.SerializationModule
import org.trustweave.credential.format.ProofSuiteId
import org.trustweave.credential.identifiers.CredentialId
import org.trustweave.credential.internal.CredentialConstants
import org.trustweave.credential.internal.RevocationChecker
import org.trustweave.credential.internal.infrastructure.DefaultEd25519SignatureVerificationAdapter
import org.trustweave.credential.internal.infrastructure.DefaultJsonLdCanonicalizationAdapter
import org.trustweave.credential.internal.infrastructure.DefaultJsonWebSignature2020Adapter
import org.trustweave.credential.model.CredentialType
import org.trustweave.credential.model.vc.CredentialProof
import org.trustweave.credential.model.vc.Issuer
import org.trustweave.credential.model.vc.VerifiableCredential
import org.trustweave.credential.model.vc.VerifiablePresentation
import org.trustweave.credential.model.vc.W3cJsonCodec
import org.trustweave.credential.proof.KMS_KEY_ID_OPTION
import org.trustweave.credential.proof.ProofPurpose
import org.trustweave.credential.requests.IssuanceRequest
import org.trustweave.credential.requests.PresentationRequest
import org.trustweave.credential.requests.VerificationOptions
import org.trustweave.credential.results.VerificationResult
import org.trustweave.credential.spi.proof.JsonLdCanonicalizationPort
import org.trustweave.credential.spi.proof.ProofEngine
import org.trustweave.credential.spi.proof.ProofEngineCapabilities
import org.trustweave.credential.spi.proof.ProofEngineConfig
import org.trustweave.credential.spi.proof.SignatureVerificationPort
import org.trustweave.credential.spi.status.CredentialStatusCheckResult
import org.trustweave.credential.spi.status.CredentialStatusChecker
import org.trustweave.did.model.VerificationMethod
import org.trustweave.kms.KeyManagementService
import org.trustweave.kms.results.SignResult
import java.util.UUID
import kotlin.time.Clock

/**
 * VC-LD (Verifiable Credentials Linked Data) proof engine.
 *
 * Supports the W3C Verifiable Credentials Data Model 1.1 and 2.0 with Linked Data Proofs.
 * Issuance targets VC 1.1 by default; a request targets VC 2.0 by declaring the
 * `https://www.w3.org/ns/credentials/v2` base context via the
 * [JsonLdDocumentBuilder.CONTEXTS_OPTION] proof option. VC 2.0 credentials are emitted with
 * `validFrom`/`validUntil` instead of `issuanceDate`/`expirationDate`.
 * Uses JSON-LD canonicalization and various signature suites.
 *
 * Infrastructure concerns (JSON-LD library, java.security) are accessed through
 * [JsonLdCanonicalizationPort] and [SignatureVerificationPort], keeping the engine
 * independent of specific cryptographic libraries.
 *
 * Document building, DID verification method resolution, and selective disclosure
 * are delegated to [JsonLdDocumentBuilder], [DidVerificationMethodResolver], and
 * [SelectiveDisclosureFilter] respectively.
 */
internal class VcLdProofEngine(
    private val config: ProofEngineConfig = ProofEngineConfig(),
    private val canonicalizationPort: JsonLdCanonicalizationPort = DefaultJsonLdCanonicalizationAdapter(),
    private val signatureVerificationPort: SignatureVerificationPort = DefaultEd25519SignatureVerificationAdapter(),
    private val jwsVerificationAdapter: DefaultJsonWebSignature2020Adapter = DefaultJsonWebSignature2020Adapter(),
    private val statusChecker: CredentialStatusChecker? = null,
) : ProofEngine {
    private val vmResolver: DidVerificationMethodResolver by lazy {
        DidVerificationMethodResolver(config.getDidResolver())
    }

    private val logger = LoggerFactory.getLogger(VcLdProofEngine::class.java)

    private val vpJson =
        Json {
            serializersModule = SerializationModule.default
        }

    override val format = ProofSuiteId.VC_LD
    override val formatName = "Verifiable Credentials (Linked Data)"

    /**
     * Supported W3C VC Data Model versions. Issuance emits VC 1.1 by default and VC 2.0
     * when the request declares the v2 base context (see [issue]); verification accepts both.
     */
    override val formatVersion = "1.1, 2.0"

    override val capabilities =
        ProofEngineCapabilities(
            selectiveDisclosure = false,
            zeroKnowledge = false,
            revocation = true,
            presentation = true,
            predicates = false,
        )

    override suspend fun issue(request: IssuanceRequest): VerifiableCredential {
        require(request.format == format) {
            "Request format ${request.format.value} does not match engine format ${format.value}"
        }

        // Get issuer IRI
        val issuerIri =
            when (val issuer = request.issuer) {
                is Issuer.IriIssuer -> issuer.id
                is Issuer.ObjectIssuer -> issuer.id
            }

        // Get key ID for signing: honor explicit KMS key ID override (e.g. did:key with Vault
        // Transit where the KMS key ID differs from the W3C verificationMethod fragment), falling
        // back to extracting the fragment from request.issuerKeyId.
        val keyId =
            (request.proofOptions?.additionalOptions?.get(KMS_KEY_ID_OPTION) as? String)
                ?.takeIf { it.isNotBlank() }
                ?: ProofEngineUtils.extractKeyId(request.issuerKeyId?.value)
                ?: throw IllegalArgumentException("issuerKeyId is required for signing")

        logger.debug("Issuing VC-LD credential: issuerKeyId={}, signing keyId={}", request.issuerKeyId?.value, keyId)

        // Generate credential ID if not provided (must be consistent between document building and credential object)
        val credentialId = request.id ?: CredentialId("urn:uuid:${UUID.randomUUID()}")

        val declaredContexts =
            (request.proofOptions?.additionalOptions?.get(JsonLdDocumentBuilder.CONTEXTS_OPTION) as? List<*>)
                ?.filterIsInstance<String>()
                .orEmpty()
        val targetsPureVc2 = JsonLdDocumentBuilder.isPureVc2(declaredContexts)

        val explicitSuite =
            request.proofOptions
                ?.additionalOptions
                ?.get("proofType")
                ?.toString()
                ?.removeSurrounding("\"")
                ?.takeIf { it.isNotBlank() }
        val requestedSuite =
            explicitSuite
                ?: if (targetsPureVc2) {
                    DATA_INTEGRITY_PROOF
                } else {
                    CredentialConstants.ProofTypes.ED25519_SIGNATURE_2020
                }
        val cryptosuite =
            resolveCryptosuiteIfDataIntegrity(
                requestedSuite = requestedSuite,
                additionalOptions = request.proofOptions?.additionalOptions.orEmpty(),
            )
        val proofSuiteContext = resolveProofSuiteContext(requestedSuite, isPureVc2 = targetsPureVc2)

        // Resolve the credential's @context: contexts declared by the request are preserved
        // (claim terms must be defined or canonicalization fails closed), the proof-suite
        // context is appended only if absent.
        val contexts = JsonLdDocumentBuilder.resolveContexts(request, proofSuiteContext, defaultToVc2 = true)

        // Build VC document for canonicalization (must use same ID that will be in the credential object)
        val vcDocument = JsonLdDocumentBuilder.build(request, credentialId.value, contexts)

        // Canonicalize document (without proof) on Dispatchers.IO in case opt-in remote context fetching is enabled
        val canonicalDocument = withContext(Dispatchers.IO) { canonicalizationPort.canonicalize(vcDocument) }
        logger.debug("Canonicalized document for signing: length={}", canonicalDocument.length)

        // Get verification method ID
        // request.issuerKeyId?.value might already be a full verification method ID (did:key:...#key-1)
        // or just a fragment (key-1). getVerificationMethod handles both cases.
        val verificationMethodIdString =
            request.issuerKeyId?.value
                ?: throw IllegalArgumentException("issuerKeyId is required")

        val verificationMethod =
            if (verificationMethodIdString.contains("#") && verificationMethodIdString.startsWith("did:")) {
                verificationMethodIdString
            } else {
                vmResolver.buildVerificationMethodId(issuerIri.value, verificationMethodIdString)
            }

        // Create Linked Data Proof
        val proofPurpose = request.proofOptions?.purpose?.standardValue ?: CredentialConstants.ProofPurposes.ASSERTION_METHOD
        val proofCreated = Clock.System.now()
        val additionalProperties =
            buildMap<String, JsonElement> {
                cryptosuite?.let { put("cryptosuite", JsonPrimitive(it)) }
                request.proofOptions?.challenge?.let { put("challenge", JsonPrimitive(it)) }
                request.proofOptions?.domain?.let { put("domain", JsonPrimitive(it)) }
            }

        // W3C Data Integrity: the signature must also cover the canonicalized proof options
        // (proof node without proofValue/jws) so that challenge, domain, created,
        // proofPurpose and verificationMethod cannot be rewritten after signing.
        val proofOptionsDocument =
            ProofEngineUtils.buildProofOptionsDocument(
                context = contexts,
                proofType = requestedSuite,
                created = proofCreated.toString(),
                verificationMethod = verificationMethod,
                proofPurpose = proofPurpose,
                additionalProperties = additionalProperties,
            )
        val canonicalProofOptions = withContext(Dispatchers.IO) { canonicalizationPort.canonicalize(proofOptionsDocument) }
        val signingPayload = ProofEngineUtils.composeDataIntegrityPayload(canonicalProofOptions, canonicalDocument)

        // JsonWebSignature2020 uses a JWS-based proofValue; all other suites use base64url raw bytes
        val finalSignature =
            if (requestedSuite == CredentialConstants.ProofTypes.JSON_WEB_SIGNATURE_2020) {
                signPayloadAsJws(
                    signingPayload,
                    keyId,
                    request.proofOptions
                        ?.additionalOptions
                        ?.get("jwsAlgorithm")
                        ?.toString()
                        ?.removeSurrounding("\"") ?: "EdDSA",
                )
            } else {
                signPayload(signingPayload, keyId)
            }
        logger.debug("Generated signature for VC-LD credential: prefix={}", finalSignature.take(20))

        val isJws2020 = requestedSuite == CredentialConstants.ProofTypes.JSON_WEB_SIGNATURE_2020
        val proofAdditionalProperties =
            if (isJws2020) {
                additionalProperties + ("jws" to JsonPrimitive(finalSignature))
            } else {
                additionalProperties
            }
        val linkedDataProof =
            CredentialProof.LinkedDataProof(
                type = requestedSuite,
                created = proofCreated,
                verificationMethod = verificationMethod,
                proofPurpose = proofPurpose,
                proofValue = if (isJws2020) "" else finalSignature,
                additionalProperties = proofAdditionalProperties,
            )

        // Build VerifiableCredential (context must match the signed canonical document).
        // VC version honesty: a pure VC 2.0 credential carries validFrom/validUntil
        // (issuanceDate/expirationDate do not exist in the v2 vocabulary); VC 1.1 (and
        // dual-context) credentials keep issuanceDate/expirationDate. The same rule is
        // applied by JsonLdDocumentBuilder.build so the credential matches the signed
        // canonical document field-for-field.
        val isVc2 = JsonLdDocumentBuilder.isPureVc2(contexts)
        return VerifiableCredential(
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
            proof = linkedDataProof,
            additionalSubjects = request.additionalSubjects,
            additionalStatuses = request.additionalStatuses,
            additionalSchemas = request.additionalSchemas,
            localizedName = request.localizedName,
            localizedDescription = request.localizedDescription,
            relatedResource = request.relatedResource,
            renderMethod = request.renderMethod,
            confidenceMethod = request.confidenceMethod,
        )
    }

    override suspend fun verify(
        credential: VerifiableCredential,
        options: VerificationOptions,
    ): VerificationResult {
        // Validate proof type
        val proof =
            validateProofType(credential) ?: return createInvalidProofResult(
                credential,
                "VC-LD credential must have LinkedDataProof",
                "Expected LinkedDataProof but got ${credential.proof?.javaClass?.simpleName}",
            )

        return try {
            // Extract issuer IRI
            val issuerIri = extractIssuerIri(credential)

            // Validate proof suite type and cryptosuite before canonicalization / verification.
            validateSupportedProofSuite(proof)?.let { errorReason ->
                return createInvalidProofResult(
                    credential,
                    errorReason,
                    errorReason,
                )
            }

            // Enforce proof purpose: credential proofs must be assertions. A proof created
            // for another purpose (e.g. keyAgreement) must not be accepted here.
            val expectedPurpose = CredentialConstants.ProofPurposes.ASSERTION_METHOD
            if (proof.proofPurpose != expectedPurpose) {
                return createInvalidProofResult(
                    credential,
                    "Proof purpose '${proof.proofPurpose}' is not acceptable for credential " +
                        "verification; expected '$expectedPurpose'",
                    "proofPurpose must be '$expectedPurpose' for credential proofs",
                )
            }

            // Resolve verification method; it must be authorized for assertionMethod in the
            // issuer's DID document.
            val verificationMethod =
                vmResolver.resolve(issuerIri, proof.verificationMethod, expectedPurpose)
                    ?: return createInvalidIssuerResult(credential, issuerIri)

            // Canonicalize document on Dispatchers.IO in case opt-in remote context fetching is enabled
            val canonical =
                withContext(Dispatchers.IO) {
                    canonicalizationPort.canonicalize(
                        JsonLdDocumentBuilder.buildWithoutProof(credential),
                    )
                }
            logger.debug(
                "Verifying VC-LD credential: canonicalLength={}, verificationMethod={}, publicKeyJwkPresent={}",
                canonical.length,
                proof.verificationMethod,
                verificationMethod.publicKeyJwk != null,
            )

            // Reconstruct and canonicalize the proof options (proof without proofValue/jws):
            // the signature covers SHA-256(proof options) || SHA-256(document), so tampering
            // with challenge, domain, created, proofPurpose or verificationMethod fails here.
            val proofOptionsDocument =
                ProofEngineUtils.buildProofOptionsDocument(
                    context = credential.context,
                    proofType = proof.type,
                    created = proof.created.toString(),
                    verificationMethod = proof.verificationMethod,
                    proofPurpose = proof.proofPurpose,
                    additionalProperties = proof.additionalProperties,
                )
            val canonicalProofOptions = withContext(Dispatchers.IO) { canonicalizationPort.canonicalize(proofOptionsDocument) }
            val verificationPayload = ProofEngineUtils.composeDataIntegrityPayload(canonicalProofOptions, canonical)

            // Verify signature
            if (!verifyCredentialSignature(verificationPayload, proof, verificationMethod)) {
                return createInvalidProofResult(
                    credential,
                    "Linked Data Proof signature verification failed",
                    "Invalid signature on VC-LD document",
                )
            }

            // Temporal validity checks (W3C VC 1.1 expirationDate and VC 2.0 validFrom/validUntil)
            val now = Clock.System.now()
            val skew = options.clockSkewTolerance
            if (options.checkNotBefore) {
                val notBefore = credential.validFrom
                if (notBefore != null && now + skew < notBefore) {
                    return VerificationResult.Invalid.NotYetValid(
                        credential = credential,
                        validFrom = notBefore,
                    )
                }
            }
            if (options.checkExpiration) {
                val expiresAt = credential.validUntil ?: credential.expirationDate
                if (expiresAt != null && now - skew > expiresAt) {
                    return VerificationResult.Invalid.Expired(
                        credential = credential,
                        expiredAt = expiresAt,
                    )
                }
            }

            // Revocation / suspension check
            val effectiveChecker =
                statusChecker
                    ?: (config.properties["statusChecker"] as? CredentialStatusChecker)
            val statusWarnings = mutableListOf<String>()
            if (options.checkRevocation && credential.credentialStatus != null) {
                // An undeterminable status (including missing statusChecker) follows
                // options.revocationFailurePolicy (fail closed by default).
                val outcome =
                    RevocationChecker.checkWithStatusChecker(credential, effectiveChecker, options.revocationFailurePolicy)
                outcome.failure?.let { return it }
                statusWarnings += outcome.warnings
                when (val status = outcome.status) {
                    is CredentialStatusCheckResult.Revoked -> return VerificationResult.Invalid.Revoked(
                        credential = credential,
                        revokedAt = null,
                        errors = listOf("Credential has been revoked: ${status.reason ?: "no reason provided"}"),
                    )
                    is CredentialStatusCheckResult.Suspended -> return VerificationResult.Invalid.Suspended(
                        credential = credential,
                        suspendedAt = null,
                        reason = status.reason,
                        errors = listOf("Credential is suspended: ${status.reason ?: "no reason provided"}"),
                    )
                    else -> {}
                }
            }

            // Create valid result
            createValidVerificationResult(credential, issuerIri, proof).let { valid ->
                if (statusWarnings.isEmpty()) valid else valid.copy(warnings = valid.warnings + statusWarnings)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            logger.error("Failed to verify VC-LD proof: credentialId={}, error={}", credential.id?.value ?: "unknown", e.message, e)
            createInvalidProofResult(
                credential,
                "Failed to verify VC-LD proof",
                "Verification error",
            )
        }
    }

    private fun validateProofType(credential: VerifiableCredential): CredentialProof.LinkedDataProof? =
        credential.proof as? CredentialProof.LinkedDataProof

    private fun extractIssuerIri(credential: VerifiableCredential): Iri =
        when (val issuer = credential.issuer) {
            is Issuer.IriIssuer -> issuer.id
            is Issuer.ObjectIssuer -> issuer.id
        }

    private fun verifyCredentialSignature(
        payload: ByteArray,
        proof: CredentialProof.LinkedDataProof,
        verificationMethod: VerificationMethod,
    ): Boolean {
        val signatureValue =
            if (proof.type == CredentialConstants.ProofTypes.JSON_WEB_SIGNATURE_2020) {
                (proof.additionalProperties["jws"] as? JsonPrimitive)
                    ?.takeIf { it.isString }
                    ?.content
                    ?.takeIf { it.isNotBlank() }
                    ?: proof.proofValue
            } else {
                proof.proofValue
            }
        val isValid = verifySignature(payload, signatureValue, verificationMethod, proof.type)
        logger.debug("VC-LD signature verification result: isValid={}", isValid)
        return isValid
    }

    /**
     * Creates a valid verification result.
     *
     * @param credential The verified credential
     * @param issuerIri The issuer IRI
     * @param proof The LinkedDataProof
     * @return VerificationResult.Valid
     */
    private fun createValidVerificationResult(
        credential: VerifiableCredential,
        issuerIri: Iri,
        proof: CredentialProof.LinkedDataProof,
    ): VerificationResult.Valid =
        VerificationResult.Valid(
            credential = credential,
            issuerIri = issuerIri,
            subjectIri = credential.credentialSubject.id,
            issuedAt =
                credential.issuanceDate ?: credential.validFrom ?: kotlin.time.Clock.System
                    .now(),
            expiresAt = credential.expirationDate ?: credential.validUntil,
            warnings = emptyList(),
            formatMetadata =
                buildJsonObject {
                    put("proofType", proof.type)
                    (proof.additionalProperties["cryptosuite"] as? JsonPrimitive)
                        ?.takeIf { it.isString }
                        ?.content
                        ?.let { put("cryptosuite", it) }
                    put("verificationMethod", proof.verificationMethod)
                    put("proofPurpose", proof.proofPurpose)
                },
        )

    /**
     * Creates an invalid proof result.
     *
     * @param credential The credential
     * @param reason The reason for failure
     * @param errorMessage The error message
     * @return VerificationResult.Invalid.InvalidProof
     */
    private fun createInvalidProofResult(
        credential: VerifiableCredential,
        reason: String,
        errorMessage: String,
    ): VerificationResult.Invalid.InvalidProof =
        VerificationResult.Invalid.InvalidProof(
            credential = credential,
            reason = reason,
            errors = listOf(errorMessage),
            warnings = emptyList(),
        )

    /**
     * Creates an invalid issuer result.
     *
     * @param credential The credential
     * @param issuerIri The issuer IRI that failed to resolve
     * @return VerificationResult.Invalid.InvalidIssuer
     */
    private fun createInvalidIssuerResult(
        credential: VerifiableCredential,
        issuerIri: Iri,
    ): VerificationResult.Invalid.InvalidIssuer =
        VerificationResult.Invalid.InvalidIssuer(
            credential = credential,
            issuerIri = issuerIri,
            reason =
                "Could not resolve issuer IRI, find the proof's verification method, or the " +
                    "verification method is not authorized for the " +
                    "'${CredentialConstants.ProofPurposes.ASSERTION_METHOD}' proof purpose in the " +
                    "issuer's DID document",
            errors =
                listOf(
                    "Failed to resolve issuer '${issuerIri.value}' or its verification method is not " +
                        "listed under '${CredentialConstants.ProofPurposes.ASSERTION_METHOD}'",
                ),
            warnings = emptyList(),
        )

    override suspend fun createPresentation(
        credentials: List<VerifiableCredential>,
        request: PresentationRequest,
    ): VerifiablePresentation {
        require(capabilities.presentation) {
            "VC-LD engine does not support presentations"
        }

        if (credentials.isEmpty()) {
            throw IllegalArgumentException("At least one credential is required for presentation")
        }

        // VC-LD signatures (Ed25519Signature2020 / JsonWebSignature2020) cover the entire
        // canonicalized credential document: removing claims from a signed credential would
        // invalidate its issuer signature. Refuse non-empty disclosedClaims rather than mutating
        // signed credentials; use SD-JWT-VC or BBS+ for selective disclosure.
        val disclosedClaims = request.disclosedClaims
        if (!disclosedClaims.isNullOrEmpty()) {
            throw UnsupportedOperationException(
                "VC-LD proof suites do not support selective disclosure on already-signed credentials; " +
                    "use SD-JWT-VC (ProofSuiteId.SD_JWT_VC) for selective disclosure.",
            )
        }

        // Get holder from first credential's subject
        val holder =
            credentials.first().credentialSubject.id
                ?: throw IllegalArgumentException("Cannot create presentation: credential subject has no id")

        val isVc2Presentation = credentials.any { JsonLdDocumentBuilder.isPureVc2(it.context) }
        val baseContext =
            if (isVc2Presentation) {
                CredentialConstants.VcContexts.VC_2_0
            } else {
                CredentialConstants.VcContexts.VC_1_1
            }

        val proofOptions =
            request.proofOptions
                ?: return VerifiablePresentation(
                    context = listOf(baseContext),
                    type = listOf(CredentialType.Custom("VerifiablePresentation")),
                    holder = holder,
                    verifiableCredential = credentials,
                    proof = null,
                )

        // When proofOptions is supplied, callers explicitly requested a presentation proof
        // (e.g., challenge/domain binding). Never silently return proof = null: require a
        // verificationMethod and a configured signer/KMS to produce a real LinkedDataProof.
        val verificationMethodIdString =
            proofOptions.verificationMethod?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException(
                    "proofOptions.verificationMethod is required to sign a VC-LD presentation; " +
                        "omit proofOptions to create an unsigned presentation.",
                )

        val keyId =
            (proofOptions.additionalOptions[KMS_KEY_ID_OPTION] as? String)
                ?.takeIf { it.isNotBlank() }
                ?: ProofEngineUtils.extractKeyId(verificationMethodIdString)
                ?: throw IllegalArgumentException(
                    "Could not extract keyId from proofOptions.verificationMethod: '$verificationMethodIdString'",
                )

        val verificationMethod =
            if (verificationMethodIdString.contains("#") && verificationMethodIdString.startsWith("did:")) {
                verificationMethodIdString
            } else {
                vmResolver.buildVerificationMethodId(holder.value, verificationMethodIdString)
            }

        val explicitSuite =
            proofOptions.additionalOptions["proofType"]
                ?.toString()
                ?.removeSurrounding("\"")
                ?.takeIf { it.isNotBlank() }
        val requestedSuite =
            explicitSuite
                ?: if (isVc2Presentation) {
                    DATA_INTEGRITY_PROOF
                } else {
                    CredentialConstants.ProofTypes.ED25519_SIGNATURE_2020
                }
        val cryptosuite =
            resolveCryptosuiteIfDataIntegrity(
                requestedSuite = requestedSuite,
                additionalOptions = proofOptions.additionalOptions,
            )
        val proofSuiteContext = resolveProofSuiteContext(requestedSuite, isPureVc2 = isVc2Presentation)

        val contexts =
            buildList {
                add(baseContext)
                val extraContexts =
                    (proofOptions.additionalOptions[JsonLdDocumentBuilder.CONTEXTS_OPTION] as? Collection<*>)
                        ?.mapNotNull { it?.toString()?.takeIf(String::isNotBlank) }
                        .orEmpty()
                extraContexts.forEach { if (it !in this) add(it) }
                if (proofSuiteContext != null && proofSuiteContext !in this) add(proofSuiteContext)
            }

        // Presentations authenticate the holder; default ProofOptions.purpose (AssertionMethod)
        // maps to authentication for presentation proofs unless another purpose was explicitly chosen.
        val proofPurpose =
            if (proofOptions.purpose == ProofPurpose.AssertionMethod) {
                CredentialConstants.ProofPurposes.AUTHENTICATION
            } else {
                proofOptions.purpose.standardValue
            }

        val challenge =
            proofOptions.challenge
                ?: proofOptions.additionalOptions["challenge"]?.toString()?.removeSurrounding("\"")
        val domain =
            proofOptions.domain
                ?: proofOptions.additionalOptions["domain"]?.toString()?.removeSurrounding("\"")

        val additionalProperties =
            buildMap<String, JsonElement> {
                cryptosuite?.let { put("cryptosuite", JsonPrimitive(it)) }
                challenge?.let { put("challenge", JsonPrimitive(it)) }
                domain?.let { put("domain", JsonPrimitive(it)) }
            }

        // Per W3C VP Data Integrity spec, challenge and domain live inside proof options
        // (not as undefined top-level VP fields) so the JSON-LD document canonicalizes cleanly
        // and the signature binds challenge/domain.
        val unsignedPresentation =
            VerifiablePresentation(
                context = contexts,
                type = listOf(CredentialType.Custom("VerifiablePresentation")),
                holder = holder,
                verifiableCredential = credentials,
                proof = null,
            )

        val vpDocument = W3cJsonCodec.toW3cJson(unsignedPresentation, includeProof = false)

        val canonicalVp = withContext(Dispatchers.IO) { canonicalizationPort.canonicalize(vpDocument) }
        val proofCreated = Clock.System.now()
        val proofOptionsDocument =
            ProofEngineUtils.buildProofOptionsDocument(
                context = contexts,
                proofType = requestedSuite,
                created = proofCreated.toString(),
                verificationMethod = verificationMethod,
                proofPurpose = proofPurpose,
                additionalProperties = additionalProperties,
            )
        val canonicalProofOptions = withContext(Dispatchers.IO) { canonicalizationPort.canonicalize(proofOptionsDocument) }
        val signingPayload = ProofEngineUtils.composeDataIntegrityPayload(canonicalProofOptions, canonicalVp)

        val finalSignature =
            if (requestedSuite == CredentialConstants.ProofTypes.JSON_WEB_SIGNATURE_2020) {
                signPayloadAsJws(
                    signingPayload,
                    keyId,
                    proofOptions.additionalOptions["jwsAlgorithm"]
                        ?.toString()
                        ?.removeSurrounding("\"") ?: "EdDSA",
                )
            } else {
                signPayload(signingPayload, keyId)
            }

        val isJws2020 = requestedSuite == CredentialConstants.ProofTypes.JSON_WEB_SIGNATURE_2020
        val proofAdditionalProperties =
            if (isJws2020) {
                additionalProperties + ("jws" to JsonPrimitive(finalSignature))
            } else {
                additionalProperties
            }
        val linkedDataProof =
            CredentialProof.LinkedDataProof(
                type = requestedSuite,
                created = proofCreated,
                verificationMethod = verificationMethod,
                proofPurpose = proofPurpose,
                proofValue = if (isJws2020) "" else finalSignature,
                additionalProperties = proofAdditionalProperties,
            )

        return unsignedPresentation.copy(proof = linkedDataProof)
    }

    override suspend fun initialize(config: ProofEngineConfig) {
        // Initialize JSON-LD processor, signature suites, etc.
    }

    override suspend fun close() {
        // Cleanup resources
    }

    override fun isReady(): Boolean = true

    private suspend fun signPayload(
        payload: ByteArray,
        keyId: String,
    ): String {
        logger.debug("Signing payload: keyId={}, payloadLength={}", keyId, payload.size)
        // Get signer function if available (preferred), otherwise get KMS and create signer
        val signer =
            getSignerFunction() ?: run {
                val kms =
                    getKms() ?: throw IllegalStateException(
                        "KMS not configured. Provide KMS via ProofEngineConfig.properties[\"kms\"] or signer via properties[\"signer\"]",
                    )
                createKmsSigner(kms)
            }

        // Sign the composed Data Integrity payload
        val signatureBytes = signer(payload, keyId)
        logger.debug("Signed payload: keyId={}, signatureLength={}", keyId, signatureBytes.size)

        // Ed25519Signature2020 REQUIRES proofValue to be multibase base58-btc ('z' prefix).
        // Earlier versions emitted raw base64url, which external conformant verifiers
        // reject; verification still accepts that legacy form (decodeEd25519ProofValue).
        return ProofEngineUtils.encodeEd25519ProofValue(signatureBytes)
    }

    /**
     * Verify Linked Data Proof signature via [SignatureVerificationPort].
     *
     * @param payload The composed Data Integrity payload
     *   (`SHA-256(canonical proof options) || SHA-256(canonical document)`)
     * @param proofValue The encoded signature (multibase `z`/`u`, or legacy raw base64url)
     * @param verificationMethod The verification method from DID document
     * @param proofType The proof type (e.g., "Ed25519Signature2020")
     * @return True if signature is valid, false otherwise
     */
    private fun verifySignature(
        payload: ByteArray,
        proofValue: String,
        verificationMethod: VerificationMethod,
        proofType: String,
    ): Boolean {
        logger.debug("Verifying signature: proofType={}, proofValueLength={}", proofType, proofValue.length)
        if (proofValue.isBlank()) {
            logger.warn("Proof value is blank")
            return false
        }

        // JsonWebSignature2020: proofValue is a detached JWS (header..signature, no payload in middle)
        if (proofType == CredentialConstants.ProofTypes.JSON_WEB_SIGNATURE_2020) {
            logger.debug("Verifying JsonWebSignature2020 detached JWS")
            return jwsVerificationAdapter.verifyDetachedJws(proofValue, payload, verificationMethod)
        }

        if (proofType != CredentialConstants.ProofTypes.ED25519_SIGNATURE_2020 &&
            proofType != DATA_INTEGRITY_PROOF
        ) {
            logger.warn("Unsupported VC-LD proof type: {}", proofType)
            return false
        }

        // Ed25519Signature2020 / DataIntegrityProof (eddsa-rdfc-2022) proofValue is multibase
        // base58-btc ('z' prefix) per the suite specification; 'u' (base64url multibase) and
        // legacy raw base64url (issued by earlier TrustWeave versions) are also accepted.
        val signatureBytes = ProofEngineUtils.decodeEd25519ProofValue(proofValue)
        if (signatureBytes == null) {
            logger.error("Failed to decode proofValue (not multibase base58-btc/base64url, nor raw base64url)")
            return false
        }

        logger.debug("Verifying signature: signatureLength={}, payloadLength={}", signatureBytes.size, payload.size)
        return signatureVerificationPort.verify(payload, signatureBytes, verificationMethod, proofType)
    }

    private fun resolveProofSuiteContext(
        requestedSuite: String,
        isPureVc2: Boolean,
    ): String? =
        when (requestedSuite) {
            CredentialConstants.ProofTypes.ED25519_SIGNATURE_2020 ->
                CredentialConstants.SecuritySuites.ED25519_2020_V1
            CredentialConstants.ProofTypes.JSON_WEB_SIGNATURE_2020 ->
                CredentialConstants.SecuritySuites.JSON_WEB_SIGNATURE_2020_V1
            DATA_INTEGRITY_PROOF ->
                // W3C VC 2.0 base context natively defines DataIntegrityProof; appending
                // data-integrity-v2 alongside credentials/v2 triggers JSON-LD 1.1 protected-term
                // redefinition. VC 1.1 credentials require data-integrity-v2 explicitly.
                if (isPureVc2) null else CredentialConstants.SecuritySuites.DATA_INTEGRITY_V2
            else ->
                throw IllegalArgumentException(
                    "Unsupported VC-LD proofType '$requestedSuite'; supported proofTypes are " +
                        "'${CredentialConstants.ProofTypes.ED25519_SIGNATURE_2020}', " +
                        "'${CredentialConstants.ProofTypes.JSON_WEB_SIGNATURE_2020}', and '$DATA_INTEGRITY_PROOF'",
                )
        }

    private fun resolveCryptosuiteIfDataIntegrity(
        requestedSuite: String,
        additionalOptions: Map<String, Any?>,
    ): String? {
        if (requestedSuite != DATA_INTEGRITY_PROOF) return null
        val requested =
            additionalOptions["cryptosuite"]
                ?.toString()
                ?.removeSurrounding("\"")
                ?.takeIf { it.isNotBlank() }
                ?: CRYPTOSUITE_EDDSA_RDFC_2022
        if (requested != CRYPTOSUITE_EDDSA_RDFC_2022) {
            throw IllegalArgumentException(
                "Unsupported DataIntegrityProof cryptosuite '$requested'; supported cryptosuite is '$CRYPTOSUITE_EDDSA_RDFC_2022'",
            )
        }
        return requested
    }

    private fun validateSupportedProofSuite(proof: CredentialProof.LinkedDataProof): String? =
        when (proof.type) {
            CredentialConstants.ProofTypes.ED25519_SIGNATURE_2020,
            CredentialConstants.ProofTypes.JSON_WEB_SIGNATURE_2020,
            -> null
            DATA_INTEGRITY_PROOF -> {
                val suite =
                    (proof.additionalProperties["cryptosuite"] as? JsonPrimitive)
                        ?.takeIf { it.isString }
                        ?.content
                if (suite == CRYPTOSUITE_EDDSA_RDFC_2022) {
                    null
                } else {
                    "Unsupported or missing DataIntegrityProof cryptosuite '${suite ?: "<absent>"}'; " +
                        "supported cryptosuite is '$CRYPTOSUITE_EDDSA_RDFC_2022'"
                }
            }
            else ->
                "Unsupported Linked Data Proof type '${proof.type}'; supported types are " +
                    "'${CredentialConstants.ProofTypes.ED25519_SIGNATURE_2020}', " +
                    "'${CredentialConstants.ProofTypes.JSON_WEB_SIGNATURE_2020}', and '$DATA_INTEGRITY_PROOF'"
        }

    companion object {
        internal const val DATA_INTEGRITY_PROOF = CredentialConstants.ProofTypes.BBS_2023
        internal const val CRYPTOSUITE_EDDSA_RDFC_2022 = "eddsa-rdfc-2022"
    }

    /**
     * Sign using detached JWS (JsonWebSignature2020 proof type).
     * Returns the compact JWS with empty second segment: `<header>..<signature>`.
     */
    private suspend fun signPayloadAsJws(
        payload: ByteArray,
        keyId: String,
        algorithm: String,
    ): String {
        val kms = getKms() ?: throw IllegalStateException("KMS required for JsonWebSignature2020 signing")
        val jwsAlgorithm =
            when (algorithm.uppercase()) {
                "EDDSA", "ED25519" -> JWSAlgorithm.EdDSA
                "ES256" -> JWSAlgorithm.ES256
                "ES256K", "SECP256K1" -> JWSAlgorithm.ES256K
                "ES384" -> JWSAlgorithm.ES384
                "ES512" -> JWSAlgorithm.ES512
                else -> throw IllegalArgumentException("Unsupported JsonWebSignature2020 algorithm: '$algorithm'")
            }
        // RFC 7797 / W3C JsonWebSignature2020: detached unencoded payload requires b64=false & crit=["b64"].
        val header =
            JWSHeader
                .Builder(jwsAlgorithm)
                .base64URLEncodePayload(false)
                .criticalParams(setOf("b64"))
                .build()
        val signingInput = "${header.toBase64URL()}.".toByteArray(Charsets.US_ASCII) + payload
        val signResult = kms.sign(KeyId(keyId), signingInput)
        val sigBytes =
            when (signResult) {
                is SignResult.Success -> signResult.signature
                is SignResult.Failure.KeyNotFound -> throw IllegalStateException("Key not found: ${signResult.keyId.value}")
                is SignResult.Failure.UnsupportedAlgorithm -> throw IllegalStateException("Unsupported algorithm")
                is SignResult.Failure.Error -> throw IllegalStateException("Sign error: ${signResult.reason}")
            }
        // RFC 7518 §3.4: the JWS signature segment of an ECDSA algorithm MUST be the raw
        // IEEE P1363 r||s form. The KMS contract is P1363 for EC keys, but providers built
        // before that contract (and many backends) emit ASN.1 DER — embedding DER raw would
        // produce a JWS that can never verify. Transcode DER input; P1363 passes through.
        // Ed25519 signatures are already the raw 64-byte RFC 8032 form and are not touched.
        val jwsSignatureBytes =
            if (ProofEngineUtils.isEcdsaJwsAlgorithm(jwsAlgorithm)) {
                ProofEngineUtils.ensureP1363EcdsaJwsSignature(sigBytes, jwsAlgorithm)
            } else {
                sigBytes
            }
        // Detached JWS: header..signature (empty payload segment)
        return "${header.toBase64URL()}..${Base64URL.encode(jwsSignatureBytes)}"
    }

    private fun getKms(): KeyManagementService? = config.properties["kms"] as? KeyManagementService

    @Suppress("UNCHECKED_CAST")
    private fun getSignerFunction(): (
        suspend (
            ByteArray,
            String,
        ) -> ByteArray
    )? =
        config.properties["signer"] as? (suspend (ByteArray, String) -> ByteArray)

    private fun createKmsSigner(kms: KeyManagementService): suspend (ByteArray, String) -> ByteArray =
        { data: ByteArray, kid: String ->
            val signResult = kms.sign(KeyId(kid), data)
            when (signResult) {
                is SignResult.Success -> signResult.signature
                is SignResult.Failure.KeyNotFound -> throw IllegalStateException(
                    "Failed to sign VC-LD document: Key not found: ${signResult.keyId.value}",
                )
                is SignResult.Failure.UnsupportedAlgorithm -> throw IllegalStateException(
                    "Failed to sign VC-LD document: Unsupported algorithm: ${signResult.reason ?: "Algorithm ${signResult.requestedAlgorithm?.name} is not compatible with key algorithm ${signResult.keyAlgorithm.name}"}",
                )
                is SignResult.Failure.Error -> throw IllegalStateException(
                    "Failed to sign VC-LD document: ${signResult.reason}",
                    signResult.cause,
                )
            }
        }
}
