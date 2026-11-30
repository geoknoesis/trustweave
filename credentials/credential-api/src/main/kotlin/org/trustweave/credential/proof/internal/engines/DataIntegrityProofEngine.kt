package org.trustweave.credential.proof.internal.engines

import com.upokecenter.cbor.CBORObject
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.bouncycastle.jce.ECNamedCurveTable
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.slf4j.LoggerFactory
import org.trustweave.core.identifiers.Iri
import org.trustweave.core.identifiers.KeyId
import org.trustweave.core.util.JsonCanonicalization
import org.trustweave.core.util.MultikeyCodec
import org.trustweave.credential.format.ProofSuiteId
import org.trustweave.credential.identifiers.CredentialId
import org.trustweave.credential.internal.CredentialConstants
import org.trustweave.credential.internal.RevocationChecker
import org.trustweave.credential.internal.infrastructure.DefaultJsonLdCanonicalizationAdapter
import org.trustweave.credential.model.CredentialType
import org.trustweave.credential.model.vc.CredentialProof
import org.trustweave.credential.model.vc.VerifiableCredential
import org.trustweave.credential.model.vc.VerifiablePresentation
import org.trustweave.credential.model.vc.W3cJsonCodec
import org.trustweave.credential.proof.ProofPurpose
import org.trustweave.credential.requests.IssuanceRequest
import org.trustweave.credential.requests.PresentationRequest
import org.trustweave.credential.requests.VerificationOptions
import org.trustweave.credential.results.VerificationResult
import org.trustweave.credential.spi.proof.JsonLdCanonicalizationPort
import org.trustweave.credential.spi.proof.ProofEngine
import org.trustweave.credential.spi.proof.ProofEngineCapabilities
import org.trustweave.credential.spi.proof.ProofEngineConfig
import org.trustweave.credential.spi.status.CredentialStatusCheckResult
import org.trustweave.credential.spi.status.CredentialStatusChecker
import org.trustweave.did.model.VerificationMethod
import org.trustweave.kms.KeyManagementService
import org.trustweave.kms.results.SignResult
import org.trustweave.kms.util.EcdsaSignatureCodec
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * W3C Verifiable Credential Data Integrity v1.0 / v1.1 proof engine.
 *
 * Implements standardized W3C Data Integrity Recommendations and 2026 Working Drafts:
 * - **EdDSA Cryptosuites v1.0 / v1.1:** `eddsa-rdfc-2022`, `eddsa-jcs-2022`
 * - **ECDSA Cryptosuites v1.0 / v1.1:** `ecdsa-rdfc-2019` (P-256 / P-384), `ecdsa-jcs-2019`
 *   (P-256 / P-384), `ecdsa-sd-2023` (selective disclosure base + derived proofs)
 * - **Quantum-Resistant Cryptosuites v1.0 (FPWD 2026):** `mldsa44-rdfc-2024`, `mldsa44-jcs-2024`,
 *   `mldsa65-rdfc-2024`, `mldsa65-jcs-2024`, `mldsa87-rdfc-2024`, `mldsa87-jcs-2024`
 * - **Proof Sets & Proof Chains:** verifies every proof in `credential.allProofs`, enforces
 *   `previousProof` dependency resolution, and rejects expired proofs (`proof.expires`).
 */
