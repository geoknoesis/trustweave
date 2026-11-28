package org.trustweave.trust

import kotlinx.coroutines.runBlocking
import org.trustweave.anchor.BlockchainAnchorRegistry
import org.trustweave.did.DidCreationOptions
import org.trustweave.did.DidMethod
import org.trustweave.did.identifiers.Did
import org.trustweave.did.model.DidDocument
import org.trustweave.did.registry.DidMethodRegistry
import org.trustweave.did.resolver.DidResolutionResult
import org.trustweave.testkit.kms.InMemoryKeyManagementService
import org.trustweave.trust.dsl.TrustWeaveConfig
import kotlin.test.Test
import kotlin.test.assertIs

/**
 * Regression tests ensuring that [TrustWeave] propagates [DidResolutionResult.Deactivated]
 * and refuses to treat deactivated DIDs as resolvable documents.
 */
class DeactivatedDidRegressionTest {
    private val deactivatedMethod =
        object : DidMethod {
            override val method: String = "deact"

            override suspend fun createDid(options: DidCreationOptions): DidDocument =
                throw UnsupportedOperationException()

            override suspend fun resolveDid(did: Did): DidResolutionResult =
                DidResolutionResult.Deactivated(did)

            override suspend fun updateDid(
                did: Did,
                updater: (DidDocument) -> DidDocument,
            ): DidDocument = throw UnsupportedOperationException()

            override suspend fun deactivateDid(did: Did): Boolean = true
        }

    @Test
    fun `resolveDid returns Deactivated for deactivated DID`() =
        runBlocking {
            val registry = DidMethodRegistry().apply { register(deactivatedMethod) }
            val trustWeave =
                TrustWeave(
                    TrustWeaveConfig(
                        name = "deactivated-test",
                        kms = InMemoryKeyManagementService(),
                        didRegistry = registry,
                        blockchainRegistry = BlockchainAnchorRegistry(),
                        credentialConfig = TrustWeaveConfig.CredentialConfig(),
                        credentialService = null,
                    ),
                )

            val result = trustWeave.resolveDid("did:deact:revoked-subject")
            assertIs<DidResolutionResult.Deactivated>(result)
        }
}
