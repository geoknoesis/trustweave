package org.trustweave.credential.format

import kotlinx.serialization.Serializable

/**
 * Proof suite identifier.
 *
 * Identifies the proof suite that a ProofEngine handles.
 * Each ProofEngine is registered for a specific proof suite (e.g., VC_LD, SD_JWT_VC).
 * All proof suites are built-in and always available.
 *
 * **Example:**
 * ```kotlin
 * // Use enum values directly
 * val vcLdSuite = ProofSuiteId.VC_LD
 * val sdJwtVcSuite = ProofSuiteId.SD_JWT_VC
 * ```
 */
@Serializable
enum class ProofSuiteId(
    val value: String,
) {
    /** W3C Verifiable Credential with Linked Data Proofs (VC-LD, legacy Ed25519Signature2020/JWS2020). */
    VC_LD("vc-ld"),

    /** W3C Verifiable Credential Data Integrity v1.0/v1.1 (eddsa-rdfc-2022, eddsa-jcs-2022, ecdsa-rdfc-2019, ecdsa-jcs-2019, ecdsa-sd-2023, mldsa-*). */
    DATA_INTEGRITY("data-integrity"),

    /** W3C Securing Verifiable Credentials using JOSE (`application/vc+jwt`, `application/vp+jwt`). */
    VC_JWT("vc-jwt"),

    /** W3C Securing Verifiable Credentials using COSE (`application/vc+cose`, `application/vp+cose`). */
    VC_COSE("vc+cose"),

    /** W3C VC-JOSE-COSE SD-JWT profile (`application/vc+sd-jwt`, VCDM 2.0 top-level payload). */
    VC_SD_JWT("vc+sd-jwt"),

    /** IETF SD-JWT-VC (`application/dc+sd-jwt`, flat claims + `vct` metadata). */
    SD_JWT_VC("sd-jwt-vc"),

    /** ISO 18013-5 mDL / mDoc (CBOR/COSE). OID4VCI/OID4VP format identifier: mso_mdoc */
    MDOC("mso_mdoc"),

    /** W3C Data Integrity BBS Cryptosuite 2023 (selective disclosure + unlinkable ZK proofs). */
    BBS_2023("bbs-2023"),

    /**
     * ETSI TS 119 182-1 JAdES (JSON Advanced Electronic Signatures).
     *
     * eIDAS 2.0 qualified-signature wrapper around a W3C VC JSON payload. The
     * [org.trustweave.credential.model.vc.CredentialProof.JAdES] variant stores the produced JWS
     * (JSON Flattened or Compact) verbatim. Supported profiles: B-B (basic) and B-T (basic +
     * signature-time-stamp). See `signatures:jades` for the implementation and
     * `docs/architecture/eidas-qes-design.md` for the design rationale.
     */
    JADES("jades"),
    ;

    override fun toString(): String = value

    companion object {
        /**
         * Parse a string to a ProofSuiteId enum value (matches enum name or wire value).
         *
         * @throws IllegalArgumentException if the string doesn't match any known proof suite
         */
        fun fromString(value: String): ProofSuiteId =
            entries.firstOrNull {
                it.name.equals(value, ignoreCase = true) || it.value.equals(value, ignoreCase = true)
            }
                ?: throw IllegalArgumentException("Unknown proof suite ID: $value")
    }
}
