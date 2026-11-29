package org.trustweave.credential.render

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.trustweave.core.identifiers.Iri
import org.trustweave.core.util.MultikeyCodec
import org.trustweave.credential.model.CredentialType
import org.trustweave.credential.model.vc.CredentialSubject
import org.trustweave.credential.model.vc.Issuer
import org.trustweave.credential.model.vc.RenderMethod
import org.trustweave.credential.model.vc.VerifiableCredential
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CredentialRenderServiceTest {
    @Test
    fun `verifies template digestMultibase, renders claims safely, and blocks XSS injection`() =
        runBlocking {
            val svgTemplate =
                """<svg xmlns="http://www.w3.org/2000/svg"><script>alert(1)</script><text onclick="evil()">{{credentialSubject.name}} - {{credentialSubject.degree}}</text></svg>"""
            val digest = MultikeyCodec.computeDigestMultibase(svgTemplate.toByteArray(Charsets.UTF_8))

            val vc =
                VerifiableCredential(
                    type = listOf(CredentialType.fromString("VerifiableCredential")),
                    issuer = Issuer.IriIssuer(Iri("did:example:uni")),
                    credentialSubject =
                        CredentialSubject(
                            id = Iri("did:example:alice"),
                            claims =
                                mapOf(
                                    "name" to JsonPrimitive("Alice <script>pwn()</script>"),
                                    "degree" to JsonPrimitive("BSc"),
                                ),
                        ),
                    renderMethod =
                        listOf(
                            RenderMethod(
                                id = Iri("https://uni.example/card.svg"),
                                type = "TemplateRenderMethod",
                                renderSuite = CredentialRenderService.SUITE_SVG_MUSTACHE,
                                digestMultibase = digest,
                            ),
                        ),
                )

            val service =
                CredentialRenderService(
                    templateFetcher = { svgTemplate.toByteArray(Charsets.UTF_8) },
                    requireDigest = true,
                )

            val result = assertIs<RenderResult.Success>(service.render(vc))
            assertTrue(result.digestVerified)
            assertEquals("image/svg+xml", result.mediaType)
            assertTrue(result.content.contains("Alice &lt;script&gt;pwn()&lt;/script&gt; - BSc"))
            assertFalse(result.content.contains("<script>"))
            assertFalse(result.content.contains("onclick="))

            // Tampered template must fail closed with DIGEST_MISMATCH
            val tamperedService =
                CredentialRenderService(
                    templateFetcher = { "<svg>TAMPERED</svg>".toByteArray(Charsets.UTF_8) },
                    requireDigest = true,
                )
            val failed = assertIs<RenderResult.Failure>(tamperedService.render(vc))
            assertEquals("DIGEST_MISMATCH", failed.code)
        }
}
