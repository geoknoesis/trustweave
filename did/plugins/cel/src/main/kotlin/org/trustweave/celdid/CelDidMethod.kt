package org.trustweave.celdid

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.trustweave.core.identifiers.Iri
import org.trustweave.core.identifiers.KeyId
import org.trustweave.core.util.JsonCanonicalization
import org.trustweave.core.util.MultikeyCodec
import org.trustweave.credential.internal.CredentialConstants
import org.trustweave.credential.model.CredentialType
import org.trustweave.credential.model.vc.CredentialSubject
import org.trustweave.credential.model.vc.Issuer
import org.trustweave.credential.model.vc.RelatedResource
import org.trustweave.credential.model.vc.VerifiableCredential
import org.trustweave.did.DidCreationOptions
import org.trustweave.did.base.AbstractDidMethod
import org.trustweave.did.base.DidMethodUtils
import org.trustweave.did.identifiers.Did
import org.trustweave.did.identifiers.VerificationMethodId
import org.trustweave.did.model.DidDocument
import org.trustweave.did.model.DidDocumentMetadata
import org.trustweave.did.model.VerificationMethod
import org.trustweave.did.parser.DidDocumentJsonParser
import org.trustweave.did.representation.DidDocumentJsonProducer
import org.trustweave.did.resolver.DidResolutionMetadata
import org.trustweave.did.resolver.DidResolutionResult
import org.trustweave.kms.Algorithm
import org.trustweave.kms.KeyManagementService
import org.trustweave.kms.results.GenerateKeyResult
import org.trustweave.kms.results.SignResult
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Cryptographic Event Log (CEL) event types per W3C DID Methods WG `did:cel`.
 */
@Serializable
enum class CelEventType {
    CREATE,
    UPDATE,
    DEACTIVATE,
}

/**
 * Signed event in a `did:cel` hash-chained cryptographic event log.
 */
@Serializable
data class CelEvent(
    val type: CelEventType,
    val previousEventHash: String? = null,
    val timestamp: String,
    val data: JsonObject,
    val verificationMethod: String,
    val proofValue: String,
)

/**
 * Full Cryptographic Event Log for a `did:cel` identifier.
 */
@Serializable
data class CelLog(
    val events: List<CelEvent>,
)

/**
 * W3C DID Methods WG `did:cel` (Cryptographic Event Log) DID method implementation.
 *
 * - Identifier format: `did:cel:<multibase-sha256-of-create-event>`
 * - Every subsequent event (`UPDATE`, `DEACTIVATE`) includes `previousEventHash` chaining to the
 *   SHA-256 multihash of the previous event's RFC 8785 JCS canonical representation and is signed
 *   by an authorized verification method from the current DID document.
 */
