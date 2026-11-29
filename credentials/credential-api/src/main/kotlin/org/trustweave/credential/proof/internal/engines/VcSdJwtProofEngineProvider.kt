package org.trustweave.credential.proof.internal.engines

import org.trustweave.credential.format.ProofSuiteId
import org.trustweave.credential.model.vc.SdJwtProfile
import org.trustweave.credential.spi.proof.ProofEngine
import org.trustweave.credential.spi.proof.ProofEngineConfig
import org.trustweave.credential.spi.proof.ProofEngineProvider

/** SPI provider for W3C `application/vc+sd-jwt` ([ProofSuiteId.VC_SD_JWT]). */
class VcSdJwtProofEngineProvider : ProofEngineProvider {
    override val name: String = "vc-sd-jwt"
    override val supportedFormatIds: List<ProofSuiteId> = listOf(ProofSuiteId.VC_SD_JWT)

    override fun create(options: Map<String, Any?>): ProofEngine =
        SdJwtProofEngine(
            config = ProofEngineConfig(properties = options.entries.mapNotNull { (k, v) -> v?.let { k to it } }.toMap()),
            profile = SdJwtProfile.W3C_VC_SD_JWT,
        )
}
