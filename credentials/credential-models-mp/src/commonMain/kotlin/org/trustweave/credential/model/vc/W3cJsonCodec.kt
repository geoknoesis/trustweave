package org.trustweave.credential.model.vc

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.trustweave.core.identifiers.Iri
import org.trustweave.core.serialization.SerializationModule
import org.trustweave.credential.identifiers.CredentialId
import org.trustweave.credential.identifiers.SchemaId
import org.trustweave.credential.identifiers.StatusListId
import org.trustweave.credential.internal.CredentialConstants
import org.trustweave.credential.model.CredentialType
import org.trustweave.credential.model.Evidence
import org.trustweave.credential.model.StatusPurpose
import kotlin.time.Instant

/**
 * Lossless W3C VCDM 2.0 / 2.1 wire JSON encoder and decoder.
 *
 * Handles every VCDM 2.0 polymorphism rule:
 * - `@context` containing URI strings and/or inline JSON-LD context objects.
 * - Single-or-array `credentialSubject`, `credentialStatus`, `credentialSchema`, `evidence`,
 *   `termsOfUse`, `relatedResource`, `renderMethod`, `confidenceMethod`, and `proof` (Proof Sets
 *   and Proof Chains, serialized without synthetic `"@type"` discriminators).
 * - `name` and `description` as plain string, single [LanguageValue] object, or array of
 *   [LanguageValue] objects.
 * - `VerifiablePresentation.verifiableCredential` containing inline VCs and/or
 *   [EnvelopedVerifiableCredential] objects, and optional `holder`.
 */
object W3cJsonCodec {
    private val json =
        Json {
            serializersModule = SerializationModule.default
            ignoreUnknownKeys = true
            encodeDefaults = false
        }

    /** Encodes a [VerifiableCredential] to a spec-conformant W3C VCDM JSON object. */
    fun toW3cJson(
        vc: VerifiableCredential,
        includeProof: Boolean = true,
    ): JsonObject =
        buildJsonObject {
            put(
                "@context",
                buildJsonArray {
                    vc.context.forEach { add(it) }
                    vc.inlineContexts.forEach { add(it) }
                },
            )
            vc.id?.let { put("id", it.value) }
            put("type", JsonArray(vc.type.map { JsonPrimitive(it.value) }))
            put("issuer", encodeIssuer(vc.issuer))

            if (vc.isVc2 && !vc.isVc1) {
                (vc.validFrom ?: vc.issuanceDate)?.let { put("validFrom", it.toString()) }
                (vc.validUntil ?: vc.expirationDate)?.let { put("validUntil", it.toString()) }
            } else {
                vc.issuanceDate?.let { put("issuanceDate", it.toString()) }
                vc.validFrom?.let { put("validFrom", it.toString()) }
                vc.expirationDate?.let { put("expirationDate", it.toString()) }
                vc.validUntil?.let { put("validUntil", it.toString()) }
            }

            encodeLocalizedText(vc.name, vc.localizedName)?.let { put("name", it) }
            encodeLocalizedText(vc.description, vc.localizedDescription)?.let { put("description", it) }

            val subjects = vc.allSubjects
            if (subjects.size == 1) {
                put("credentialSubject", encodeSubject(subjects.first()))
            } else {
                put("credentialSubject", JsonArray(subjects.map { encodeSubject(it) }))
            }

            val statuses = vc.allStatuses
            if (statuses.size == 1) {
                put("credentialStatus", encodeStatus(statuses.first()))
            } else if (statuses.size > 1) {
                put("credentialStatus", JsonArray(statuses.map { encodeStatus(it) }))
            }

            val schemas = vc.allSchemas
            if (schemas.size == 1) {
                put("credentialSchema", encodeSchema(schemas.first()))
            } else if (schemas.size > 1) {
                put("credentialSchema", JsonArray(schemas.map { encodeSchema(it) }))
            }

            vc.evidence?.takeIf { it.isNotEmpty() }?.let { list ->
                put("evidence", json.encodeToJsonElement(list))
            }
            vc.termsOfUse?.takeIf { it.isNotEmpty() }?.let { list ->
                put("termsOfUse", json.encodeToJsonElement(list))
            }
            vc.refreshService?.let { rs ->
                put("refreshService", json.encodeToJsonElement(rs))
            }
            vc.relatedResource?.takeIf { it.isNotEmpty() }?.let { list ->
                put("relatedResource", json.encodeToJsonElement(list))
            }
            vc.renderMethod?.takeIf { it.isNotEmpty() }?.let { list ->
                val encoded = list.map { encodeRenderMethod(it) }
                put("renderMethod", if (encoded.size == 1) encoded.first() else JsonArray(encoded))
            }
            vc.confidenceMethod?.takeIf { it.isNotEmpty() }?.let { list ->
                val encoded = list.map { encodeConfidenceMethod(it) }
                put("confidenceMethod", if (encoded.size == 1) encoded.first() else JsonArray(encoded))
            }

            if (includeProof) {
                val proofs = vc.allProofs
                if (proofs.size == 1) {
                    put("proof", CredentialProofSerializer.encodeToJsonObject(proofs.first()))
                } else if (proofs.size > 1) {
                    put("proof", JsonArray(proofs.map { CredentialProofSerializer.encodeToJsonObject(it) }))
                }
            }
        }

