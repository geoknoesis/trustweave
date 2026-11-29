package org.trustweave.credential.proof.internal.engines

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import org.trustweave.core.serialization.SerializationModule
import org.trustweave.credential.internal.CredentialConstants
import org.trustweave.credential.model.Evidence
import org.trustweave.credential.model.vc.ConfidenceMethod
import org.trustweave.credential.model.vc.CredentialStatus
import org.trustweave.credential.model.vc.CredentialSubject
import org.trustweave.credential.model.vc.Issuer
import org.trustweave.credential.model.vc.LanguageValue
import org.trustweave.credential.model.vc.RenderMethod
import org.trustweave.credential.model.vc.VerifiableCredential
import org.trustweave.credential.model.vc.W3cJsonCodec
import org.trustweave.credential.requests.IssuanceRequest

/**
 * Builds JSON-LD document representations of verifiable credentials.
 *
 * Defaults to W3C VCDM 2.0 (`https://www.w3.org/ns/credentials/v2`) unless the request
 * explicitly declares VC 1.1 (`https://www.w3.org/2018/credentials/v1`).
 *
 * Covers every credential field — `name`, `description` (and Language Value Objects),
 * multi-valued `credentialSubject`, `credentialStatus`, `credentialSchema`, `evidence`,
 * `termsOfUse`, `refreshService`, `relatedResource`, `renderMethod`, and `confidenceMethod` —
 * so no credential metadata is left unsigned during canonicalization.
 */
internal object JsonLdDocumentBuilder {
    const val CONTEXTS_OPTION = org.trustweave.credential.jsonld.JsonLdContexts.CONTEXTS_PROOF_OPTION

    private val json =
        Json {
            serializersModule = SerializationModule.default
            encodeDefaults = false
        }

    /**
     * Resolve the `@context` list for a credential being issued.
     *
     * Defaults to W3C VC 2.0 (`https://www.w3.org/ns/credentials/v2`) when no base VC context is
     * declared. When [proofSuiteContext] is provided (non-blank), appends it unless it is the
     * Data Integrity v2 context and VC 2.0/2.1 is already present (VC 2.0 natively defines
     * Data Integrity v2 terms).
     */
    fun resolveContexts(
        request: IssuanceRequest,
        proofSuiteContext: String? = null,
        defaultToVc2: Boolean = true,
    ): List<String> {
        val declared =
            (request.proofOptions?.additionalOptions?.get(CONTEXTS_OPTION) as? List<*>)
                ?.filterIsInstance<String>()
                .orEmpty()
        val baseContext =
            declared.firstOrNull {
                it == CredentialConstants.VcContexts.VC_2_0 ||
                    it == CredentialConstants.VcContexts.VC_2_1 ||
                    it == CredentialConstants.VcContexts.VC_1_1
            } ?: if (defaultToVc2) CredentialConstants.VcContexts.VC_2_0 else CredentialConstants.VcContexts.VC_1_1

        return buildList {
            add(baseContext)
            declared.forEach { context -> if (context !in this) add(context) }
            if (!proofSuiteContext.isNullOrBlank() && proofSuiteContext !in this) {
                val redundantDi =
                    proofSuiteContext == CredentialConstants.SecuritySuites.DATA_INTEGRITY_V2 &&
                        (
                            CredentialConstants.VcContexts.VC_2_0 in this ||
                                CredentialConstants.VcContexts.VC_2_1 in this
                        )
                if (!redundantDi) {
                    add(proofSuiteContext)
                }
            }
        }
    }

    /**
     * Whether [contexts] declares a pure W3C VC 2.0 / 2.1 credential (v2/v2.1 present and v1.1 absent).
     */
    fun isPureVc2(contexts: List<String>): Boolean =
        (
            CredentialConstants.VcContexts.VC_2_0 in contexts ||
                CredentialConstants.VcContexts.VC_2_1 in contexts
        ) &&
            CredentialConstants.VcContexts.VC_1_1 !in contexts

