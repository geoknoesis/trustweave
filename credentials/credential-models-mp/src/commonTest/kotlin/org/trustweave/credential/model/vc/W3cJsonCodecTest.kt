package org.trustweave.credential.model.vc

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.trustweave.core.identifiers.Iri
import org.trustweave.credential.identifiers.CredentialId
import org.trustweave.credential.identifiers.SchemaId
import org.trustweave.credential.identifiers.StatusListId
import org.trustweave.credential.internal.CredentialConstants
import org.trustweave.credential.model.CredentialType
import org.trustweave.credential.model.StatusPurpose
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class W3cJsonCodecTest {
    @Test
    fun `encodes and decodes VCDM 2_0 credential with multi-valued fields, language maps, and spec-clean proof JSON`() {
        val vc =
            VerifiableCredential(
                context = listOf(CredentialConstants.VcContexts.VC_2_0),
                id = CredentialId("urn:uuid:1234-5678"),
                type = listOf(CredentialType.fromString("VerifiableCredential"), CredentialType.fromString("UniversityDegreeCredential")),
                issuer = Issuer.IriIssuer(Iri("did:example:issuer")),
                validFrom = Instant.parse("2026-01-01T00:00:00Z"),
                validUntil = Instant.parse("2027-01-01T00:00:00Z"),
                localizedName = listOf(LanguageValue("Bachelor Degree", "en", "ltr"), LanguageValue("Licence", "fr", "ltr")),
                localizedDescription = listOf(LanguageValue("Official diploma", "en")),
                credentialSubject = CredentialSubject(id = Iri("did:example:holder1"), claims = mapOf("degree" to JsonPrimitive("BSc"))),
                additionalSubjects =
                    listOf(
                        CredentialSubject(
                            id = Iri("did:example:holder2"),
                            claims =
                                mapOf(
                                    "degree" to JsonPrimitive("MSc"),
                                ),
                        ),
                    ),
                credentialStatus =
                    CredentialStatus(
                        id = StatusListId("https://issuer.example/status/1#42"),
                        type = "BitstringStatusListEntry",
                        statusPurpose = StatusPurpose.REVOCATION,
                        statusListIndex = "42",
                        statusListCredential = StatusListId("https://issuer.example/status/1"),
                    ),
                additionalStatuses =
                    listOf(
                        CredentialStatus(
                            id = StatusListId("https://issuer.example/status/2#7"),
                            type = "BitstringStatusListEntry",
                            statusPurpose = StatusPurpose.SUSPENSION,
                            statusListIndex = "7",
                            statusListCredential = StatusListId("https://issuer.example/status/2"),
                        ),
                    ),
                credentialSchema = CredentialSchema(id = SchemaId("https://issuer.example/schema/1.json"), type = "JsonSchema"),
                additionalSchemas = listOf(CredentialSchema(id = SchemaId("https://issuer.example/schema/2.json"), type = "JsonSchema")),
                relatedResource =
                    listOf(
                        RelatedResource(
                            id = Iri("https://issuer.example/diploma.pdf"),
                            digestSRI = "sha256-abc123",
                            mediaType = "application/pdf",
                        ),
                    ),
                renderMethod =
                    listOf(
                        RenderMethod(
                            id = Iri("https://issuer.example/template.svg"),
                            type = "TemplateRenderMethod",
                            name = "Diploma Card",
                            renderSuite = "svg-mustache",
                            digestMultibase = "uEiC1234",
                        ),
                    ),
                confidenceMethod =
                    listOf(
                        ConfidenceMethod(
                            id = Iri("https://issuer.example/confidence/1"),
                            type = "KeyBindingConfidenceMethod",
                        ),
                    ),
                proof =
                    CredentialProof.DataIntegrityProof(
                        id = "urn:uuid:proof-1",
                        cryptosuite = CredentialConstants.Cryptosuites.EDDSA_RDFC_2022,
                        created = Instant.parse("2026-01-01T00:00:00Z"),
                        verificationMethod = "did:example:issuer#key-1",
                        proofPurpose = CredentialConstants.ProofPurposes.ASSERTION_METHOD,
                        proofValue = "z3FXQqF",
                    ),
                additionalProofs =
                    listOf(
                        CredentialProof.DataIntegrityProof(
                            id = "urn:uuid:proof-2",
                            cryptosuite = CredentialConstants.Cryptosuites.ECDSA_JCS_2019,
                            created = Instant.parse("2026-01-01T00:01:00Z"),
                            verificationMethod = "did:example:issuer#key-2",
                            proofPurpose = CredentialConstants.ProofPurposes.ASSERTION_METHOD,
                            proofValue = "z9ABC",
                            previousProof = listOf("urn:uuid:proof-1"),
                        ),
                    ),
            )

        val encoded = W3cJsonCodec.toW3cJson(vc)

        // Proof must be an array with NO synthetic @type discriminator
        val proofs = encoded["proof"]?.jsonArray
        assertNotNull(proofs)
        assertEquals(2, proofs.size)
        for (p in proofs) {
            val obj = p.jsonObject
            assertFalse(obj.containsKey("@type"), "Spec-clean proof JSON must never emit synthetic @type")
            assertEquals("DataIntegrityProof", obj["type"]?.jsonPrimitive?.content)
        }

        // Multi-valued arrays
        assertTrue(encoded["credentialSubject"] is JsonArray)
        assertTrue(encoded["credentialStatus"] is JsonArray)
        assertTrue(encoded["credentialSchema"] is JsonArray)
        assertTrue(encoded["name"] is JsonArray)
        assertNotNull(encoded["relatedResource"])
        assertNotNull(encoded["renderMethod"])
        assertNotNull(encoded["confidenceMethod"])

        // Round-trip parse
        val decoded = W3cJsonCodec.parseCredential(encoded)
        assertEquals(vc.id, decoded.id)
        assertEquals(2, decoded.allSubjects.size)
        assertEquals(2, decoded.allStatuses.size)
        assertEquals(2, decoded.allSchemas.size)
        assertEquals(2, decoded.allProofs.size)
        assertEquals(2, decoded.localizedName?.size)
        assertEquals("Bachelor Degree", decoded.localizedName?.first()?.value)
        assertEquals("en", decoded.localizedName?.first()?.language)
        assertEquals(1, decoded.relatedResource?.size)
        assertEquals("sha256-abc123", decoded.relatedResource?.first()?.digestSRI)
        assertEquals(1, decoded.renderMethod?.size)
        assertEquals("TemplateRenderMethod", decoded.renderMethod?.first()?.type)
        assertEquals(1, decoded.confidenceMethod?.size)
        assertEquals("KeyBindingConfidenceMethod", decoded.confidenceMethod?.first()?.type)
    }

    @Test
    fun `encodes and decodes bearer presentation with null holder and enveloped credential`() {
        val env = EnvelopedVerifiableCredential.fromJwt("eyJhbGciOiJFZERTQSJ9.eyJzdWIiOiIxMjMifQ.sig")
        val vp =
            VerifiablePresentation(
                type = listOf(CredentialType.fromString("VerifiablePresentation")),
                holder = null,
                envelopedCredentials = listOf(env),
            )
        val encoded = W3cJsonCodec.toW3cJson(vp)
        assertFalse(encoded.containsKey("holder"))
        val decoded = W3cJsonCodec.parsePresentation(encoded)
        assertNull(decoded.holder)
        assertEquals(1, decoded.envelopedCredentials.size)
        assertEquals(CredentialConstants.MediaTypes.VC_JWT, decoded.envelopedCredentials.first().mediaType())
    }
}
