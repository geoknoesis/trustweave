package org.trustweave.credential.internal

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.util.Base64URL
import com.nimbusds.jwt.SignedJWT
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.slf4j.LoggerFactory
import org.trustweave.core.identifiers.Iri
import org.trustweave.core.identifiers.KeyId
import org.trustweave.credential.format.ProofSuiteId
import org.trustweave.credential.model.vc.CredentialProof
import org.trustweave.credential.model.vc.VerifiablePresentation
import org.trustweave.credential.proof.PresentationNonceStore
import org.trustweave.credential.proof.internal.engines.ProofEngineUtils
import org.trustweave.credential.requests.VerificationOptions
import org.trustweave.credential.results.VerificationResult
import org.trustweave.credential.spi.proof.ProofEngine
import org.trustweave.did.identifiers.Did
import org.trustweave.did.identifiers.VerificationMethodId
import org.trustweave.did.model.VerificationMethod
import org.trustweave.did.resolver.DidResolver
import java.util.Base64
import kotlin.time.Duration.Companion.minutes

// Helper: extract a String field from DataIntegrityProof, LinkedDataProof, JwtProof, CoseProof,
// or SD-JWT Key Binding JWT (challenge -> "nonce", domain -> "aud").
private fun CredentialProof?.proofStringField(field: String): String? =
    when (this) {
        is CredentialProof.DataIntegrityProof ->
            when (field) {
                "challenge" -> challenge ?: additionalProperties[field]?.let { (it as? JsonPrimitive)?.contentOrNull }
                "domain" -> domain ?: additionalProperties[field]?.let { (it as? JsonPrimitive)?.contentOrNull }
                else -> additionalProperties[field]?.let { (it as? JsonPrimitive)?.contentOrNull }
            }
        is CredentialProof.LinkedDataProof ->
            additionalProperties[field]?.let { (it as? JsonPrimitive)?.contentOrNull }
        is CredentialProof.SdJwtVcProof ->
            PresentationVerification.kbJwtBoundField(sdJwtVc, field)
        is CredentialProof.JwtProof ->
            runCatching {
                val claims = SignedJWT.parse(jwt).jwtClaimsSet
                when (field) {
                    "challenge" -> claims.getStringClaim("nonce") ?: claims.getStringClaim("challenge")
                    "domain" -> claims.audience?.firstOrNull() ?: claims.getStringClaim("domain")
                    else -> claims.getStringClaim(field)
                }
            }.getOrNull()
        is CredentialProof.CoseProof ->
            runCatching {
                val parsed =
                    org.trustweave.credential.proof.internal.engines
                        .VcCoseProofEngine()
                        .parseCoseSign1(coseSign1) ?: return@runCatching null
                val obj =
                    kotlinx.serialization.json.Json
                        .parseToJsonElement(String(parsed.payloadBytes, Charsets.UTF_8)) as? JsonObject
                        ?: return@runCatching null
                when (field) {
                    "challenge" ->
                        (obj["nonce"] as? JsonPrimitive)?.contentOrNull
                            ?: (obj["challenge"] as? JsonPrimitive)?.contentOrNull
                    "domain" ->
                        (obj["aud"] as? JsonPrimitive)?.contentOrNull
                            ?: (obj["domain"] as? JsonPrimitive)?.contentOrNull
                    else -> (obj[field] as? JsonPrimitive)?.contentOrNull
                }
            }.getOrNull()
        else -> null
    }

/**
 * Presentation verification utilities.
 *
 * Extracted from DefaultCredentialService to improve maintainability and testability.
 */
internal object PresentationVerification {
    private val logger = LoggerFactory.getLogger(PresentationVerification::class.java)

    /**
     * Key under [VerificationOptions.additionalOptions] carrying the maximum accepted age
     * of an SD-JWT Key Binding JWT, as a [kotlin.time.Duration].
     *
     * A KB-JWT proves *fresh* possession of the holder's key; an arbitrarily old `iat`
     * would let a captured presentation be replayed indefinitely (subject only to the
     * nonce policy of the verifier). When the option is absent,
     * [DEFAULT_KB_JWT_MAX_AGE] (two minutes) applies. The verifier's `clockSkewTolerance`
     * is added on top of the max age. Within that window the nonce is the only replay defence,
     * so verifiers that cannot tolerate any replay should also supply a
     * [org.trustweave.credential.proof.PresentationNonceStore].
     *
     * Example: `VerificationOptions(additionalOptions = mapOf("kbJwtMaxAge" to 5.minutes))`
     */
    const val KB_JWT_MAX_AGE_OPTION = "kbJwtMaxAge"

    /** Default maximum accepted age of a KB-JWT `iat` (see [KB_JWT_MAX_AGE_OPTION]). */
    val DEFAULT_KB_JWT_MAX_AGE: kotlin.time.Duration = 2.minutes