internal class DataIntegrityProofEngine(
    private val config: ProofEngineConfig = ProofEngineConfig(),
    private val canonicalizationPort: JsonLdCanonicalizationPort = DefaultJsonLdCanonicalizationAdapter(),
    private val statusChecker: CredentialStatusChecker? = null,
) : ProofEngine {
    private val logger = LoggerFactory.getLogger(DataIntegrityProofEngine::class.java)
    private val vmResolver: DidVerificationMethodResolver by lazy {
        DidVerificationMethodResolver(config.getDidResolver())
    }
    private val secureRandom = SecureRandom()

    override val format: ProofSuiteId = ProofSuiteId.DATA_INTEGRITY
    override val formatName: String = "W3C Verifiable Credential Data Integrity"
    override val formatVersion: String = "1.0, 1.1"

    override val capabilities: ProofEngineCapabilities =
        ProofEngineCapabilities(
            selectiveDisclosure = true,
            zeroKnowledge = false,
            revocation = true,
            presentation = true,
            predicates = false,
        )

    companion object {
        const val CRYPTOSUITE_OPTION = "cryptosuite"
        const val MANDATORY_POINTERS_OPTION = "mandatoryPointers"
        const val SELECTIVE_POINTERS_OPTION = "selectivePointers"
        const val PREVIOUS_PROOF_OPTION = "previousProof"
        const val PROOF_ID_OPTION = "proofId"
        const val PROOF_EXPIRES_OPTION = "expires"
        const val NONCE_OPTION = "nonce"

        /** W3C ecdsa-sd-2023 CBOR proof headers per vc-di-ecdsa §3.3. */
        private val ECDSA_SD_BASE_HEADER = byteArrayOf(0xD9.toByte(), 0x5D, 0x00)
        private val ECDSA_SD_DERIVED_HEADER = byteArrayOf(0xD9.toByte(), 0x5D, 0x01)

        val SUPPORTED_CRYPTOSUITES: Set<String> =
            setOf(
                CredentialConstants.Cryptosuites.EDDSA_RDFC_2022,
                CredentialConstants.Cryptosuites.EDDSA_JCS_2022,
                CredentialConstants.Cryptosuites.ECDSA_RDFC_2019,
                CredentialConstants.Cryptosuites.ECDSA_JCS_2019,
                CredentialConstants.Cryptosuites.ECDSA_SD_2023,
                CredentialConstants.Cryptosuites.MLDSA_44_RDFC_2024,
                CredentialConstants.Cryptosuites.MLDSA_44_JCS_2024,
                CredentialConstants.Cryptosuites.MLDSA_65_RDFC_2024,
                CredentialConstants.Cryptosuites.MLDSA_65_JCS_2024,
                CredentialConstants.Cryptosuites.MLDSA_87_RDFC_2024,
                CredentialConstants.Cryptosuites.MLDSA_87_JCS_2024,
            )

        fun isJcsSuite(cryptosuite: String): Boolean =
            cryptosuite in
                setOf(
                    CredentialConstants.Cryptosuites.EDDSA_JCS_2022,
                    CredentialConstants.Cryptosuites.ECDSA_JCS_2019,
                    CredentialConstants.Cryptosuites.MLDSA_44_JCS_2024,
                    CredentialConstants.Cryptosuites.MLDSA_65_JCS_2024,
                    CredentialConstants.Cryptosuites.MLDSA_87_JCS_2024,
                )

        fun isEcdsaSuite(cryptosuite: String): Boolean =
            cryptosuite in
                setOf(
                    CredentialConstants.Cryptosuites.ECDSA_RDFC_2019,
                    CredentialConstants.Cryptosuites.ECDSA_JCS_2019,
                    CredentialConstants.Cryptosuites.ECDSA_SD_2023,
                )

        fun isPqSuite(cryptosuite: String): Boolean = cryptosuite.startsWith("mldsa")
    }

    // -------------------------------------------------------------------------
    // Issue
    // -------------------------------------------------------------------------

    override suspend fun issue(request: IssuanceRequest): VerifiableCredential {
        require(request.format == format) {
            "Request format ${request.format.value} does not match engine format ${format.value}"
        }

        val cryptosuite =
            request.proofOptions
                ?.additionalOptions
                ?.get(CRYPTOSUITE_OPTION)
                ?.toString()
                ?.removeSurrounding("\"")
                ?: CredentialConstants.Cryptosuites.EDDSA_RDFC_2022

        require(cryptosuite in SUPPORTED_CRYPTOSUITES) {
            "Unsupported W3C Data Integrity cryptosuite '$cryptosuite'. Supported: $SUPPORTED_CRYPTOSUITES"
        }

        val issuerIri = request.issuer.id
        val verificationMethodIdString =
            request.issuerKeyId?.value
                ?: throw IllegalArgumentException("issuerKeyId is required for DataIntegrityProof signing")
        val keyId =
            ProofEngineUtils.extractKeyId(verificationMethodIdString)
                ?: throw IllegalArgumentException("Could not extract keyId from '$verificationMethodIdString'")
        val verificationMethod =
            if (verificationMethodIdString.contains("#") && verificationMethodIdString.startsWith("did:")) {
                verificationMethodIdString
            } else {
                vmResolver.buildVerificationMethodId(issuerIri.value, verificationMethodIdString)
            }

        val credentialId = request.id ?: CredentialId("urn:uuid:${UUID.randomUUID()}")
        val contexts =
            JsonLdDocumentBuilder.resolveContexts(
                request = request,
                proofSuiteContext = CredentialConstants.SecuritySuites.DATA_INTEGRITY_V2,
                defaultToVc2 = true,
            )
        val unsecuredDoc = JsonLdDocumentBuilder.build(request, credentialId.value, contexts)

        val proofPurpose =
            request.proofOptions?.purpose?.standardValue ?: CredentialConstants.ProofPurposes.ASSERTION_METHOD
        val created = Clock.System.now()
        val domain = request.proofOptions?.domain
        val challenge = request.proofOptions?.challenge
        val nonce =
            request.proofOptions
                ?.additionalOptions
                ?.get(NONCE_OPTION)
                ?.toString()
                ?.removeSurrounding("\"")
        val proofId =
            request.proofOptions
                ?.additionalOptions
                ?.get(PROOF_ID_OPTION)
                ?.toString()
                ?.removeSurrounding("\"")
        val expires =
            (request.proofOptions?.additionalOptions?.get(PROOF_EXPIRES_OPTION) as? Instant)
                ?: request.proofOptions?.additionalOptions?.get(PROOF_EXPIRES_OPTION)?.toString()?.let {
                    runCatching { Instant.parse(it) }.getOrNull()
                }
        val previousProof =
            when (val p = request.proofOptions?.additionalOptions?.get(PREVIOUS_PROOF_OPTION)) {
                is String -> listOf(p)
                is Collection<*> -> p.mapNotNull { it?.toString() }
                else -> null
            }

        val proofConfig =
            buildProofConfigJson(
                contexts = contexts,
                cryptosuite = cryptosuite,
                created = created.toString(),
                verificationMethod = verificationMethod,
                proofPurpose = proofPurpose,
                id = proofId,
                expires = expires?.toString(),
                domain = domain,
                challenge = challenge,
                nonce = nonce,
                previousProof = previousProof,
                includeContext = !isJcsSuite(cryptosuite),
            )

        val proofValue =
            if (cryptosuite == CredentialConstants.Cryptosuites.ECDSA_SD_2023) {
                @Suppress("UNCHECKED_CAST")
                val mandatoryPointers =
                    (request.proofOptions?.additionalOptions?.get(MANDATORY_POINTERS_OPTION) as? List<*>)
                        ?.filterIsInstance<String>()
                        ?: defaultMandatoryPointers()
                createEcdsaSdBaseProofValue(
                    unsecuredDoc = unsecuredDoc,
                    proofConfig = proofConfig,
                    mandatoryPointers = mandatoryPointers,
                    keyId = keyId,
                )
            } else {
                val hashAlg = resolveHashAlgorithm(cryptosuite, keyId)
                val toSign = computeDataIntegrityHash(unsecuredDoc, proofConfig, cryptosuite, hashAlg)
                val rawSig = signBytes(toSign, keyId, cryptosuite, hashAlg)
                val prefix = if (isPqSuite(cryptosuite)) 'u' else 'z'
                MultikeyCodec.encodeMultibase(rawSig, prefix)
            }

        val diProof =
            CredentialProof.DataIntegrityProof(
                type = CredentialConstants.ProofTypes.DATA_INTEGRITY_PROOF,
                cryptosuite = cryptosuite,
                created = created,
                verificationMethod = verificationMethod,
                proofPurpose = proofPurpose,
                proofValue = proofValue,
                id = proofId,
                expires = expires,
                domain = domain,
                challenge = challenge,
                nonce = nonce,
                previousProof = previousProof,
            )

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
            proof = diProof,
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

    // -------------------------------------------------------------------------
    // Verify (supports single proof, Proof Sets, and Proof Chains)
    // -------------------------------------------------------------------------

    override suspend fun verify(
        credential: VerifiableCredential,
        options: VerificationOptions,
    ): VerificationResult {
        val proofs = credential.allProofs.filterIsInstance<CredentialProof.DataIntegrityProof>()
        if (proofs.isEmpty() || proofs.size != credential.allProofs.size) {
            return VerificationResult.Invalid.InvalidProof(
                credential = credential,
                reason = "DataIntegrityProofEngine requires DataIntegrityProof(s)",
                errors = listOf("Expected DataIntegrityProof"),
            )
        }

        return try {
            val issuerIri = credential.issuer.id
            val now = Clock.System.now()
            val skew = options.clockSkewTolerance

            // Verify Proof Chain references (W3C Data Integrity v1.0 §2.3)
            val proofIds = proofs.mapNotNull { it.id }.toSet()
            for (proof in proofs) {
                proof.previousProof?.forEach { prevId ->
                    if (prevId !in proofIds) {
                        return VerificationResult.Invalid.InvalidProof(
                            credential = credential,
                            reason = "Proof chain references unknown previousProof '$prevId'",
                            errors = listOf("Missing previousProof '$prevId' in credential proof chain"),
                        )
                    }
                }
            }

            // Verify every proof in the Proof Set / Proof Chain
            val unsecuredDoc = JsonLdDocumentBuilder.buildWithoutProof(credential)
            val verifiedById = mutableMapOf<String, CredentialProof.DataIntegrityProof>()

            // Order proofs so chained proofs are verified after their previousProof dependencies
            val orderedProofs =
                topologicalOrderProofs(proofs)
                    ?: return VerificationResult.Invalid.InvalidProof(
                        credential = credential,
                        reason = "Cyclic previousProof reference in DataIntegrityProof chain",
                        errors = listOf("Proof chain contains a cycle"),
                    )

            for (proof in orderedProofs) {
                val failure = verifySingleProof(credential, unsecuredDoc, proof, issuerIri, verifiedById, options, now, skew)
                if (failure != null) return failure
                proof.id?.let { verifiedById[it] = proof }
            }

            // Temporal validity checks
            if (options.checkNotBefore) {
                val notBefore = credential.validFrom ?: if (!credential.isVc2) credential.issuanceDate else null
                if (notBefore != null && now + skew < notBefore) {
                    return VerificationResult.Invalid.NotYetValid(credential = credential, validFrom = notBefore)
                }
            }
            if (options.checkExpiration) {
                val expiresAt = credential.validUntil ?: credential.expirationDate
                if (expiresAt != null && now - skew > expiresAt) {
                    return VerificationResult.Invalid.Expired(credential = credential, expiredAt = expiresAt)
                }
            }

            // Revocation check
            val effectiveChecker =
                statusChecker ?: (config.properties["statusChecker"] as? CredentialStatusChecker)
            val statusWarnings = mutableListOf<String>()
            if (options.checkRevocation && effectiveChecker != null && credential.credentialStatus != null) {
                val outcome =
                    RevocationChecker.checkWithStatusChecker(
                        credential,
                        effectiveChecker,
                        options.revocationFailurePolicy,
                    )
                outcome.failure?.let { return it }
                statusWarnings += outcome.warnings
                when (val status = outcome.status) {
                    is CredentialStatusCheckResult.Revoked ->
                        return VerificationResult.Invalid.Revoked(
                            credential = credential,
                            revokedAt = null,
                            errors = listOf("Credential has been revoked: ${status.reason ?: "no reason provided"}"),
                        )
                    is CredentialStatusCheckResult.Suspended ->
                        return VerificationResult.Invalid.InvalidProof(
                            credential = credential,
                            reason = "Credential is suspended: ${status.reason ?: "no reason provided"}",
                            errors = listOf("Credential suspended"),
                        )
                    else -> Unit
                }
            }

            val primaryProof = orderedProofs.first()
            VerificationResult.Valid(
                credential = credential,
                issuerIri = issuerIri,
                subjectIri = credential.credentialSubject.id,
                issuedAt = credential.validFrom ?: credential.issuanceDate ?: now,
                expiresAt = credential.validUntil ?: credential.expirationDate,
                warnings = statusWarnings,
                formatMetadata =
                    buildJsonObject {
                        put("proofType", primaryProof.type)
                        put("cryptosuite", primaryProof.cryptosuite)
                        put("verificationMethod", primaryProof.verificationMethod)
                        put("proofPurpose", primaryProof.proofPurpose)
                        put("proofCount", orderedProofs.size)
                    },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            logger.error("Failed to verify DataIntegrityProof: {}", e.message, e)
            VerificationResult.Invalid.InvalidProof(
                credential = credential,
                reason = "Failed to verify DataIntegrityProof: ${e.message}",
                errors = listOf("Verification error: ${e.message}"),
            )
        }
    }

    private suspend fun verifySingleProof(
        credential: VerifiableCredential,
        unsecuredDoc: JsonObject,
        proof: CredentialProof.DataIntegrityProof,
        issuerIri: Iri,
        verifiedById: Map<String, CredentialProof.DataIntegrityProof>,
        options: VerificationOptions,
        now: Instant,
        skew: kotlin.time.Duration,
    ): VerificationResult.Invalid? {
        if (proof.cryptosuite !in SUPPORTED_CRYPTOSUITES) {
            return VerificationResult.Invalid.InvalidProof(
                credential = credential,
                reason = "Unsupported DataIntegrityProof cryptosuite '${proof.cryptosuite}'",
                errors = listOf("Unsupported cryptosuite: ${proof.cryptosuite}"),
            )
        }
        val expectedPurpose = CredentialConstants.ProofPurposes.ASSERTION_METHOD
        if (proof.proofPurpose != expectedPurpose) {
            return VerificationResult.Invalid.InvalidProof(
                credential = credential,
                reason = "Proof purpose '${proof.proofPurpose}' rejected; expected '$expectedPurpose'",
                errors = listOf("proofPurpose must be '$expectedPurpose'"),
            )
        }
        proof.expires?.let { exp ->
            if (now - skew > exp) {
                return VerificationResult.Invalid.InvalidProof(
                    credential = credential,
                    reason = "DataIntegrityProof has expired at $exp",
                    errors = listOf("Proof expired at $exp"),
                )
            }
        }
        if (options.verifyChallenge && options.expectedChallenge != null && proof.challenge != options.expectedChallenge) {
            return VerificationResult.Invalid.InvalidProof(
                credential = credential,
                reason = "Challenge mismatch: expected '${options.expectedChallenge}', got '${proof.challenge}'",
                errors = listOf("Challenge mismatch"),
            )
        }
        if (options.verifyDomain && options.expectedDomain != null && proof.domain != options.expectedDomain) {
            return VerificationResult.Invalid.InvalidProof(
                credential = credential,
                reason = "Domain mismatch: expected '${options.expectedDomain}', got '${proof.domain}'",
                errors = listOf("Domain mismatch"),
            )
        }

        val vm =
            vmResolver.resolve(issuerIri, proof.verificationMethod, expectedPurpose)
                ?: return VerificationResult.Invalid.InvalidIssuer(
                    credential = credential,
                    issuerIri = issuerIri,
                    reason = "Could not resolve verification method '${proof.verificationMethod}' for '$expectedPurpose'",
                    errors = listOf("Failed to resolve issuer '${issuerIri.value}' verification method"),
                )

        // Enforce CID 1.0 verification method lifecycle (if expires/revoked are populated)
        val proofTime = proof.created ?: now
        if (!isVerificationMethodActive(vm, proofTime, now, skew)) {
            return VerificationResult.Invalid.InvalidProof(
                credential = credential,
                reason = "Verification method '${vm.id.value}' is expired or revoked",
                errors = listOf("Verification method '${vm.id.value}' is not active"),
            )
        }

        // For chained proofs (previousProof present), include referenced prior proofs in the
        // secured document being hashed, per W3C Data Integrity v1.0 §2.3.
        val previousProofIds = proof.previousProof
        val docToVerify =
            if (!previousProofIds.isNullOrEmpty()) {
                val priorProofObjs =
                    previousProofIds.mapNotNull { verifiedById[it] }.map {
                        org.trustweave.credential.model.vc.CredentialProofSerializer
                            .encodeToJsonObject(it)
                    }
                buildJsonObject {
                    unsecuredDoc.forEach { (k, v) -> put(k, v) }
                    if (priorProofObjs.size == 1) {
                        put("proof", priorProofObjs.first())
                    } else if (priorProofObjs.size > 1) {
                        put("proof", JsonArray(priorProofObjs))
                    }
                }
            } else {
                unsecuredDoc
            }

        val proofConfig =
            buildProofConfigJson(
                contexts = credential.context,
                cryptosuite = proof.cryptosuite,
                created = proof.created?.toString(),
                verificationMethod = proof.verificationMethod,
                proofPurpose = proof.proofPurpose,
                id = proof.id,
                expires = proof.expires?.toString(),
                domain = proof.domain,
                challenge = proof.challenge,
                nonce = proof.nonce,
                previousProof = proof.previousProof,
                additionalProperties = proof.additionalProperties,
                includeContext = !isJcsSuite(proof.cryptosuite),
            )

        val valid =
            if (proof.cryptosuite == CredentialConstants.Cryptosuites.ECDSA_SD_2023) {
                verifyEcdsaSdProof(docToVerify, proofConfig, proof.proofValue, vm)
            } else {
                verifyStandardDataIntegrityProof(docToVerify, proofConfig, proof, vm)
            }

        return if (valid) {
            null
        } else {
            VerificationResult.Invalid.InvalidProof(
                credential = credential,
                reason = "DataIntegrityProof (${proof.cryptosuite}) signature verification failed",
                errors = listOf("Invalid signature for cryptosuite '${proof.cryptosuite}'"),
            )
        }
    }

    /**
     * Public-to-module presentation proof verifier invoked by [org.trustweave.credential.internal.DefaultCredentialService].
     */
    internal fun verifyPresentationDataIntegrityProof(
        vpDocument: JsonObject,
        proof: CredentialProof.DataIntegrityProof,
        verificationMethod: VerificationMethod,
    ): Boolean {
        if (proof.cryptosuite !in SUPPORTED_CRYPTOSUITES) return false
        val contexts =
            when (val ctx = vpDocument["@context"]) {
                is JsonArray -> ctx.mapNotNull { (it as? JsonPrimitive)?.content }
                is JsonPrimitive -> listOf(ctx.content)
                else -> listOf(CredentialConstants.VcContexts.VC_2_0)
            }
        val proofConfig =
            buildProofConfigJson(
                contexts = contexts,
                cryptosuite = proof.cryptosuite,
                created = proof.created?.toString(),
                verificationMethod = proof.verificationMethod,
                proofPurpose = proof.proofPurpose,
                id = proof.id,
                expires = proof.expires?.toString(),
                domain = proof.domain,
                challenge = proof.challenge,
                nonce = proof.nonce,
                previousProof = proof.previousProof,
                additionalProperties = proof.additionalProperties,
                includeContext = !isJcsSuite(proof.cryptosuite),
            )
        return verifyStandardDataIntegrityProof(vpDocument, proofConfig, proof, verificationMethod)
    }

    // -------------------------------------------------------------------------
    // Create Presentation (with ecdsa-sd-2023 selective disclosure + VP signing)
    // -------------------------------------------------------------------------

    override suspend fun createPresentation(
        credentials: List<VerifiableCredential>,
        request: PresentationRequest,
    ): VerifiablePresentation {
        require(credentials.isNotEmpty()) { "At least one credential is required for presentation" }

        val disclosedClaims = request.disclosedClaims
        val presentedCredentials =
            credentials.map { cred ->
                val diProof = cred.proof as? CredentialProof.DataIntegrityProof
                if (!disclosedClaims.isNullOrEmpty()) {
                    if (diProof != null && diProof.cryptosuite == CredentialConstants.Cryptosuites.ECDSA_SD_2023) {
                        deriveEcdsaSdCredential(cred, diProof, disclosedClaims)
                    } else {
                        throw UnsupportedOperationException(
                            "Cryptosuite '${diProof?.cryptosuite}' does not support selective disclosure; " +
                                "use 'ecdsa-sd-2023', 'bbs-2023', or SD-JWT.",
                        )
                    }
                } else {
                    cred
                }
            }

        val holder = credentials.first().credentialSubject.id
        val vpContexts =
            buildList {
                add(CredentialConstants.VcContexts.VC_2_0)
                val extra =
                    (request.proofOptions?.additionalOptions?.get(JsonLdDocumentBuilder.CONTEXTS_OPTION) as? Collection<*>)
                        ?.mapNotNull { it?.toString()?.takeIf(String::isNotBlank) }
                        .orEmpty()
                extra.forEach { if (it !in this) add(it) }
            }

        val proofOptions =
            request.proofOptions
                ?: return VerifiablePresentation(
                    context = vpContexts,
                    type = listOf(CredentialType.Custom("VerifiablePresentation")),
                    holder = holder,
                    verifiableCredential = presentedCredentials,
                    proof = null,
                )

        val vmIdStr =
            proofOptions.verificationMethod?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException(
                    "proofOptions.verificationMethod is required to sign a DataIntegrityProof presentation",
                )
        val keyId =
            ProofEngineUtils.extractKeyId(vmIdStr)
                ?: throw IllegalArgumentException("Could not extract keyId from '$vmIdStr'")
        val verificationMethod =
            if (vmIdStr.contains("#") && vmIdStr.startsWith("did:")) {
                vmIdStr
            } else {
                val h = holder ?: throw IllegalArgumentException("Holder IRI required when verificationMethod is relative")
                vmResolver.buildVerificationMethodId(h.value, vmIdStr)
            }

        val cryptosuite =
            proofOptions.additionalOptions[CRYPTOSUITE_OPTION]?.toString()?.removeSurrounding("\"")
                ?: CredentialConstants.Cryptosuites.EDDSA_RDFC_2022
        require(cryptosuite in SUPPORTED_CRYPTOSUITES && cryptosuite != CredentialConstants.Cryptosuites.ECDSA_SD_2023) {
            "Unsupported presentation cryptosuite '$cryptosuite'"
        }

        val proofPurpose =
            if (proofOptions.purpose == ProofPurpose.AssertionMethod) {
                CredentialConstants.ProofPurposes.AUTHENTICATION
            } else {
                proofOptions.purpose.standardValue
            }
        val challenge = proofOptions.challenge ?: proofOptions.additionalOptions["challenge"]?.toString()
        val domain = proofOptions.domain ?: proofOptions.additionalOptions["domain"]?.toString()
        val nonce = proofOptions.additionalOptions[NONCE_OPTION]?.toString()

        val unsignedVp =
            VerifiablePresentation(
                context = vpContexts,
                type = listOf(CredentialType.Custom("VerifiablePresentation")),
                holder = holder,
                verifiableCredential = presentedCredentials,
                proof = null,
            )
        val vpDoc = W3cJsonCodec.toW3cJson(unsignedVp, includeProof = false)
        val created = Clock.System.now()
        val proofConfig =
            buildProofConfigJson(
                contexts = vpContexts,
                cryptosuite = cryptosuite,
                created = created.toString(),
                verificationMethod = verificationMethod,
                proofPurpose = proofPurpose,
                domain = domain,
                challenge = challenge,
                nonce = nonce,
                includeContext = !isJcsSuite(cryptosuite),
            )
        val hashAlg = resolveHashAlgorithm(cryptosuite, keyId)
        val toSign = computeDataIntegrityHash(vpDoc, proofConfig, cryptosuite, hashAlg)
        val rawSig = signBytes(toSign, keyId, cryptosuite, hashAlg)
        val prefix = if (isPqSuite(cryptosuite)) 'u' else 'z'

        val proof =
            CredentialProof.DataIntegrityProof(
                type = CredentialConstants.ProofTypes.DATA_INTEGRITY_PROOF,
                cryptosuite = cryptosuite,
                created = created,
                verificationMethod = verificationMethod,
                proofPurpose = proofPurpose,
                proofValue = MultikeyCodec.encodeMultibase(rawSig, prefix),
                domain = domain,
                challenge = challenge,
                nonce = nonce,
            )
        return unsignedVp.copy(proof = proof, challenge = challenge, domain = domain)
    }

    override suspend fun initialize(config: ProofEngineConfig) {}

    override suspend fun close() {}

    override fun isReady(): Boolean = true

    // -------------------------------------------------------------------------
    // Standard Data Integrity Verification & Hashing
    // -------------------------------------------------------------------------

    private fun verifyStandardDataIntegrityProof(
        docWithoutProof: JsonObject,
        proofConfig: JsonObject,
        proof: CredentialProof.DataIntegrityProof,
        vm: VerificationMethod,
    ): Boolean {
        val extracted = ProofEngineUtils.extractAnyPublicKey(vm) ?: return false
        val expectedAlg = expectedAlgorithmForCryptosuite(proof.cryptosuite, extracted.algorithm) ?: return false
        if (extracted.algorithm != expectedAlg) return false

        val hashAlg = if (extracted.algorithm == "P-384") "SHA-384" else "SHA-256"
        val toVerify = computeDataIntegrityHash(docWithoutProof, proofConfig, proof.cryptosuite, hashAlg)
        val sigBytes =
            try {
                MultikeyCodec.decodeMultibase(proof.proofValue)
            } catch (_: Exception) {
                return false
            }
        return ProofEngineUtils.verifyRawSignatureWithKey(toVerify, sigBytes, extracted)
    }

    private fun expectedAlgorithmForCryptosuite(
        cryptosuite: String,
        keyAlg: String,
    ): String? =
        when (cryptosuite) {
            CredentialConstants.Cryptosuites.EDDSA_RDFC_2022,
            CredentialConstants.Cryptosuites.EDDSA_JCS_2022,
            -> "Ed25519"
            CredentialConstants.Cryptosuites.ECDSA_RDFC_2019,
            CredentialConstants.Cryptosuites.ECDSA_JCS_2019,
            -> if (keyAlg == "P-256" || keyAlg == "P-384") keyAlg else null
            CredentialConstants.Cryptosuites.ECDSA_SD_2023 -> "P-256"
            CredentialConstants.Cryptosuites.MLDSA_44_RDFC_2024,
            CredentialConstants.Cryptosuites.MLDSA_44_JCS_2024,
            -> "ML-DSA-44"
            CredentialConstants.Cryptosuites.MLDSA_65_RDFC_2024,
            CredentialConstants.Cryptosuites.MLDSA_65_JCS_2024,
            -> "ML-DSA-65"
            CredentialConstants.Cryptosuites.MLDSA_87_RDFC_2024,
            CredentialConstants.Cryptosuites.MLDSA_87_JCS_2024,
            -> "ML-DSA-87"
            else -> null
        }

    private fun computeDataIntegrityHash(
        unsecuredDoc: JsonObject,
        proofConfig: JsonObject,
        cryptosuite: String,
        hashAlgorithm: String,
    ): ByteArray {
        val digest = MessageDigest.getInstance(hashAlgorithm)
        return if (isJcsSuite(cryptosuite)) {
            val proofBytes = JsonCanonicalization.canonicalizeBytes(proofConfig)
            val docBytes = JsonCanonicalization.canonicalizeBytes(unsecuredDoc)
            digest.digest(proofBytes) + MessageDigest.getInstance(hashAlgorithm).digest(docBytes)
        } else {
            val canonProof = canonicalizationPort.canonicalize(proofConfig)
            val canonDoc = canonicalizationPort.canonicalize(unsecuredDoc)
            digest.digest(canonProof.toByteArray(Charsets.UTF_8)) +
                MessageDigest.getInstance(hashAlgorithm).digest(canonDoc.toByteArray(Charsets.UTF_8))
        }
    }

    // -------------------------------------------------------------------------
    // W3C ecdsa-sd-2023 (Base Proof, Derived Proof, Verification)
    // -------------------------------------------------------------------------

    private fun defaultMandatoryPointers(): List<String> = listOf("/issuer", "/validFrom", "/validUntil", "/type", "/credentialSubject/id")

    private suspend fun createEcdsaSdBaseProofValue(
        unsecuredDoc: JsonObject,
        proofConfig: JsonObject,
        mandatoryPointers: List<String>,
        keyId: String,
    ): String {
        val hmacKey = ByteArray(32).also { secureRandom.nextBytes(it) }
        val canonicalNQuads = canonicalizeToLines(unsecuredDoc)
        val skolemizedLines = hmacRelabelBlankNodes(canonicalNQuads, hmacKey)

        val mandatoryDoc = selectMandatorySubdocument(unsecuredDoc, mandatoryPointers)
        val mandatoryNQuads =
            if (mandatoryDoc != null) {
                hmacRelabelBlankNodes(canonicalizeToLines(mandatoryDoc), hmacKey).toSet()
            } else {
                emptySet()
            }

        val mandatoryLines = skolemizedLines.filter { it in mandatoryNQuads }
        val nonMandatoryLines = skolemizedLines.filter { it !in mandatoryNQuads }

        // Ephemeral P-256 keypair for signing each non-mandatory N-Quad
        val kpg = KeyPairGenerator.getInstance("EC", bcProvider)
        kpg.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
        val ephemeralPair = kpg.generateKeyPair()
        val ephemeralPubCompressed = compressP256PublicKey(ephemeralPair.public as ECPublicKey)
        val ephemeralPubMulticodec = MultikeyCodec.KeyType.P256.varintPrefix + ephemeralPubCompressed

        val statementSignatures =
            nonMandatoryLines.map { nquad ->
                val sig =
                    Signature.getInstance("SHA256withECDSA", bcProvider).run {
                        initSign(ephemeralPair.private)
                        update(nquad.toByteArray(Charsets.UTF_8))
                        sign()
                    }
                EcdsaSignatureCodec.derToP1363(sig, 32)
            }

        val proofHash = sha256(canonicalizationPort.canonicalize(proofConfig).toByteArray(Charsets.UTF_8))
        val mandatoryHash = sha256(mandatoryLines.joinToString("\n").toByteArray(Charsets.UTF_8))
        val basePayload = proofHash + ephemeralPubMulticodec + mandatoryHash
        val baseSignature = signBytes(basePayload, keyId, CredentialConstants.Cryptosuites.ECDSA_SD_2023, "SHA-256")

        // CBOR array: [baseSignature, ephemeralPubMulticodec, hmacKey, signatures, mandatoryPointers]
        val cbor =
            CBORObject.NewArray().apply {
                Add(baseSignature)
                Add(ephemeralPubMulticodec)
                Add(hmacKey)
                Add(
                    CBORObject.NewArray().apply {
                        statementSignatures.forEach { Add(it) }
                    },
                )
                Add(
                    CBORObject.NewArray().apply {
                        mandatoryPointers.forEach { Add(it) }
                    },
                )
            }
        val bytes = ECDSA_SD_BASE_HEADER + cbor.EncodeToBytes()
        return MultikeyCodec.encodeMultibase(bytes, 'u')
    }

    private fun deriveEcdsaSdCredential(
        credential: VerifiableCredential,
        baseProof: CredentialProof.DataIntegrityProof,
        disclosedClaims: Set<String>,
    ): VerifiableCredential {
        val rawBytes = MultikeyCodec.decodeMultibase(baseProof.proofValue)
        require(
            rawBytes.size > 3 &&
                rawBytes[0] == ECDSA_SD_BASE_HEADER[0] &&
                rawBytes[1] == ECDSA_SD_BASE_HEADER[1] &&
                rawBytes[2] == ECDSA_SD_BASE_HEADER[2],
        ) {
            "Cannot derive proof: credential proofValue is not an ecdsa-sd-2023 base proof"
        }

        val cbor = CBORObject.DecodeFromBytes(rawBytes.copyOfRange(3, rawBytes.size))
        val baseSignature = cbor[0].GetByteString()
        val ephemeralPubMulticodec = cbor[1].GetByteString()
        val hmacKey = cbor[2].GetByteString()
        val allSignatures = (0 until cbor[3].size()).map { cbor[3][it].GetByteString() }
        val mandatoryPointers = (0 until cbor[4].size()).map { cbor[4][it].AsString() }

        val fullDoc = JsonLdDocumentBuilder.buildWithoutProof(credential)
        val fullSkolemized = hmacRelabelBlankNodes(canonicalizeToLines(fullDoc), hmacKey)
        val mandatoryDoc = selectMandatorySubdocument(fullDoc, mandatoryPointers)
        val mandatorySet =
            if (mandatoryDoc != null) {
                hmacRelabelBlankNodes(canonicalizeToLines(mandatoryDoc), hmacKey).toSet()
            } else {
                emptySet()
            }

        val nonMandatoryLines = fullSkolemized.filter { it !in mandatorySet }
        val sigByLine = nonMandatoryLines.zip(allSignatures).toMap()

        // Filter credentialSubject claims to disclosed claims only
        val filteredSubject =
            credential.credentialSubject.copy(
                claims = credential.credentialSubject.claims.filterKeys { it in disclosedClaims },
            )
        val derivedCred = credential.copy(credentialSubject = filteredSubject)
        val derivedDoc = JsonLdDocumentBuilder.buildWithoutProof(derivedCred)
        val derivedCanonicalLines = canonicalizeToLines(derivedDoc)
        val derivedSkolemized = hmacRelabelBlankNodes(derivedCanonicalLines, hmacKey)

        // Build labelMap (canonical blank node id -> HMAC label) and select matching signatures
        val labelMap = CBORObject.NewMap()
        val mandatoryIndexes = mutableListOf<Int>()
        val selectedSignatures = mutableListOf<ByteArray>()
        derivedSkolemized.forEachIndexed { idx, line ->
            if (line in mandatorySet) {
                mandatoryIndexes.add(idx)
            } else {
                val sig =
                    sigByLine[line]
                        ?: throw IllegalStateException(
                            "Disclosed N-Quad statement has no matching base signature: $line",
                        )
                selectedSignatures.add(sig)
            }
        }
        // Record blank-node label map from derived canonical ids to HMAC labels
        val blankNodeRegex = Regex("_:(c14n\\d+)")
        derivedCanonicalLines.zip(derivedSkolemized).forEach { (orig, relabeled) ->
            val origIds = blankNodeRegex.findAll(orig).map { it.groupValues[1] }.toList()
            val newIds = Regex("_:(u[A-Za-z0-9_-]+)").findAll(relabeled).map { it.groupValues[1] }.toList()
            origIds.zip(newIds).forEach { (k, v) -> labelMap[k] = CBORObject.FromObject(v) }
        }

        // CBOR derived proof: [baseSignature, ephemeralPubMulticodec, signatures, labelMap, mandatoryIndexes]
        val derivedCbor =
            CBORObject.NewArray().apply {
                Add(baseSignature)
                Add(ephemeralPubMulticodec)
                Add(
                    CBORObject.NewArray().apply {
                        selectedSignatures.forEach { Add(it) }
                    },
                )
                Add(labelMap)
                Add(
                    CBORObject.NewArray().apply {
                        mandatoryIndexes.forEach { Add(it) }
                    },
                )
            }
        val derivedProofValue = MultikeyCodec.encodeMultibase(ECDSA_SD_DERIVED_HEADER + derivedCbor.EncodeToBytes(), 'u')
        return derivedCred.copy(proof = baseProof.copy(proofValue = derivedProofValue))
    }

    private fun verifyEcdsaSdProof(
        docWithoutProof: JsonObject,
        proofConfig: JsonObject,
        proofValue: String,
        issuerVm: VerificationMethod,
    ): Boolean {
        val raw =
            try {
                MultikeyCodec.decodeMultibase(proofValue)
            } catch (_: Exception) {
                return false
            }
        if (raw.size <= 3) return false
        val isBase =
            raw[0] == ECDSA_SD_BASE_HEADER[0] &&
                raw[1] == ECDSA_SD_BASE_HEADER[1] &&
                raw[2] == ECDSA_SD_BASE_HEADER[2]
        val isDerived =
            raw[0] == ECDSA_SD_DERIVED_HEADER[0] &&
                raw[1] == ECDSA_SD_DERIVED_HEADER[1] &&
                raw[2] == ECDSA_SD_DERIVED_HEADER[2]
        if (!isBase && !isDerived) return false

        val cbor = CBORObject.DecodeFromBytes(raw.copyOfRange(3, raw.size))
        val baseSignature = cbor[0].GetByteString()
        val ephemeralPubMulticodec = cbor[1].GetByteString()
        val ephemeralMultibase = MultikeyCodec.encodeMultibase(ephemeralPubMulticodec, 'z')
        val ephemeralKey = ProofEngineUtils.extractAnyPublicKeyFromMultibase(ephemeralMultibase) ?: return false
        if (ephemeralKey.algorithm != "P-256") return false

        val proofHash = sha256(canonicalizationPort.canonicalize(proofConfig).toByteArray(Charsets.UTF_8))

        val (mandatoryLines, nonMandatoryLines, signatures) =
            if (isBase) {
                val hmacKey = cbor[2].GetByteString()
                val sigs = (0 until cbor[3].size()).map { cbor[3][it].GetByteString() }
                val pointers = (0 until cbor[4].size()).map { cbor[4][it].AsString() }
                val skolemized = hmacRelabelBlankNodes(canonicalizeToLines(docWithoutProof), hmacKey)
                val mandDoc = selectMandatorySubdocument(docWithoutProof, pointers)
                val mandSet =
                    if (mandDoc != null) hmacRelabelBlankNodes(canonicalizeToLines(mandDoc), hmacKey).toSet() else emptySet()
                Triple(skolemized.filter { it in mandSet }, skolemized.filter { it !in mandSet }, sigs)
            } else {
                val sigs = (0 until cbor[2].size()).map { cbor[2][it].GetByteString() }
                val labelMapCbor = cbor[3]
                val mandIndexes = (0 until cbor[4].size()).map { cbor[4][it].AsInt32() }.toSet()
                val labelMap =
                    labelMapCbor.keys.associate { k -> k.AsString() to labelMapCbor[k].AsString() }
                val canonicalLines = canonicalizeToLines(docWithoutProof)
                val relabeled =
                    canonicalLines.map { line ->
                        Regex("_:(c14n\\d+)").replace(line) { m ->
                            val mapped = labelMap[m.groupValues[1]] ?: m.groupValues[1]
                            "_:$mapped"
                        }
                    }
                val mand = relabeled.filterIndexed { idx, _ -> idx in mandIndexes }
                val nonMand = relabeled.filterIndexed { idx, _ -> idx !in mandIndexes }
                Triple(mand, nonMand, sigs)
            }

        if (nonMandatoryLines.size != signatures.size) return false

        // 1. Verify issuer base signature over proofHash || ephemeralPubMulticodec || mandatoryHash
        val mandatoryHash = sha256(mandatoryLines.joinToString("\n").toByteArray(Charsets.UTF_8))
        val basePayload = proofHash + ephemeralPubMulticodec + mandatoryHash
        val issuerKey = ProofEngineUtils.extractAnyPublicKey(issuerVm) ?: return false
        if (issuerKey.algorithm != "P-256") return false
        if (!ProofEngineUtils.verifyRawSignatureWithKey(basePayload, baseSignature, issuerKey)) return false

        // 2. Verify every disclosed non-mandatory N-Quad signature under the ephemeral P-256 key
        for ((line, sig) in nonMandatoryLines.zip(signatures)) {
            if (!ProofEngineUtils.verifyRawSignatureWithKey(line.toByteArray(Charsets.UTF_8), sig, ephemeralKey)) {
                return false
            }
        }
        return true
    }

    private fun canonicalizeToLines(doc: JsonObject): List<String> =
        canonicalizationPort
            .canonicalize(doc)
            .split('\n')
            .filter { it.isNotBlank() }

    private fun hmacRelabelBlankNodes(
        lines: List<String>,
        hmacKey: ByteArray,
    ): List<String> {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(hmacKey, "HmacSHA256"))
        val b64 =
            java.util.Base64
                .getUrlEncoder()
                .withoutPadding()
        val regex = Regex("_:(c14n\\d+)")
        return lines
            .map { line ->
                regex.replace(line) { m ->
                    val id = m.groupValues[1]
                    val digest = mac.doFinal(id.toByteArray(Charsets.UTF_8))
                    "_:u${b64.encodeToString(digest)}"
                }
            }.sorted()
    }

    private fun selectMandatorySubdocument(
        doc: JsonObject,
        pointers: List<String>,
    ): JsonObject? {
        if (pointers.isEmpty()) return null
        val selected = linkedMapOf<String, JsonElement>()
        doc["@context"]?.let { selected["@context"] = it }
        doc["id"]?.let { selected["id"] = it }
        doc["type"]?.let { selected["type"] = it }
        for (pointer in pointers) {
            val parts = pointer.removePrefix("/").split("/").filter { it.isNotBlank() }
            if (parts.isEmpty()) continue
            if (parts.size == 1) {
                doc[parts[0]]?.let { selected[parts[0]] = it }
            } else if (parts.size == 2 && parts[0] == "credentialSubject") {
                val subj = doc["credentialSubject"] as? JsonObject ?: continue
                val value = subj[parts[1]] ?: continue
                val existing = (selected["credentialSubject"] as? JsonObject)?.toMutableMap() ?: linkedMapOf()
                existing[parts[1]] = value
                selected["credentialSubject"] = JsonObject(existing)
            }
        }
        return if (selected.size > 1) JsonObject(selected) else null
    }

    private fun compressP256PublicKey(pub: ECPublicKey): ByteArray {
        val spec = ECNamedCurveTable.getParameterSpec("secp256r1")
        val point = spec.curve.createPoint(pub.w.affineX, pub.w.affineY)
        return point.getEncoded(true)
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun buildProofConfigJson(
        contexts: List<String>,
        cryptosuite: String,
        created: String?,
        verificationMethod: String,
        proofPurpose: String,
        id: String? = null,
        expires: String? = null,
        domain: String? = null,
        challenge: String? = null,
        nonce: String? = null,
        previousProof: List<String>? = null,
        additionalProperties: Map<String, JsonElement> = emptyMap(),
        includeContext: Boolean = true,
    ): JsonObject =
        buildJsonObject {
            if (includeContext) {
                put("@context", buildJsonArray { contexts.forEach { add(JsonPrimitive(it)) } })
            }
            id?.let { put("id", it) }
            put("type", CredentialConstants.ProofTypes.DATA_INTEGRITY_PROOF)
            put("cryptosuite", cryptosuite)
            created?.let { put("created", it) }
            put("verificationMethod", verificationMethod)
            put("proofPurpose", proofPurpose)
            expires?.let { put("expires", it) }
            domain?.let { put("domain", it) }
            challenge?.let { put("challenge", it) }
            nonce?.let { put("nonce", it) }
            previousProof?.takeIf { it.isNotEmpty() }?.let { prev ->
                if (prev.size == 1) {
                    put("previousProof", prev.first())
                } else {
                    put("previousProof", JsonArray(prev.map { JsonPrimitive(it) }))
                }
            }
            additionalProperties.forEach { (k, v) ->
                if (k != "proofValue" && k != "jws") put(k, v)
            }
        }

    private fun topologicalOrderProofs(proofs: List<CredentialProof.DataIntegrityProof>): List<CredentialProof.DataIntegrityProof>? {
        if (proofs.size <= 1) return proofs
        val byId = proofs.mapNotNull { p -> p.id?.let { it to p } }.toMap()
        val visited = HashSet<CredentialProof.DataIntegrityProof>()
        val visiting = HashSet<CredentialProof.DataIntegrityProof>()
        val result = mutableListOf<CredentialProof.DataIntegrityProof>()

        fun visit(p: CredentialProof.DataIntegrityProof): Boolean {
            if (p in visited) return true
            if (p in visiting) return false
            visiting.add(p)
            p.previousProof?.forEach { prevId ->
                val dep = byId[prevId] ?: return false
                if (!visit(dep)) return false
            }
            visiting.remove(p)
            visited.add(p)
            result.add(p)
            return true
        }

        for (p in proofs) {
            if (!visit(p)) return null
        }
        return result
    }

    private fun isVerificationMethodActive(
        vm: VerificationMethod,
        proofTime: Instant,
        now: Instant,
        skew: kotlin.time.Duration,
    ): Boolean {
        val expires = vm.expires
        val revoked = vm.revoked
        if (expires != null && now - skew > expires) return false
        if (revoked != null && proofTime >= revoked) return false
        return true
    }

    private suspend fun resolveHashAlgorithm(
        cryptosuite: String,
        keyId: String,
    ): String {
        if (cryptosuite == CredentialConstants.Cryptosuites.ECDSA_RDFC_2019 ||
            cryptosuite == CredentialConstants.Cryptosuites.ECDSA_JCS_2019
        ) {
            val kms = getKms()
            if (kms != null) {
                val pubResult = kms.getPublicKey(KeyId(keyId))
                if (pubResult is org.trustweave.kms.results.GetPublicKeyResult.Success) {
                    if (pubResult.keyHandle.algorithm.uppercase() in setOf("P-384", "P384", "ES384")) {
                        return "SHA-384"
                    }
                }
            }
        }
        return "SHA-256"
    }

    private suspend fun signBytes(
        payload: ByteArray,
        keyId: String,
        cryptosuite: String,
        hashAlg: String,
    ): ByteArray {
        val signer =
            getSignerFunction() ?: run {
                val kms =
                    getKms() ?: throw IllegalStateException(
                        "KMS or signer function is required for DataIntegrityProof signing",
                    )
                createKmsSigner(kms)
            }
        val raw = signer(payload, keyId)
        return if (isEcdsaSuite(cryptosuite)) {
            val fieldSize = if (hashAlg == "SHA-384") 48 else 32
            if (raw.size == fieldSize * 2) {
                raw
            } else if (EcdsaSignatureCodec.isDer(raw)) {
                EcdsaSignatureCodec.derToP1363(raw, fieldSize)
            } else {
                raw
            }
        } else {
            raw
        }
    }

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    /**
     * Private BouncyCastle provider instance passed directly to JCA factories so this library
     * never mutates JVM-global `java.security.Security` providers.
     */
    private val bcProvider: BouncyCastleProvider by lazy { BouncyCastleProvider() }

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
                is SignResult.Failure.Error -> throw IllegalStateException("Signing error: ${res.reason}", res.cause)
            }
        }
}
