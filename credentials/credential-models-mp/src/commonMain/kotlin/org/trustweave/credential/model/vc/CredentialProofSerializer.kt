package org.trustweave.credential.model.vc

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.trustweave.core.serialization.SerializationModule
import org.trustweave.credential.internal.CredentialConstants
import kotlin.time.Instant

/**
 * Spec-clean serializer for [CredentialProof].
 *
 * **Wire conformance:** Emits clean W3C Data Integrity / Linked Data / JOSE / COSE JSON
 * **without** injecting a synthetic `"@type"` discriminator property (in JSON-LD, `@type` aliases
 * `type` and broke interoperability with external W3C Data Integrity verifiers).
 *
 * **Deserialization:** Infers the [CredentialProof] subtype structurally from standard fields
 * (`cryptosuite` / `type == "DataIntegrityProof"`, `proofValue`/`verificationMethod`, `sdJwtVc`,
 * `jwt`, `coseSign1`, `deviceResponse`, `jws`+`profile`), while continuing to accept legacy
 * `"@type"`-tagged JSON for backward-compatible reads of previously persisted credentials.
 */
object CredentialProofSerializer : KSerializer<CredentialProof> {
    private val json =
        Json {
            prettyPrint = false
            encodeDefaults = false
            ignoreUnknownKeys = true
            useArrayPolymorphism = false
            serializersModule = SerializationModule.default
        }

    private val DATA_INTEGRITY_KNOWN_KEYS =
        setOf(
            "@type",
            "type",
            "cryptosuite",
            "created",
            "verificationMethod",
            "proofPurpose",
            "proofValue",
            "id",
            "expires",
            "domain",
            "challenge",
            "nonce",
            "previousProof",
            "additionalProperties",
        )

    private val LINKED_DATA_KNOWN_KEYS =
        setOf(
            "@type",
            "type",
            "created",
            "verificationMethod",
            "proofPurpose",
            "proofValue",
            "jws",
            "additionalProperties",
        )

    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("CredentialProof")

    override fun serialize(
        encoder: Encoder,
        value: CredentialProof,
    ) {
        when (encoder) {
            is JsonEncoder -> encoder.encodeJsonElement(encodeToJsonObject(value))
            else ->
                when (value) {
                    is CredentialProof.DataIntegrityProof ->
                        CredentialProof.DataIntegrityProof.serializer().serialize(encoder, value)
                    is CredentialProof.LinkedDataProof ->
                        CredentialProof.LinkedDataProof.serializer().serialize(encoder, value)
                    is CredentialProof.JwtProof ->
                        CredentialProof.JwtProof.serializer().serialize(encoder, value)
                    is CredentialProof.CoseProof ->
                        CredentialProof.CoseProof.serializer().serialize(encoder, value)
                    is CredentialProof.SdJwtVcProof ->
                        CredentialProof.SdJwtVcProof.serializer().serialize(encoder, value)
                    is CredentialProof.MdocProof ->
                        CredentialProof.MdocProof.serializer().serialize(encoder, value)
                    is CredentialProof.JAdES ->
                        CredentialProof.JAdES.serializer().serialize(encoder, value)
                }
        }
    }