    /**
     * Verify challenge if required.
     *
     * @param presentation The presentation to verify
     * @param options Verification options
     * @return VerificationResult.Invalid if challenge verification fails, null if valid
     */
    fun verifyChallenge(
        presentation: VerifiablePresentation,
        options: VerificationOptions,
    ): VerificationResult.Invalid.InvalidProof? {
        if (!options.shouldVerifyChallenge) {
            return null
        }

        if (options.expectedChallenge == null) {
            return VerificationResult.Invalid.InvalidProof(
                credential = presentation.verifiableCredential.first(),
                reason = "verifyChallenge is enabled but no expectedChallenge was provided",
                errors = listOf("verifyChallenge requires expectedChallenge to be set"),
            )
        }

        // Per W3C VP spec, challenge must be inside the proof, not the outer envelope.
        val proofChallenge = presentation.proof.proofStringField("challenge")
        if (proofChallenge != options.expectedChallenge) {
            return VerificationResult.Invalid.InvalidProof(
                credential = presentation.verifiableCredential.first(),
                reason = "Challenge mismatch",
                errors =
                    listOf(
                        "Expected challenge '${options.expectedChallenge}', " +
                            "but got '$proofChallenge'",
                    ),
            )
        }

        return null
    }

    /**
     * Verify domain if required.
     *
     * @param presentation The presentation to verify
     * @param options Verification options
     * @return VerificationResult.Invalid if domain verification fails, null if valid
     */
    fun verifyDomain(
        presentation: VerifiablePresentation,
        options: VerificationOptions,
    ): VerificationResult.Invalid.InvalidProof? {
        if (!options.shouldVerifyDomain) {
            return null
        }

        if (options.expectedDomain == null) {
            return VerificationResult.Invalid.InvalidProof(
                credential = presentation.verifiableCredential.first(),
                reason = "verifyDomain is enabled but no expectedDomain was provided",
                errors = listOf("verifyDomain requires expectedDomain to be set"),
            )
        }

        // Per W3C VP spec, domain must be inside the proof, not the outer envelope.
        val proofDomain = presentation.proof.proofStringField("domain")
        if (proofDomain != options.expectedDomain) {
            return VerificationResult.Invalid.InvalidProof(
                credential = presentation.verifiableCredential.first(),
                reason = "Domain mismatch",
                errors =
                    listOf(
                        "Expected domain '${options.expectedDomain}', " +
                            "but got '$proofDomain'",
                    ),
            )
        }

        return null
    }

    /**
     * Verify presentation proof format is supported.
     *
     * @param proofFormat The proof format
     * @param engines Available proof engines
     * @param presentation The presentation (for error context)
     * @return VerificationResult.Invalid if format not supported, null if supported
     */
    fun verifyProofFormatSupported(
        proofFormat: ProofSuiteId,
        engines: Map<ProofSuiteId, ProofEngine>,
        presentation: VerifiablePresentation,
    ): VerificationResult.Invalid.UnsupportedFormat? {
        if (engines[proofFormat] == null) {
            return VerificationResult.Invalid.UnsupportedFormat(
                credential = presentation.verifiableCredential.first(),
                format = proofFormat,
                errors =
                    listOf(
                        "Presentation proof format '${proofFormat.value}' is not supported. " +
                            "Supported formats: ${engines.keys.map { it.value }}",
                    ),
            )
        }
        return null
    }

    /**
     * Resolve verification method for presentation proof.
     *
     * Enforces proof purpose for presentations:
     * 1. The proof's declared `proofPurpose` must be `authentication`.
     * 2. The verification method must be referenced in the `authentication` relationship
     *    array of the holder's DID document (a key listed only under, e.g., `keyAgreement`
     *    is rejected).
     *
     * @param holderIri The holder IRI
     * @param verificationMethodId The verification method ID
     * @param didResolver DID resolver
     * @param declaredProofPurpose The `proofPurpose` declared by the presentation proof
     * @return VerificationMethod if resolved and authorized, null otherwise
     */
    suspend fun resolvePresentationProofVerificationMethod(
        holderIri: Iri,
        verificationMethodId: String,
        didResolver: DidResolver,
        declaredProofPurpose: String,
    ): VerificationMethod? {
        if (!holderIri.isDid) {
            return null
        }

        val expectedPurpose = CredentialConstants.ProofPurposes.AUTHENTICATION
        if (declaredProofPurpose != expectedPurpose) {
            logger.warn(
                "Presentation proof purpose '{}' rejected; expected '{}'",
                declaredProofPurpose,
                expectedPurpose,
            )
            return null
        }

        return ProofEngineUtils.resolveVerificationMethod(
            issuerIri = holderIri,
            verificationMethodId = verificationMethodId,
            didResolver = didResolver,
            expectedProofPurpose = expectedPurpose,
        )
    }

