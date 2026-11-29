package org.trustweave.credential.internal

import org.trustweave.credential.format.ProofSuiteId
import org.trustweave.credential.model.vc.SdJwtProfile
import org.trustweave.credential.proof.internal.engines.DataIntegrityProofEngine
import org.trustweave.credential.proof.internal.engines.SdJwtProofEngine
import org.trustweave.credential.proof.internal.engines.VcCoseProofEngine
import org.trustweave.credential.proof.internal.engines.VcJoseProofEngine
import org.trustweave.credential.proof.internal.engines.VcLdProofEngine
import org.trustweave.credential.spi.proof.ProofEngine
import org.trustweave.credential.spi.proof.ProofEngineConfig

/**
 * Internal helper to create a map of all built-in proof engines.
 *
 * Registers W3C Data Integrity 1.0/1.1, W3C VC-JOSE (`vc+jwt`), W3C VC-COSE (`vc+cose`),
 * W3C SD-JWT (`vc+sd-jwt`), IETF SD-JWT-VC (`dc+sd-jwt`), and legacy VC-LD engines.
 */
internal fun createBuiltInEngines(
    didResolver: org.trustweave.did.resolver.DidResolver? = null,
    extraProperties: Map<String, Any?> = emptyMap(),
): Map<ProofSuiteId, ProofEngine> {
    val nonNullProperties: Map<String, Any> =
        extraProperties.entries.mapNotNull { (k, v) -> v?.let { k to it } }.toMap()
    val config =
        if (didResolver != null) {
            ProofEngineConfig(didResolver = didResolver, properties = nonNullProperties)
        } else {
            ProofEngineConfig(properties = nonNullProperties)
        }

    val vcLdEngine = VcLdProofEngine(config)
    val dataIntegrityEngine = DataIntegrityProofEngine(config)
    val vcJoseEngine = VcJoseProofEngine(config)
    val vcCoseEngine = VcCoseProofEngine(config)
    val ietfSdJwtEngine = SdJwtProofEngine(config, SdJwtProfile.IETF_DC_SD_JWT)
    val w3cSdJwtEngine = SdJwtProofEngine(config, SdJwtProfile.W3C_VC_SD_JWT)

    return linkedMapOf(
        vcLdEngine.format to vcLdEngine,
        dataIntegrityEngine.format to dataIntegrityEngine,
        vcJoseEngine.format to vcJoseEngine,
        vcCoseEngine.format to vcCoseEngine,
        ietfSdJwtEngine.format to ietfSdJwtEngine,
        w3cSdJwtEngine.format to w3cSdJwtEngine,
    )
}
