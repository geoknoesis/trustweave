package org.trustweave.credential.verifier

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.trustweave.core.util.JsonCanonicalization
import org.trustweave.core.util.MultikeyCodec
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Configuration options for [LeanVc2EddsaJcsVerifier].
 *
 * All defaults enforce strict W3C VC 2.0 `eddsa-jcs-2022` verification with zero network I/O.
 *
 * @property requireVc2Context When `true` (default), requires `@context` to include
 *   `"https://www.w3.org/ns/credentials/v2"`.
 * @property expectedProofPurpose Required `proof.proofPurpose` value (defaults to `"assertionMethod"`).
 * @property expectedChallenge When non-null, requires every proof's `challenge` to match.
 * @property expectedDomain When non-null, requires every proof's `domain` to match (string or array).
 * @property expectedHolderDid When non-null, requires `credentialSubject.id` to match.
 * @property checkTemporalValidity When `true` (default), enforces `validFrom`, `validUntil` /
 *   `expirationDate`, and validity interval ordering (`validFrom < effectiveExpiry`).
 * @property clockSkew Allowed clock-skew tolerance for temporal and proof-expiry checks (default 60s).
 * @property now Optional reference timestamp for deterministic testing; defaults to [Clock.System.now].
 * @property trustedIssuers Optional allowlist of trusted issuer DIDs/URIs; when non-null, the
 *   credential's `issuer` must be a member.
 * @property maxDocumentBytes Maximum accepted UTF-8 document size in bytes (default 1 MiB).
 * @property publicKeyResolver Optional synchronous resolver returning raw 32-byte Ed25519 public
 *   key bytes for `(verificationMethod, issuer)` (for example, `did:web` or statically pinned keys).
 *   When `null` or when it returns `null`, built-in zero-network `did:key:z...` Ed25519 resolution
 *   is used with strict verification-method-to-issuer binding.
 */
data class LeanVc2VerificationOptions(
    val requireVc2Context: Boolean = true,
    val expectedProofPurpose: String = "assertionMethod",
    val expectedChallenge: String? = null,
    val expectedDomain: String? = null,
    val expectedHolderDid: String? = null,
    val checkTemporalValidity: Boolean = true,
    val clockSkew: Duration = 60.seconds,
    val now: Instant? = null,
    val trustedIssuers: Set<String>? = null,
    val maxDocumentBytes: Int = 1_048_576,
    val publicKeyResolver: ((verificationMethod: String, issuer: String) -> ByteArray?)? = null,
) {
    init {
        require(maxDocumentBytes > 0) { "maxDocumentBytes must be positive, got $maxDocumentBytes" }
        require(!clockSkew.isNegative()) { "clockSkew must not be negative, got $clockSkew" }
    }
}

/**
 * Result of verifying a W3C Verifiable Credential with [LeanVc2EddsaJcsVerifier].
 */
sealed interface LeanVc2VerificationResult {
    /** Whether verification succeeded. */
    val isValid: Boolean
        get() = this is Valid

    /**
     * Machine-readable failure classifications returned by [Invalid].
     */
    enum class FailureCode {
        DOCUMENT_TOO_LARGE,
        MALFORMED_JSON,
        INVALID_CREDENTIAL_STRUCTURE,
        UNSUPPORTED_PROOF,
        INVALID_PROOF_PURPOSE,
        CHALLENGE_MISMATCH,
        DOMAIN_MISMATCH,
        PROOF_EXPIRED,
        UNTRUSTED_ISSUER,
        HOLDER_MISMATCH,
        KEY_RESOLUTION_FAILED,
        INVALID_SIGNATURE,
        NOT_YET_VALID,
        EXPIRED,
        INVALID_VALIDITY_INTERVAL,
    }

    /**
     * Credential passed all structural, cryptographic, policy, and temporal checks.
     */
    data class Valid(
        val issuer: String,
        val subjectId: String?,
        val types: List<String>,
        val cryptosuite: String,
        val verificationMethod: String,
        val validFrom: Instant?,
        val validUntil: Instant?,
        val proofCount: Int,
        val document: JsonObject,
    ) : LeanVc2VerificationResult

    /**
     * Credential failed verification with a structured [code] and human-readable [reason].
     */
    data class Invalid(
        val code: FailureCode,
        val reason: String,
    ) : LeanVc2VerificationResult
}

