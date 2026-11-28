package org.trustweave.trust.dsl.credential

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.trustweave.credential.CredentialService
import org.trustweave.credential.format.ProofSuiteId
import org.trustweave.credential.identifiers.StatusListId
import org.trustweave.credential.model.StatusPurpose
import org.trustweave.credential.model.vc.CredentialStatus
import org.trustweave.credential.model.vc.VerifiableCredential
import org.trustweave.credential.proof.KMS_KEY_ID_OPTION
import org.trustweave.credential.proof.ProofOptions
import org.trustweave.credential.proof.ProofPurpose
import org.trustweave.credential.proof.proofOptionsForIssuance
import org.trustweave.credential.requests.IssuanceRequest
import org.trustweave.credential.results.IssuanceResult
import org.trustweave.credential.revocation.CredentialRevocationManager
import org.trustweave.credential.transform.toJsonLd
import org.trustweave.did.identifiers.Did
import org.trustweave.did.identifiers.VerificationMethodId
import org.trustweave.trust.dsl.credential.CredentialBuilder

/**
 * Issuance Builder DSL.
 *
 * Provides a fluent API for issuing credentials.
 * Focused only on credential-specific operations.
 *
 * **Example Usage**:
 * ```kotlin
 * import org.trustweave.did.identifiers.Did
 * val issuerDid = Did("did:key:university")
 * val issuedCredential = trustWeave.issue {
 *     credential {
 *         id("https://example.edu/credentials/123")
 *         type("DegreeCredential")
 *         issuer(issuerDid)
 *         subject {
 *             id("did:key:student")
 *             "degree" {
 *                 "type" to "BachelorDegree"
 *                 "name" to "Bachelor of Science"
 *             }
 *         }
 *         issued(Clock.System.now())
 *         withRevocation() // Auto-creates status list if needed
 *     }
 *     signedBy(issuerDid, "key-1")
 *     withProof(ProofType.Ed25519Signature2020)
 * }.getOrThrow()
 * ```
 */
