package org.trustweave.credential.internal

import org.slf4j.LoggerFactory
import org.trustweave.credential.model.vc.VerifiableCredential
import org.trustweave.credential.requests.RevocationFailurePolicy
import org.trustweave.credential.results.VerificationResult
import org.trustweave.credential.revocation.CredentialRevocationManager
import org.trustweave.credential.spi.status.CredentialStatusCheckResult
import org.trustweave.credential.spi.status.CredentialStatusChecker
import kotlin.time.Clock

/**
 * Revocation checking utilities.
 *
 * This utility object handles credential revocation status checks with proper error handling
 * and policy enforcement. It provides a centralized way to check if a credential has been
 * revoked or suspended, with configurable failure policies.
 *
 * **Key Features:**
 * - Revocation status checking via CredentialRevocationManager
 * - Suspension status checking
 * - Policy-based error handling (fail-fast vs. fail-soft)
 * - Comprehensive error handling for network and I/O errors
 * - Proper cancellation support for coroutines
 *
 * **Failure Policies:**
 * - `FAIL_FAST`: Return invalid result immediately on revocation check failure
 * - `FAIL_SOFT`: Return warnings but allow verification to proceed
 *
 * **Usage:**
 * ```kotlin
 * val (invalidResult, warnings) = RevocationChecker.checkRevocationStatus(
 *     credential = credential,
 *     revocationManager = revocationManager,
 *     policy = RevocationFailurePolicy.FAIL_FAST
 * )
 *
 * if (invalidResult != null) {
 *     return invalidResult
 * }
 * // Add warnings to verification result
 * ```
 *
 * **Note:** This is an internal utility used by DefaultCredentialService during verification.
 */
internal object RevocationChecker {
    private val logger = LoggerFactory.getLogger(RevocationChecker::class.java)

