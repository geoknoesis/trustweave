package org.trustweave.credential.proof.internal.engines

import org.trustweave.credential.format.ProofSuiteId
import org.trustweave.credential.spi.proof.ProofEngine
import org.trustweave.credential.spi.proof.ProofEngineConfig
import org.trustweave.credential.spi.proof.ProofEngineProvider

/** SPI provider for [VcCoseProofEngine] (W3C `application/vc+cose` & `application/vp+cose`). */
class VcCoseProofEngineProvider : ProofEngineProvider {
    override val name: String = "vc-cose"
    override val supportedFormatIds: List<ProofSuiteId> = listOf(ProofSuiteId.VC_COSE)

    override fun create(options: Map<String, Any?>): ProofEngine =
        VcCoseProofEngine(
            ProofEngineConfig(properties = options.entries.mapNotNull { (k, v) -> v?.let { k to it } }.toMap()),
        )
}