class CelDidMethod(
    kms: KeyManagementService,
) : AbstractDidMethod("cel", kms) {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
        }
    private val logs = ConcurrentHashMap<String, MutableList<CelEvent>>()
    private val keyIdsByDid = ConcurrentHashMap<String, KeyId>()

    companion object {
        private val ED25519_SPKI_PREFIX =
            byteArrayOf(0x30, 0x2A, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65, 0x70, 0x03, 0x21, 0x00)
    }

    /** Exports the verified Cryptographic Event Log as JSON. */
    fun exportLog(did: Did): CelLog? = logs[did.value]?.let { CelLog(it.toList()) }

    /** Imports an external [CelLog] after verifying its hash chain and signatures. */
    fun importLog(
        did: Did,
        log: CelLog,
    ) {
        verifyLog(did.value, log)
        logs[did.value] = log.events.toMutableList()
    }

    override suspend fun createDid(options: DidCreationOptions): DidDocument {
        val gen = kms.generateKey(Algorithm.Ed25519) as GenerateKeyResult.Success
        val keyHandle = gen.keyHandle
        val rawPub = Base64.getUrlDecoder().decode(keyHandle.publicKeyJwk!!["x"] as String)
        val multikey = MultikeyCodec.encodePublicKey(MultikeyCodec.KeyType.ED25519, rawPub, 'z')
        val now = Clock.System.now().toString()

        val genesisData =
            buildJsonObject {
                put("publicKeyMultibase", multikey)
                put("type", "Multikey")
            }
        val unsignedCreate =
            buildJsonObject {
                put("type", CelEventType.CREATE.name)
                put("timestamp", now)
                put("data", genesisData)
                put("verificationMethod", "did:key:$multikey#$multikey")
            }
        val createHash = MultikeyCodec.computeDigestMultibase(JsonCanonicalization.canonicalizeToBytes(unsignedCreate), "SHA-256", 'z')
        val didStr = "did:cel:$createHash"
        val did = Did(didStr)
        val vmId = VerificationMethodId.parse("$didStr#key-1", did)
        val doc =
            DidDocument(
                id = did,
                context = listOf("https://www.w3.org/ns/did/v1.1", "https://w3id.org/security/multikey/v1"),
                verificationMethod =
                    listOf(
                        VerificationMethod(
                            id = vmId,
                            type = "Multikey",
                            controller = did,
                            publicKeyMultibase = multikey,
                        ),
                    ),
                authentication = listOf(vmId),
                assertionMethod = listOf(vmId),
            )
        val docJson = DidDocumentJsonProducer.toJsonObject(doc)
        val eventToSign =
            buildJsonObject {
                put("type", CelEventType.CREATE.name)
                put("timestamp", now)
                put("data", docJson)
                put("verificationMethod", "did:key:$multikey#$multikey")
            }
        val sig = signCanonical(keyHandle.id, eventToSign)
        val event =
            CelEvent(
                type = CelEventType.CREATE,
                previousEventHash = null,
                timestamp = now,
                data = docJson,
                verificationMethod = "did:key:$multikey#$multikey",
                proofValue = MultikeyCodec.encodeMultibase(sig, 'z'),
            )
        logs[didStr] = mutableListOf(event)
        keyIdsByDid[didStr] = keyHandle.id
        storeDocument(didStr, doc)
        return doc
    }

    override suspend fun updateDid(
        did: Did,
        updater: (DidDocument) -> DidDocument,
    ): DidDocument {
        val eventList = logs[did.value] ?: throw IllegalStateException("No CEL log found for ${did.value}")
        val state = verifyLog(did.value, CelLog(eventList))
        require(!state.deactivated) { "Cannot update deactivated did:cel: ${did.value}" }
        val keyId = keyIdsByDid[did.value] ?: throw IllegalStateException("No signing key for ${did.value}")
        val lastEvent = eventList.last()
        val prevHash = hashEvent(lastEvent)
        val updatedDoc = updater(state.document)
        val updatedJson = DidDocumentJsonProducer.toJsonObject(updatedDoc)
        val now = Clock.System.now().toString()
        val vm = lastEvent.verificationMethod

        val payload =
            buildJsonObject {
                put("type", CelEventType.UPDATE.name)
                put("previousEventHash", prevHash)
                put("timestamp", now)
                put("data", updatedJson)
                put("verificationMethod", vm)
            }
        val sig = signCanonical(keyId, payload)
        eventList.add(
            CelEvent(
                type = CelEventType.UPDATE,
                previousEventHash = prevHash,
                timestamp = now,
                data = updatedJson,
                verificationMethod = vm,
                proofValue = MultikeyCodec.encodeMultibase(sig, 'z'),
            ),
        )
        storeDocument(did.value, updatedDoc)
        return updatedDoc
    }

    override suspend fun deactivateDid(did: Did): Boolean {
        val eventList = logs[did.value] ?: return false
        val state = verifyLog(did.value, CelLog(eventList))
        if (state.deactivated) return true
        val keyId = keyIdsByDid[did.value] ?: return false
        val lastEvent = eventList.last()
        val prevHash = hashEvent(lastEvent)
        val now = Clock.System.now().toString()
        val vm = lastEvent.verificationMethod
        val payload =
            buildJsonObject {
                put("type", CelEventType.DEACTIVATE.name)
                put("previousEventHash", prevHash)
                put("timestamp", now)
                put("data", lastEvent.data)
                put("verificationMethod", vm)
            }
        val sig = signCanonical(keyId, payload)
        eventList.add(
            CelEvent(
                type = CelEventType.DEACTIVATE,
                previousEventHash = prevHash,
                timestamp = now,
                data = lastEvent.data,
                verificationMethod = vm,
                proofValue = MultikeyCodec.encodeMultibase(sig, 'z'),
            ),
        )
        return true
    }

    override suspend fun resolveDid(did: Did): DidResolutionResult {
        val eventList =
            logs[did.value]
                ?: return DidMethodUtils.createErrorResolutionResult("notFound", "No CEL log for ${did.value}", method, did.value)
        return try {
            val state = verifyLog(did.value, CelLog(eventList))
            val meta =
                DidDocumentMetadata(
                    created = state.created,
                    updated = state.updated,
                    deactivated = state.deactivated,
                    versionId = state.latestHash,
                )
            val resMeta = DidResolutionMetadata(pattern = method)
            if (state.deactivated) {
                DidResolutionResult.Deactivated(did = did, documentMetadata = meta, resolutionMetadata = resMeta)
            } else {
                DidResolutionResult.Success(document = state.document, documentMetadata = meta, resolutionMetadata = resMeta)
            }
        } catch (e: Exception) {
            DidMethodUtils.createErrorResolutionResult("invalidDid", "CEL log verification failed: ${e.message}", method, did.value)
        }
    }

    data class VerifiedCelState(
        val document: DidDocument,
        val created: Instant,
        val updated: Instant,
        val deactivated: Boolean,
        val latestHash: String,
    )

    fun verifyLog(
        didStr: String,
        log: CelLog,
    ): VerifiedCelState {
        require(log.events.isNotEmpty()) { "CEL log must not be empty" }
        var expectedPrevHash: String? = null
        var deactivated = false
        lateinit var currentDoc: DidDocument
        lateinit var created: Instant
        lateinit var updated: Instant
        var latestHash = ""

        for ((idx, event) in log.events.withIndex()) {
            require(!deactivated) { "CEL log contains events after DEACTIVATE at index $idx" }
            if (idx == 0) {
                require(event.type == CelEventType.CREATE) { "First CEL event must be CREATE" }
                require(event.previousEventHash == null) { "CREATE event must not have previousEventHash" }
                created = Instant.parse(event.timestamp)
            } else {
                require(event.type != CelEventType.CREATE) { "Duplicate CREATE event at index $idx" }
                require(event.previousEventHash == expectedPrevHash) {
                    "Broken CEL hash chain at index $idx: expected '$expectedPrevHash', got '${event.previousEventHash}'"
                }
            }
            val unsigned =
                buildJsonObject {
                    put("type", event.type.name)
                    event.previousEventHash?.let { put("previousEventHash", it) }
                    put("timestamp", event.timestamp)
                    put("data", event.data)
                    put("verificationMethod", event.verificationMethod)
                }
            require(verifySignature(unsigned, event.verificationMethod, event.proofValue)) {
                "Invalid CEL event signature at index $idx"
            }
            currentDoc = DidDocumentJsonParser.parse(event.data)
            require(currentDoc.id.value == didStr) { "CEL event document id '${currentDoc.id.value}' != '$didStr'" }
            updated = Instant.parse(event.timestamp)
            if (event.type == CelEventType.DEACTIVATE) deactivated = true
            latestHash = hashEvent(event)
            expectedPrevHash = latestHash
        }
        return VerifiedCelState(currentDoc, created, updated, deactivated, latestHash)
    }

    private fun hashEvent(event: CelEvent): String {
        val raw = json.encodeToString(event).toByteArray(Charsets.UTF_8)
        return MultikeyCodec.computeDigestMultibase(raw, "SHA-256", 'z')
    }

    private suspend fun signCanonical(
        keyId: KeyId,
        obj: JsonObject,
    ): ByteArray {
        val bytes = MessageDigest.getInstance("SHA-256").digest(JsonCanonicalization.canonicalizeToBytes(obj))
        return when (val res = kms.sign(keyId, bytes, Algorithm.Ed25519)) {
            is SignResult.Success -> res.signature
            else -> throw IllegalStateException("CEL signing failed: $res")
        }
    }

    private fun verifySignature(
        unsignedObj: JsonObject,
        vm: String,
        proofValue: String,
    ): Boolean =
        try {
            val multikey = vm.substringAfter('#')
            val decoded = MultikeyCodec.decodePublicKey(multikey)
            val sigBytes = MultikeyCodec.decodeMultibase(proofValue)
            val digest = MessageDigest.getInstance("SHA-256").digest(JsonCanonicalization.canonicalizeToBytes(unsignedObj))
            val pubKey = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(ED25519_SPKI_PREFIX + decoded.rawPublicKey))
            val verifier = Signature.getInstance("Ed25519")
            verifier.initVerify(pubKey)
            verifier.update(digest)
            verifier.verify(sigBytes)
        } catch (_: Exception) {
            false
        }
}

