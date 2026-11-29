package org.trustweave.credential.proof.internal.engines

import org.trustweave.credential.format.ProofSuiteId
import org.trustweave.credential.spi.proof.ProofEngine
import org.trustweave.credential.spi.proof.ProofEngineConfig
import org.trustweave.credential.spi.proof.ProofEngineProvider

/** SPI provider for [VcJoseProofEngine] (W3C `application/vc+jwt` & `application/vp+jwt`). */
class VcJoseProofEngineProvider : ProofEngineProvider {
    override val name: String = "vc-jose"
    override val supportedFormatIds: List<ProofSuiteId> = listOf(ProofSuiteId.VC_JWT)

    override fun create(options: Map<String, Any?>): ProofEngine =
        VcJoseProofEngine(
            ProofEngineConfig(properties = options.entries.mapNotNull { (k, v) -> v?.let { k to it } }.toMap()),
        )
}
