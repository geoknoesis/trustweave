package org.trustweave.credential.results

import kotlinx.serialization.json.JsonElement
import org.trustweave.credential.format.ProofSuiteId
import org.trustweave.credential.model.vc.VerifiableCredential

/**
 * Result of credential issuance operation.
 *
 * Sealed hierarchy for exhaustive, type-safe error handling.
 *
 * **Usage:**
 * ```kotlin
 * when (val result = service.issue(request)) {
 *     is IssuanceResult.Success -> {
 *         val envelope = result.envelope
 *         // Use credential
 *     }
 *     is IssuanceResult.Failure.UnsupportedFormat -> {
 *         // Handle unsupported format
 *     }
 *     // Compiler ensures all cases handled
 * }
 * ```
 */
sealed class IssuanceResult {
    /**
     * Issuance succeeded.
     */
    data class Success(
        val credential: VerifiableCredential,
        val warnings: List<String> = emptyList(),
    ) : IssuanceResult()

    /**
     * Issuance failed.
     */
    sealed class Failure : IssuanceResult() {
        abstract val errors: List<String>
        abstract val warnings: List<String>

        /**
         * Format not supported (no adapter available).
         */
        data class UnsupportedFormat(
            val format: ProofSuiteId,
            val supportedFormats: List<ProofSuiteId> = emptyList(),
            override val errors: List<String> = emptyList(),
            override val warnings: List<String> = emptyList(),
        ) : Failure() {
            constructor(
                format: ProofSuiteId,
                supportedFormats: List<ProofSuiteId> = emptyList(),
            ) : this(
                format = format,
                supportedFormats = supportedFormats,
                errors =
                    if (supportedFormats.isEmpty()) {
                        listOf("Proof suite '${format.value}' is not supported. No proof suites available.")
                    } else {
                        listOf(
                            "Proof suite '${format.value}' is not supported. " +
                                "Supported proof suites: ${supportedFormats.joinToString(", ") { it.value }}",
                        )
                    },
                warnings = emptyList(),
            )
        }

        /**
         * Adapter not ready (not initialized).
         */
        data class AdapterNotReady(
            val format: ProofSuiteId,
            val reason: String? = null,
            override val errors: List<String> = emptyList(),
            override val warnings: List<String> = emptyList(),
        ) : Failure() {
            constructor(
                format: ProofSuiteId,
                reason: String? = null,
            ) : this(
                format = format,
                reason = reason,
                errors =
                    listOf(
                        "Adapter for format '${format.value}' is not ready${reason?.let { ": $it" } ?: ""}",
                    ),
                warnings = emptyList(),
            )
        }

        /**
         * Request validation failed.
         */
        data class InvalidRequest(
            val field: String,
            val reason: String,
            override val errors: List<String> = emptyList(),
            override val warnings: List<String> = emptyList(),
        ) : Failure() {
            constructor(
                field: String,
                reason: String,
            ) : this(
                field = field,
                reason = reason,
                errors = listOf("Invalid request: field '$field' - $reason"),
                warnings = emptyList(),
            )
        }

        /**
         * Issuance failed due to adapter error.
         */
        data class AdapterError(
            val format: ProofSuiteId,
            val reason: String,
            val cause: Throwable? = null,
            override val errors: List<String> = emptyList(),
            override val warnings: List<String> = emptyList(),
            val formatSpecificError: JsonElement? = null,
        ) : Failure() {
            constructor(
                format: ProofSuiteId,
                reason: String,
                cause: Throwable? = null,
            ) : this(
                format = format,
                reason = reason,
                cause = cause,
                errors = listOf("Issuance failed for format '${format.value}': $reason"),
                warnings = emptyList(),
                formatSpecificError = null,
            )
        }

        /**
         * Multiple validation failures.
         */
        data class MultipleFailures(
            val failures: List<Failure>,
            override val errors: List<String> = emptyList(),
            override val warnings: List<String> = emptyList(),
        ) : Failure() {
            init {
                require(failures.isNotEmpty()) { "MultipleFailures requires at least one failure" }
            }

            constructor(
                failures: List<Failure>,
            ) : this(
                failures = failures,
                errors = failures.flatMap { it.errors },
                warnings = failures.flatMap { it.warnings },
            )
        }
    }

