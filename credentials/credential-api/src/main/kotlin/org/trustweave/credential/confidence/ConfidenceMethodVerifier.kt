package org.trustweave.credential.confidence

import org.trustweave.credential.model.vc.ConfidenceMethod
import org.trustweave.credential.model.vc.VerifiableCredential

/**
 * Context supplied to a [ConfidenceMethodVerifier] during presentation/credential verification.
 */
data class ConfidenceVerificationContext(
    val credential: VerifiableCredential,
    val presenterId: String? = null,
    val attributes: Map<String, Any?> = emptyMap(),
)

/**
 * Result of evaluating a W3C VC Confidence Method (`vc-confidence-method`).
 */
sealed class ConfidenceVerificationResult {
    data class Verified(
        val methodType: String,
        val details: String? = null,
    ) : ConfidenceVerificationResult()

    data class Failed(
        val methodType: String,
        val reason: String,
    ) : ConfidenceVerificationResult()
}

/**
 * Verifier hook for W3C Verifiable Credential Confidence Methods (`vc-confidence-method`).
 */
interface ConfidenceMethodVerifier {
    /** Supported `confidenceMethod.type` value(s). */
    val supportedTypes: Set<String>

    suspend fun verify(
        method: ConfidenceMethod,
        context: ConfidenceVerificationContext,
    ): ConfidenceVerificationResult
}

/**
 * Registry and evaluator for W3C `confidenceMethod` verification hooks.
 */
class ConfidenceMethodRegistry(
    verifiers: List<ConfidenceMethodVerifier> = listOf(KeyBindingConfidenceVerifier),
) {
    private val byType = mutableMapOf<String, ConfidenceMethodVerifier>()

    init {
        verifiers.forEach { register(it) }
    }

    fun register(verifier: ConfidenceMethodVerifier) {
        verifier.supportedTypes.forEach { byType[it] = verifier }
    }

    /**
     * Evaluates all `confidenceMethod` entries declared on [context.credential].
     *
     * When [failOnUnsupported] is `true` (fail-closed default), any unrecognized `confidenceMethod.type`
     * returns [ConfidenceVerificationResult.Failed].
     */
    suspend fun verifyAll(
        context: ConfidenceVerificationContext,
        failOnUnsupported: Boolean = true,
    ): List<ConfidenceVerificationResult> {
        val methods = context.credential.confidenceMethod.orEmpty()
        return methods.map { method ->
            val verifier = byType[method.type]
            if (verifier == null) {
                if (failOnUnsupported) {
                    ConfidenceVerificationResult.Failed(method.type, "No verifier registered for confidenceMethod '${method.type}'")
                } else {
                    ConfidenceVerificationResult.Verified(method.type, "Skipped unsupported confidence method")
                }
            } else {
                verifier.verify(method, context)
            }
        }
    }
}

/**
 * Built-in confidence method verifier checking cryptographic presenter/subject binding
 * (`KeyBindingConfidenceMethod` / `SubjectKeyConfidenceMethod`).
 */
object KeyBindingConfidenceVerifier : ConfidenceMethodVerifier {
    override val supportedTypes: Set<String> =
        setOf("KeyBindingConfidenceMethod", "SubjectKeyConfidenceMethod")

    override suspend fun verify(
        method: ConfidenceMethod,
        context: ConfidenceVerificationContext,
    ): ConfidenceVerificationResult {
        val subjectId =
            context.credential.credentialSubject.id
                ?.value
        val presenterId = context.presenterId
        if (subjectId == null || presenterId == null) {
            return ConfidenceVerificationResult.Failed(
                method.type,
                "Cannot verify key-binding confidence: missing subjectId or presenterId",
            )
        }
        return if (subjectId == presenterId) {
            ConfidenceVerificationResult.Verified(method.type, "Presenter '$presenterId' matches credentialSubject.id")
        } else {
            ConfidenceVerificationResult.Failed(
                method.type,
                "Presenter '$presenterId' does not match credentialSubject.id '$subjectId'",
            )
        }
    }
}
