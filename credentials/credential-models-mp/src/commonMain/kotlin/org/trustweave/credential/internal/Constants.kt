package org.trustweave.credential.internal

/**
 * Constants used throughout the credential API module.
 *
 * Centralizes W3C VC Data Model, Data Integrity, VC-JOSE-COSE, Controlled Identifiers,
 * and Bitstring Status List identifiers.
 */
object CredentialConstants {
    /**
     * Proof type constants.
     */
    object ProofTypes {
        /** W3C Data Integrity v1.0 / v1.1 proof type. */
        const val DATA_INTEGRITY_PROOF = "DataIntegrityProof"

        /** Legacy Ed25519Signature2020 Linked Data Proof type. */
        const val ED25519_SIGNATURE_2020 = "Ed25519Signature2020"

        /** Legacy JsonWebSignature2020 Linked Data Proof type (detached JWS). */
        const val JSON_WEB_SIGNATURE_2020 = "JsonWebSignature2020"

        /** BBS-2023 W3C Data Integrity BBS Cryptosuite proof type (`DataIntegrityProof`). */
        const val BBS_2023 = DATA_INTEGRITY_PROOF

        /** ECDSA RDFC 2019 W3C Data Integrity cryptosuite identifier (retained for compatibility). */
        const val ECDSA_RDFC_2019 = "ecdsa-rdfc-2019"
    }

    /**
     * Standardized W3C Data Integrity cryptosuite identifiers.
     */
    object Cryptosuites {
        /** W3C Data Integrity EdDSA Cryptosuites v1.0 / v1.1 (RDFC-1.0). */
        const val EDDSA_RDFC_2022 = "eddsa-rdfc-2022"

        /** W3C Data Integrity EdDSA Cryptosuites v1.0 / v1.1 (RFC 8785 JCS). */
        const val EDDSA_JCS_2022 = "eddsa-jcs-2022"

        /** W3C Data Integrity ECDSA Cryptosuites v1.0 / v1.1 (P-256 / P-384, RDFC-1.0). */
        const val ECDSA_RDFC_2019 = "ecdsa-rdfc-2019"

        /** W3C Data Integrity ECDSA Cryptosuites v1.0 / v1.1 (P-256 / P-384, RFC 8785 JCS). */
        const val ECDSA_JCS_2019 = "ecdsa-jcs-2019"

        /** W3C Data Integrity ECDSA Selective Disclosure Cryptosuite v1.0 / v1.1. */
        const val ECDSA_SD_2023 = "ecdsa-sd-2023"

        /** W3C Data Integrity BBS Cryptosuites v1.0 (unlinkable selective disclosure + pseudonyms). */
        const val BBS_2023 = "bbs-2023"

        /** W3C Quantum-Resistant Cryptosuites v1.0 (ML-DSA-44 with RDFC-1.0). */
        const val MLDSA_44_RDFC_2024 = "mldsa44-rdfc-2024"

        /** W3C Quantum-Resistant Cryptosuites v1.0 (ML-DSA-44 with RFC 8785 JCS). */
        const val MLDSA_44_JCS_2024 = "mldsa44-jcs-2024"

        /** W3C Quantum-Resistant Cryptosuites v1.0 (ML-DSA-65 with RDFC-1.0). */
        const val MLDSA_65_RDFC_2024 = "mldsa65-rdfc-2024"

        /** W3C Quantum-Resistant Cryptosuites v1.0 (ML-DSA-65 with RFC 8785 JCS). */
        const val MLDSA_65_JCS_2024 = "mldsa65-jcs-2024"

        /** W3C Quantum-Resistant Cryptosuites v1.0 (ML-DSA-87 with RDFC-1.0). */
        const val MLDSA_87_RDFC_2024 = "mldsa87-rdfc-2024"

        /** W3C Quantum-Resistant Cryptosuites v1.0 (ML-DSA-87 with RFC 8785 JCS). */
        const val MLDSA_87_JCS_2024 = "mldsa87-jcs-2024"

