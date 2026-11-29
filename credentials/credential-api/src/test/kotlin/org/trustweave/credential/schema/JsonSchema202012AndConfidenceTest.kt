package org.trustweave.credential.schema

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.trustweave.core.identifiers.Iri
import org.trustweave.credential.confidence.ConfidenceMethodRegistry
import org.trustweave.credential.confidence.ConfidenceVerificationContext
import org.trustweave.credential.confidence.ConfidenceVerificationResult
import org.trustweave.credential.model.CredentialType
import org.trustweave.credential.model.vc.ConfidenceMethod
import org.trustweave.credential.model.vc.CredentialSubject
import org.trustweave.credential.model.vc.Issuer
import org.trustweave.credential.model.vc.VerifiableCredential
import org.trustweave.credential.schema.internal.JsonSchemaValidator
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class JsonSchema202012AndConfidenceTest {
    private val validator = JsonSchemaValidator()

    @Test
    fun `validates Draft 2020-12 $ref, $defs, if-then-else, patternProperties, full-VC JsonSchema, and JsonSchemaCredential`() =
        runBlocking {
            val schemaCredential =
                Json
                    .parseToJsonElement(
                        """
                        {
                          "type": ["VerifiableCredential", "JsonSchemaCredential"],
                          "credentialSubject": {
                            "jsonSchema": {
                              "${'$'}schema": "https://json-schema.org/draft/2020-12/schema",
                              "${'$'}defs": {
                                "nonEmptyString": { "type": "string", "minLength": 1 }
                              },
                              "type": "object",
                              "required": ["issuer", "credentialSubject"],
                              "properties": {
                                "issuer": { "${'$'}ref": "#/${'$'}defs/nonEmptyString" },
                                "credentialSubject": {
                                  "type": "object",
                                  "properties": {
                                    "country": { "type": "string" },
                                    "postalCode": { "type": "string" }
                                  },
                                  "patternProperties": {
                                    "^x_": { "type": "string" }
                                  },
                                  "if": {
                                    "properties": { "country": { "const": "US" } },
                                    "required": ["country"]
                                  },
                                  "then": {
                                    "required": ["postalCode"]
                                  }
                                }
                              }
                            }
                          }
                        }
                        """.trimIndent(),
                    ).jsonObject

            val validVc =
                VerifiableCredential(
                    type = listOf(CredentialType.fromString("VerifiableCredential")),
                    issuer = Issuer.IriIssuer(Iri("did:example:issuer")),
                    credentialSubject =
                        CredentialSubject(
                            id = Iri("did:example:alice"),
                            claims =
                                mapOf(
                                    "country" to JsonPrimitive("US"),
                                    "postalCode" to JsonPrimitive("10001"),
                                    "x_custom" to JsonPrimitive("ok"),
                                ),
                        ),
                )
            assertTrue(validator.validate(validVc, schemaCredential).valid)

            // Missing postalCode when country == US violates if/then
            val missingPostal =
                validVc.copy(
                    credentialSubject =
                        CredentialSubject(
                            id = Iri("did:example:alice"),
                            claims = mapOf("country" to JsonPrimitive("US")),
                        ),
                )
            assertFalse(validator.validate(missingPostal, schemaCredential).valid)

            // Non-string x_* violates patternProperties
            val badPattern =
                validVc.copy(
                    credentialSubject =
                        CredentialSubject(
                            id = Iri("did:example:alice"),
                            claims = mapOf("country" to JsonPrimitive("CA"), "x_bad" to JsonPrimitive(42)),
                        ),
                )
            assertFalse(validator.validate(badPattern, schemaCredential).valid)
        }

    @Test
    fun `evaluates ConfidenceMethod verification hooks fail-closed`() =
        runBlocking {
            val vc =
                VerifiableCredential(
                    type = listOf(CredentialType.fromString("VerifiableCredential")),
                    issuer = Issuer.IriIssuer(Iri("did:example:issuer")),
                    credentialSubject = CredentialSubject(id = Iri("did:example:alice")),
                    confidenceMethod = listOf(ConfidenceMethod(type = "KeyBindingConfidenceMethod")),
                )
            val registry = ConfidenceMethodRegistry()

            val ok = registry.verifyAll(ConfidenceVerificationContext(vc, presenterId = "did:example:alice"))
            assertIs<ConfidenceVerificationResult.Verified>(ok.single())

            val mismatch = registry.verifyAll(ConfidenceVerificationContext(vc, presenterId = "did:example:mallory"))
            assertIs<ConfidenceVerificationResult.Failed>(mismatch.single())
        }
}