    /**
     * True if issuance succeeded.
     */
    val isSuccess: Boolean
        get() = this is Success

    /**
     * True if issuance failed.
     */
    val isFailure: Boolean
        get() = this is Failure

    /**
     * Get the credential if successful, otherwise null.
     */
    val credentialOrNull: VerifiableCredential?
        get() = (this as? Success)?.credential

    /**
     * Get all errors (flattened for nested failures).
     */
    val allErrors: List<String>
        get() =
            when (this) {
                is Success -> emptyList()
                is Failure.UnsupportedFormat -> errors
                is Failure.AdapterNotReady -> errors
                is Failure.InvalidRequest -> errors
                is Failure.AdapterError -> errors
                is Failure.MultipleFailures -> multipleFailureErrors(failures, errors)
            }

    /**
     * Get all warnings.
     */
    val allWarnings: List<String>
        get() =
            when (this) {
                is Success -> warnings
                is Failure -> warnings
            }
}

/**
 * Extension function for fluent result handling.
 */
inline fun <T> IssuanceResult.onSuccess(action: (VerifiableCredential) -> Unit): IssuanceResult {
    if (this is IssuanceResult.Success) action(credential)
    return this
}

inline fun <T> IssuanceResult.onFailure(action: (IssuanceResult.Failure) -> Unit): IssuanceResult {
    if (this is IssuanceResult.Failure) action(this)
    return this
}

/**
 * Get value or throw [IllegalStateException] with a contextual message for each failure case.
 */
fun IssuanceResult.getOrThrow(): VerifiableCredential =
    when (this) {
        is IssuanceResult.Success -> credential
        is IssuanceResult.Failure.UnsupportedFormat -> {
            val suggestion =
                if (supportedFormats.isNotEmpty()) {
                    " Use one of the supported formats: ${supportedFormats.joinToString(", ") { it.value }}"
                } else {
                    " No credential formats are available. Configure credential format support in TrustWeave.build { credentials { ... } }"
                }
            throw IllegalStateException(
                "Unsupported credential format '${format.value}'.$suggestion",
            )
        }
        is IssuanceResult.Failure.AdapterNotReady -> {
            throw IllegalStateException(
                "Credential service adapter not ready: ${reason ?: "Unknown reason"}. " +
                    "Ensure the credential service is properly initialized and configured.",
            )
        }
        is IssuanceResult.Failure.InvalidRequest -> {
            throw IllegalStateException(
                "Invalid issuance request: field '$field' - $reason. " +
                    "Check that all required fields are provided and valid.",
            )
        }
        is IssuanceResult.Failure.AdapterError -> {
            throw IllegalStateException(
                "Credential service error: $reason. " +
                    "This may indicate an issue with the credential service configuration or implementation.",
            )
        }
        is IssuanceResult.Failure.MultipleFailures -> {
            throw IllegalStateException(
                "Credential issuance failed with multiple errors: ${allErrors.joinToString("; ")}",
            )
        }
    }

/**
 * Get value or null.
 */
fun IssuanceResult.getOrNull(): VerifiableCredential? = credentialOrNull

/**
 * Map over success value.
 */
inline fun <R> IssuanceResult.map(transform: (VerifiableCredential) -> VerifiableCredential): IssuanceResult =
    when (this) {
        is IssuanceResult.Success -> IssuanceResult.Success(transform(credential))
        is IssuanceResult.Failure -> this
    }

/**
 * Fold (pattern matching as expression).
 */
inline fun <R> IssuanceResult.fold(
    onFailure: (IssuanceResult.Failure) -> R,
    onSuccess: (VerifiableCredential) -> R,
): R =
    when (this) {
        is IssuanceResult.Success -> onSuccess(credential)
        is IssuanceResult.Failure -> onFailure(this)
    }

/**
 * Errors of a [IssuanceResult.Failure.MultipleFailures]: those of every nested failure, then any error listed on the
 * result itself that the nested failures do not already carry. The convenience constructor copies the nested errors
 * into `errors`, so counting both would report each one twice.
 */
internal fun multipleFailureErrors(
    failures: List<IssuanceResult.Failure>,
    errors: List<String>,
): List<String> {
    val nested = failures.flatMap { it.allErrors }
    val extra = errors.toMutableList()
    nested.forEach { extra.remove(it) }
    return nested + extra
}