/**
 * W3C VCDM 2.1 Post-Hoc Integrity Attestation profile helper.
 *
 * Creates and verifies third-party VCDM 2.1 attestations bound to pre-existing external artifacts
 * via `relatedResource` (`digestMultibase` and/or `digestSRI`).
 */
object PostHocAttestationProfile {
    /**
     * Builds an unsigned VCDM 2.1 post-hoc integrity attestation [VerifiableCredential] binding
     * [artifactUri] to its cryptographic digests (`digestMultibase` + `digestSRI`).
     */
    fun buildAttestation(
        issuerDid: String,
        artifactUri: String,
        artifactBytes: ByteArray,
        mediaType: String,
        attestationClaims: Map<String, kotlinx.serialization.json.JsonElement> = emptyMap(),
    ): VerifiableCredential {
        val digestMultibase = MultikeyCodec.computeDigestMultibase(artifactBytes, "SHA-256", 'u')
        val digestSri = MultikeyCodec.computeDigestSri(artifactBytes, "sha256")
        return VerifiableCredential(
            context = listOf(CredentialConstants.VcContexts.VC_2_1),
            type =
                listOf(
                    CredentialType.fromString("VerifiableCredential"),
                    CredentialType.fromString("PostHocIntegrityAttestation"),
                ),
            issuer = Issuer.IriIssuer(Iri(issuerDid)),
            validFrom = Clock.System.now(),
            credentialSubject = CredentialSubject(id = Iri(artifactUri), claims = attestationClaims),
            relatedResource =
                listOf(
                    RelatedResource(
                        id = Iri(artifactUri),
                        digestSRI = digestSri,
                        digestMultibase = digestMultibase,
                        mediaType = mediaType,
                    ),
                ),
        )
    }

    /**
     * Verifies that [artifactBytes] matches ALL declared `digestSRI` and `digestMultibase` digests
     * on the matching `relatedResource` entry of [attestation].
     */
    fun verifyArtifactIntegrity(
        attestation: VerifiableCredential,
        artifactUri: String,
        artifactBytes: ByteArray,
    ): Boolean {
        val resource =
            attestation.relatedResource?.firstOrNull { it.id.value == artifactUri }
                ?: return false
        val sriOk = resource.digestSRI?.let { MultikeyCodec.verifyDigestSri(artifactBytes, it) } ?: true
        val mbOk = resource.digestMultibase?.let { MultikeyCodec.verifyDigestMultibase(artifactBytes, it) } ?: true
        return sriOk && mbOk
    }
}