        /** W3C Quantum-Resistant Cryptosuites v1.0 (SLH-DSA with JCS). */
        const val SLHDSA_JCS_2024 = "slhdsa-jcs-2024"
    }

    /**
     * Proof purpose constants (W3C VC Data Model / Controlled Identifiers v1.0).
     */
    object ProofPurposes {
        /** Assertion method proof purpose - standard for credential issuance. */
        const val ASSERTION_METHOD = "assertionMethod"

        /** Authentication proof purpose - standard for verifiable presentations. */
        const val AUTHENTICATION = "authentication"

        /** Capability invocation proof purpose. */
        const val CAPABILITY_INVOCATION = "capabilityInvocation"

        /** Capability delegation proof purpose. */
        const val CAPABILITY_DELEGATION = "capabilityDelegation"
    }

    /**
     * JSON-LD format constants.
     */
    object JsonLdFormats {
        /** N-Quads format for JSON-LD canonicalization. */
        const val N_QUADS = "application/n-quads"
    }

    /**
     * W3C VC & Identifier Context URIs.
     */
    object VcContexts {
        /** W3C Verifiable Credentials 1.1 context. */
        const val VC_1_1 = "https://www.w3.org/2018/credentials/v1"

        /** W3C Verifiable Credentials 2.0 context (W3C Recommendation, May 2025). */
        const val VC_2_0 = "https://www.w3.org/ns/credentials/v2"

        /** W3C Verifiable Credentials 2.1 context (Working Draft, 2026). */
        const val VC_2_1 = "https://www.w3.org/ns/credentials/v2.1"

        /** W3C Controlled Identifiers v1.0 context (W3C Recommendation, May 2025). */
        const val CID_1_0 = "https://www.w3.org/ns/cid/v1"

        /** W3C Decentralized Identifiers v1.1 context (CR, 2026). */
        const val DID_1_1 = "https://www.w3.org/ns/did/v1.1"
    }

    /**
     * W3C VC & VC-JOSE-COSE registered media types.
     */
    object MediaTypes {
        const val VC = "application/vc"
        const val VP = "application/vp"
        const val VC_LD_JSON = "application/vc+ld+json"
        const val VP_LD_JSON = "application/vp+ld+json"
        const val VC_JWT = "application/vc+jwt"
        const val VP_JWT = "application/vp+jwt"
        const val VC_SD_JWT = "application/vc+sd-jwt"
        const val DC_SD_JWT = "application/dc+sd-jwt"
        const val VC_COSE = "application/vc+cose"
        const val VP_COSE = "application/vp+cose"
    }

    /**
     * Security suite context URIs.
     */
    object SecuritySuites {
        /** Legacy Ed25519 Signature Suite 2020 context. */
        const val ED25519_2020_V1 = "https://w3id.org/security/suites/ed25519-2020/v1"

        /** Legacy JsonWebSignature2020 context. */
        const val JSON_WEB_SIGNATURE_2020_V1 = "https://w3id.org/security/suites/jws-2020/v1"

        /** W3C Data Integrity v2 context (DataIntegrityProof, cryptosuite, Multikey). */
        const val DATA_INTEGRITY_V2 = "https://w3id.org/security/data-integrity/v2"

        /** W3C Controlled Identifiers v1.0 context. */
        const val CID_V1 = "https://www.w3.org/ns/cid/v1"
    }

    /**
     * Default timeouts and limits for operations.
     */
    object OperationLimits {
        /** Default timeout for DID resolution (in milliseconds). */
        const val DEFAULT_DID_RESOLUTION_TIMEOUT_MS = 5000L

        /** Default timeout for revocation status checks (in milliseconds). */
        const val DEFAULT_REVOCATION_CHECK_TIMEOUT_MS = 3000L

        /** Default timeout for schema validation (in milliseconds). */
        const val DEFAULT_SCHEMA_VALIDATION_TIMEOUT_MS = 5000L

        /** Maximum retry attempts for transient failures. */
        const val MAX_RETRY_ATTEMPTS = 3
    }
}