    /** Parses a W3C VCDM 1.1 / 2.0 / 2.1 JSON object into a [VerifiableCredential]. */
    fun parseCredential(obj: JsonObject): VerifiableCredential {
        val uriContexts = mutableListOf<String>()
        val inlineContexts = mutableListOf<JsonObject>()
        when (val ctx = obj["@context"]) {
            is JsonPrimitive -> ctx.contentOrNull?.let { uriContexts.add(it) }
            is JsonArray ->
                ctx.forEach { el ->
                    when (el) {
                        is JsonPrimitive -> el.contentOrNull?.let { uriContexts.add(it) }
                        is JsonObject -> inlineContexts.add(el)
                        else -> Unit
                    }
                }
            else -> uriContexts.add(CredentialConstants.VcContexts.VC_2_0)
        }
        val effectiveContexts =
            if (uriContexts.isEmpty()) listOf(CredentialConstants.VcContexts.VC_2_0) else uriContexts

        val types =
            when (val t = obj["type"]) {
                is JsonPrimitive -> listOf(CredentialType.fromString(t.content))
                is JsonArray -> t.map { CredentialType.fromString(it.jsonPrimitive.content) }
                else -> throw IllegalArgumentException("VerifiableCredential missing 'type'")
            }

        val issuer =
            when (val iss = obj["issuer"]) {
                is JsonPrimitive -> Issuer.IriIssuer(Iri(iss.content))
                is JsonObject -> {
                    val id =
                        iss["id"]?.jsonPrimitive?.contentOrNull
                            ?: throw IllegalArgumentException("Issuer object missing 'id'")
                    val extra = iss.filterKeys { it != "id" && it != "name" }
                    Issuer.ObjectIssuer(
                        id = Iri(id),
                        name = iss["name"]?.jsonPrimitive?.contentOrNull,
                        additionalProperties = extra,
                    )
                }
                else -> throw IllegalArgumentException("VerifiableCredential missing 'issuer'")
            }

        val subjects =
            when (val subj = obj["credentialSubject"]) {
                is JsonObject -> listOf(parseSubject(subj))
                is JsonArray -> subj.map { parseSubject(it.jsonObject) }
                else -> throw IllegalArgumentException("VerifiableCredential missing 'credentialSubject'")
            }
        require(subjects.isNotEmpty()) { "VerifiableCredential.credentialSubject must not be empty" }

        val statuses =
            when (val st = obj["credentialStatus"]) {
                is JsonObject -> listOf(parseStatus(st))
                is JsonArray -> st.map { parseStatus(it.jsonObject) }
                else -> emptyList()
            }

        val schemas =
            when (val sc = obj["credentialSchema"]) {
                is JsonObject -> listOf(parseSchema(sc))
                is JsonArray -> sc.map { parseSchema(it.jsonObject) }
                else -> emptyList()
            }

        val proofs =
            when (val pr = obj["proof"]) {
                is JsonObject -> listOf(CredentialProofSerializer.decodeFromJsonObject(pr))
                is JsonArray -> pr.map { CredentialProofSerializer.decodeFromJsonObject(it.jsonObject) }
                else -> emptyList()
            }

        val (plainName, locName) = parseLocalizedText(obj["name"])
        val (plainDesc, locDesc) = parseLocalizedText(obj["description"])

        val evidence =
            when (val ev = obj["evidence"]) {
                is JsonObject -> listOf(json.decodeFromJsonElement<Evidence>(ev))
                is JsonArray -> ev.map { json.decodeFromJsonElement<Evidence>(it) }
                else -> null
            }

        val termsOfUse =
            when (val tou = obj["termsOfUse"]) {
                is JsonObject -> listOf(json.decodeFromJsonElement<TermsOfUse>(tou))
                is JsonArray -> tou.map { json.decodeFromJsonElement<TermsOfUse>(it) }
                else -> null
            }

        val refreshService =
            when (val rs = obj["refreshService"]) {
                is JsonObject -> json.decodeFromJsonElement<RefreshService>(rs)
                is JsonArray -> rs.firstOrNull()?.let { json.decodeFromJsonElement<RefreshService>(it) }
                else -> null
            }

        val relatedResources =
            when (val rr = obj["relatedResource"]) {
                is JsonObject -> listOf(json.decodeFromJsonElement<RelatedResource>(rr))
                is JsonArray -> rr.map { json.decodeFromJsonElement<RelatedResource>(it) }
                else -> null
            }

        val renderMethods =
            when (val rm = obj["renderMethod"]) {
                is JsonObject -> listOf(parseRenderMethod(rm))
                is JsonArray -> rm.map { parseRenderMethod(it.jsonObject) }
                else -> null
            }

        val confidenceMethods =
            when (val cm = obj["confidenceMethod"]) {
                is JsonObject -> listOf(parseConfidenceMethod(cm))
                is JsonArray -> cm.map { parseConfidenceMethod(it.jsonObject) }
                else -> null
            }

        return VerifiableCredential(
            context = effectiveContexts,
            id = obj["id"]?.jsonPrimitive?.contentOrNull?.let { CredentialId(it) },
            type = types,
            issuer = issuer,
            issuanceDate = obj["issuanceDate"]?.jsonPrimitive?.contentOrNull?.let { Instant.parse(it) },
            credentialSubject = subjects.first(),
            validFrom = obj["validFrom"]?.jsonPrimitive?.contentOrNull?.let { Instant.parse(it) },
            expirationDate = obj["expirationDate"]?.jsonPrimitive?.contentOrNull?.let { Instant.parse(it) },
            validUntil = obj["validUntil"]?.jsonPrimitive?.contentOrNull?.let { Instant.parse(it) },
            name = plainName,
            description = plainDesc,
            credentialStatus = statuses.firstOrNull(),
            credentialSchema = schemas.firstOrNull(),
            evidence = evidence,
            termsOfUse = termsOfUse,
            refreshService = refreshService,
            proof = proofs.firstOrNull(),
            additionalSubjects = subjects.drop(1),
            additionalStatuses = statuses.drop(1),
            additionalSchemas = schemas.drop(1),
            additionalProofs = proofs.drop(1),
            inlineContexts = inlineContexts,
            localizedName = locName,
            localizedDescription = locDesc,
            relatedResource = relatedResources,
            renderMethod = renderMethods,
            confidenceMethod = confidenceMethods,
        )
    }

