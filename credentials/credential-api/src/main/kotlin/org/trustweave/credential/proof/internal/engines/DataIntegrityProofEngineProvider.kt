package org.trustweave.credential.proof.internal.engines

import org.trustweave.credential.format.ProofSuiteId
import org.trustweave.credential.spi.proof.ProofEngine
import org.trustweave.credential.spi.proof.ProofEngineConfig
import org.trustweave.credential.spi.proof.ProofEngineProvider

/**
 * SPI provider for [DataIntegrityProofEngine] (W3C Data Integrity v1.0 / v1.1).
 */
class DataIntegrityProofEngineProvider : ProofEngineProvider {
    override val name: String = "data-integrity"
    override val supportedFormatIds: List<ProofSuiteId> = listOf(ProofSuiteId.DATA_INTEGRITY)

    override fun create(options: Map<String, Any?>): ProofEngine =
        DataIntegrityProofEngine(
            ProofEngineConfig(properties = options.entries.mapNotNull { (k, v) -> v?.let { k to it } }.toMap()),
        )
}