    /**
     * Verify presentation signature.
     *
     * Validates the cryptographic signature on a verifiable presentation.
     * Currently only supports Ed25519Signature2020 proof suite.
     *
     * Per the W3C Data Integrity specification, the verified payload is
     * `SHA-256(canonical proof options) || SHA-256(canonical presentation document)`,
     * where the proof options are the proof node without `proofValue`/`jws`. This binds
     * `challenge`, `domain`, `created`, `proofPurpose` and `verificationMethod` to the
     * signature, so a captured presentation cannot be replayed with a rewritten challenge.
     *
     * **Security Considerations:**
     * - Fail-closed: any canonicalization error yields `false`
     * - Uses constant-time operations where possible (Java Signature API)
     * - Canonicalization enforces document size limits (DoS protection)
     *
     * @param vpDocument The presentation document as JSON (without the proof node)
     * @param proof The presentation's Linked Data Proof
     * @param verificationMethod Verification method containing the public key
     * @return true if signature is valid, false otherwise
     */
    fun verifyPresentationSignature(
        vpDocument: JsonObject,
        proof: CredentialProof.LinkedDataProof,
        verificationMethod: VerificationMethod,
    ): Boolean {
        // Input validation
        if (proof.proofValue.isBlank()) {
            return false
        }

        // Support Ed25519Signature2020 and W3C Data Integrity 1.0 (DataIntegrityProof / eddsa-rdfc-2022)
        when (proof.type) {
            CredentialConstants.ProofTypes.ED25519_SIGNATURE_2020 -> {}
            CredentialConstants.ProofTypes.BBS_2023 -> {
                val cryptosuite =
                    (proof.additionalProperties["cryptosuite"] as? JsonPrimitive)
                        ?.takeIf { it.isString }
                        ?.content
                if (cryptosuite != "eddsa-rdfc-2022") {
                    return false
                }
            }
            else -> return false
        }

        val payload =
            try {
                val canonical = JsonLdUtils.canonicalizeDocument(vpDocument)
                val proofOptionsDocument =
                    ProofEngineUtils.buildProofOptionsDocument(
                        context = extractContexts(vpDocument),
                        proofType = proof.type,
                        created = proof.created.toString(),
                        verificationMethod = proof.verificationMethod,
                        proofPurpose = proof.proofPurpose,
                        additionalProperties = proof.additionalProperties,
                    )
                val canonicalProofOptions = JsonLdUtils.canonicalizeDocument(proofOptionsDocument)
                ProofEngineUtils.composeDataIntegrityPayload(canonicalProofOptions, canonical)
            } catch (e: Exception) {
                // Fail closed: a presentation that cannot be canonicalized cannot be verified.
                logger.warn("Presentation canonicalization failed during proof verification: {}", e.message)
                return false
            }

        return try {
            // Extract public key from verification method
            val publicKey = ProofEngineUtils.extractPublicKey(verificationMethod) ?: return false

            // Decode signature: multibase base58-btc ('z', spec form) / base64url ('u'),
            // with legacy raw base64url accepted for backward compatibility.
            val signatureBytes =
                ProofEngineUtils.decodeEd25519ProofValue(proof.proofValue)
                    ?: return false

            // Validate signature length (Ed25519 signatures are always 64 bytes)
            if (signatureBytes.size != SecurityConstants.ED25519_SIGNATURE_LENGTH_BYTES) {
                return false
            }

            // Verify Ed25519 signature using Java Security API
            // Note: Java's Signature API uses constant-time operations internally
            val signature = java.security.Signature.getInstance("Ed25519")
            signature.initVerify(publicKey)
            signature.update(payload)
            signature.verify(signatureBytes)
        } catch (e: java.security.InvalidKeyException) {
            // Invalid public key format
            false
        } catch (e: java.security.SignatureException) {
            // Signature verification failure
            false
        } catch (e: Exception) {
            // Other errors (e.g., unsupported algorithm)
            false
        }
    }

    // ---------------------------------------------------------------------------------
    // SD-JWT-VC Key Binding JWT (KB-JWT) verification
    // ---------------------------------------------------------------------------------

    /**
     * Extract the Key Binding JWT from a compact SD-JWT
     * (`<Issuer-signed JWT>~<Disclosure 1>~...~<KB-JWT>`), or null when absent.
     */
    fun extractKbJwt(compactSdJwt: String): String? {
        if (!compactSdJwt.contains('~')) return null
        return compactSdJwt.substringAfterLast('~').takeIf { it.isNotBlank() }
    }