    /** Encodes a [VerifiablePresentation] to a spec-conformant W3C VCDM JSON object. */
    fun toW3cJson(
        vp: VerifiablePresentation,
        includeProof: Boolean = true,
    ): JsonObject =
        buildJsonObject {
            put("@context", JsonArray(vp.context.map { JsonPrimitive(it) }))
            vp.id?.let { put("id", it.value) }
            put("type", JsonArray(vp.type.map { JsonPrimitive(it.value) }))
            vp.holder?.let { put("holder", it.value) }
            val allCredElements =
                vp.verifiableCredential.map { toW3cJson(it, includeProof = true) } +
                    vp.envelopedCredentials.map { env ->
                        buildJsonObject {
                            put("@context", JsonArray(env.context.map { JsonPrimitive(it) }))
                            put("id", env.id)
                            put("type", JsonArray(env.type.map { JsonPrimitive(it) }))
                        }
                    }
            if (allCredElements.isNotEmpty()) {
                put("verifiableCredential", JsonArray(allCredElements))
            }
            if (includeProof) {
                val proofs = vp.allProofs
                if (proofs.size == 1) {
                    put("proof", CredentialProofSerializer.encodeToJsonObject(proofs.first()))
                } else if (proofs.size > 1) {
                    put("proof", JsonArray(proofs.map { CredentialProofSerializer.encodeToJsonObject(it) }))
                }
            }
        }

