package org.trustweave.did.resolution

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.trustweave.core.identifiers.KeyId
import org.trustweave.did.identifiers.Did
import org.trustweave.did.identifiers.VerificationMethodId
import org.trustweave.did.model.DidDocument
import org.trustweave.did.model.DidDocumentMetadata
import org.trustweave.did.model.DidService
import org.trustweave.did.model.ServiceEndpoint
import org.trustweave.did.model.VerificationMethod
import org.trustweave.did.representation.DidMediaTypes
import org.trustweave.did.resolver.DefaultUniversalResolver
import org.trustweave.did.resolver.DidErrorType
import org.trustweave.did.resolver.DidResolutionResult
import org.trustweave.did.resolver.DidResolver
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.Optional
import java.util.concurrent.CompletableFuture
import javax.net.ssl.SSLSession
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

class DidUrlDereferencerTest {
    private val sampleDid = Did("did:example:123")
    private val sampleVm =
        VerificationMethod(
            id = VerificationMethodId(sampleDid, KeyId("#key-1")),
            type = "Multikey",
            controller = sampleDid,
            publicKeyMultibase = "z6MkhaXgBZDvotDkL5257faiztiGiC2QtKLGpbnnEGta2doK",
        )
    private val sampleService =
        DidService(
            id = "did:example:123#hub",
            type = listOf("IdentityHub"),
            serviceEndpoint = ServiceEndpoint.Url("https://hub.example.com/base/"),
        )
    private val sampleDoc =
        DidDocument(
            id = sampleDid,
            verificationMethod = listOf(sampleVm),
            authentication = listOf(sampleVm.id),
            service = listOf(sampleService),
        )

    @Test
    fun `dereference bare DID returns document`() =
        runTest {
            val resolver = DidResolver { DidResolutionResult.Success(sampleDoc) }
            val result = resolver.dereference("did:example:123")
            val success = assertIs<DidDereferencingResult.Success>(result)
            val content = assertIs<DidDereferencedContent.Document>(success.content)
            assertEquals(sampleDid, content.document.id)
        }

    @Test
    fun `dereference fragment returns verification method`() =
        runTest {
            val resolver = DidResolver { DidResolutionResult.Success(sampleDoc) }
            val result = resolver.dereference("did:example:123#key-1")
            val success = assertIs<DidDereferencingResult.Success>(result)
            val content = assertIs<DidDereferencedContent.VerificationMethodContent>(success.content)
            assertEquals(sampleVm.id, content.verificationMethod.id)

            val json = DidDereferencingResultJson.toJson(success)
            assertEquals(DidMediaTypes.DID_URL_DEREFERENCING, DidDereferencingResultJson.MEDIA_TYPE)
            assertTrue(json.containsKey("dereferencingMetadata"))
            assertTrue(json.containsKey("contentStream"))
            assertTrue(json.containsKey("contentMetadata"))
        }

    @Test
    fun `dereference fragment returns service`() =
        runTest {
            val resolver = DidResolver { DidResolutionResult.Success(sampleDoc) }
            val result = resolver.dereference("did:example:123#hub")
            val success = assertIs<DidDereferencingResult.Success>(result)
            val content = assertIs<DidDereferencedContent.ServiceContent>(success.content)
            assertEquals("did:example:123#hub", content.service.id)
        }

    @Test
    fun `dereference service parameter with relativeRef resolves URI`() =
        runTest {
            val resolver = DidResolver { DidResolutionResult.Success(sampleDoc) }
            val result = resolver.dereference("did:example:123?service=hub&relativeRef=docs/v1.json#sec1")
            val success = assertIs<DidDereferencingResult.Success>(result)
            val content = assertIs<DidDereferencedContent.ServiceEndpointUri>(success.content)
            assertEquals("https://hub.example.com/base/docs/v1.json#sec1", content.uri)
        }

    @Test
    fun `dereference detects cycle and fails safely`() =
        runTest {
            val didA = Did("did:example:a")
            val didB = Did("did:example:b")
            val docA =
                DidDocument(
                    id = didA,
                    service =
                        listOf(
                            DidService(
                                id = "#loop",
                                type = listOf("Loop"),
                                serviceEndpoint = ServiceEndpoint.Url("did:example:b?service=loop"),
                            ),
                        ),
                )
            val docB =
                DidDocument(
                    id = didB,
                    service =
                        listOf(
                            DidService(
                                id = "#loop",
                                type = listOf("Loop"),
                                serviceEndpoint = ServiceEndpoint.Url("did:example:a?service=loop"),
                            ),
                        ),
                )
            val resolver =
                DidResolver { did ->
                    when (did.value) {
                        didA.value -> DidResolutionResult.Success(docA)
                        didB.value -> DidResolutionResult.Success(docB)
                        else -> DidResolutionResult.Failure.NotFound(did)
                    }
                }

            val result = resolver.dereference("did:example:a?service=loop")
            val failure = assertIs<DidDereferencingResult.Failure>(result)
            assertEquals(DidErrorType.INVALID_DID_URL, failure.error.type)
            assertTrue(failure.error.detail?.contains("cycle", ignoreCase = true) == true)
        }

