package org.trustweave.credential.model.vc

import kotlinx.serialization.Contextual
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import org.trustweave.credential.identifiers.CredentialId
import org.trustweave.credential.internal.CredentialConstants
import org.trustweave.credential.model.CredentialType
import org.trustweave.credential.model.Evidence
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Verifiable Credential as defined by W3C Verifiable Credentials Data Model v2.0 / v2.1
 * (with full backward compatibility for v1.1).
 *
 * Defaults `@context` to W3C VCDM 2.0 (`https://www.w3.org/ns/credentials/v2`).
 * Supports single and multi-valued `credentialSubject`, `credentialStatus`, `credentialSchema`,
 * and `proof` (Proof Sets & Proof Chains), Language Value Objects for `name`/`description`,
 * inline JSON-LD contexts, `relatedResource` integrity digests, `renderMethod`, and
 * `confidenceMethod`.
 */
@Serializable
data class VerifiableCredential(
    // Required VC fields — defaults to W3C VCDM 2.0
    @SerialName("@context")
    val context: List<String> = listOf(CredentialConstants.VcContexts.VC_2_0),
    val id: CredentialId? = null,
    val type: List<CredentialType>,
    val issuer: Issuer,
    @SerialName("issuanceDate")
    @Contextual val issuanceDate: Instant? = null,
    @SerialName("credentialSubject")
    val credentialSubject: CredentialSubject,
    // Optional VC fields
    @SerialName("validFrom")
    @Contextual val validFrom: Instant? = null,
    @SerialName("expirationDate")
    @Contextual val expirationDate: Instant? = null,
    @SerialName("validUntil")
    @Contextual val validUntil: Instant? = null,
    // VC 2.0 human-readable metadata (plain string or Language Value Objects)
    val name: String? = null,
    val description: String? = null,
    @SerialName("credentialStatus")
    val credentialStatus: CredentialStatus? = null,
    @SerialName("credentialSchema")
    val credentialSchema: CredentialSchema? = null,
    val evidence: List<Evidence>? = null,
    @SerialName("termsOfUse")
    val termsOfUse: List<TermsOfUse>? = null,
    @SerialName("refreshService")
    val refreshService: RefreshService? = null,
    val proof: CredentialProof? = null,
    // VCDM 2.0 / 2.1 multi-valued and companion properties
    val additionalSubjects: List<CredentialSubject> = emptyList(),
    val additionalStatuses: List<CredentialStatus> = emptyList(),
    val additionalSchemas: List<CredentialSchema> = emptyList(),
    val additionalProofs: List<CredentialProof> = emptyList(),
    val inlineContexts: List<JsonObject> = emptyList(),
    val localizedName: List<LanguageValue>? = null,
    val localizedDescription: List<LanguageValue>? = null,
    @SerialName("relatedResource")
    val relatedResource: List<RelatedResource>? = null,
    @SerialName("renderMethod")
    val renderMethod: List<RenderMethod>? = null,
    @SerialName("confidenceMethod")
    val confidenceMethod: List<ConfidenceMethod>? = null,
) {
    /** All credential subjects (primary + any additional subjects per VCDM 2.0 §4.4). */
    val allSubjects: List<CredentialSubject>
        get() = listOf(credentialSubject) + additionalSubjects

    /** All credential status entries (primary + any additional statuses per VCDM 2.0 §4.10). */
    val allStatuses: List<CredentialStatus>
        get() = listOfNotNull(credentialStatus) + additionalStatuses

    /** All credential schema references (primary + any additional schemas per VCDM 2.0 §4.11). */
    val allSchemas: List<CredentialSchema>
        get() = listOfNotNull(credentialSchema) + additionalSchemas

    /** All cryptographic proofs (Proof Set / Proof Chain per W3C Data Integrity v1.0 §2.2–2.3). */
    val allProofs: List<CredentialProof>
        get() = listOfNotNull(proof) + additionalProofs

    /**
     * The single source of truth for a credential's *temporal* validity at [instant].
     *
     * Honours VC 1.1 and VC 2.0 fields together: the credential expires at the **earliest** of
     * `expirationDate` and `validUntil` (expired once `instant` is strictly after it), and it is
     * not valid before the **latest** of `validFrom` and `issuanceDate`.
     *
     * This looks at dates only. It says nothing about revocation/status or about the proof; use
     * the credential verifier for those.
     */
    fun temporalValidity(instant: Instant = Clock.System.now()): TemporalValidity {
        val expiry = listOfNotNull(validUntil, expirationDate).minOrNull()
        val notBefore = listOfNotNull(validFrom, issuanceDate).maxOrNull()
        return when {
            expiry != null && instant > expiry -> TemporalValidity.EXPIRED
            notBefore != null && instant < notBefore -> TemporalValidity.NOT_YET_VALID
            else -> TemporalValidity.VALID
        }
    }

    /**
     * Check if the credential is within its validity period at the given instant.
     *
     * Temporal only (see [temporalValidity]): it does **not** check revocation/status or the
     * cryptographic proof.
     */
    fun isValid(instant: Instant = Clock.System.now()): Boolean = temporalValidity(instant) == TemporalValidity.VALID

    /** Check if the credential type includes "VerifiableCredential". */
    val isVerifiableCredential: Boolean
        get() = type.any { it.value == "VerifiableCredential" }

    /**
     * Validate that `@context` contains at least one recognized W3C VC context
     * (VC 1.1, VC 2.0, or VC 2.1).
     */
    fun hasValidContext(): Boolean {
        val validContexts =
            setOf(
                CredentialConstants.VcContexts.VC_1_1,
                CredentialConstants.VcContexts.VC_2_0,
                CredentialConstants.VcContexts.VC_2_1,
            )
        return context.any { it in validContexts }
    }

    /** Check if credential declares the VC 2.0 or VC 2.1 context. */
    val isVc2: Boolean
        get() =
            context.contains(CredentialConstants.VcContexts.VC_2_0) ||
                context.contains(CredentialConstants.VcContexts.VC_2_1)

    /** Check if credential declares the VC 2.1 context. */
    val isVc21: Boolean
        get() = context.contains(CredentialConstants.VcContexts.VC_2_1)

    /** Check if credential declares the VC 1.1 context. */
    val isVc1: Boolean
        get() = context.contains(CredentialConstants.VcContexts.VC_1_1)
}

/** Outcome of the date-based (temporal) validity check of a credential; see [VerifiableCredential.temporalValidity]. */
enum class TemporalValidity {
    /** Inside the validity period. */
    VALID,

    /** Before `validFrom` / `issuanceDate`. */
    NOT_YET_VALID,

    /** After the earliest of `expirationDate` / `validUntil`. */
    EXPIRED,
}