    /** Parses a W3C VCDM JSON object into a [VerifiablePresentation]. */
    fun parsePresentation(obj: JsonObject): VerifiablePresentation {
        val contexts =
            when (val ctx = obj["@context"]) {
                is JsonPrimitive -> listOfNotNull(ctx.contentOrNull)
                is JsonArray -> ctx.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                else -> listOf(CredentialConstants.VcContexts.VC_2_0)
            }
        val types =
            when (val t = obj["type"]) {
                is JsonPrimitive -> listOf(CredentialType.fromString(t.content))
                is JsonArray -> t.map { CredentialType.fromString(it.jsonPrimitive.content) }
                else -> listOf(CredentialType.Custom("VerifiablePresentation"))
            }
        val holder = obj["holder"]?.jsonPrimitive?.contentOrNull?.let { Iri(it) }
        val vcs = mutableListOf<VerifiableCredential>()
        val enveloped = mutableListOf<EnvelopedVerifiableCredential>()
        val rawVcs =
            when (val el = obj["verifiableCredential"]) {
                is JsonArray -> el.toList()
                is JsonObject -> listOf(el)
                else -> emptyList()
            }
        for (el in rawVcs) {
            val vcObj = el.jsonObject
            val vcTypes =
                when (val t = vcObj["type"]) {
                    is JsonPrimitive -> listOf(t.content)
                    is JsonArray -> t.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    else -> emptyList()
                }
            if ("EnvelopedVerifiableCredential" in vcTypes) {
                enveloped.add(json.decodeFromJsonElement<EnvelopedVerifiableCredential>(vcObj))
            } else {
                vcs.add(parseCredential(vcObj))
            }
        }
        val proofs =
            when (val pr = obj["proof"]) {
                is JsonObject -> listOf(CredentialProofSerializer.decodeFromJsonObject(pr))
                is JsonArray -> pr.map { CredentialProofSerializer.decodeFromJsonObject(it.jsonObject) }
                else -> emptyList()
            }
        return VerifiablePresentation(
            context = contexts.ifEmpty { listOf(CredentialConstants.VcContexts.VC_2_0) },
            id = obj["id"]?.jsonPrimitive?.contentOrNull?.let { CredentialId(it) },
            type = types,
            holder = holder,
            verifiableCredential = vcs,
            proof = proofs.firstOrNull(),
            envelopedCredentials = enveloped,
            additionalProofs = proofs.drop(1),
        )
    }