    @Test
    fun `dereference rejects deactivated DID`() =
        runTest {
            val resolver = DidResolver { did -> DidResolutionResult.Deactivated(did) }
            val result = resolver.dereference("did:example:123#key-1")
            val failure = assertIs<DidDereferencingResult.Failure>(result)
            assertEquals(DidErrorType.NOT_FOUND, failure.error.type)
        }

    @Test
    fun `DidDocumentMetadata fromJson round-trips proof and all fields`() {
        val proofObj =
            buildJsonObject {
                put("type", "DataIntegrityProof")
                put("cryptosuite", "eddsa-jcs-2022")
                put("proofValue", "z3abc")
            }
        val original =
            DidDocumentMetadata(
                created = Instant.parse("2026-01-01T00:00:00Z"),
                updated = Instant.parse("2026-02-01T00:00:00Z"),
                deactivated = false,
                versionId = "v2",
                nextUpdate = Instant.parse("2026-03-01T00:00:00Z"),
                nextVersionId = "v3",
                canonicalId = Did("did:example:canon"),
                equivalentId = listOf(Did("did:example:alias1")),
                proof = listOf(proofObj),
            )
        val json = original.toJson()
        val parsed = DidDocumentMetadata.fromJson(json)
        assertEquals(original, parsed)
        assertEquals(1, parsed.proof.size)
        assertEquals("DataIntegrityProof", (parsed.proof.first()["type"] as JsonPrimitive).content)
    }

    @Test
    fun `DefaultUniversalResolver forwards ResolutionOptions as query parameters`() =
        runTest {
            var capturedUri: URI? = null
            val responseJson =
                """
                {
                  "didDocument": {
                    "@context": "https://www.w3.org/ns/did/v1.1",
                    "id": "did:example:123"
                  },
                  "didDocumentMetadata": {
                    "versionId": "v1",
                    "proof": [{"type": "DataIntegrityProof"}]
                  },
                  "didResolutionMetadata": {
                    "contentType": "application/did"
                  }
                }
                """.trimIndent()

            val stubClient =
                object : HttpClient() {
                    override fun cookieHandler() = Optional.empty<java.net.CookieHandler>()

                    override fun connectTimeout() = Optional.empty<java.time.Duration>()

                    override fun followRedirects() = Redirect.NEVER

                    override fun proxy() = Optional.empty<java.net.ProxySelector>()

                    override fun sslContext() = javax.net.ssl.SSLContext.getDefault()

                    override fun sslParameters() = javax.net.ssl.SSLParameters()

                    override fun authenticator() = Optional.empty<java.net.Authenticator>()

                    override fun version() = Version.HTTP_1_1

                    override fun executor() = Optional.empty<java.util.concurrent.Executor>()

                    override fun <T : Any?> send(
                        request: HttpRequest,
                        responseBodyHandler: HttpResponse.BodyHandler<T>,
                    ): HttpResponse<T> = throw UnsupportedOperationException()

                    @Suppress("UNCHECKED_CAST")
                    override fun <T : Any?> sendAsync(
                        request: HttpRequest,
                        responseBodyHandler: HttpResponse.BodyHandler<T>,
                    ): CompletableFuture<HttpResponse<T>> {
                        capturedUri = request.uri()
                        val resp =
                            object : HttpResponse<InputStream> {
                                override fun statusCode() = 200

                                override fun request() = request

                                override fun previousResponse() = Optional.empty<HttpResponse<InputStream>>()

                                override fun headers() = HttpHeaders.of(emptyMap()) { _, _ -> true }

                                override fun body(): InputStream = ByteArrayInputStream(responseJson.toByteArray())

                                override fun sslSession() = Optional.empty<SSLSession>()

                                override fun uri() = request.uri()

                                override fun version() = Version.HTTP_1_1
                            }
                        return CompletableFuture.completedFuture(resp as HttpResponse<T>)
                    }

                    override fun <T : Any?> sendAsync(
                        request: HttpRequest,
                        responseBodyHandler: HttpResponse.BodyHandler<T>,
                        pushPromiseHandler: HttpResponse.PushPromiseHandler<T>?,
                    ): CompletableFuture<HttpResponse<T>> = sendAsync(request, responseBodyHandler)
                }

            val resolver =
                DefaultUniversalResolver(
                    baseUrl = "https://resolver.example.com",
                    httpClient = stubClient,
                )
            val result =
                resolver.resolveDid(
                    "did:example:123",
                    ResolutionOptions(
                        versionId = "v1",
                        noCache = true,
                        expandRelativeUrls = true,
                    ),
                )
            val success = assertIs<DidResolutionResult.Success>(result)
            assertEquals("v1", success.documentMetadata.versionId)
            assertEquals(1, success.documentMetadata.proof.size)
            val query = capturedUri?.rawQuery.orEmpty()
            assertTrue(query.contains("versionId=v1"), "Expected versionId in query: $query")
            assertTrue(query.contains("noCache=true"), "Expected noCache in query: $query")
            assertTrue(query.contains("expandRelativeUrls=true"), "Expected expandRelativeUrls in query: $query")
        }
}
