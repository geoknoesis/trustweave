package org.trustweave.credential.requests

import org.trustweave.credential.format.ProofSuiteId
import org.trustweave.credential.identifiers.CredentialId
import org.trustweave.credential.model.CredentialType
import org.trustweave.credential.model.Evidence
import org.trustweave.credential.model.vc.ConfidenceMethod
import org.trustweave.credential.model.vc.CredentialSchema
import org.trustweave.credential.model.vc.CredentialStatus
import org.trustweave.credential.model.vc.CredentialSubject
import org.trustweave.credential.model.vc.Issuer
import org.trustweave.credential.model.vc.LanguageValue
import org.trustweave.credential.model.vc.RefreshService
import org.trustweave.credential.model.vc.RelatedResource
import org.trustweave.credential.model.vc.RenderMethod
import org.trustweave.credential.model.vc.TermsOfUse
import org.trustweave.credential.proof.ProofOptions
import org.trustweave.did.identifiers.VerificationMethodId
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Request for Verifiable Credential issuance.
 *
 * Aligned with W3C VC Data Model v2.0 / v2.1 and v1.1.
 */
data class IssuanceRequest(
    val format: ProofSuiteId,
    val issuer: Issuer,
    val issuerKeyId: VerificationMethodId? = null,
    val credentialSubject: CredentialSubject,
    val type: List<CredentialType>,
    val id: CredentialId? = null,
    val issuedAt: Instant = Clock.System.now(),
    val validFrom: Instant? = null,
    val validUntil: Instant? = null,
    val credentialStatus: CredentialStatus? = null,
    val credentialSchema: CredentialSchema? = null,
    val evidence: List<Evidence>? = null,
    val proofOptions: ProofOptions? = null,
    val name: String? = null,
    val description: String? = null,
    val localizedName: List<LanguageValue>? = null,
    val localizedDescription: List<LanguageValue>? = null,
    val termsOfUse: List<TermsOfUse>? = null,
    val refreshService: RefreshService? = null,
    val relatedResource: List<RelatedResource>? = null,
    val renderMethod: List<RenderMethod>? = null,
    val confidenceMethod: List<ConfidenceMethod>? = null,
    val additionalSubjects: List<CredentialSubject> = emptyList(),
    val additionalStatuses: List<CredentialStatus> = emptyList(),
    val additionalSchemas: List<CredentialSchema> = emptyList(),
)
