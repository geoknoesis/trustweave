package org.trustweave.trust.services

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.trustweave.credential.CredentialService
import org.trustweave.credential.extensions.toProofSuiteId
import org.trustweave.credential.model.ProofType
import org.trustweave.credential.results.IssuanceResult
import org.trustweave.credential.revocation.CredentialRevocationManager
import org.trustweave.did.resolver.DidResolver
import org.trustweave.trust.dsl.credential.IssuanceBuilder
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Use case for credential issuance.
 *
 * Orchestrates [CredentialService] to issue verifiable credentials.
 * Depends only on abstractions (ports)—follows Dependency Inversion Principle.
 */
class CredentialIssuanceService(
    private val credentialService: CredentialService,
    private val revocationManager: CredentialRevocationManager?,
    private val didResolver: DidResolver?,
    private val defaultProofType: ProofType,
    private val ioDispatcher: CoroutineDispatcher,
    /** See `IssuanceBuilder.autoAnchor` — anchors a digest envelope of every issued credential. */
    private val autoAnchor: Boolean = false,
    private val defaultChain: String? = null,
    private val blockchainService: org.trustweave.anchor.services.BlockchainService? = null,
    private val didRegistry: org.trustweave.did.registry.DidMethodRegistry? = null,
) {
    /**
     * Issue a verifiable credential using the configured service.
     *
     * @param timeout Maximum time to wait for issuance (default: 30 seconds)
     * @param block DSL block for building the credential and specifying issuance parameters
     * @return Sealed result type with success or detailed failure information
     */
    suspend fun issue(
        timeout: Duration = 30.seconds,
        block: IssuanceBuilder.() -> Unit,
    ): IssuanceResult =
        try {
            withTimeout(timeout) {
                withContext(ioDispatcher) {
                    val builder =
                        IssuanceBuilder(
                            credentialService = credentialService,
                            revocationManager = revocationManager,
                            defaultProofSuite = defaultProofType.toProofSuiteId(),
                            ioDispatcher = ioDispatcher,
                            didResolver = didResolver,
                            autoAnchor = autoAnchor,
                            defaultChain = defaultChain,
                            blockchainService = blockchainService,
                            didRegistry = didRegistry,
                        )
                    builder.block()
                    builder.build()
                }
            }
        } catch (e: TimeoutCancellationException) {
            // Map OUR timeout to the sealed failure contract. If the surrounding coroutine
            // was itself cancelled (parent cancellation / enclosing timeout), propagate it.
            currentCoroutineContext().ensureActive()
            IssuanceResult.Failure.AdapterError(
                format = defaultProofType.toProofSuiteId(),
                reason = "Credential issuance timed out after $timeout",
                cause = e,
            )
        }
}