    /**
     * Build a JSON-LD document from an [IssuanceRequest] for signing (without `proof`).
     */
    fun build(
        request: IssuanceRequest,
        credentialIdValue: String,
        contexts: List<String>,
    ): JsonObject =
        buildJsonObject {
            put(
                "@context",
                buildJsonArray {
                    contexts.forEach { context -> add(context) }
                },
            )
            put("id", credentialIdValue)
            put(
                "type",
                buildJsonArray {
                    request.type.forEach { type -> add(type.value) }
                },
            )
            putIssuer(this, request.issuer)

            if (isPureVc2(contexts)) {
                put("validFrom", (request.validFrom ?: request.issuedAt).toString())
                request.validUntil?.let { put("validUntil", it.toString()) }
            } else {
                put("issuanceDate", request.issuedAt.toString())
                request.validFrom?.let { put("validFrom", it.toString()) }
                request.validUntil?.let { put("expirationDate", it.toString()) }
            }

            encodeLocalized(request.name, request.localizedName)?.let { put("name", it) }
            encodeLocalized(request.description, request.localizedDescription)?.let { put("description", it) }

            val subjects = listOf(request.credentialSubject) + request.additionalSubjects
            putSubjects(this, subjects)

            val statuses = listOfNotNull(request.credentialStatus) + request.additionalStatuses
            putStatuses(this, statuses)

            val schemas = listOfNotNull(request.credentialSchema) + request.additionalSchemas
            putSchemas(this, schemas)

            request.evidence?.takeIf { it.isNotEmpty() }?.let { putEvidence(this, it) }
            request.termsOfUse?.takeIf { it.isNotEmpty() }?.let { put("termsOfUse", json.encodeToJsonElement(it)) }
            request.refreshService?.let { put("refreshService", json.encodeToJsonElement(it)) }
            request.relatedResource?.takeIf { it.isNotEmpty() }?.let {
                put("relatedResource", json.encodeToJsonElement(it))
            }
            request.renderMethod?.takeIf { it.isNotEmpty() }?.let { putRenderMethods(this, it) }
            request.confidenceMethod?.takeIf { it.isNotEmpty() }?.let { putConfidenceMethods(this, it) }
        }

    /**
     * Build a JSON-LD document from an existing [VerifiableCredential], omitting `proof`.
     */
    fun buildWithoutProof(credential: VerifiableCredential): JsonObject =
        buildJsonObject {
            put(
                "@context",
                buildJsonArray {
                    credential.context.forEach { ctx -> add(ctx) }
                    credential.inlineContexts.forEach { inline -> add(inline) }
                },
            )
            credential.id?.let { put("id", it.value) }
            put(
                "type",
                buildJsonArray {
                    credential.type.forEach { type -> add(type.value) }
                },
            )
            putIssuer(this, credential.issuer)
            credential.issuanceDate?.let { put("issuanceDate", it.toString()) }
            credential.validFrom?.let { put("validFrom", it.toString()) }
            credential.expirationDate?.let { put("expirationDate", it.toString()) }
            credential.validUntil?.let { put("validUntil", it.toString()) }

            encodeLocalized(credential.name, credential.localizedName)?.let { put("name", it) }
            encodeLocalized(credential.description, credential.localizedDescription)?.let { put("description", it) }

            putSubjects(this, credential.allSubjects)
            putStatuses(this, credential.allStatuses)
            putSchemas(this, credential.allSchemas)

            credential.evidence?.takeIf { it.isNotEmpty() }?.let { putEvidence(this, it) }
            credential.termsOfUse?.takeIf { it.isNotEmpty() }?.let { put("termsOfUse", json.encodeToJsonElement(it)) }
            credential.refreshService?.let { put("refreshService", json.encodeToJsonElement(it)) }
            credential.relatedResource?.takeIf { it.isNotEmpty() }?.let {
                put("relatedResource", json.encodeToJsonElement(it))
            }
            credential.renderMethod?.takeIf { it.isNotEmpty() }?.let { putRenderMethods(this, it) }
            credential.confidenceMethod?.takeIf { it.isNotEmpty() }?.let { putConfidenceMethods(this, it) }
        }