    private fun encodeIssuer(issuer: Issuer): JsonElement =
        when (issuer) {
            is Issuer.IriIssuer -> JsonPrimitive(issuer.id.value)
            is Issuer.ObjectIssuer ->
                buildJsonObject {
                    put("id", issuer.id.value)
                    issuer.name?.let { put("name", it) }
                    issuer.additionalProperties.forEach { (k, v) -> put(k, v) }
                }
        }

    private fun encodeSubject(subject: CredentialSubject): JsonObject =
        buildJsonObject {
            subject.id?.let { put("id", it.value) }
            subject.claims.forEach { (k, v) -> put(k, v) }
        }

    private fun parseSubject(obj: JsonObject): CredentialSubject =
        CredentialSubject(
            id = obj["id"]?.jsonPrimitive?.contentOrNull?.let { Iri(it) },
            claims = obj.filterKeys { it != "id" },
        )

    fun encodeStatus(status: CredentialStatus): JsonObject =
        buildJsonObject {
            put("id", status.id.value)
            put("type", status.type)
            put("statusPurpose", status.statusPurpose.stringValue)
            status.statusListIndex?.let { put("statusListIndex", it) }
            status.statusListCredential?.let { put("statusListCredential", it.value) }
            status.statusSize?.let { put("statusSize", it) }
            status.statusMessage?.takeIf { it.isNotEmpty() }?.let { msgs ->
                put("statusMessage", json.encodeToJsonElement(msgs))
            }
            status.statusReference?.let { put("statusReference", it.value) }
            status.ttl?.let { put("ttl", it) }
            // Flatten formatData entries directly onto the status object (no non-standard wrapper!)
            status.formatData.forEach { (k, v) ->
                if (k !in STATUS_RESERVED_KEYS) put(k, v)
            }
        }

    private val STATUS_RESERVED_KEYS =
        setOf(
            "id",
            "type",
            "statusPurpose",
            "statusListIndex",
            "statusListCredential",
            "statusSize",
            "statusMessage",
            "statusReference",
            "ttl",
            "formatData",
        )

    private fun parseStatus(obj: JsonObject): CredentialStatus {
        val id =
            obj["id"]?.jsonPrimitive?.contentOrNull
                ?: throw IllegalArgumentException("credentialStatus missing 'id'")
        val type =
            obj["type"]?.jsonPrimitive?.contentOrNull
                ?: throw IllegalArgumentException("credentialStatus missing 'type'")
        val purposeStr = obj["statusPurpose"]?.jsonPrimitive?.contentOrNull
        val purpose =
            purposeStr?.let { p ->
                StatusPurpose.entries.firstOrNull { it.stringValue.equals(p, ignoreCase = true) }
                    ?: StatusPurpose.REVOCATION
            } ?: StatusPurpose.REVOCATION
        val statusMessages =
            obj["statusMessage"]?.jsonArray?.map { el ->
                val m = el.jsonObject
                StatusMessage(
                    status = m["status"]?.jsonPrimitive?.content ?: "",
                    message = m["message"]?.jsonPrimitive?.content ?: "",
                )
            }
        val extra =
            buildMap {
                (obj["formatData"] as? JsonObject)?.forEach { (k, v) -> put(k, v) }
                obj.forEach { (k, v) -> if (k !in STATUS_RESERVED_KEYS) put(k, v) }
            }
        return CredentialStatus(
            id = StatusListId(id),
            type = type,
            statusPurpose = purpose,
            statusListIndex = obj["statusListIndex"]?.jsonPrimitive?.contentOrNull,
            statusListCredential = obj["statusListCredential"]?.jsonPrimitive?.contentOrNull?.let { StatusListId(it) },
            formatData = extra,
            statusSize = obj["statusSize"]?.jsonPrimitive?.intOrNull,
            statusMessage = statusMessages,
            statusReference = obj["statusReference"]?.jsonPrimitive?.contentOrNull?.let { Iri(it) },
            ttl = obj["ttl"]?.jsonPrimitive?.longOrNull,
        )
    }