/**
 * Lean, zero-RDF, zero-JSON-LD, zero-network-by-default W3C Verifiable Credential 2.0 verifier
 * for the `eddsa-jcs-2022` Data Integrity cryptosuite.
 *
 * Implements W3C Verifiable Credentials Data Model v2.0, W3C Data Integrity v1.0 (including
 * Proof Sets and `previousProof` Proof Chains), RFC 8785 JSON Canonicalization Scheme (JCS),
 * and W3C Data Integrity EdDSA Cryptosuites (`eddsa-jcs-2022`) using pure JDK cryptography
 * (`Ed25519` `KeyFactory` / `Signature` and `SHA-256` `MessageDigest`) — without requiring a
 * `TrustWeave` facade, KMS, JSON-LD document loader, BouncyCastle global provider registration,
 * or coroutines.
 */
class LeanVc2EddsaJcsVerifier(
    private val defaultOptions: LeanVc2VerificationOptions = LeanVc2VerificationOptions(),
) {
    /**
     * Verifies a serialized JSON W3C Verifiable Credential string against [options].
     */
    fun verify(
        credentialJson: String,
        options: LeanVc2VerificationOptions = defaultOptions,
    ): LeanVc2VerificationResult {
        val byteSize = credentialJson.toByteArray(Charsets.UTF_8).size
        if (byteSize > options.maxDocumentBytes) {
            return invalid(
                LeanVc2VerificationResult.FailureCode.DOCUMENT_TOO_LARGE,
                "Credential document size ($byteSize bytes) exceeds maximum allowed (${options.maxDocumentBytes} bytes)",
            )
        }

        val parsed =
            try {
                json.parseToJsonElement(credentialJson)
            } catch (e: Exception) {
                return invalid(
                    LeanVc2VerificationResult.FailureCode.MALFORMED_JSON,
                    "Failed to parse credential JSON: ${e.message ?: "invalid JSON"}",
                )
            }

        if (parsed !is JsonObject) {
            return invalid(
                LeanVc2VerificationResult.FailureCode.MALFORMED_JSON,
                "Credential JSON root must be a JSON object",
            )
        }

        return verifyParsed(parsed, options)
    }

    /**
     * Verifies a parsed [JsonObject] W3C Verifiable Credential against [options].
     */
    fun verify(
        document: JsonObject,
        options: LeanVc2VerificationOptions = defaultOptions,
    ): LeanVc2VerificationResult {
        val byteSize = document.toString().toByteArray(Charsets.UTF_8).size
        if (byteSize > options.maxDocumentBytes) {
            return invalid(
                LeanVc2VerificationResult.FailureCode.DOCUMENT_TOO_LARGE,
                "Credential document size ($byteSize bytes) exceeds maximum allowed (${options.maxDocumentBytes} bytes)",
            )
        }
        return verifyParsed(document, options)
    }

    private fun verifyParsed(
        document: JsonObject,
        options: LeanVc2VerificationOptions,
    ): LeanVc2VerificationResult {
        // 1. Validate @context
        val contextFailure = validateContext(document["@context"], options.requireVc2Context)
        if (contextFailure != null) return contextFailure

        // 2. Validate type (must include "VerifiableCredential")
        val types =
            extractTypes(document["type"])
                ?: return invalid(
                    LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
                    "Credential 'type' must be a non-empty string or array of strings containing 'VerifiableCredential'",
                )
        if (VERIFIABLE_CREDENTIAL_TYPE !in types) {
            return invalid(
                LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
                "Credential 'type' must include '$VERIFIABLE_CREDENTIAL_TYPE'",
            )
        }

        // 3. Validate issuer (string IRI/DID or object with string 'id')
        val issuer =
            extractIssuer(document["issuer"])
                ?: return invalid(
                    LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
                    "Credential 'issuer' must be a non-blank string or an object with a non-blank string 'id'",
                )

        // 4. Validate credentialSubject (object or non-empty array of objects)
        val subjectResult = extractSubject(document["credentialSubject"])
        if (subjectResult is SubjectExtraction.Failure) return subjectResult.invalid
        val subjectId = (subjectResult as SubjectExtraction.Success).subjectId

        // 5. Parse credential-level temporal fields (structural check)
        val validFrom =
            when (val r = parseOptionalInstant(document, "validFrom")) {
                is InstantParseResult.Failure -> return r.invalid
                is InstantParseResult.Success -> r.instant
            }
        val validUntil =
            when (val r = parseOptionalInstant(document, "validUntil")) {
                is InstantParseResult.Failure -> return r.invalid
                is InstantParseResult.Success -> r.instant
            }
        val expirationDate =
            when (val r = parseOptionalInstant(document, "expirationDate")) {
                is InstantParseResult.Failure -> return r.invalid
                is InstantParseResult.Success -> r.instant
            }
        val effectiveExpiry = listOfNotNull(validUntil, expirationDate).minOrNull()

        // 6. Extract proof(s)
        val rawProofs =
            extractProofObjects(document["proof"])
                ?: return invalid(
                    LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
                    "Credential must contain a 'proof' object or non-empty array of proof objects",
                )

        // 7. Parse & validate proof structure, type, cryptosuite, and previousProof chain
        val parsedProofs = mutableListOf<ParsedProof>()
        val seenProofIds = HashSet<String>()
        for (proofObj in rawProofs) {
            val parsedProof =
                when (val r = parseProofMetadata(proofObj)) {
                    is ProofParseResult.Failure -> return r.invalid
                    is ProofParseResult.Success -> r.proof
                }
            if (parsedProof.id != null && !seenProofIds.add(parsedProof.id)) {
                return invalid(
                    LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
                    "Duplicate proof id '${parsedProof.id}' in credential proof set",
                )
            }
            parsedProofs.add(parsedProof)
        }

        // Validate previousProof references exist
        for (proof in parsedProofs) {
            for (prevId in proof.previousProof) {
                if (prevId !in seenProofIds) {
                    return invalid(
                        LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
                        "Proof chain references unknown previousProof '$prevId'",
                    )
                }
            }
        }

        // Topologically order proofs so chained proofs are verified after their dependencies
        val orderedProofs =
            topologicalOrderProofs(parsedProofs)
                ?: return invalid(
                    LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
                    "Cyclic previousProof reference in DataIntegrityProof chain",
                )

        // 8. Trusted issuer allowlist check (fail fast before key resolution)
        if (options.trustedIssuers != null && issuer !in options.trustedIssuers) {
            return invalid(
                LeanVc2VerificationResult.FailureCode.UNTRUSTED_ISSUER,
                "Issuer '$issuer' is not in the trusted issuers allowlist",
            )
        }

        val effectiveNow = options.now ?: Clock.System.now()
        val unsecuredDoc = JsonObject(document.filterKeys { it != "proof" })
        val verifiedById = HashMap<String, JsonObject>(orderedProofs.size)

        // 9. Verify every proof in topological order
        for (proof in orderedProofs) {
            val failure = verifySingleProof(proof, unsecuredDoc, issuer, verifiedById, options, effectiveNow)
            if (failure != null) return failure
            if (proof.id != null) {
                verifiedById[proof.id] = proof.rawObject
            }
        }

        // 10. Holder binding check
        if (options.expectedHolderDid != null && subjectId != options.expectedHolderDid) {
            return invalid(
                LeanVc2VerificationResult.FailureCode.HOLDER_MISMATCH,
                "Credential subject '$subjectId' does not match expected holder '${options.expectedHolderDid}'",
            )
        }

        // 11. Temporal validity interval and window checks
        if (options.checkTemporalValidity) {
            if (validFrom != null && effectiveExpiry != null && validFrom >= effectiveExpiry) {
                return invalid(
                    LeanVc2VerificationResult.FailureCode.INVALID_VALIDITY_INTERVAL,
                    "Credential validFrom ($validFrom) must be strictly before expiration ($effectiveExpiry)",
                )
            }
            if (validFrom != null && effectiveNow + options.clockSkew < validFrom) {
                return invalid(
                    LeanVc2VerificationResult.FailureCode.NOT_YET_VALID,
                    "Credential is not valid until $validFrom (now=$effectiveNow, skew=${options.clockSkew})",
                )
            }
            if (effectiveExpiry != null && effectiveNow - options.clockSkew > effectiveExpiry) {
                return invalid(
                    LeanVc2VerificationResult.FailureCode.EXPIRED,
                    "Credential expired at $effectiveExpiry (now=$effectiveNow, skew=${options.clockSkew})",
                )
            }
        }

        val primaryProof = orderedProofs.first()
        return LeanVc2VerificationResult.Valid(
            issuer = issuer,
            subjectId = subjectId,
            types = types,
            cryptosuite = EDDSA_JCS_2022_CRYPTOSUITE,
            verificationMethod = primaryProof.verificationMethod,
            validFrom = validFrom,
            validUntil = effectiveExpiry,
            proofCount = orderedProofs.size,
            document = document,
        )
    }

    private fun verifySingleProof(
        proof: ParsedProof,
        unsecuredDoc: JsonObject,
        issuer: String,
        verifiedById: Map<String, JsonObject>,
        options: LeanVc2VerificationOptions,
        effectiveNow: Instant,
    ): LeanVc2VerificationResult.Invalid? {
        // Proof purpose
        if (proof.proofPurpose != options.expectedProofPurpose) {
            return invalid(
                LeanVc2VerificationResult.FailureCode.INVALID_PROOF_PURPOSE,
                "Proof purpose '${proof.proofPurpose}' does not match expected '${options.expectedProofPurpose}'",
            )
        }

        // Proof-level expiry
        if (proof.expires != null && effectiveNow - options.clockSkew > proof.expires) {
            return invalid(
                LeanVc2VerificationResult.FailureCode.PROOF_EXPIRED,
                "DataIntegrityProof expired at ${proof.expires} (now=$effectiveNow, skew=${options.clockSkew})",
            )
        }

        // Challenge
        if (options.expectedChallenge != null && proof.challenge != options.expectedChallenge) {
            return invalid(
                LeanVc2VerificationResult.FailureCode.CHALLENGE_MISMATCH,
                "Proof challenge '${proof.challenge}' does not match expected '${options.expectedChallenge}'",
            )
        }

        // Domain (supports single string or array of strings per W3C Data Integrity v1.0)
        if (options.expectedDomain != null && options.expectedDomain !in proof.domains) {
            return invalid(
                LeanVc2VerificationResult.FailureCode.DOMAIN_MISMATCH,
                "Proof domain '${proof.domains}' does not match expected '${options.expectedDomain}'",
            )
        }

        // Resolve 32-byte raw Ed25519 public key
        val rawPublicKey =
            resolveEd25519PublicKey(proof.verificationMethod, issuer, options.publicKeyResolver)
                ?: return invalid(
                    LeanVc2VerificationResult.FailureCode.KEY_RESOLUTION_FAILED,
                    "Failed to resolve Ed25519 public key for verificationMethod '${proof.verificationMethod}' and issuer '$issuer'",
                )

        // Decode multibase base58btc proofValue (must be 64-byte Ed25519 signature)
        val signatureBytes =
            decodeEddsaJcsProofValue(proof.proofValue)
                ?: return invalid(
                    LeanVc2VerificationResult.FailureCode.INVALID_SIGNATURE,
                    "Proof 'proofValue' is not a valid base58-btc multibase 64-byte Ed25519 signature",
                )

        // Compose document to verify (including referenced previousProof objects per W3C DI v1.0 §2.3)
        val docToVerify =
            if (proof.previousProof.isEmpty()) {
                unsecuredDoc
            } else {
                val priorProofs = proof.previousProof.map { verifiedById.getValue(it) }
                buildJsonObject {
                    unsecuredDoc.forEach { (k, v) -> put(k, v) }
                    if (priorProofs.size == 1) {
                        put("proof", priorProofs.first())
                    } else {
                        put("proof", JsonArray(priorProofs))
                    }
                }
            }

        val proofConfig = JsonObject(proof.rawObject.filterKeys { it != "proofValue" })

        val signingInput =
            try {
                val proofConfigBytes = JsonCanonicalization.canonicalizeBytes(proofConfig)
                val docBytes = JsonCanonicalization.canonicalizeBytes(docToVerify)
                val proofHash = MessageDigest.getInstance("SHA-256").digest(proofConfigBytes)
                val docHash = MessageDigest.getInstance("SHA-256").digest(docBytes)
                proofHash + docHash
            } catch (e: Exception) {
                return invalid(
                    LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
                    "Failed to canonicalize credential or proof with JCS (RFC 8785): ${e.message}",
                )
            }

        if (!verifyEd25519Signature(rawPublicKey, signingInput, signatureBytes)) {
            return invalid(
                LeanVc2VerificationResult.FailureCode.INVALID_SIGNATURE,
                "Ed25519 signature verification failed for eddsa-jcs-2022 proof",
            )
        }

        return null
    }

    private fun resolveEd25519PublicKey(
        verificationMethod: String,
        issuer: String,
        customResolver: ((verificationMethod: String, issuer: String) -> ByteArray?)?,
    ): ByteArray? {
        if (customResolver != null) {
            val resolved =
                try {
                    customResolver.invoke(verificationMethod, issuer)
                } catch (_: Exception) {
                    return null
                }
            if (resolved != null) {
                return if (resolved.size == ED25519_PUBLIC_KEY_BYTES) resolved else null
            }
        }

        return resolveDidKeyEd25519(verificationMethod, issuer)
    }

    private fun resolveDidKeyEd25519(
        verificationMethod: String,
        issuer: String,
    ): ByteArray? {
        if (!issuer.startsWith(DID_KEY_BASE58_PREFIX)) return null
        val multibaseKey = issuer.removePrefix(DID_KEY_PREFIX)

        // Strict verificationMethod-to-issuer binding prevents cross-issuer key spoofing
        if (verificationMethod != issuer && verificationMethod != "$issuer#$multibaseKey") {
            return null
        }

        return try {
            val decoded = MultikeyCodec.decodePublicKey(multibaseKey)
            if (decoded.keyType == MultikeyCodec.KeyType.ED25519 &&
                decoded.rawPublicKey.size == ED25519_PUBLIC_KEY_BYTES
            ) {
                decoded.rawPublicKey
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeEddsaJcsProofValue(proofValue: String): ByteArray? {
        if (!proofValue.startsWith("z")) return null
        return try {
            val decoded = MultikeyCodec.decodeMultibase(proofValue)
            if (decoded.size == ED25519_SIGNATURE_BYTES) decoded else null
        } catch (_: Exception) {
            null
        }
    }

    private fun verifyEd25519Signature(
        rawPublicKey: ByteArray,
        message: ByteArray,
        signature: ByteArray,
    ): Boolean {
        if (rawPublicKey.size != ED25519_PUBLIC_KEY_BYTES || signature.size != ED25519_SIGNATURE_BYTES) {
            return false
        }
        return try {
            val spki = ByteArray(ED25519_SPKI_PREFIX.size + rawPublicKey.size)
            ED25519_SPKI_PREFIX.copyInto(spki, destinationOffset = 0)
            rawPublicKey.copyInto(spki, destinationOffset = ED25519_SPKI_PREFIX.size)
            val publicKey = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(spki))
            val verifier = Signature.getInstance("Ed25519")
            verifier.initVerify(publicKey)
            verifier.update(message)
            verifier.verify(signature)
        } catch (_: Exception) {
            false
        }
    }

    private fun validateContext(
        element: JsonElement?,
        requireVc2Context: Boolean,
    ): LeanVc2VerificationResult.Invalid? {
        if (element == null) {
            return if (requireVc2Context) {
                invalid(
                    LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
                    "Credential '@context' is required and must include '$VC_2_0_CONTEXT'",
                )
            } else {
                null
            }
        }

        val contextUris =
            when (element) {
                is JsonPrimitive -> {
                    if (!element.isString || element.content.isBlank()) {
                        return invalid(
                            LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
                            "Credential '@context' string must not be blank",
                        )
                    }
                    listOf(element.content)
                }
                is JsonArray -> {
                    if (element.isEmpty()) {
                        return invalid(
                            LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
                            "Credential '@context' array must not be empty",
                        )
                    }
                    val uris = mutableListOf<String>()
                    for (item in element) {
                        when (item) {
                            is JsonPrimitive -> {
                                if (!item.isString || item.content.isBlank()) {
                                    return invalid(
                                        LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
                                        "Credential '@context' entries must be non-blank strings or context objects",
                                    )
                                }
                                uris.add(item.content)
                            }
                            is JsonObject -> Unit
                            else ->
                                return invalid(
                                    LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
                                    "Credential '@context' entries must be non-blank strings or context objects",
                                )
                        }
                    }
                    uris
                }
                else ->
                    return invalid(
                        LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
                        "Credential '@context' must be a string or array",
                    )
            }

        if (requireVc2Context && VC_2_0_CONTEXT !in contextUris) {
            return invalid(
                LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
                "Credential '@context' must include '$VC_2_0_CONTEXT'",
            )
        }
        return null
    }

    private fun extractTypes(element: JsonElement?): List<String>? =
        when (element) {
            is JsonPrimitive ->
                if (element.isString && element.content.isNotBlank()) listOf(element.content) else null
            is JsonArray -> {
                if (element.isEmpty()) return null
                val list = ArrayList<String>(element.size)
                for (item in element) {
                    if (item !is JsonPrimitive || !item.isString || item.content.isBlank()) return null
                    list.add(item.content)
                }
                list
            }
            else -> null
        }

    private fun extractIssuer(element: JsonElement?): String? =
        when (element) {
            is JsonPrimitive -> if (element.isString && element.content.isNotBlank()) element.content else null
            is JsonObject -> {
                val idEl = element["id"]
                if (idEl is JsonPrimitive && idEl.isString && idEl.content.isNotBlank()) idEl.content else null
            }
            else -> null
        }

    private fun extractSubject(element: JsonElement?): SubjectExtraction =
        when (element) {
            is JsonObject -> extractSubjectIdFromObject(element)
            is JsonArray -> {
                if (element.isEmpty()) {
                    SubjectExtraction.Failure(
                        invalid(
                            LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
                            "Credential 'credentialSubject' array must not be empty",
                        ),
                    )
                } else {
                    var firstSubjectId: String? = null
                    for ((idx, item) in element.withIndex()) {
                        if (item !is JsonObject) {
                            return SubjectExtraction.Failure(
                                invalid(
                                    LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
                                    "Credential 'credentialSubject' array must contain only JSON objects",
                                ),
                            )
                        }
                        val extracted = extractSubjectIdFromObject(item)
                        if (extracted is SubjectExtraction.Failure) return extracted
                        if (idx == 0) {
                            firstSubjectId = (extracted as SubjectExtraction.Success).subjectId
                        }
                    }
                    SubjectExtraction.Success(firstSubjectId)
                }
            }
            else ->
                SubjectExtraction.Failure(
                    invalid(
                        LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
                        "Credential must contain a 'credentialSubject' object or array of objects",
                    ),
                )
        }

    private fun extractSubjectIdFromObject(subjectObj: JsonObject): SubjectExtraction {
        val idEl = subjectObj["id"] ?: return SubjectExtraction.Success(null)
        if (idEl !is JsonPrimitive || !idEl.isString || idEl.content.isBlank()) {
            return SubjectExtraction.Failure(
                invalid(
                    LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
                    "Credential 'credentialSubject.id' must be a non-blank string when present",
                ),
            )
        }
        return SubjectExtraction.Success(idEl.content)
    }

    private fun extractProofObjects(element: JsonElement?): List<JsonObject>? =
        when (element) {
            is JsonObject -> listOf(element)
            is JsonArray -> {
                if (element.isEmpty()) return null
                val list = ArrayList<JsonObject>(element.size)
                for (item in element) {
                    if (item !is JsonObject) return null
                    list.add(item)
                }
                list
            }
            else -> null
        }

    private fun parseProofMetadata(proofObj: JsonObject): ProofParseResult {
        val type = extractNonBlankString(proofObj["type"])
        if (type != DATA_INTEGRITY_PROOF_TYPE) {
            return ProofParseResult.Failure(
                invalid(
                    LeanVc2VerificationResult.FailureCode.UNSUPPORTED_PROOF,
                    "Unsupported proof type '$type'; expected '$DATA_INTEGRITY_PROOF_TYPE'",
                ),
            )
        }

        val cryptosuite = extractNonBlankString(proofObj["cryptosuite"])
        if (cryptosuite != EDDSA_JCS_2022_CRYPTOSUITE) {
            return ProofParseResult.Failure(
                invalid(
                    LeanVc2VerificationResult.FailureCode.UNSUPPORTED_PROOF,
                    "Unsupported cryptosuite '$cryptosuite'; expected '$EDDSA_JCS_2022_CRYPTOSUITE'",
                ),
            )
        }

        val id =
            if ("id" in proofObj) {
                extractNonBlankString(proofObj["id"])
                    ?: return ProofParseResult.Failure(
                        invalid(
                            LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
                            "Proof 'id' must be a non-blank string when present",
                        ),
                    )
            } else {
                null
            }

        val verificationMethod =
            extractNonBlankString(proofObj["verificationMethod"])
                ?: return ProofParseResult.Failure(
                    invalid(
                        LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
                        "Proof is missing required non-blank string 'verificationMethod'",
                    ),
                )

        val proofPurpose =
            extractNonBlankString(proofObj["proofPurpose"])
                ?: return ProofParseResult.Failure(
                    invalid(
                        LeanVc2VerificationResult.FailureCode.INVALID_PROOF_PURPOSE,
                        "Proof is missing required non-blank string 'proofPurpose'",
                    ),
                )

        val proofValue =
            extractNonBlankString(proofObj["proofValue"])
                ?: return ProofParseResult.Failure(
                    invalid(
                        LeanVc2VerificationResult.FailureCode.INVALID_SIGNATURE,
                        "Proof is missing required non-blank string 'proofValue'",
                    ),
                )

        // Validate optional 'created' timestamp format if present
        when (val created = parseOptionalInstant(proofObj, "created")) {
            is InstantParseResult.Failure -> return ProofParseResult.Failure(created.invalid)
            is InstantParseResult.Success -> Unit
        }

        val expires =
            when (val exp = parseOptionalInstant(proofObj, "expires")) {
                is InstantParseResult.Failure -> return ProofParseResult.Failure(exp.invalid)
                is InstantParseResult.Success -> exp.instant
            }

        val challenge =
            if ("challenge" in proofObj) {
                extractNonBlankString(proofObj["challenge"])
                    ?: return ProofParseResult.Failure(
                        invalid(
                            LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
                            "Proof 'challenge' must be a non-blank string when present",
                        ),
                    )
            } else {
                null
            }

        val domains =
            if ("domain" in proofObj) {
                extractStringOrStringList(proofObj["domain"])
                    ?: return ProofParseResult.Failure(
                        invalid(
                            LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
                            "Proof 'domain' must be a non-blank string or array of non-blank strings",
                        ),
                    )
            } else {
                emptyList()
            }

        val previousProof =
            if ("previousProof" in proofObj) {
                extractStringOrStringList(proofObj["previousProof"])
                    ?: return ProofParseResult.Failure(
                        invalid(
                            LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
                            "Proof 'previousProof' must be a non-blank string or non-empty array of non-blank strings",
                        ),
                    )
            } else {
                emptyList()
            }

        return ProofParseResult.Success(
            ParsedProof(
                id = id,
                verificationMethod = verificationMethod,
                proofPurpose = proofPurpose,
                proofValue = proofValue,
                expires = expires,
                challenge = challenge,
                domains = domains,
                previousProof = previousProof,
                rawObject = proofObj,
            ),
        )
    }

    private fun parseOptionalInstant(
        obj: JsonObject,
        field: String,
    ): InstantParseResult {
        val element = obj[field] ?: return InstantParseResult.Success(null)
        val raw =
            extractNonBlankString(element)
                ?: return InstantParseResult.Failure(
                    invalid(
                        LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
                        "Field '$field' must be an ISO-8601 timestamp string",
                    ),
                )
        return try {
            InstantParseResult.Success(Instant.parse(raw))
        } catch (_: Exception) {
            InstantParseResult.Failure(
                invalid(
                    LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
                    "Field '$field' is not a valid ISO-8601 timestamp: '$raw'",
                ),
            )
        }
    }

    private fun extractNonBlankString(element: JsonElement?): String? =
        if (element is JsonPrimitive && element.isString && element.content.isNotBlank()) {
            element.content
        } else {
            null
        }

    private fun extractStringOrStringList(element: JsonElement?): List<String>? =
        when (element) {
            is JsonPrimitive ->
                if (element.isString && element.content.isNotBlank()) listOf(element.content) else null
            is JsonArray -> {
                if (element.isEmpty()) return null
                val list = ArrayList<String>(element.size)
                for (item in element) {
                    val str = extractNonBlankString(item) ?: return null
                    list.add(str)
                }
                list
            }
            else -> null
        }

    private fun topologicalOrderProofs(proofs: List<ParsedProof>): List<ParsedProof>? {
        if (proofs.size <= 1) {
            val single = proofs.firstOrNull() ?: return proofs
            if (single.previousProof.isNotEmpty()) return null
            return proofs
        }
        val byId = proofs.mapNotNull { p -> p.id?.let { it to p } }.toMap()
        val visited = HashSet<ParsedProof>()
        val visiting = HashSet<ParsedProof>()
        val result = ArrayList<ParsedProof>(proofs.size)

        fun visit(p: ParsedProof): Boolean {
            if (p in visited) return true
            if (p in visiting) return false
            visiting.add(p)
            for (prevId in p.previousProof) {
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

    private fun invalid(
        code: LeanVc2VerificationResult.FailureCode,
        reason: String,
    ): LeanVc2VerificationResult.Invalid = LeanVc2VerificationResult.Invalid(code = code, reason = reason)

    private data class ParsedProof(
        val id: String?,
        val verificationMethod: String,
        val proofPurpose: String,
        val proofValue: String,
        val expires: Instant?,
        val challenge: String?,
        val domains: List<String>,
        val previousProof: List<String>,
        val rawObject: JsonObject,
    )

    private sealed interface SubjectExtraction {
        data class Success(
            val subjectId: String?,
        ) : SubjectExtraction

        data class Failure(
            val invalid: LeanVc2VerificationResult.Invalid,
        ) : SubjectExtraction
    }

    private sealed interface InstantParseResult {
        data class Success(
            val instant: Instant?,
        ) : InstantParseResult

        data class Failure(
            val invalid: LeanVc2VerificationResult.Invalid,
        ) : InstantParseResult
    }

    private sealed interface ProofParseResult {
        data class Success(
            val proof: ParsedProof,
        ) : ProofParseResult

        data class Failure(
            val invalid: LeanVc2VerificationResult.Invalid,
        ) : ProofParseResult
    }

    companion object {
        /** W3C Verifiable Credentials Data Model v2.0 context URI. */
        const val VC_2_0_CONTEXT: String = "https://www.w3.org/ns/credentials/v2"

        /** W3C Data Integrity proof type value. */
        const val DATA_INTEGRITY_PROOF_TYPE: String = "DataIntegrityProof"

        /** W3C Data Integrity EdDSA JCS 2022 cryptosuite identifier. */
        const val EDDSA_JCS_2022_CRYPTOSUITE: String = "eddsa-jcs-2022"

        private const val VERIFIABLE_CREDENTIAL_TYPE = "VerifiableCredential"
        private const val DID_KEY_PREFIX = "did:key:"
        private const val DID_KEY_BASE58_PREFIX = "did:key:z"
        private const val ED25519_PUBLIC_KEY_BYTES = 32
        private const val ED25519_SIGNATURE_BYTES = 64

        /**
         * Fixed 12-byte ASN.1 DER SubjectPublicKeyInfo header for Ed25519 (RFC 8410 §4, OID 1.3.101.112).
         * Concatenating this prefix with a 32-byte raw Ed25519 public key yields a valid X.509 SPKI key
         * accepted directly by JDK `KeyFactory.getInstance("Ed25519")`.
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

        private val json = Json

        private val defaultInstance = LeanVc2EddsaJcsVerifier()

        /**
         * Verifies a serialized JSON W3C Verifiable Credential string using a default verifier instance.
         */
        fun verify(
            credentialJson: String,
            options: LeanVc2VerificationOptions = LeanVc2VerificationOptions(),
        ): LeanVc2VerificationResult = defaultInstance.verify(credentialJson, options)

        /**
         * Verifies a parsed [JsonObject] W3C Verifiable Credential using a default verifier instance.
         */
        fun verify(
            document: JsonObject,
            options: LeanVc2VerificationOptions = LeanVc2VerificationOptions(),
        ): LeanVc2VerificationResult = defaultInstance.verify(document, options)
    }
}
