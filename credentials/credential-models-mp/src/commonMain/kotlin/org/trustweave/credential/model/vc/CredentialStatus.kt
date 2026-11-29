package org.trustweave.credential.model.vc

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import org.trustweave.core.identifiers.Iri
import org.trustweave.credential.identifiers.StatusListId
import org.trustweave.credential.model.StatusPurpose

/**
 * VC Credential Status — status entry per W3C Verifiable Credentials Data Model 2.0 and
 * W3C Bitstring Status List v1.0 / v1.1.
 *
 * Supports single-bit (`revocation`, `suspension`, `refresh`) and multi-bit (`statusSize > 1`
 * with mandatory `statusMessage` lookup table and optional `statusReference`) status entries.
 */
@Serializable
data class CredentialStatus(
    val id: StatusListId,
    val type: String = "BitstringStatusListEntry",
    val statusPurpose: StatusPurpose = StatusPurpose.REVOCATION,
    val statusListIndex: String? = null,
    val statusListCredential: StatusListId? = null,
    val formatData: Map<String, JsonElement> = emptyMap(),
    val statusSize: Int? = null,
    val statusMessage: List<StatusMessage>? = null,
    val statusReference: Iri? = null,
    val ttl: Long? = null,
)