    private fun encodeSchema(schema: CredentialSchema): JsonObject =
        buildJsonObject {
            put("id", schema.id.value)
            put("type", schema.type)
        }

    private fun parseSchema(obj: JsonObject): CredentialSchema =
        CredentialSchema(
            id = SchemaId(obj["id"]?.jsonPrimitive?.content ?: throw IllegalArgumentException("credentialSchema missing 'id'")),
            type = obj["type"]?.jsonPrimitive?.content ?: throw IllegalArgumentException("credentialSchema missing 'type'"),
        )

    private fun encodeLocalizedText(
        plain: String?,
        localized: List<LanguageValue>?,
    ): JsonElement? =
        when {
            !localized.isNullOrEmpty() ->
                if (localized.size == 1 && localized.first().language == null && localized.first().direction == null) {
                    JsonPrimitive(localized.first().value)
                } else if (localized.size == 1) {
                    json.encodeToJsonElement(localized.first())
                } else {
                    json.encodeToJsonElement(localized)
                }
            plain != null -> JsonPrimitive(plain)
            else -> null
        }

    private fun parseLocalizedText(element: JsonElement?): Pair<String?, List<LanguageValue>?> =
        when (element) {
            is JsonPrimitive -> element.contentOrNull to null
            is JsonObject -> {
                val lv = json.decodeFromJsonElement<LanguageValue>(element)
                lv.value to listOf(lv)
            }
            is JsonArray -> {
                val list =
                    element.mapNotNull { item ->
                        when (item) {
                            is JsonPrimitive -> item.contentOrNull?.let { LanguageValue(it) }
                            is JsonObject -> json.decodeFromJsonElement<LanguageValue>(item)
                            else -> null
                        }
                    }
                list.firstOrNull()?.value to list.ifEmpty { null }
            }
            else -> null to null
        }

    private fun encodeRenderMethod(rm: RenderMethod): JsonObject =
        buildJsonObject {
            rm.id?.let { put("id", it.value) }
            put("type", rm.type)
            rm.name?.let { put("name", it) }
            rm.renderSuite?.let { put("renderSuite", it) }
            rm.template?.let { put("template", it) }
            rm.mediaQuery?.let { put("mediaQuery", it) }
            rm.digestMultibase?.let { put("digestMultibase", it) }
            rm.properties.forEach { (k, v) -> put(k, v) }
        }

    private fun parseRenderMethod(obj: JsonObject): RenderMethod {
        val known = setOf("id", "type", "name", "renderSuite", "template", "mediaQuery", "digestMultibase")
        return RenderMethod(
            id = obj["id"]?.jsonPrimitive?.contentOrNull?.let { Iri(it) },
            type = obj["type"]?.jsonPrimitive?.content ?: throw IllegalArgumentException("renderMethod missing 'type'"),
            name = obj["name"]?.jsonPrimitive?.contentOrNull,
            renderSuite = obj["renderSuite"]?.jsonPrimitive?.contentOrNull,
            template = obj["template"]?.jsonPrimitive?.contentOrNull,
            mediaQuery = obj["mediaQuery"]?.jsonPrimitive?.contentOrNull,
            digestMultibase = obj["digestMultibase"]?.jsonPrimitive?.contentOrNull,
            properties = obj.filterKeys { it !in known },
        )
    }

    private fun encodeConfidenceMethod(cm: ConfidenceMethod): JsonObject =
        buildJsonObject {
            cm.id?.let { put("id", it.value) }
            put("type", cm.type)
            cm.properties.forEach { (k, v) -> put(k, v) }
        }

    private fun parseConfidenceMethod(obj: JsonObject): ConfidenceMethod {
        val known = setOf("id", "type")
        return ConfidenceMethod(
            id = obj["id"]?.jsonPrimitive?.contentOrNull?.let { Iri(it) },
            type = obj["type"]?.jsonPrimitive?.content ?: throw IllegalArgumentException("confidenceMethod missing 'type'"),
            properties = obj.filterKeys { it !in known },
        )
    }
}