    /**
     * Check revocation status with proper error handling.
     *
     * @param credential The credential to check
     * @param revocationManager Revocation manager (if available)
     * @param policy Failure policy to apply
     * @return Pair of (VerificationResult?, List<String>) where first is failure result (if any),
     *         and second is warnings to add to successful verification
     */
    suspend fun checkRevocationStatus(
        credential: VerifiableCredential,
        revocationManager: CredentialRevocationManager?,
        policy: RevocationFailurePolicy,
    ): Pair<VerificationResult.Invalid?, List<String>> {
        if (revocationManager == null) {
            return if (credential.credentialStatus == null) {
                Pair(null, emptyList())
            } else {
                handleRevocationFailure(
                    credential = credential,
                    error = IllegalStateException("No revocation manager configured"),
                    reason = "Credential has a credentialStatus but no revocation manager is configured",
                    policy = policy,
                )
            }
        }
        if (credential.credentialStatus == null) {
            return Pair(null, emptyList())
        }

        return try {
            val revocationStatus = revocationManager.checkRevocationStatus(credential)

            if (revocationStatus.revoked) {
                val errorMessage = "Credential has been revoked${revocationStatus.reason?.let { ": $it" } ?: ""}"
                Pair(
                    VerificationResult.Invalid.Revoked(
                        credential = credential,
                        revokedAt = revocationStatus.revokedAt ?: Clock.System.now(),
                        errors = listOf(errorMessage),
                        warnings = emptyList(),
                        revocationReason = revocationStatus.reason,
                    ),
                    emptyList(),
                )
            } else if (revocationStatus.suspended) {
                val errorMessage = "Credential is suspended${revocationStatus.reason?.let { ": $it" } ?: ""}"
                Pair(
                    VerificationResult.Invalid.Suspended(
                        credential = credential,
                        suspendedAt = revocationStatus.revokedAt,
                        reason = revocationStatus.reason,
                        errors = listOf(errorMessage),
                        warnings = emptyList(),
                    ),
                    emptyList(),
                )
            } else {
                // Credential is not revoked
                Pair(null, emptyList())
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // CancellationException must be the FIRST catch clause so it is never swallowed
            // by a broader handler (e.g. IOException or Exception) in the clauses below.
            throw e
        } catch (e: java.util.concurrent.TimeoutException) {
            handleRevocationFailure(
                credential = credential,
                error = e,
                reason = "Revocation check timed out",
                policy = policy,
            )
        } catch (e: java.net.UnknownHostException) {
            handleRevocationFailure(
                credential = credential,
                error = e,
                reason = "Revocation service unreachable: ${e.message}",
                policy = policy,
            )
        } catch (e: java.net.ConnectException) {
            handleRevocationFailure(
                credential = credential,
                error = e,
                reason = "Revocation service connection refused: ${e.message}",
                policy = policy,
            )
        } catch (e: java.io.IOException) {
            handleRevocationFailure(
                credential = credential,
                error = e,
                reason = "Revocation check I/O error: ${e.message}",
                policy = policy,
            )
        } catch (e: IllegalStateException) {
            handleRevocationFailure(
                credential = credential,
                error = e,
                reason = "Revocation manager error: ${e.message}",
                policy = policy,
            )
        } catch (e: IllegalArgumentException) {
            handleRevocationFailure(
                credential = credential,
                error = e,
                reason = "Invalid revocation check request: ${e.message}",
                policy = policy,
            )
        } catch (e: Exception) {
            handleRevocationFailure(
                credential = credential,
                error = e,
                reason = "Unexpected revocation check error: ${e.message}",
                policy = policy,
            )
        }
    }

    /**
     * Outcome of [checkWithStatusChecker].
     *
     * @property status   The checker's result, or `null` when the checker threw.
     * @property failure  Policy-mandated failure when the status could not be determined.
     * @property warnings Warnings to attach to a successful verification.
     */
    data class StatusCheckOutcome(
        val status: CredentialStatusCheckResult?,
        val failure: VerificationResult.Invalid?,
        val warnings: List<String>,
    )

    /**
     * Runs an engine-level [CredentialStatusChecker] and applies [policy] when the status could
     * not be determined — a [CredentialStatusCheckResult.CheckFailed] result or an exception from
     * the checker. Those are routed through the same [RevocationFailurePolicy] handling as
     * [checkRevocationStatus]: fail closed by default, warn under `FAIL_WITH_WARNING`, log under
     * `FAIL_OPEN`. Conclusive outcomes (valid, revoked, suspended, no status) are returned in
     * [StatusCheckOutcome.status] so the calling engine keeps producing its own typed result.
     */
    suspend fun checkWithStatusChecker(
        credential: VerifiableCredential,
        checker: CredentialStatusChecker?,
        policy: RevocationFailurePolicy,
    ): StatusCheckOutcome {
        if (checker == null) {
            if (credential.credentialStatus == null) {
                return StatusCheckOutcome(null, null, emptyList())
            }
            val (failure, warnings) =
                handleRevocationFailure(
                    credential = credential,
                    error = IllegalStateException("No credential status checker configured"),
                    reason = "Credential has a credentialStatus but no statusChecker is configured",
                    policy = policy,
                )
            return StatusCheckOutcome(null, failure, warnings)
        }
        val status =
            try {
                checker.checkStatus(credential)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                val (failure, warnings) =
                    handleRevocationFailure(credential, e, "Status check error: ${e.message}", policy)
                return StatusCheckOutcome(null, failure, warnings)
            }
        if (status is CredentialStatusCheckResult.CheckFailed) {
            val (failure, warnings) =
                handleRevocationFailure(
                    credential,
                    IllegalStateException(status.reason),
                    "Status check failed: ${status.reason}",
                    policy,
                )
            return StatusCheckOutcome(status, failure, warnings)
        }
        return StatusCheckOutcome(status, null, emptyList())
    }

    /**
     * Handle revocation check failure according to policy.
     *
     * Implements the revocation failure policy pattern:
     * - **FAIL_CLOSED**: Reject credential if revocation cannot be verified (most secure)
     * - **FAIL_WITH_WARNING**: Accept credential but add warning (balanced)
     * - **FAIL_OPEN**: Accept credential silently (most permissive, use with caution)
     *
     * @param credential The credential being verified
     * @param error The exception that occurred during revocation check
     * @param reason Human-readable reason for the failure
     * @param policy The revocation failure policy to apply
     * @return Pair of (VerificationResult.Invalid?, List<String>) where first is failure result (if any),
     *         and second is warnings to add to successful verification
     */
    private fun handleRevocationFailure(
        credential: VerifiableCredential,
        error: Throwable,
        reason: String,
        policy: RevocationFailurePolicy,
    ): Pair<VerificationResult.Invalid?, List<String>> =
        when (policy) {
            RevocationFailurePolicy.FAIL_CLOSED -> {
                // Fail-closed: Reject credential if revocation cannot be checked
                Pair(
                    VerificationResult.Invalid.RevocationCheckFailed(
                        credential = credential,
                        reason = reason,
                        errors = listOf(reason),
                        cause = error,
                    ),
                    emptyList(),
                )
            }
            RevocationFailurePolicy.FAIL_WITH_WARNING -> {
                // Fail-with-warning: Continue verification but add warning
                Pair(
                    null,
                    listOf("Revocation check failed: $reason. Verification continues with warning."),
                )
            }
            RevocationFailurePolicy.FAIL_OPEN -> {
                // Fail-open: accept the credential, but never silently. A verifier running this
                // policy has decided availability outweighs certainty about revocation; that
                // decision still has to be visible in the record afterwards, because the
                // credential is accepted with its status genuinely unknown.
                logger.warn(
                    "Revocation check failed and policy is FAIL_OPEN; accepting credential {} " +
                        "with unknown revocation status: {}",
                    credential.id?.value ?: "<no id>",
                    reason,
                )
                Pair(null, emptyList())
            }
        }
}
