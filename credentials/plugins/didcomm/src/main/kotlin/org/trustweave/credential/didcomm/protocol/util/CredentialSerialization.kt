package org.trustweave.credential.didcomm.protocol.util

import kotlinx.serialization.json.*
import org.trustweave.credential.model.vc.VerifiableCredential
import org.trustweave.credential.model.vc.VerifiablePresentation

/**
 * Serialization utilities for credentials in DIDComm protocol context.
 *
 * This provides protocol-specific serialization for embedding credentials
 * in DIDComm message attachments. Format-specific serialization should
 * be handled by format plugins; this utility provides a generic JSON
 * representation for protocol message purposes.
 */
private val didCommAttachmentJson =
    Json {
        prettyPrint = false
        encodeDefaults = false
        classDiscriminator = "@type" // Use @type instead of type to avoid conflict with LinkedDataProof.type
        useArrayPolymorphism = false
    }

/**
 * Serialize VerifiableCredential to JSON for DIDComm message attachments.
 *
 * Uses kotlinx.serialization to serialize the VC model directly.
 */
fun VerifiableCredential.toJsonObject(): JsonObject =
    didCommAttachmentJson.encodeToJsonElement(this) as JsonObject

/**
 * Serialize VerifiablePresentation to JSON for DIDComm message attachments.
 *
 * Uses kotlinx.serialization to serialize the VP model directly.
 */
fun VerifiablePresentation.toJsonObject(): JsonObject =
    didCommAttachmentJson.encodeToJsonElement(this) as JsonObject
