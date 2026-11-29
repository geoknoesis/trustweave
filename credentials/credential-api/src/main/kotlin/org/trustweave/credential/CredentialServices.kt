package org.trustweave.credential

import org.trustweave.credential.format.ProofSuiteId
import org.trustweave.credential.internal.DefaultCredentialService
import org.trustweave.credential.internal.createBuiltInEngines
import org.trustweave.credential.model.vc.SdJwtProfile
import org.trustweave.credential.proof.internal.engines.DataIntegrityProofEngine
import org.trustweave.credential.proof.internal.engines.SdJwtProofEngine
import org.trustweave.credential.proof.internal.engines.VcCoseProofEngine
import org.trustweave.credential.proof.internal.engines.VcJoseProofEngine
import org.trustweave.credential.proof.internal.engines.VcLdProofEngine
import org.trustweave.credential.revocation.CredentialRevocationManager
import org.trustweave.credential.schema.SchemaRegistry
import org.trustweave.credential.spi.proof.ProofEngine
import org.trustweave.credential.spi.proof.ProofEngineConfig
import org.trustweave.did.resolver.DidResolver

/**
 * Creates a credential service with all built-in proof formats:
 * W3C Data Integrity (`DATA_INTEGRITY`), W3C VC-JOSE (`VC_JWT`), W3C VC-COSE (`VC_COSE`),
 * W3C `VC_SD_JWT`, IETF `SD_JWT_VC`, and legacy `VC_LD`.
 */
fun credentialService(
    didResolver: DidResolver,
    schemaRegistry: SchemaRegistry? = null,
    revocationManager: CredentialRevocationManager? = null,
): CredentialService {
    val engines = createBuiltInEngines(didResolver = didResolver)
    return DefaultCredentialService(
        engines = engines,
        didResolver = didResolver,
        schemaRegistry = schemaRegistry,
        revocationManager = revocationManager,
    )
}

/**
 * Creates a credential service with all built-in proof formats and a custom signer.
 */
fun credentialService(
    didResolver: DidResolver,
    signer: suspend (ByteArray, String) -> ByteArray,
    schemaRegistry: SchemaRegistry? = null,
    revocationManager: CredentialRevocationManager? = null,
): CredentialService {
    val engines =
        createBuiltInEngines(
            didResolver = didResolver,
            extraProperties = mapOf("signer" to signer),
        )
    return DefaultCredentialService(
        engines = engines,
        didResolver = didResolver,
        schemaRegistry = schemaRegistry,
        revocationManager = revocationManager,
    )
}

/**
 * Factory object for creating CredentialService and bare ProofEngine instances.
 */
object CredentialServices {
    /**
     * Public factory for the W3C Data Integrity 1.0/1.1 proof engine
     * (`eddsa-rdfc-2022`, `eddsa-jcs-2022`, `ecdsa-rdfc-2019`, `ecdsa-jcs-2019`, `ecdsa-sd-2023`, `mldsa*-*`).
     */
    fun dataIntegrityProofEngine(
        didResolver: DidResolver,
        signer: suspend (ByteArray, String) -> ByteArray,
    ): ProofEngine =
        DataIntegrityProofEngine(
            ProofEngineConfig(didResolver = didResolver, properties = mapOf("signer" to signer)),
        )

    /**
     * Public factory for the W3C Data Integrity 1.0/1.1 proof engine backed by a [org.trustweave.kms.KeyManagementService].
     */
    fun dataIntegrityProofEngine(
        didResolver: DidResolver,
        kms: org.trustweave.kms.KeyManagementService,
    ): ProofEngine =
        DataIntegrityProofEngine(
            ProofEngineConfig(didResolver = didResolver, properties = mapOf("kms" to kms)),
        )

    /**
     * Public factory for the legacy VC-LD proof engine (`Ed25519Signature2020` / `JsonWebSignature2020`).
     */
    fun vcLdProofEngine(
        didResolver: DidResolver,
        signer: suspend (ByteArray, String) -> ByteArray,
    ): ProofEngine =
        VcLdProofEngine(
            ProofEngineConfig(didResolver = didResolver, properties = mapOf("signer" to signer)),
        )

    /**
     * Creates a credential service with specified proof formats and KMS.
     */
    fun createCredentialService(
        kms: org.trustweave.kms.KeyManagementService,
        didResolver: DidResolver,
        formats: List<ProofSuiteId> =
            listOf(
                ProofSuiteId.DATA_INTEGRITY,
                ProofSuiteId.VC_JWT,
                ProofSuiteId.VC_COSE,
                ProofSuiteId.VC_SD_JWT,
                ProofSuiteId.SD_JWT_VC,
                ProofSuiteId.VC_LD,
            ),
        schemaRegistry: SchemaRegistry? = null,
        revocationManager: CredentialRevocationManager? = null,
    ): CredentialService {
        val signer: suspend (ByteArray, String) -> ByteArray = { data, keyId ->
            val signResult =
                kms.sign(
                    org.trustweave.core.identifiers
                        .KeyId(keyId),
                    data,
                )
            when (signResult) {
                is org.trustweave.kms.results.SignResult.Success -> signResult.signature
                is org.trustweave.kms.results.SignResult.Failure.KeyNotFound -> {
                    throw IllegalStateException("Signing failed: Key not found: ${signResult.keyId.value}")
                }
                is org.trustweave.kms.results.SignResult.Failure.UnsupportedAlgorithm -> {
                    throw IllegalStateException("Signing failed: Unsupported algorithm: ${signResult.reason ?: "Algorithm mismatch"}")
                }
                is org.trustweave.kms.results.SignResult.Failure.Error -> {
                    throw IllegalStateException("Signing failed: ${signResult.reason}")
                }
            }
        }

        val config =
            ProofEngineConfig(
                didResolver = didResolver,
                properties = mapOf("signer" to signer, "kms" to kms),
            )

        val engines = mutableMapOf<ProofSuiteId, ProofEngine>()
        if (ProofSuiteId.VC_LD in formats) engines[ProofSuiteId.VC_LD] = VcLdProofEngine(config)
        if (ProofSuiteId.DATA_INTEGRITY in formats) engines[ProofSuiteId.DATA_INTEGRITY] = DataIntegrityProofEngine(config)
        if (ProofSuiteId.VC_JWT in formats) engines[ProofSuiteId.VC_JWT] = VcJoseProofEngine(config)
        if (ProofSuiteId.VC_COSE in formats) engines[ProofSuiteId.VC_COSE] = VcCoseProofEngine(config)
        if (ProofSuiteId.SD_JWT_VC in formats) {
            engines[ProofSuiteId.SD_JWT_VC] = SdJwtProofEngine(config, SdJwtProfile.IETF_DC_SD_JWT)
        }
        if (ProofSuiteId.VC_SD_JWT in formats) {
            engines[ProofSuiteId.VC_SD_JWT] = SdJwtProofEngine(config, SdJwtProfile.W3C_VC_SD_JWT)
        }

        return DefaultCredentialService(
            engines = engines,
            didResolver = didResolver,
            schemaRegistry = schemaRegistry,
            revocationManager = revocationManager,
        )
    }
}