    fun encodeToJsonObject(value: CredentialProof): JsonObject =
        when (value) {
            is CredentialProof.DataIntegrityProof ->
                buildJsonObject {
                    value.id?.let { put("id", it) }
                    put("type", value.type)
                    put("cryptosuite", value.cryptosuite)
                    value.created?.let { put("created", it.toString()) }
                    put("verificationMethod", value.verificationMethod)
                    put("proofPurpose", value.proofPurpose)
                    value.expires?.let { put("expires", it.toString()) }
                    value.domain?.let { put("domain", it) }
                    value.challenge?.let { put("challenge", it) }
                    value.nonce?.let { put("nonce", it) }
                    value.previousProof?.takeIf { it.isNotEmpty() }?.let { prev ->
                        if (prev.size == 1) {
                            put("previousProof", prev.first())
                        } else {
                            put("previousProof", JsonArray(prev.map { JsonPrimitive(it) }))
                        }
                    }
                    put("proofValue", value.proofValue)
                    value.additionalProperties.forEach { (k, v) ->
                        if (k !in DATA_INTEGRITY_KNOWN_KEYS) put(k, v)
                    }
                }
            is CredentialProof.LinkedDataProof ->
                buildJsonObject {
                    put("type", value.type)
                    put("created", value.created.toString())
                    put("verificationMethod", value.verificationMethod)
                    put("proofPurpose", value.proofPurpose)
                    put("proofValue", value.proofValue)
                    value.additionalProperties.forEach { (k, v) ->
                        if (k !in LINKED_DATA_KNOWN_KEYS) put(k, v)
                    }
                }
            is CredentialProof.JwtProof -> json.encodeToJsonElement(value).jsonObject
            is CredentialProof.CoseProof -> json.encodeToJsonElement(value).jsonObject
            is CredentialProof.SdJwtVcProof -> json.encodeToJsonElement(value).jsonObject
            is CredentialProof.MdocProof -> json.encodeToJsonElement(value).jsonObject
            is CredentialProof.JAdES -> json.encodeToJsonElement(value).jsonObject
        }

    override fun deserialize(decoder: Decoder): CredentialProof {
        if (decoder !is JsonDecoder) {
            throw SerializationException("CredentialProofSerializer requires JsonDecoder")
        }
        val jsonElement = decoder.decodeJsonElement()
        val obj = jsonElement.jsonObject
        return decodeFromJsonObject(obj)
    }

    internal fun decodeFromJsonObject(obj: JsonObject): CredentialProof {
        // 1. Honor legacy "@type" discriminator when reading previously serialized TrustWeave proofs
        when (val legacyDiscriminator = obj["@type"]?.jsonPrimitive?.contentOrNull) {
            "DataIntegrityProof" -> return decodeDataIntegrityProof(obj)
            "LinkedDataProof" -> return decodeLinkedDataProof(obj)
            "JwtProof" -> return json.decodeFromJsonElement<CredentialProof.JwtProof>(obj)
            "CoseProof" -> return json.decodeFromJsonElement<CredentialProof.CoseProof>(obj)
            "SdJwtVcProof" -> return json.decodeFromJsonElement<CredentialProof.SdJwtVcProof>(obj)
            "MdocProof" -> return json.decodeFromJsonElement<CredentialProof.MdocProof>(obj)
            "JAdES" -> return json.decodeFromJsonElement<CredentialProof.JAdES>(obj)
            null -> Unit
            else -> throw SerializationException("Unknown CredentialProof @type: $legacyDiscriminator")
        }

        // 2. Structural inference for spec-clean W3C / JOSE / COSE / mDoc / JAdES proofs
        val typeField = obj["type"]?.jsonPrimitive?.contentOrNull
        return when {
            typeField == CredentialConstants.ProofTypes.DATA_INTEGRITY_PROOF || obj.containsKey("cryptosuite") ->
                decodeDataIntegrityProof(obj)
            obj.containsKey("verificationMethod") && obj.containsKey("proofPurpose") ->
                decodeLinkedDataProof(obj)
            obj.containsKey("sdJwtVc") ->
                json.decodeFromJsonElement<CredentialProof.SdJwtVcProof>(obj)
            obj.containsKey("jwt") ->
                json.decodeFromJsonElement<CredentialProof.JwtProof>(obj)
            obj.containsKey("coseSign1") ->
                json.decodeFromJsonElement<CredentialProof.CoseProof>(obj)
            obj.containsKey("deviceResponse") ->
                json.decodeFromJsonElement<CredentialProof.MdocProof>(obj)
            obj.containsKey("jws") && obj.containsKey("profile") ->
                json.decodeFromJsonElement<CredentialProof.JAdES>(obj)
            else ->
                throw SerializationException(
                    "Unable to determine CredentialProof variant from keys: ${obj.keys.sorted()}",
                )
        }
    }

