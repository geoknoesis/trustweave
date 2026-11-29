package org.trustweave.credential.proof.internal.engines

import com.upokecenter.cbor.CBORObject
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
import org.trustweave.kms.util.EcdsaSignatureCodec
import java.util.Base64
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * W3C Securing Verifiable Credentials using COSE (`vc-jose-cose`, W3C Recommendation May 2025).
 *
 * Implements `application/vc+cose` and `application/vp+cose` using RFC 9052 `COSE_Sign1`
 * (CBOR Tag 18):
 * - Protected header parameters:
 *   - `1` (`alg`): EdDSA (-8), ES256 (-7), ES384 (-35), ES512 (-36), ES256K (-47)
 *   - `3` (`content type`): `"application/vc"` or `"application/vp"`
 *   - `4` (`kid`): UTF-8 bytes of the issuer/holder verification method ID
 *   - `16` (`typ`, RFC 9596): `"application/vc+cose"` or `"application/vp+cose"`
 * - Payload: UTF-8 bytes of the VCDM 2.0 JSON document.
 * - `Sig_structure`: `["Signature1", protectedHeaderBytes, h'', payloadBytes]`.
 */
internal class VcCoseProofEngine(
    private val config: ProofEngineConfig = ProofEngineConfig(),
    private val statusChecker: CredentialStatusChecker? = null,
) : ProofEngine {
    private val vmResolver: DidVerificationMethodResolver by lazy {
        DidVerificationMethodResolver(config.getDidResolver())
    }

    override val format: ProofSuiteId = ProofSuiteId.VC_COSE
    override val formatName: String = "W3C Securing Verifiable Credentials using COSE (vc+cose)"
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
        const val COSE_SIGN1_TAG = 18
        const val HEADER_ALG = 1
        const val HEADER_CONTENT_TYPE = 3
        const val HEADER_KID = 4
        const val HEADER_TYP = 16

        const val ALG_EDDSA = -8
        const val ALG_ES256 = -7
        const val ALG_ES384 = -35
        const val ALG_ES512 = -36
        const val ALG_ES256K = -47
        const val COSE_ALGORITHM_OPTION = "coseAlgorithm"
    }

    override suspend fun issue(request: IssuanceRequest): VerifiableCredential {
        require(request.format == format) {
            "Request format ${request.format.value} does not match engine format ${format.value}"
        }

        val issuerIri = request.issuer.id
        val vmIdStr =
            request.issuerKeyId?.value
                ?: throw IllegalArgumentException("issuerKeyId is required for vc+cose signing")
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

        val payloadBytes = W3cJsonCodec.toW3cJson(unsignedVc, includeProof = false).toString().toByteArray(Charsets.UTF_8)
        val coseAlg =
            resolveCoseAlgorithm(
                request.proofOptions
                    ?.additionalOptions
                    ?.get(COSE_ALGORITHM_OPTION)
                    ?.toString(),
                keyId,
            )
        val coseSign1Bytes =
            signCoseSign1(
                payloadBytes = payloadBytes,
                coseAlg = coseAlg,
                kid = verificationMethod,
                contentType = CredentialConstants.MediaTypes.VC,
                typ = CredentialConstants.MediaTypes.VC_COSE,
                keyId = keyId,
            )

        return unsignedVc.copy(
            proof =
                CredentialProof.CoseProof(
                    coseSign1 = coseSign1Bytes,
                    mediaType = CredentialConstants.MediaTypes.VC_COSE,
                ),
        )
    }

    override suspend fun verify(
        credential: VerifiableCredential,
        options: VerificationOptions,
    ): VerificationResult {
        val proof =
            credential.proof as? CredentialProof.CoseProof
                ?: return VerificationResult.Invalid.InvalidProof(
                    credential = credential,
                    reason = "VC-COSE credential must have CoseProof",
                    errors = listOf("Expected CoseProof"),
                )

        return try {
            val parsed =
                parseCoseSign1(proof.coseSign1)
                    ?: return VerificationResult.Invalid.InvalidProof(
                        credential = credential,
                        reason = "Malformed COSE_Sign1 structure",
                        errors = listOf("Invalid CBOR COSE_Sign1"),
                    )

            if (parsed.typ != null && parsed.typ != CredentialConstants.MediaTypes.VC_COSE) {
                return VerificationResult.Invalid.InvalidProof(
                    credential = credential,
                    reason = "Unexpected COSE typ '${parsed.typ}' (expected '${CredentialConstants.MediaTypes.VC_COSE}')",
                    errors = listOf("Invalid COSE typ header"),
                )
            }

            val payloadObj = Json.parseToJsonElement(String(parsed.payloadBytes, Charsets.UTF_8)).jsonObject
            val signedIssuer =
                when (val iss = payloadObj["issuer"]) {
                    is kotlinx.serialization.json.JsonPrimitive -> iss.contentOrNull
                    is JsonObject -> iss["id"]?.jsonPrimitive?.contentOrNull
                    else -> null
                }
            val issuerIri = credential.issuer.id
            if (signedIssuer != null && signedIssuer != issuerIri.value) {
                return VerificationResult.Invalid.InvalidIssuer(
                    credential = credential,
                    issuerIri = issuerIri,
                    reason = "Signed COSE issuer '$signedIssuer' does not match envelope issuer '${issuerIri.value}'",
                    errors = listOf("Issuer mismatch"),
                )
            }

            val vm =
                ProofEngineUtils.resolveVerificationMethod(
                    issuerIri = issuerIri,
                    verificationMethodId = parsed.kid,
                    didResolver = config.getDidResolver(),
                    expectedProofPurpose = CredentialConstants.ProofPurposes.ASSERTION_METHOD,
                ) ?: return VerificationResult.Invalid.InvalidIssuer(
                    credential = credential,
                    issuerIri = issuerIri,
                    reason = "Could not resolve issuer verification method '${parsed.kid}'",
                    errors = listOf("Failed to resolve issuer '${issuerIri.value}' key"),
                )

            val expectedKeyAlg = coseAlgToKeyAlgorithm(parsed.alg)
            if (expectedKeyAlg == null ||
                !ProofEngineUtils.verifyRawSignature(
                    payload = parsed.sigStructureBytes,
                    signatureBytes = parsed.signatureBytes,
                    verificationMethod = vm,
                    expectedAlgorithm = expectedKeyAlg,
                )
            ) {
                return VerificationResult.Invalid.InvalidProof(
                    credential = credential,
                    reason = "vc+cose COSE_Sign1 signature verification failed",
                    errors = listOf("Invalid COSE_Sign1 signature (alg=${parsed.alg})"),
                )
            }

            // Temporal checks
            val now = Clock.System.now()
            val skew = options.clockSkewTolerance
            val signedValidFrom =
                payloadObj["validFrom"]?.jsonPrimitive?.contentOrNull?.let { runCatching { Instant.parse(it) }.getOrNull() }
            val signedValidUntil =
                payloadObj["validUntil"]?.jsonPrimitive?.contentOrNull?.let { runCatching { Instant.parse(it) }.getOrNull() }
                    ?: payloadObj["expirationDate"]?.jsonPrimitive?.contentOrNull?.let { runCatching { Instant.parse(it) }.getOrNull() }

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
                    reason = "Credential envelope expiration does not match signed vc+cose validUntil",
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
                        put("coseAlg", parsed.alg)
                        put("typ", parsed.typ ?: CredentialConstants.MediaTypes.VC_COSE)
                        parsed.kid?.let { put("kid", it) }
                    },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            VerificationResult.Invalid.InvalidProof(
                credential = credential,
                reason = "Failed to verify vc+cose: ${e.message}",
                errors = listOf("vc+cose error: ${e.message}"),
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
                (cred.proof as? CredentialProof.CoseProof)?.let {
                    EnvelopedVerifiableCredential.fromCoseBase64(Base64.getEncoder().encodeToString(it.coseSign1))
                }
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
                ?: throw IllegalArgumentException("proofOptions.verificationMethod is required to sign vp+cose")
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
            }.toString().toByteArray(Charsets.UTF_8)

        val coseAlg =
            resolveCoseAlgorithm(proofOptions.additionalOptions[COSE_ALGORITHM_OPTION]?.toString(), keyId)
        val coseBytes =
            signCoseSign1(
                payloadBytes = vpPayload,
                coseAlg = coseAlg,
                kid = verificationMethod,
                contentType = CredentialConstants.MediaTypes.VP,
                typ = CredentialConstants.MediaTypes.VP_COSE,
                keyId = keyId,
            )
        return unsignedVp.copy(
            proof =
                CredentialProof.CoseProof(
                    coseSign1 = coseBytes,
                    mediaType = CredentialConstants.MediaTypes.VP_COSE,
                ),
        )
    }

    /** Verifies a `vp+cose` presentation proof. */
    internal suspend fun verifyPresentationCose(
        presentation: VerifiablePresentation,
        proof: CredentialProof.CoseProof,
        didResolver: org.trustweave.did.resolver.DidResolver,
    ): VerificationResult.Invalid.InvalidProof? {
        val firstCred = presentation.verifiableCredential.firstOrNull()
        val parsed =
            parseCoseSign1(proof.coseSign1)
                ?: return VerificationResult.Invalid.InvalidProof(
                    credential = firstCred,
                    reason = "Malformed vp+cose COSE_Sign1",
                    errors = listOf("Invalid vp+cose CBOR"),
                )
        if (parsed.typ != null && parsed.typ != CredentialConstants.MediaTypes.VP_COSE) {
            return VerificationResult.Invalid.InvalidProof(
                credential = firstCred,
                reason = "Unexpected vp+cose typ '${parsed.typ}'",
                errors = listOf("Invalid vp+cose typ"),
            )
        }
        val holderIri =
            presentation.holder
                ?: return VerificationResult.Invalid.InvalidProof(
                    credential = firstCred,
                    reason = "vp+cose presentation missing holder IRI",
                    errors = listOf("Missing holder IRI"),
                )
        val vm =
            ProofEngineUtils.resolveVerificationMethod(
                issuerIri = holderIri,
                verificationMethodId = parsed.kid,
                didResolver = didResolver,
                expectedProofPurpose = CredentialConstants.ProofPurposes.AUTHENTICATION,
            ) ?: return VerificationResult.Invalid.InvalidProof(
                credential = firstCred,
                reason = "Could not resolve authentication key '${parsed.kid}' for holder '${holderIri.value}'",
                errors = listOf("Unresolvable holder authentication key"),
            )
        val expectedAlg = coseAlgToKeyAlgorithm(parsed.alg)
        if (expectedAlg == null ||
            !ProofEngineUtils.verifyRawSignature(parsed.sigStructureBytes, parsed.signatureBytes, vm, expectedAlg)
        ) {
            return VerificationResult.Invalid.InvalidProof(
                credential = firstCred,
                reason = "vp+cose signature verification failed",
                errors = listOf("Invalid vp+cose signature"),
            )
        }
        return null
    }

    override suspend fun initialize(config: ProofEngineConfig) {}

    override suspend fun close() {}

    override fun isReady(): Boolean = true

    internal data class ParsedCoseSign1(
        val alg: Int,
        val kid: String?,
        val contentType: String?,
        val typ: String?,
        val payloadBytes: ByteArray,
        val signatureBytes: ByteArray,
        val sigStructureBytes: ByteArray,
    )

    internal fun parseCoseSign1(bytes: ByteArray): ParsedCoseSign1? =
        try {
            val decoded = CBORObject.DecodeFromBytes(bytes)
            val array =
                if (decoded.isTagged && decoded.mostOuterTag.ToInt32Checked() == COSE_SIGN1_TAG) {
                    decoded.UntagOne()
                } else {
                    decoded
                }
            if (array.type != com.upokecenter.cbor.CBORType.Array || array.size() != 4) return null
            val protectedBytes = array[0].GetByteString()
            val unprotected = array[1]
            val payloadBytes = array[2].GetByteString()
            val signatureBytes = array[3].GetByteString()
            val protectedMap = CBORObject.DecodeFromBytes(protectedBytes)
            val alg = protectedMap[CBORObject.FromObject(HEADER_ALG)]?.AsInt32() ?: return null
            val kidObj =
                protectedMap[CBORObject.FromObject(HEADER_KID)]
                    ?: unprotected[CBORObject.FromObject(HEADER_KID)]
            val kid =
                when {
                    kidObj == null -> null
                    kidObj.type == com.upokecenter.cbor.CBORType.ByteString ->
                        String(kidObj.GetByteString(), Charsets.UTF_8)
                    kidObj.type == com.upokecenter.cbor.CBORType.TextString -> kidObj.AsString()
                    else -> null
                }
            val cty = protectedMap[CBORObject.FromObject(HEADER_CONTENT_TYPE)]?.AsString()
            val typ = protectedMap[CBORObject.FromObject(HEADER_TYP)]?.AsString()
            val sigStructure =
                CBORObject
                    .NewArray()
                    .apply {
                        Add("Signature1")
                        Add(protectedBytes)
                        Add(ByteArray(0))
                        Add(payloadBytes)
                    }.EncodeToBytes()
            ParsedCoseSign1(alg, kid, cty, typ, payloadBytes, signatureBytes, sigStructure)
        } catch (_: Exception) {
            null
        }

    private suspend fun signCoseSign1(
        payloadBytes: ByteArray,
        coseAlg: Int,
        kid: String,
        contentType: String,
        typ: String,
        keyId: String,
    ): ByteArray {
        val protectedMap =
            CBORObject.NewMap().apply {
                set(CBORObject.FromObject(HEADER_ALG), CBORObject.FromObject(coseAlg))
                set(CBORObject.FromObject(HEADER_CONTENT_TYPE), CBORObject.FromObject(contentType))
                set(CBORObject.FromObject(HEADER_KID), CBORObject.FromObject(kid.toByteArray(Charsets.UTF_8)))
                set(CBORObject.FromObject(HEADER_TYP), CBORObject.FromObject(typ))
            }
        val protectedBytes = protectedMap.EncodeToBytes()
        val sigStructure =
            CBORObject
                .NewArray()
                .apply {
                    Add("Signature1")
                    Add(protectedBytes)
                    Add(ByteArray(0))
                    Add(payloadBytes)
                }.EncodeToBytes()

        val signer =
            getSignerFunction() ?: run {
                val kms = getKms() ?: throw IllegalStateException("KMS or signer required for vc+cose signing")
                createKmsSigner(kms)
            }
        val rawSig = signer(sigStructure, keyId)
        val normalizedSig = normalizeCoseSignature(rawSig, coseAlg)

        val coseArray =
            CBORObject.NewArray().apply {
                Add(protectedBytes)
                Add(CBORObject.NewMap())
                Add(payloadBytes)
                Add(normalizedSig)
            }
        return CBORObject.FromObjectAndTag(coseArray, COSE_SIGN1_TAG).EncodeToBytes()
    }

    private fun normalizeCoseSignature(
        rawSig: ByteArray,
        coseAlg: Int,
    ): ByteArray {
        val fieldSize =
            when (coseAlg) {
                ALG_ES256, ALG_ES256K -> 32
                ALG_ES384 -> 48
                ALG_ES512 -> 66
                else -> return rawSig
            }
        return if (rawSig.size == fieldSize * 2) {
            rawSig
        } else if (EcdsaSignatureCodec.isDer(rawSig)) {
            EcdsaSignatureCodec.derToP1363(rawSig, fieldSize)
        } else {
            rawSig
        }
    }

    private fun coseAlgToKeyAlgorithm(coseAlg: Int): String? =
        when (coseAlg) {
            ALG_EDDSA -> "Ed25519"
            ALG_ES256 -> "P-256"
            ALG_ES384 -> "P-384"
            ALG_ES512 -> "P-521"
            ALG_ES256K -> "secp256k1"
            else -> null
        }

    private suspend fun resolveCoseAlgorithm(
        requested: String?,
        keyId: String,
    ): Int {
        requested?.removeSurrounding("\"")?.uppercase()?.let {
            return when (it) {
                "EDDSA", "ED25519", "-8" -> ALG_EDDSA
                "ES256", "P-256", "-7" -> ALG_ES256
                "ES384", "P-384", "-35" -> ALG_ES384
                "ES512", "P-521", "-36" -> ALG_ES512
                "ES256K", "SECP256K1", "-47" -> ALG_ES256K
                else -> throw IllegalArgumentException("Unsupported COSE algorithm '$requested'")
            }
        }
        val kms = getKms()
        if (kms != null) {
            val res = kms.getPublicKey(KeyId(keyId))
            if (res is GetPublicKeyResult.Success) {
                return when (res.keyHandle.algorithm.uppercase()) {
                    "ED25519", "EDDSA" -> ALG_EDDSA
                    "P-256", "P256", "ES256" -> ALG_ES256
                    "P-384", "P384", "ES384" -> ALG_ES384
                    "P-521", "P521", "ES512" -> ALG_ES512
                    "SECP256K1", "ES256K" -> ALG_ES256K
                    else -> ALG_EDDSA
                }
            }
        }
        return ALG_EDDSA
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