    /**
     * Read a presentation-binding field from the KB-JWT of a compact SD-JWT.
     *
     * Maps the generic field names used by [verifyChallenge]/[verifyDomain] onto the
     * KB-JWT claim names mirrored from creation: `challenge` -> `nonce`, `domain` -> `aud`.
     *
     * Note: callers must verify the KB-JWT signature first ([verifySdJwtKeyBinding]);
     * this helper only reads claims.
     */
    fun kbJwtBoundField(
        compactSdJwt: String,
        field: String,
    ): String? {
        val kbJwtString = extractKbJwt(compactSdJwt) ?: return null
        return try {
            val claims = SignedJWT.parse(kbJwtString).jwtClaimsSet
            when (field) {
                "challenge" -> claims.getStringClaim("nonce")
                "domain" -> claims.audience?.firstOrNull()
                else -> null
            }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Verify the Key Binding JWT of an SD-JWT-VC presentation.
     *
     * Mirrors what `SdJwtProofEngine.buildKbJwt` produces:
     * - header: `alg=EdDSA`, `typ=kb+jwt`, `kid` referencing the holder's key
     * - claims: `iat`, `nonce` (the challenge), `sd_hash` (SHA-256 over the presented
     *   compact SD-JWT without the KB-JWT), optional `aud` (the domain)
     *
     * **Holder binding (`cnf`, RFC 7800 / SD-JWT VC) — enforced unconditionally:**
     * the authoritative holder identity comes from the `cnf` claim inside the
     * issuer-signed JWTs of the *presented credentials* (whose issuer signatures were
     * verified during the per-credential verification pass) — NOT from the unsigned,
     * attacker-rewritable presentation envelope. When any presented SD-JWT credential
     * carries `cnf`:
     * - all `cnf` bindings must designate a single DID (kid-style),
     * - the envelope `holder` must equal that DID (mismatch is rejected),
     * - the KB-JWT must be signed by an authentication-authorized key of that DID
     *   (and, when `cnf.kid` names a specific verification method, by exactly that
     *   method).
     * This is independent of [VerificationOptions.enforceHolderBinding]. A `cnf` claim
     * that is present but cannot be enforced (e.g. JWK-only `cnf`, non-DID kid) fails
     * closed. Only when **no** presented credential carries `cnf` (legacy credentials
     * issued before cnf support, or credentials without a holder DID) does verification
     * fall back to the weaker envelope-holder binding, where the `holder` field itself
     * selects the DID the KB-JWT is checked against.
     *
     * Checks performed here (fail-closed):
     * 1. KB-JWT present and parseable, with `typ` of `kb+jwt`
     * 2. The presentation-level compact SD-JWT carries the same issuer-signed JWT as
     *    the first presented credential (prevents substituting an unverified token)
     * 3. `cnf` holder binding as described above; signature verifies against a key of
     *    the bound DID (or, cnf-less, of the envelope holder) that is authorized for
     *    the `authentication` verification relationship
     * 4. `sd_hash` matches the presented token (binds the KB-JWT to exactly these
     *    disclosures — no mix-and-match)
     * 5. `iat` present, not in the future beyond the clock-skew tolerance, and fresh
     *
     * `nonce`/`aud` are checked against the verifier's expected challenge/domain by
     * [verifyChallenge]/[verifyDomain] via [kbJwtBoundField] (options-driven).
     *
     * @return null when the key binding is valid, otherwise the failure result
     */
    suspend fun verifySdJwtKeyBinding(
        presentation: VerifiablePresentation,
        proof: CredentialProof.SdJwtVcProof,
        options: VerificationOptions,
        didResolver: DidResolver,
    ): VerificationResult.Invalid.InvalidProof? {
        val firstCredential = presentation.verifiableCredential.first()
        val compactSdJwt = proof.sdJwtVc

        val kbJwtString =
            extractKbJwt(compactSdJwt)
                ?: return VerificationResult.Invalid.InvalidProof(
                    credential = firstCredential,
                    reason = "SD-JWT-VC presentation proof is missing the Key Binding JWT",
                    errors =
                        listOf(
                            "Presentation proof verification requires a KB-JWT appended to the compact SD-JWT",
                        ),
                )

        val holderIri = presentation.holder

        val kbJwt =
            try {
                SignedJWT.parse(kbJwtString)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                return VerificationResult.Invalid.InvalidProof(
                    credential = firstCredential,
                    reason = "Key Binding JWT could not be parsed",
                    errors = listOf("Malformed KB-JWT: ${e.message}"),
                )
            }

        if (kbJwt.header.type?.toString() != "kb+jwt") {
            return VerificationResult.Invalid.InvalidProof(
                credential = firstCredential,
                reason = "Key Binding JWT 'typ' header must be 'kb+jwt'",
                errors = listOf("Unexpected KB-JWT typ: ${kbJwt.header.type}"),
            )
        }

        // The presentation-level token must carry the SAME issuer-signed JWT as the first
        // presented credential — that credential's issuer signature was verified in the
        // per-credential pass, so this ties the KB-JWT (and any cnf claim) to verified,
        // issuer-signed data instead of an attacker-substituted token.
        val firstCredentialJwt =
            (firstCredential.proof as? CredentialProof.SdJwtVcProof)
                ?.sdJwtVc
                ?.substringBefore("~")
        if (firstCredentialJwt == null || firstCredentialJwt != compactSdJwt.substringBefore("~")) {
            return VerificationResult.Invalid.InvalidProof(
                credential = firstCredential,
                reason =
                    "Presentation proof SD-JWT does not match the presented credential's " +
                        "issuer-signed JWT (possible token substitution)",
                errors =
                    listOf(
                        "The issuer-signed JWT in the presentation proof must be identical to the " +
                            "first presented credential's issuer-signed JWT",
                    ),
            )
        }

        // --- cnf-based holder binding (RFC 7800 / SD-JWT VC) --------------------------------
        // Collect cnf bindings from the issuer-signed JWTs of ALL presented SD-JWT
        // credentials. These JWTs are issuer-signed and were signature-verified during the
        // per-credential verification pass, so cnf is trustworthy; the envelope holder is not.
        val cnfBindings =
            presentation.verifiableCredential.mapNotNull { credential ->
                (credential.proof as? CredentialProof.SdJwtVcProof)
                    ?.let { extractCnfBinding(it.sdJwtVc) }
            }
        cnfBindings.filterIsInstance<CnfBinding.Unsupported>().firstOrNull()?.let { unsupported ->
            // cnf is present but cannot be enforced — fail closed instead of silently
            // downgrading to the weaker envelope-holder binding.
            return VerificationResult.Invalid.InvalidProof(
                credential = firstCredential,
                reason =
                    "A presented credential carries a 'cnf' holder binding that cannot be " +
                        "enforced: ${unsupported.detail}",
                errors =
                    listOf(
                        "Unsupported cnf binding (only kid-style DID or jwk bindings are supported): " +
                            unsupported.detail,
                    ),
            )
        }
        // The KB-JWT's sd_hash covers only the presentation-level token, i.e. the FIRST credential.
        // Any further SD-JWT credential is not covered by it, so it is only acceptable when its own
        // issuer-signed cnf binds it to the (single, checked below) holder. A cnf-less extra would be
        // a bearer credential carried along by someone else's key binding.
        presentation.verifiableCredential.drop(1).forEach { extra ->
            val extraProof = extra.proof as? CredentialProof.SdJwtVcProof ?: return@forEach
            if (extractCnfBinding(extraProof.sdJwtVc) == null) {
                return VerificationResult.Invalid.InvalidProof(
                    credential = extra,
                    reason =
                        "A presented SD-JWT credential beyond the first carries no 'cnf' holder binding, " +
                            "so the Key Binding JWT (which covers only the first credential) does not bind it",
                    errors =
                        listOf(
                            "Additional SD-JWT credentials must be bound to the holder by an issuer-signed cnf claim",
                        ),
                )
            }
        }
        val cnfKids = cnfBindings.filterIsInstance<CnfBinding.Kid>().map { it.kid }.distinct()
        val cnfJwks = cnfBindings.filterIsInstance<CnfBinding.Jwk>().map { it.jwk }.distinct()
        if ((cnfKids.isNotEmpty() && cnfJwks.isNotEmpty()) || cnfKids.size > 1 || cnfJwks.size > 1) {
            return VerificationResult.Invalid.InvalidProof(
                credential = firstCredential,
                reason = "Presented credentials carry conflicting 'cnf' holder bindings",
                errors =
                    listOf(
                        "All presented SD-JWT credentials must be bound to the same holder; " +
                            "found cnf kids: $cnfKids, cnf jwks: ${cnfJwks.size}",
                    ),
            )
        }
        val cnfKid = cnfKids.singleOrNull()
        val cnfJwk = cnfJwks.singleOrNull()

        val verificationMethod: VerificationMethod =
            if (cnfJwk != null) {
                // JWK-only cnf.jwk holder binding (RFC 7800 §3.2 / SD-JWT VC): construct a
                // synthetic VerificationMethod directly from the issuer-signed cnf.jwk so the
                // KB-JWT signature is verified against the exact issuer-bound holder public key.
                val syntheticDid = if (holderIri?.isDid == true) Did(holderIri.value) else Did("did:jwk:cnf")
                VerificationMethod(
                    id = VerificationMethodId(syntheticDid, KeyId("cnf-jwk")),
                    type = "JsonWebKey2020",
                    controller = syntheticDid,
                    publicKeyJwk = cnfJwk,
                )
            } else {
                if (holderIri != null && !holderIri.isDid) {
                    return VerificationResult.Invalid.InvalidProof(
                        credential = firstCredential,
                        reason = "Presentation holder '${holderIri.value}' is not a DID",
                        errors = listOf("Non-DID holder IRI cannot be verified: ${holderIri.value}"),
                    )
                }
                val cnfDid = cnfKid?.substringBefore('#')
                if (cnfDid != null && holderIri != null && holderIri.value != cnfDid) {
                    return VerificationResult.Invalid.InvalidProof(
                        credential = firstCredential,
                        reason =
                            "Presentation holder '${holderIri.value}' does not match the " +
                                "issuer-signed 'cnf' holder binding '$cnfDid'",
                        errors =
                            listOf(
                                "Envelope holder must equal the cnf-designated DID; the holder field is " +
                                    "unsigned and cannot re-bind a cnf-bound credential",
                            ),
                    )
                }

                // The KB-JWT must be signed by a key authorized for authentication on the BOUND
                // DID: the cnf-designated DID when present (authoritative, issuer-signed), else —
                // for legacy cnf-less credentials only — the declared envelope holder.
                val bindingIri =
                    cnfDid?.let { Iri(it) }
                        ?: holderIri
                        ?: return VerificationResult.Invalid.InvalidProof(
                            credential = firstCredential,
                            reason = "Cannot verify KB-JWT: presentation has neither cnf binding nor holder DID",
                            errors = listOf("Missing holder binding for KB-JWT verification"),
                        )
                val resolved =
                    ProofEngineUtils.resolveVerificationMethod(
                        issuerIri = bindingIri,
                        verificationMethodId = kbJwt.header.keyID,
                        didResolver = didResolver,
                        expectedProofPurpose = CredentialConstants.ProofPurposes.AUTHENTICATION,
                    ) ?: return VerificationResult.Invalid.InvalidProof(
                        credential = firstCredential,
                        reason =
                            "Could not resolve a verification method for the KB-JWT key " +
                                "'${kbJwt.header.keyID}', or the key is not authorized for 'authentication' " +
                                "on the bound holder '${bindingIri.value}'" +
                                if (cnfDid != null) " (cnf-designated)" else "",
                        errors = listOf("KB-JWT key does not belong to the bound presentation holder"),
                    )

                // When cnf names a specific verification method (kid with a fragment), the KB-JWT
                // must be signed by exactly that method, not merely any key of the same DID.
                if (cnfKid != null && cnfKid.contains('#') && resolved.id.value != cnfKid) {
                    return VerificationResult.Invalid.InvalidProof(
                        credential = firstCredential,
                        reason =
                            "KB-JWT key '${resolved.id.value}' is not the cnf-designated " +
                                "verification method '$cnfKid'",
                        errors =
                            listOf(
                                "cnf.kid designates a specific verification method; the KB-JWT " +
                                    "must be signed by that method",
                            ),
                    )
                }
                resolved
            }

        if (!ProofEngineUtils.verifyMultiAlgJws(kbJwt, verificationMethod)) {
            return VerificationResult.Invalid.InvalidProof(
                credential = firstCredential,
                reason = "Key Binding JWT signature verification failed",
                errors = listOf("Invalid signature on KB-JWT"),
            )
        }

        val claims = kbJwt.jwtClaimsSet

        // sd_hash binds the KB-JWT to exactly the presented disclosures.
        val presentedPart = compactSdJwt.substringBeforeLast("~") + "~"
        val expectedSdHash =
            Base64.getUrlEncoder().withoutPadding().encodeToString(
                java.security.MessageDigest
                    .getInstance("SHA-256")
                    .digest(presentedPart.toByteArray(Charsets.UTF_8)),
            )
        val sdHash =
            try {
                claims.getStringClaim("sd_hash")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                null
            }
        if (sdHash == null || sdHash != expectedSdHash) {
            return VerificationResult.Invalid.InvalidProof(
                credential = firstCredential,
                reason = "Key Binding JWT sd_hash does not match the presented SD-JWT",
                errors = listOf("KB-JWT sd_hash mismatch (disclosures may have been altered)"),
            )
        }

        // The disclosures sd_hash covers are the segments of the presentation token; the credential's
        // `disclosures` field is what per-credential verification actually evaluated. They must be the
        // same set, otherwise the holder's signature does not vouch for what is being disclosed.
        val signedDisclosures =
            compactSdJwt
                .split("~")
                .drop(1)
                .dropLast(1)
                .filter { it.isNotEmpty() }
                .sorted()
        val evaluatedDisclosures =
            ((firstCredential.proof as? CredentialProof.SdJwtVcProof)?.disclosures ?: emptyList()).sorted()
        if (signedDisclosures != evaluatedDisclosures) {
            return VerificationResult.Invalid.InvalidProof(
                credential = firstCredential,
                reason = "Key Binding JWT does not cover the credential's disclosures",
                errors =
                    listOf(
                        "The disclosures in the sd_hash-covered presentation token differ from the " +
                            "credential's disclosures (${signedDisclosures.size} vs ${evaluatedDisclosures.size})",
                    ),
            )
        }

        // iat must be present and not in the future (beyond clock-skew tolerance).
        val issuedAt =
            claims.issueTime
                ?: return VerificationResult.Invalid.InvalidProof(
                    credential = firstCredential,
                    reason = "Key Binding JWT is missing the 'iat' claim",
                    errors = listOf("KB-JWT iat is required"),
                )
        val iatInstant = kotlin.time.Instant.fromEpochMilliseconds(issuedAt.time)
        val now =
            kotlin.time.Clock.System
                .now()
        if (iatInstant > now.plus(options.clockSkewTolerance)) {
            return VerificationResult.Invalid.InvalidProof(
                credential = firstCredential,
                reason = "Key Binding JWT 'iat' is in the future",
                errors =
                    listOf(
                        "KB-JWT iat $iatInstant is later than $now plus ${options.clockSkewTolerance} skew",
                    ),
            )
        }

        // iat must also be fresh: an old-but-valid KB-JWT is a replay vector. The max age
        // is configurable via the KB_JWT_MAX_AGE_OPTION additional option (default
        // DEFAULT_KB_JWT_MAX_AGE), with clockSkewTolerance added on top.
        val maxAge = kbJwtMaxAge(options)
        if (iatInstant < now.minus(maxAge).minus(options.clockSkewTolerance)) {
            return VerificationResult.Invalid.InvalidProof(
                credential = firstCredential,
                reason = "Key Binding JWT 'iat' is too old (max age $maxAge)",
                errors =
                    listOf(
                        "KB-JWT iat $iatInstant is older than $now minus $maxAge max age " +
                            "and ${options.clockSkewTolerance} skew; the presentation may be a replay. " +
                            "Verifiers can tune this via VerificationOptions.additionalOptions" +
                            "[\"$KB_JWT_MAX_AGE_OPTION\"]",
                    ),
            )
        }

        return null
    }

    /**
     * Verifies a Key Binding JWT signature across `EdDSA`, `ES256`, `ES384`, and `ES512`,
     * enforcing strict `kty`/`crv` <-> `alg` agreement (fail-closed on any mismatch or
     * unsupported algorithm).
     */
    private fun verifyKbJwtSignature(
        signedJwt: SignedJWT,
        verificationMethod: VerificationMethod,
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
        verificationMethod: VerificationMethod,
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

    /**
     * The `cnf` (confirmation, RFC 7800) holder binding carried by an issuer-signed
     * SD-JWT, as interpreted by this verifier.
     */
    internal sealed interface CnfBinding {
        /** kid-style binding: `{"cnf": {"kid": "<DID or DID-URL verification method>"}}`. */
        data class Kid(
            val kid: String,
        ) : CnfBinding

        /** JWK-only binding: `{"cnf": {"jwk": { ... }}}` (RFC 7800 §3.2 / SD-JWT VC). */
        data class Jwk(
            val jwk: Map<String, Any?>,
        ) : CnfBinding

        /** `cnf` is present but in a form this verifier cannot enforce — fail closed. */
        data class Unsupported(
            val detail: String,
        ) : CnfBinding
    }

    /**
     * Extract the `cnf` holder binding from the issuer-signed JWT (first `~`-separated
     * segment) of a compact SD-JWT.
     *
     * Returns:
     * - `null` when the JWT carries no `cnf` claim (legacy / holder-less credential),
     * - [CnfBinding.Kid] for a kid-style binding to a DID (or DID-URL verification method),
     * - [CnfBinding.Jwk] for a JWK-only binding carrying a public JWK object,
     * - [CnfBinding.Unsupported] when `cnf` is present but malformed or its `kid` is not a
     *   DID — callers must fail closed rather than ignore the binding.
     *
     * Callers must only trust the result for SD-JWTs whose issuer signature has already
     * been verified.
     */
    internal fun extractCnfBinding(compactSdJwt: String): CnfBinding? {
        val claims =
            try {
                SignedJWT.parse(compactSdJwt.substringBefore("~")).jwtClaimsSet
            } catch (e: Exception) {
                return null
            }
        if (claims.getClaim("cnf") == null) return null
        val cnf =
            try {
                claims.getJSONObjectClaim("cnf")
            } catch (e: Exception) {
                return CnfBinding.Unsupported("cnf claim is not a JSON object")
            } ?: return CnfBinding.Unsupported("cnf claim is not a JSON object")
        val kid = cnf["kid"] as? String
        if (kid != null) {
            if (!kid.substringBefore('#').startsWith("did:")) {
                return CnfBinding.Unsupported("cnf.kid '$kid' is not a DID or DID-URL")
            }
            return CnfBinding.Kid(kid)
        }
        val jwkRaw = cnf["jwk"] as? Map<*, *>
        if (jwkRaw != null) {
            val jwkMap =
                jwkRaw.entries
                    .mapNotNull { (k, v) -> if (k is String) k to v else null }
                    .toMap()
            val kty = jwkMap["kty"] as? String
            if (kty.isNullOrBlank()) {
                return CnfBinding.Unsupported("cnf.jwk is missing required string 'kty' member")
            }
            return CnfBinding.Jwk(jwkMap)
        }
        return CnfBinding.Unsupported(
            "cnf carries neither a string 'kid' nor an object 'jwk' member (members present: ${cnf.keys.sorted()})",
        )
    }

    /**
     * Format-agnostic `cnf` holder binding for presentations: every presented SD-JWT
     * credential whose (issuer-signed, already signature-verified) JWT carries a `cnf`
     * binding must be presented by the cnf-designated DID — i.e. the presentation
     * `holder` must equal the cnf DID.
     */
    fun verifyCnfHolderBinding(presentation: VerifiablePresentation): VerificationResult.Invalid.InvalidProof? {
        val firstCredential = presentation.verifiableCredential.first()
        for (credential in presentation.verifiableCredential) {
            val proof = credential.proof as? CredentialProof.SdJwtVcProof ?: continue
            when (val binding = extractCnfBinding(proof.sdJwtVc)) {
                null -> {}
                is CnfBinding.Unsupported -> return VerificationResult.Invalid.InvalidProof(
                    credential = firstCredential,
                    reason =
                        "A presented credential carries a 'cnf' holder binding that cannot " +
                            "be enforced: ${binding.detail}",
                    errors =
                        listOf(
                            "Unsupported cnf binding (only kid-style DID or jwk bindings are supported): " +
                                binding.detail,
                        ),
                )
                is CnfBinding.Jwk -> {
                    // For SD-JWT presentations, verifySdJwtKeyBinding directly verifies the
                    // KB-JWT signature against cnf.jwk. Non-SD-JWT presentation proofs (e.g. LD
                    // proofs) cannot prove possession of an embedded JWK key, so fail closed.
                    if (presentation.proof !is CredentialProof.SdJwtVcProof) {
                        return VerificationResult.Invalid.InvalidProof(
                            credential = firstCredential,
                            reason =
                                "A presented credential carries a JWK-only 'cnf.jwk' holder binding " +
                                    "which can only be verified with an SD-JWT Key Binding JWT",
                            errors =
                                listOf(
                                    "JWK-only cnf.jwk credentials require an SD-JWT KB-JWT presentation proof",
                                ),
                        )
                    }
                }
                is CnfBinding.Kid -> {
                    val cnfDid = binding.kid.substringBefore('#')
                    val holderVal = presentation.holder?.value
                    if (holderVal != cnfDid) {
                        return VerificationResult.Invalid.InvalidProof(
                            credential = firstCredential,
                            reason =
                                "Presentation holder '$holderVal' does not " +
                                    "match the issuer-signed 'cnf' holder binding '$cnfDid' of a " +
                                    "presented credential",
                            errors =
                                listOf(
                                    "cnf-bound credentials may only be presented by the cnf-designated " +
                                        "DID, regardless of the presentation proof format",
                                ),
                        )
                    }
                }
            }
        }
        return null
    }

    /**
     * Resolve the effective KB-JWT max age from [options]: the
     * [KB_JWT_MAX_AGE_OPTION] additional option when it carries a positive
     * [kotlin.time.Duration], otherwise [DEFAULT_KB_JWT_MAX_AGE].
     *
     * A present-but-invalid value (wrong type, or zero/negative) throws instead of
     * silently falling back: a verifier intending a stricter policy must not be
     * weakened to the default without noticing.
     */
    internal fun kbJwtMaxAge(options: VerificationOptions): kotlin.time.Duration {
        val raw = options.additionalOptions[KB_JWT_MAX_AGE_OPTION] ?: return DEFAULT_KB_JWT_MAX_AGE
        val configured =
            raw as? kotlin.time.Duration
                ?: throw IllegalArgumentException(
                    "Verification option '$KB_JWT_MAX_AGE_OPTION' must be a kotlin.time.Duration, " +
                        "got ${raw::class.simpleName}",
                )
        require(configured.isPositive()) {
            "Verification option '$KB_JWT_MAX_AGE_OPTION' must be positive, got $configured"
        }
        return configured
    }

    /**
     * Single-use enforcement of the SD-JWT KB-JWT `nonce` when the verifier configured a
     * [PresentationNonceStore] under [PresentationNonceStore.OPTION_KEY]; a no-op otherwise.
     *
     * Call it only after every other presentation check has passed, so a request that is rejected
     * for another reason cannot consume a nonce. Supported for SD-JWT-VC (KB-JWT `nonce`) and Linked
     * Data proofs (`challenge`); for any other proof type the result is Invalid, because the replay
     * guard the verifier asked for cannot be honoured. The key handed to the store is scoped by
     * (verifier scope or expected domain, nonce), see [PresentationNonceStore.SCOPE_OPTION_KEY].
     * A full or failing store yields an Invalid result instead of an exception.
     *
     * @return null when no store is configured or the nonce was fresh, otherwise the failure
     */
    suspend fun consumeKbJwtNonce(
        presentation: VerifiablePresentation,
        options: VerificationOptions,
    ): VerificationResult.Invalid.InvalidProof? {
        val raw = options.additionalOptions[PresentationNonceStore.OPTION_KEY] ?: return null
        val credential = presentation.verifiableCredential.first()
        val store =
            raw as? PresentationNonceStore
                ?: return VerificationResult.Invalid.InvalidProof(
                    credential = credential,
                    reason = "Verification option '${PresentationNonceStore.OPTION_KEY}' is not a PresentationNonceStore",
                    errors = listOf("Got ${raw::class.simpleName}; refusing to verify without the requested replay guard"),
                )
        val proof = presentation.proof
        if (proof !is CredentialProof.SdJwtVcProof && proof !is CredentialProof.LinkedDataProof) {
            // A store was requested but this proof type exposes no verified nonce: refuse rather than
            // silently skipping the replay guard the verifier asked for.
            return VerificationResult.Invalid.InvalidProof(
                credential = credential,
                reason = "A nonce store is configured but the presentation proof type cannot honour it",
                errors =
                    listOf(
                        "Single-use nonce enforcement supports SD-JWT-VC (KB-JWT nonce) and Linked Data " +
                            "proofs (challenge); got ${proof?.let { it::class.simpleName } ?: "no proof"}",
                    ),
            )
        }
        val nonce =
            proof.proofStringField("challenge")?.takeIf { it.isNotBlank() }
                ?: return VerificationResult.Invalid.InvalidProof(
                    credential = credential,
                    reason = "Presentation proof carries no nonce/challenge but a nonce store is configured",
                    errors = listOf("A single-use nonce store requires every presentation proof to carry a non-blank nonce"),
                )
        // Scope by verifier-trusted context so one verifier's nonce cannot collide with (or be
        // burned by) another audience's. Only verifier-supplied values are used; the presented
        // `aud`/`domain` is attacker-controlled when it is not being enforced.
        val scope =
            (options.additionalOptions[PresentationNonceStore.SCOPE_OPTION_KEY] as? String)
                ?: options.expectedDomain
                ?: ""
        val scopedKey = "${scope.length}:$scope:$nonce"
        val fresh =
            try {
                store.consume(scopedKey)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: IllegalStateException) {
                logger.warn("Presentation nonce store refused a new nonce: {}", e.message)
                return VerificationResult.Invalid.InvalidProof(
                    credential = credential,
                    reason = "Presentation nonce store is exhausted; the nonce cannot be recorded",
                    errors = listOf(e.message ?: "nonce store exhausted"),
                )
            } catch (e: Exception) {
                logger.error("Presentation nonce store failed", e)
                return VerificationResult.Invalid.InvalidProof(
                    credential = credential,
                    reason = "Presentation nonce store failed; refusing to accept without replay protection",
                    errors = listOf(e.message ?: e::class.simpleName ?: "nonce store failure"),
                )
            }
        if (!fresh) {
            return VerificationResult.Invalid.InvalidProof(
                credential = credential,
                reason = "Presentation nonce has already been used (replayed presentation)",
                errors = listOf("The nonce was already consumed; the presentation is a replay"),
            )
        }
        return null
    }

    /**
     * Holder binding for presentation proofs: the proof's `verificationMethod` must belong
     * to the declared holder DID — exact DID equality of the pre-fragment part.
     *
     * A prefix comparison is NOT sufficient: `did:example:abc` must not be satisfied by
     * `did:example:abcdef#key-1`.
     */
    fun verificationMethodBelongsToHolder(
        verificationMethod: String,
        holderDid: String,
    ): Boolean = verificationMethod.substringBefore('#') == holderDid

    /**
     * Extract the `@context` list from a presentation document, defaulting to the W3C VC
     * base context when absent.
     */
    private fun extractContexts(vpDocument: JsonObject): List<String> =
        when (val context = vpDocument["@context"]) {
            is JsonArray -> context.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            is JsonPrimitive -> listOfNotNull(context.contentOrNull)
            else -> listOf(CredentialConstants.VcContexts.VC_1_1)
        }
}