    private fun decodeDataIntegrityProof(obj: JsonObject): CredentialProof.DataIntegrityProof {
        val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: CredentialConstants.ProofTypes.DATA_INTEGRITY_PROOF
        val cryptosuite =
            obj["cryptosuite"]?.jsonPrimitive?.contentOrNull
                ?: throw SerializationException("DataIntegrityProof missing 'cryptosuite'")
        val verificationMethod =
            obj["verificationMethod"]?.jsonPrimitive?.contentOrNull
                ?: throw SerializationException("DataIntegrityProof missing 'verificationMethod'")
        val proofPurpose =
            obj["proofPurpose"]?.jsonPrimitive?.contentOrNull
                ?: throw SerializationException("DataIntegrityProof missing 'proofPurpose'")
        val proofValue =
            obj["proofValue"]?.jsonPrimitive?.contentOrNull
                ?: throw SerializationException("DataIntegrityProof missing 'proofValue'")
        val created = obj["created"]?.jsonPrimitive?.contentOrNull?.let { Instant.parse(it) }
        val expires = obj["expires"]?.jsonPrimitive?.contentOrNull?.let { Instant.parse(it) }
        val prev =
            when (val p = obj["previousProof"]) {
                is JsonPrimitive -> listOfNotNull(p.contentOrNull)
                is JsonArray -> p.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                else -> null
            }
        val extra =
            buildMap {
                (obj["additionalProperties"] as? JsonObject)?.forEach { (k, v) -> put(k, v) }
                obj.forEach { (k, v) -> if (k !in DATA_INTEGRITY_KNOWN_KEYS) put(k, v) }
            }
        return CredentialProof.DataIntegrityProof(
            type = type,
            cryptosuite = cryptosuite,
            created = created,
            verificationMethod = verificationMethod,
            proofPurpose = proofPurpose,
            proofValue = proofValue,
            id = obj["id"]?.jsonPrimitive?.contentOrNull,
            expires = expires,
            domain = obj["domain"]?.jsonPrimitive?.contentOrNull,
            challenge = obj["challenge"]?.jsonPrimitive?.contentOrNull,
            nonce = obj["nonce"]?.jsonPrimitive?.contentOrNull,
            previousProof = prev,
            additionalProperties = extra,
        )
    }

    private fun decodeLinkedDataProof(obj: JsonObject): CredentialProof.LinkedDataProof {
        val type =
            obj["type"]?.jsonPrimitive?.contentOrNull
                ?: throw SerializationException("LinkedDataProof missing 'type'")
        val createdStr =
            obj["created"]?.jsonPrimitive?.contentOrNull
                ?: throw SerializationException("LinkedDataProof missing 'created'")
        val verificationMethod =
            obj["verificationMethod"]?.jsonPrimitive?.contentOrNull
                ?: throw SerializationException("LinkedDataProof missing 'verificationMethod'")
        val proofPurpose =
            obj["proofPurpose"]?.jsonPrimitive?.contentOrNull
                ?: throw SerializationException("LinkedDataProof missing 'proofPurpose'")
        val proofValue =
            obj["proofValue"]?.jsonPrimitive?.contentOrNull
                ?: obj["jws"]?.jsonPrimitive?.contentOrNull
                ?: throw SerializationException("LinkedDataProof missing 'proofValue'")
        val extra =
            buildMap {
                (obj["additionalProperties"] as? JsonObject)?.forEach { (k, v) -> put(k, v) }
                obj.forEach { (k, v) -> if (k !in LINKED_DATA_KNOWN_KEYS) put(k, v) }
            }
        return CredentialProof.LinkedDataProof(
            type = type,
            created = Instant.parse(createdStr),
            verificationMethod = verificationMethod,
            proofPurpose = proofPurpose,
            proofValue = proofValue,
            additionalProperties = extra,
        )
    }
}