    private fun putIssuer(
        builder: JsonObjectBuilder,
        issuer: Issuer,
    ) {
        when (issuer) {
            is Issuer.IriIssuer -> builder.put("issuer", issuer.id.value)
            is Issuer.ObjectIssuer ->
                if (issuer.name == null && issuer.additionalProperties.isEmpty()) {
                    builder.put("issuer", issuer.id.value)
                } else {
                    builder.put(
                        "issuer",
                        buildJsonObject {
                            put("id", issuer.id.value)
                            issuer.name?.let { put("name", it) }
                            issuer.additionalProperties.forEach { (k, v) -> put(k, v) }
                        },
                    )
                }
        }
    }

    private fun putSubjects(
        builder: JsonObjectBuilder,
        subjects: List<CredentialSubject>,
    ) {
        if (subjects.size == 1) {
            builder.put("credentialSubject", subjectToJson(subjects.first()))
        } else {
            builder.put("credentialSubject", JsonArray(subjects.map { subjectToJson(it) }))
        }
    }

    private fun subjectToJson(subject: CredentialSubject): JsonObject =
        buildJsonObject {
            subject.id?.let { put("id", it.value) }
            subject.claims.entries.forEach { (key, value) -> put(key, value) }
        }

    private fun putStatuses(
        builder: JsonObjectBuilder,
        statuses: List<CredentialStatus>,
    ) {
        if (statuses.isEmpty()) return
        if (statuses.size == 1) {
            builder.put("credentialStatus", W3cJsonCodec.encodeStatus(statuses.first()))
        } else {
            builder.put("credentialStatus", JsonArray(statuses.map { W3cJsonCodec.encodeStatus(it) }))
        }
    }

    private fun putSchemas(
        builder: JsonObjectBuilder,
        schemas: List<org.trustweave.credential.model.vc.CredentialSchema>,
    ) {
        if (schemas.isEmpty()) return
        if (schemas.size == 1) {
            val s = schemas.first()
            builder.put(
                "credentialSchema",
                buildJsonObject {
                    put("id", s.id.value)
                    put("type", s.type)
                },
            )
        } else {
            builder.put(
                "credentialSchema",
                buildJsonArray {
                    schemas.forEach { s ->
                        add(
                            buildJsonObject {
                                put("id", s.id.value)
                                put("type", s.type)
                            },
                        )
                    }
                },
            )
        }
    }

    private fun putEvidence(
        builder: JsonObjectBuilder,
        evidenceList: List<Evidence>,
    ) {
        builder.put(
            "evidence",
            buildJsonArray {
                evidenceList.forEach { evidence ->
                    add(
                        buildJsonObject {
                            evidence.id?.let { put("id", it.value) }
                            put(
                                "type",
                                buildJsonArray {
                                    evidence.type.forEach { type -> add(type) }
                                },
                            )
                            evidence.evidenceDocument?.let { put("evidenceDocument", it) }
                            evidence.verifier?.let { put("verifier", it.value) }
                            evidence.evidenceDate?.let { put("evidenceDate", JsonPrimitive(it)) }
                        },
                    )
                }
            },
        )
    }

    private fun putRenderMethods(
        builder: JsonObjectBuilder,
        methods: List<RenderMethod>,
    ) {
        val encoded =
            methods.map { rm ->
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
            }
        builder.put("renderMethod", if (encoded.size == 1) encoded.first() else JsonArray(encoded))
    }

    private fun putConfidenceMethods(
        builder: JsonObjectBuilder,
        methods: List<ConfidenceMethod>,
    ) {
        val encoded =
            methods.map { cm ->
                buildJsonObject {
                    cm.id?.let { put("id", it.value) }
                    put("type", cm.type)
                    cm.properties.forEach { (k, v) -> put(k, v) }
                }
            }
        builder.put("confidenceMethod", if (encoded.size == 1) encoded.first() else JsonArray(encoded))
    }

    private fun encodeLocalized(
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
}
