package org.trustweave.credential.model.vc

import kotlinx.serialization.Contextual
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import org.trustweave.credential.internal.CredentialConstants
import kotlin.time.Instant

/**
 * VC Proof — format-specific cryptographic securing mechanism.
 *
 * Supports:
 * - [DataIntegrityProof] — W3C Data Integrity v1.0 / v1.1 (`eddsa-rdfc-2022`, `eddsa-jcs-2022`,
 *   `ecdsa-rdfc-2019`, `ecdsa-jcs-2019`, `ecdsa-sd-2023`, `bbs-2023`, `mldsa*-*`)
 * - [LinkedDataProof] — legacy Linked Data Proofs (`Ed25519Signature2020`, `JsonWebSignature2020`)
 * - [JwtProof] — W3C VC-JOSE-COSE `application/vc+jwt` / `application/vp+jwt`
 * - [CoseProof] — W3C VC-JOSE-COSE `application/vc+cose` / `application/vp+cose`
 * - [SdJwtVcProof] — W3C `vc+sd-jwt` and IETF `dc+sd-jwt`
 * - [MdocProof] — ISO/IEC 18013-5 mDL / mDoc
 * - [JAdES] — ETSI TS 119 182-1 JAdES
 */
@Serializable(with = CredentialProofSerializer::class)
sealed class CredentialProof {
    /**
     * W3C Data Integrity v1.0 / v1.1 proof (`type = "DataIntegrityProof"` + `cryptosuite`).
     *
     * Supports Proof Sets and Proof Chains (via [previousProof]), expiry ([expires]),
     * domain/challenge/nonce bindings, and arbitrary cryptosuite-specific properties.
     */
    @Serializable
    data class DataIntegrityProof(
        val type: String = CredentialConstants.ProofTypes.DATA_INTEGRITY_PROOF,
        val cryptosuite: String,
        @Contextual val created: Instant? = null,
        val verificationMethod: String,
        val proofPurpose: String,
        val proofValue: String,
        val id: String? = null,
        @Contextual val expires: Instant? = null,
        val domain: String? = null,
        val challenge: String? = null,
        val nonce: String? = null,
        val previousProof: List<String>? = null,
        val additionalProperties: Map<String, JsonElement> = emptyMap(),
    ) : CredentialProof()

    /**
     * Legacy VC-LD (Linked Data Proofs) — `Ed25519Signature2020`, `JsonWebSignature2020`.
     */
    @Serializable
    data class LinkedDataProof(
        val type: String,
        @Contextual val created: Instant,
        val verificationMethod: String,
        val proofPurpose: String,
        val proofValue: String,
        val additionalProperties: Map<String, JsonElement> = emptyMap(),
    ) : CredentialProof()

    /**
     * W3C VC-JOSE-COSE JWT compact serialization (`application/vc+jwt` / `application/vp+jwt`).
     */
    @Serializable
    data class JwtProof(
        val jwt: String,
        val mediaType: String = CredentialConstants.MediaTypes.VC_JWT,
    ) : CredentialProof()

    /**
     * W3C VC-JOSE-COSE COSE_Sign1 binary serialization (`application/vc+cose` / `application/vp+cose`).
     */
    @Serializable
    data class CoseProof(
        val coseSign1: ByteArray,
        val mediaType: String = CredentialConstants.MediaTypes.VC_COSE,
    ) : CredentialProof() {
        override fun equals(other: Any?): Boolean =
            other is CoseProof && coseSign1.contentEquals(other.coseSign1) && mediaType == other.mediaType

        override fun hashCode(): Int = 31 * coseSign1.contentHashCode() + mediaType.hashCode()
    }

    /**
     * SD-JWT Verifiable Credential proof — supports both W3C `vc+sd-jwt` and IETF `dc+sd-jwt`.
     */
    @Serializable
    data class SdJwtVcProof(
        val sdJwtVc: String,
        val disclosures: List<String>? = null,
        val profile: SdJwtProfile = SdJwtProfile.IETF_DC_SD_JWT,
    ) : CredentialProof()

    /**
     * ISO 18013-5 mDL/mDoc proof.
     */
    @Serializable
    data class MdocProof(
        val deviceResponse: ByteArray,
        val docType: String,
    ) : CredentialProof() {
        override fun equals(other: Any?): Boolean =
            other is MdocProof && deviceResponse.contentEquals(other.deviceResponse) && docType == other.docType

        override fun hashCode(): Int = 31 * deviceResponse.contentHashCode() + docType.hashCode()
    }

    /**
     * ETSI TS 119 182-1 JAdES proof.
     */
    @Serializable
    data class JAdES(
        val jws: String,
        val profile: String,
    ) : CredentialProof()
}