class IssuanceBuilder(
    private val credentialService: CredentialService,
    private val revocationManager: CredentialRevocationManager? = null,
    private val defaultProofSuite: ProofSuiteId = ProofSuiteId.VC_LD,
    /**
     * Coroutine dispatcher for I/O-bound operations.
     * Defaults to [Dispatchers.IO] if not provided.
     */
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /**
     * Optional DID resolver for auto-extracting key IDs from DIDs.
     * If provided, enables signedBy(Did) overload that auto-extracts key ID.
     */
    private val didResolver: org.trustweave.did.resolver.DidResolver? = null,
    /**
     * Anchor every issued credential to [defaultChain] when true (`credentials { autoAnchor(true) }`).
     *
     * What is written is a SHA-256 **digest envelope**, never the credential itself. Anchoring
     * exists to prove a credential existed and has not been altered; publishing its
     * `credentialSubject` would put the subject's claims on a public ledger permanently, and the
     * default payload mode for an anchor client is full-payload. A single configuration flag must
     * not be able to do that. Callers that genuinely want the whole document on-chain can still
     * call `trustWeave.blockchains.anchor(credential, ...)` explicitly.
     */
    private val autoAnchor: Boolean = false,
    /** Chain ID used by [autoAnchor] (`credentials { defaultChain("...") }`). */
    private val defaultChain: String? = null,
    /** Anchor service used by [autoAnchor]; null when no anchor layer is configured. */
    private val blockchainService: org.trustweave.anchor.services.BlockchainService? = null,
    /**
     * Optional DID method registry used to resolve underlying KMS key IDs for DID methods
     * (such as `did:key`) whose verification method fragment differs from the KMS key handle.
     */
    private val didRegistry: org.trustweave.did.registry.DidMethodRegistry? = null,
) {
    private var credential: VerifiableCredential? = null
    private var issuerDid: Did? = null
    private var issuerKeyId: String? = null
    private var proofSuite: ProofSuiteId? = null
    private var challenge: String? = null
    private var domain: String? = null
    private var autoRevocation: Boolean = false

    /**
     * Suite-specific options threaded into [ProofOptions.additionalOptions] when [build] runs.
     *
     * `internal` so that extension functions in sub-packages (e.g.
     * `org.trustweave.trust.dsl.credential.jades`) can configure proof-engine-specific knobs
     * without polluting the main DSL surface or forcing every caller to hand-build a
     * [ProofOptions] map.
     */
    internal val additionalProofOptions: MutableMap<String, Any?> = mutableMapOf()

    /**
     * Inject a suite-specific option into [ProofOptions.additionalOptions].
     *
     * Prefer typed extension functions (e.g. `withJadesProfile(...)`) where they exist; this
     * setter is the low-level escape hatch for engines that do not yet have a typed extension.
     */
    fun additionalOption(
        key: String,
        value: Any?,
    ) {
        require(key.isNotBlank()) { "Additional option key cannot be blank" }
        additionalProofOptions[key] = value
    }

    /**
     * Override the proof suite from outside this builder (used by typed extensions such as
     * `withJadesProfile` that imply a specific [ProofSuiteId]).
     */
    internal fun setProofSuite(suite: ProofSuiteId) {
        this.proofSuite = suite
    }

    /**
     * Guard flag: set to true the first time [build] runs so that a second call is rejected
     * before it can allocate another status-list index.
     * AtomicBoolean is used so that concurrent calls cannot both pass the guard simultaneously.
     */
    private val buildCalled =
        java.util.concurrent.atomic
            .AtomicBoolean(false)

    /**
     * Set the credential to issue (can be built inline).
     */
    fun credential(block: CredentialBuilder.() -> Unit) {
        val builder = CredentialBuilder()
        builder.block()
        credential = builder.build()
    }

    /**
     * Set the credential directly.
     */
    fun credential(credential: VerifiableCredential) {
        this.credential = credential
    }

    /**
     * Set issuer DID for signing, automatically extracting the key ID.
     *
     * This method resolves the DID and extracts the first verification method's
     * key ID automatically. The resolution happens during build().
     *
     * **Example:**
     * ```kotlin
     * val issuerDid = trustWeave.createDid { }.getOrThrowDid()
     * val credential = trustWeave.issue {
     *     credential { ... }
     *     signedBy(issuerDid)  // Key ID auto-extracted during build
     * }
     * ```
     *
     * @param issuerDid The issuer DID (key ID will be auto-extracted during build)
     */
    fun signedBy(issuerDid: Did) {
        this.issuerDid = issuerDid
        // Key ID will be resolved during build() if didResolver is available
        this.issuerKeyId = null // Mark for lazy resolution
    }

    /**
     * Set issuer DID and explicit key ID for signing.
     *
     * Use this method when you need to specify a particular key ID from the DID document.
     *
     * **Example:**
     * ```kotlin
     * val issuerDid = trustWeave.createDid { }.getOrThrowDid()
     * val credential = trustWeave.issue {
     *     credential { ... }
     *     signedBy(issuerDid, "key-1")  // Explicit key ID
     * }
     * ```
     *
     * @param issuerDid The issuer DID
     * @param keyId The key ID (fragment part, e.g., "key-1")
     */
    fun signedBy(
        issuerDid: Did,
        keyId: String,
    ) {
        require(keyId.isNotBlank()) { "Key ID cannot be blank" }
        this.issuerDid = issuerDid
        this.issuerKeyId = keyId
    }

    /**
     * Set proof suite.
     *
     * @param suite The proof suite to use for signing
     */
    fun withProof(suite: ProofSuiteId) {
        this.proofSuite = suite
    }

    /**
     * Set challenge for proof.
     */
    fun challenge(challenge: String) {
        this.challenge = challenge
    }

    /**
     * Set domain for proof.
     */
    fun domain(domain: String) {
        this.domain = domain
    }

    /**
     * Enable automatic revocation support (creates status list if needed).
     */
    fun withRevocation() {
        this.autoRevocation = true
    }

    /**
     * Build and issue the credential.
     *
     * **Must be called at most once per [IssuanceBuilder] instance.** When [withRevocation] is
     * enabled, a status-list index is allocated as part of this call.  Calling [build] a second
     * time would allocate a new (orphaned) index even if the first call failed, permanently
     * consuming capacity in the status list.  Create a new [IssuanceBuilder] instance for each
     * issuance attempt.
     *
     * This operation performs I/O-bound work (credential issuance, status list operations)
     * and uses the configured dispatcher. It is non-blocking and can be cancelled.
     *
     * @return Sealed result type with success or detailed failure information
     */
    suspend fun build(): IssuanceResult =
        withContext(ioDispatcher) {
            // Prevent repeated calls from orphaning multiple status-list indices.
            // compareAndSet atomically flips false→true; if it returns false another call got here first.
            if (!buildCalled.compareAndSet(false, true)) {
                return@withContext IssuanceResult.Failure.InvalidRequest(
                    field = "build",
                    reason = "IssuanceBuilder.build() may only be called once per builder instance",
                )
            }

            val cred =
                credential ?: return@withContext IssuanceResult.Failure.InvalidRequest(
                    field = "credential",
                    reason = "Credential is required. Use credential { ... } to build the credential.",
                )
            val resolvedIssuerDid =
                issuerDid ?: return@withContext IssuanceResult.Failure.InvalidRequest(
                    field = "issuerIdentity",
                    reason = "Issuer DID is required. Use signedBy(issuerDid, keyId) to specify the issuer.",
                )

            // Auto-resolve key ID if not provided but DID resolver is available
            val resolvedKeyId: String? =
                if (issuerKeyId != null) {
                    issuerKeyId
                } else {
                    if (didResolver == null) {
                        return@withContext IssuanceResult.Failure.InvalidRequest(
                            field = "issuerKeyId",
                            reason =
                                "Issuer key ID is required and no DID resolver is configured for auto-extraction. " +
                                    "Use signedBy(issuerDid, keyId) to specify the key ID explicitly.",
                        )
                    }
                    val resolution = didResolver.resolve(resolvedIssuerDid)
                    when (resolution) {
                        is org.trustweave.did.resolver.DidResolutionResult.Success -> {
                            resolution.document.verificationMethod.firstOrNull()?.let { vm ->
                                vm.id.value
                                    .substringAfter("#", missingDelimiterValue = "")
                                    .takeIf { it.isNotEmpty() }
                            } ?: return@withContext IssuanceResult.Failure.InvalidRequest(
                                field = "issuerKeyId",
                                reason = "DID '${resolvedIssuerDid.value}' resolved successfully but has no verification methods",
                            )
                        }
                        is org.trustweave.did.resolver.DidResolutionResult.Failure -> {
                            val errorMessage =
                                when (resolution) {
                                    is org.trustweave.did.resolver.DidResolutionResult.Failure.NotFound ->
                                        resolution.reason ?: "DID not found"
                                    is org.trustweave.did.resolver.DidResolutionResult.Failure.InvalidFormat ->
                                        resolution.reason
                                    is org.trustweave.did.resolver.DidResolutionResult.Failure.MethodNotRegistered ->
                                        "DID method '${resolution.method}' is not registered"
                                    is org.trustweave.did.resolver.DidResolutionResult.Failure.ResolutionError ->
                                        resolution.reason
                                    is org.trustweave.did.resolver.DidResolutionResult.Failure.OptionsError ->
                                        resolution.reason
                                }
                            return@withContext IssuanceResult.Failure.InvalidRequest(
                                field = "issuerDid",
                                reason = "Failed to resolve issuer DID '${resolvedIssuerDid.value}': $errorMessage",
                            )
                        }
                        is org.trustweave.did.resolver.DidResolutionResult.Deactivated -> {
                            // §4.4: a deactivated DID resolves to no document. A revoked issuer
                            // identity must not be usable to auto-extract a signing key.
                            return@withContext IssuanceResult.Failure.InvalidRequest(
                                field = "issuerDid",
                                reason = "Issuer DID '${resolvedIssuerDid.value}' is deactivated",
                            )
                        }
                    }
                }

            // Build verification method ID — normalize resolvedKeyId to just the fragment first so
            // that a full "did:example:abc#key-1" value and a bare "key-1" value both produce the
            // same result and there is no double-# ambiguity.
            // resolvedKeyId is guaranteed non-null here: every null-producing code path above
            // performs a return@withContext before reaching this line.
            val resolvedKeyIdNonNull =
                resolvedKeyId ?: return@withContext IssuanceResult.Failure.InvalidRequest(
                    field = "issuerKeyId",
                    reason = "Could not determine issuer key ID",
                )
            val normalizedKeyId =
                if (resolvedKeyIdNonNull.contains("#")) {
                    resolvedKeyIdNonNull.substringAfter("#")
                } else {
                    resolvedKeyIdNonNull
                }
            val verificationMethodId = "${resolvedIssuerDid.value}#$normalizedKeyId" // normalizedKeyId is non-null per guard above

            // Validate the verification method ID BEFORE a status-list index is allocated: a request
            // that is rejected here must not consume (and then have to give back) any capacity.
            val parsedVmId =
                try {
                    VerificationMethodId.parse(verificationMethodId)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return@withContext IssuanceResult.Failure.InvalidRequest(
                        field = "issuerKeyId",
                        reason = "Could not parse verification method ID '$verificationMethodId': ${e.message}",
                    )
                }

            // The status-list index THIS build allocated, or null. Set only by the auto-revocation
            // block below, never for a caller-supplied credentialStatus: releasing an index this build did
            // not allocate could hand out a slot that belongs to someone else's credential.
            var allocated: AllocatedStatusIndex? = null

            // Handle auto-revocation if enabled
            var credentialToIssue = cred
            if (autoRevocation && credentialToIssue.credentialStatus == null) {
                if (revocationManager != null) {
                    // SEC-09: use findOrCreateStatusList to reuse an existing active status list for
                    // the same issuer+purpose instead of creating a new list per credential, which
                    // would exhaust status-list capacity very quickly.
                    val statusListId =
                        try {
                            revocationManager.findOrCreateStatusList(
                                issuerDid = resolvedIssuerDid.value,
                                purpose = StatusPurpose.REVOCATION,
                            )
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            return@withContext IssuanceResult.Failure.AdapterError(
                                format = proofSuite ?: defaultProofSuite,
                                reason =
                                    "Failed to find or create status list for revocation. " +
                                        "This is required when withRevocation() is enabled. " +
                                        "Error: ${e.message}",
                                cause = e,
                            )
                        }

                    // Get a unique index for this credential.
                    // If the credential has no ID yet, generate a UUID and assign it back so that
                    // the status-list entry key and the issued credential ID are the same value.
                    val credentialId =
                        credentialToIssue.id?.value ?: java.util.UUID
                            .randomUUID()
                            .toString()
                    if (credentialToIssue.id == null) {
                        credentialToIssue =
                            credentialToIssue.copy(
                                id =
                                    org.trustweave.credential.identifiers
                                        .CredentialId(credentialId),
                            )
                    }
                    val statusIndex =
                        try {
                            revocationManager.assignCredentialIndex(credentialId, statusListId)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            return@withContext IssuanceResult.Failure.AdapterError(
                                format = proofSuite ?: defaultProofSuite,
                                reason = "Failed to assign credential status index: ${e.message}",
                                cause = e,
                            )
                        }

                    allocated = AllocatedStatusIndex(statusListId, statusIndex)

                    // Add credential status to credential
                    val credentialStatus =
                        CredentialStatus(
                            id = StatusListId("urn:statuslist:${statusListId.value}#$statusIndex"),
                            type = "StatusList2021Entry",
                            statusPurpose = StatusPurpose.REVOCATION,
                            statusListIndex = statusIndex.toString(),
                            statusListCredential = statusListId,
                        )

                    credentialToIssue = credentialToIssue.copy(credentialStatus = credentialStatus)
                } else {
                    return@withContext IssuanceResult.Failure.AdapterError(
                        format = proofSuite ?: defaultProofSuite,
                        reason =
                            "Revocation requested but revocation manager is not configured. " +
                                "Configure it in TrustWeave.build { revocation { provider(\"inMemory\") } }",
                    )
                }
            }

            val proofSuiteToUse = proofSuite ?: defaultProofSuite

            // Issue (and optionally anchor) as one unit so that the allocated status-list index is given
            // back on EVERY path that does not deliver the credential: a Failure result, an exception
            // (cancellation included, which is rethrown after the release), and a failed auto-anchor.
            // It is never released when issuance succeeded, and never twice.
            suspend fun issueAndAnchor(): IssuanceResult {
                // Build IssuanceRequest from VerifiableCredential
                val request =
                    IssuanceRequest(
                        format = proofSuiteToUse,
                        issuer = credentialToIssue.issuer,
                        issuerKeyId = parsedVmId,
                        credentialSubject = credentialToIssue.credentialSubject,
                        type = credentialToIssue.type,
                        id = credentialToIssue.id,
                        issuedAt =
                            credentialToIssue.issuanceDate ?: kotlin.time.Clock.System
                                .now(),
                        // null for VC 2.0-only credentials
                        validFrom = credentialToIssue.validFrom,
                        validUntil = credentialToIssue.validUntil ?: credentialToIssue.expirationDate,
                        credentialStatus = credentialToIssue.credentialStatus,
                        credentialSchema = credentialToIssue.credentialSchema,
                        evidence = credentialToIssue.evidence,
                        proofOptions =
                            run {
                                val base =
                                    if (challenge == null && domain == null) {
                                        proofOptionsForIssuance(verificationMethod = verificationMethodId)
                                    } else {
                                        ProofOptions(
                                            purpose = ProofPurpose.AssertionMethod,
                                            challenge = challenge,
                                            domain = domain,
                                            verificationMethod = verificationMethodId,
                                        )
                                    }
                                val effectiveAdditionalOptions =
                                    buildMap<String, Any?> {
                                        putAll(additionalProofOptions)
                                        val existingKmsKeyId = (get(KMS_KEY_ID_OPTION) as? String)?.takeIf { it.isNotBlank() }
                                        if (existingKmsKeyId == null) {
                                            didRegistry
                                                ?.get(resolvedIssuerDid.method)
                                                ?.kmsKeyIdFor(resolvedIssuerDid)
                                                ?.value
                                                ?.takeIf { it.isNotBlank() }
                                                ?.let { put(KMS_KEY_ID_OPTION, it) }
                                        }
                                    }
                                if (effectiveAdditionalOptions.isEmpty()) {
                                    base
                                } else {
                                    base.withAdditionalOptions(effectiveAdditionalOptions)
                                }
                            },
                    )

                // Issue credential using CredentialService
                val issueResult = credentialService.issue(request)

                // Auto-anchor. Follows the withRevocation() precedent above: an opt-in side-effect that
                // cannot be performed fails the issuance rather than being skipped. Silently not anchoring
                // is precisely the defect this path was added to fix, so "best effort" is not an option —
                // a caller who asked for an anchor and received an un-anchored credential with a Success
                // result has no way to find out.
                if (!autoAnchor || issueResult !is IssuanceResult.Success) {
                    return issueResult
                }

                val chainId =
                    defaultChain
                        ?: return IssuanceResult.Failure.InvalidRequest(
                            field = "defaultChain",
                            reason =
                                "autoAnchor is enabled but no chain is configured. " +
                                    "Set credentials { defaultChain(\"<caip-2-chain-id>\") }.",
                        )
                val anchorService =
                    blockchainService
                        ?: return IssuanceResult.Failure.AdapterError(
                            format = proofSuiteToUse,
                            reason =
                                "autoAnchor is enabled but no anchor layer is configured. " +
                                    "Add an anchor { chain(\"$chainId\") { ... } } block.",
                            cause = null,
                        )

                try {
                    // A digest envelope, not the credential — see the [autoAnchor] KDoc.
                    // The digest is over the RFC 8785 (JCS) canonical form, so any verifier can take the
                    // same credential, in any key order, and check it with BlockchainAnchorClient.verifyAnchor.
                    val envelope =
                        org.trustweave.anchor.AnchorDigest.envelope(
                            issueResult.credential.toJsonLd(),
                            "application/vc+json",
                        )
                    anchorService.anchor(
                        data = envelope,
                        serializer =
                            kotlinx.serialization.json.JsonObject
                                .serializer(),
                        chainId = chainId,
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return IssuanceResult.Failure.AdapterError(
                        format = proofSuiteToUse,
                        reason =
                            "Credential was issued but auto-anchoring to '$chainId' failed. " +
                                "This is required when autoAnchor is enabled. Error: ${e.message}",
                        cause = e,
                    )
                }

                return issueResult
            }

            suspend fun releaseAllocated(): Boolean? {
                val toRelease = allocated ?: return null
                allocated = null // at most one release per build
                // NonCancellable: the release must still run when the caller was cancelled.
                return withContext(NonCancellable) {
                    try {
                        revocationManager?.releaseStatusListIndex(toRelease.listId, toRelease.index) ?: false
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        false
                    }
                }
            }

            // On any abnormal exit (cancellation included) release the index, then rethrow unchanged.
            suspend fun abortWith(cause: Throwable) {
                val toRelease = allocated
                if (toRelease != null) {
                    val released = releaseAllocated()
                    if (released != true) cause.addSuppressed(UnreleasedStatusIndexException(toRelease))
                }
            }

            val outcome =
                try {
                    issueAndAnchor()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    abortWith(e)
                    throw e
                } catch (e: Exception) {
                    abortWith(e)
                    throw e
                }

            if (outcome is IssuanceResult.Failure) {
                val toRelease = allocated
                // The credential bound to the index was never delivered: hand the index back and keep
                // the original failure (subtype, reason, cause). When the manager cannot release it,
                // say so in a warning.
                if (toRelease != null && releaseAllocated() != true) {
                    return@withContext outcome.withWarning(
                        "Credential issuance failed after status-list index ${toRelease.index} was " +
                            "assigned in status list ${toRelease.listId.value}; that index could not be " +
                            "released and stays allocated but unused.",
                    )
                }
            }
            outcome
        }
}

/** A status-list slot allocated by one [IssuanceBuilder.build] call, eligible for release if issuance fails. */
private data class AllocatedStatusIndex(
    val listId: StatusListId,
    val index: Int,
)

/** Attached as a suppressed exception when issuance threw and the allocated index could not be released. */
internal class UnreleasedStatusIndexException(
    allocation: Any,
) : RuntimeException("Status-list index allocation could not be released and stays allocated but unused: $allocation")

/** The same failure with [warning] appended to its warnings; subtype, reason and cause are kept. */
internal fun IssuanceResult.Failure.withWarning(warning: String): IssuanceResult.Failure =
    when (this) {
        is IssuanceResult.Failure.UnsupportedFormat -> copy(warnings = warnings + warning)
        is IssuanceResult.Failure.AdapterNotReady -> copy(warnings = warnings + warning)
        is IssuanceResult.Failure.InvalidRequest -> copy(warnings = warnings + warning)
        is IssuanceResult.Failure.AdapterError -> copy(warnings = warnings + warning)
        is IssuanceResult.Failure.MultipleFailures -> copy(warnings = warnings + warning)
    }
