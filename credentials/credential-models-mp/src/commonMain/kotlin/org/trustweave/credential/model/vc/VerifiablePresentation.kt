package org.trustweave.credential.model.vc

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import org.trustweave.core.identifiers.Iri
import org.trustweave.credential.identifiers.CredentialId
import org.trustweave.credential.internal.CredentialConstants
import org.trustweave.credential.model.CredentialType
import org.trustweave.did.identifiers.Did
import kotlin.time.Instant

/**
 * Verifiable Presentation as defined by W3C Verifiable Credentials Data Model v2.0 / v2.1
 * (with full backward compatibility for v1.1).
 *
 * Per VCDM 2.0 §4.12:
 * - `@context` defaults to `https://www.w3.org/ns/credentials/v2`.
 * - `holder` is optional (nullable [Iri]?) to support bearer and anonymous presentations.
 * - May carry standard [VerifiableCredential]s and/or [EnvelopedVerifiableCredential]s.
 * - May carry a Proof Set / Proof Chain via [proof] + [additionalProofs].
 */
@Serializable
data class VerifiablePresentation(
    @SerialName("@context")
    val context: List<String> = listOf(CredentialConstants.VcContexts.VC_2_0),
    val id: CredentialId? = null,
    val type: List<CredentialType>,
    val holder: Iri? = null,
    @SerialName("verifiableCredential")
    val verifiableCredential: List<VerifiableCredential> = emptyList(),
    @Transient
    val expirationDate: Instant? = null,
    val proof: CredentialProof? = null,
    val challenge: String? = null,
    val domain: String? = null,
    val envelopedCredentials: List<EnvelopedVerifiableCredential> = emptyList(),
    val additionalProofs: List<CredentialProof> = emptyList(),
) {
    /** All proofs attached to this presentation (Proof Set / Proof Chain). */
    val allProofs: List<CredentialProof>
        get() = listOfNotNull(proof) + additionalProofs

    /** Check if the presentation type includes "VerifiablePresentation". */
    val isVerifiablePresentation: Boolean
        get() = type.any { it.value == "VerifiablePresentation" }

    /** Check if holder is present and is a DID. */
    val holderIsDid: Boolean
        get() = holder?.isDid == true

    /** Check if presentation uses VC 2.0 or 2.1 context. */
    val isVc2: Boolean
        get() =
            context.contains(CredentialConstants.VcContexts.VC_2_0) ||
                context.contains(CredentialConstants.VcContexts.VC_2_1)

    companion object {
        /** Create VerifiablePresentation with a DID holder (convenience method). */
        fun fromDidHolder(
            holder: Did,
            verifiableCredential: List<VerifiableCredential>,
            id: CredentialId? = null,
            type: List<CredentialType> = listOf(CredentialType.fromString("VerifiablePresentation")),
            expirationDate: Instant? = null,
            proof: CredentialProof? = null,
            challenge: String? = null,
            domain: String? = null,
            context: List<String> = listOf(CredentialConstants.VcContexts.VC_2_0),
        ): VerifiablePresentation =
            VerifiablePresentation(
                context = context,
                id = id,
                type = type,
                holder = holder,
                verifiableCredential = verifiableCredential,
                expirationDate = expirationDate,
                proof = proof,
                challenge = challenge,
                domain = domain,
            )
    }
}
