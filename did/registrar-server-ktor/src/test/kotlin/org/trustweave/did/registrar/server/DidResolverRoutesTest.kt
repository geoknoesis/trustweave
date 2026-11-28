package org.trustweave.did.registrar.server

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.trustweave.core.identifiers.KeyId
import org.trustweave.did.identifiers.Did
import org.trustweave.did.identifiers.VerificationMethodId
import org.trustweave.did.model.DidDocument
import org.trustweave.did.model.DidService
import org.trustweave.did.model.ServiceEndpoint
import org.trustweave.did.model.VerificationMethod
import org.trustweave.did.representation.DidMediaTypes
import org.trustweave.did.resolver.DidResolutionResult
import org.trustweave.did.resolver.DidResolver
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DidResolverRoutesTest {
    private val activeDid = Did("did:example:active")
    private val deactivatedDid = Did("did:example:deactivated")

    private val activeDoc =
        DidDocument(
            id = activeDid,
            verificationMethod =
                listOf(
                    VerificationMethod(
                        id = VerificationMethodId(activeDid, KeyId("#key-1")),
                        type = "Multikey",
                        controller = activeDid,
                        publicKeyMultibase = "z6MkhaXgBZDvotDkL5257faiztiGiC2QtKLGpbnnEGta2doK",
                    ),
                ),
            service =
                listOf(
                    DidService(
                        id = "#hub",
                        type = listOf("IdentityHub"),
                        serviceEndpoint = ServiceEndpoint.Url("https://hub.example.com"),
                    ),
                ),
        )

    private val testResolver =
        DidResolver { did ->
            when (did.value) {
                activeDid.value -> DidResolutionResult.Success(activeDoc)
                deactivatedDid.value -> DidResolutionResult.Deactivated(deactivatedDid)
                else -> DidResolutionResult.Failure.NotFound(did)
            }
        }

    @Test
    fun `GET identifiers returns 200 with did-resolution envelope`() =
        testApplication {
            application {
                routing {
                    configureDidResolverRoutes(testResolver, supportedMethods = { listOf("example", "key") })
                }
            }
            val response = client.get("/1.0/identifiers/did:example:active")
            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(response.headers[HttpHeaders.ContentType]?.startsWith(DidMediaTypes.DID_RESOLUTION) == true)
            val json = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("did:example:active", json["didDocument"]?.jsonObject?.get("id")?.jsonPrimitive?.content)
        }

    @Test
    fun `GET identifiers with Accept application-did returns bare document`() =
        testApplication {
            application {
                routing { configureDidResolverRoutes(testResolver) }
            }
            val response =
                client.get("/1.0/identifiers/did:example:active") {
                    header(HttpHeaders.Accept, DidMediaTypes.DID)
                }
            assertEquals(HttpStatusCode.OK, response.status)
            val json = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("did:example:active", json["id"]?.jsonPrimitive?.content)
        }

    @Test
    fun `GET identifiers returns 410 Gone for deactivated DID`() =
        testApplication {
            application {
                routing { configureDidResolverRoutes(testResolver) }
            }
            val response = client.get("/1.0/identifiers/did:example:deactivated")
            assertEquals(HttpStatusCode.Gone, response.status)
            val json = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals(
                true,
                json["didDocumentMetadata"]?.jsonObject?.get("deactivated")?.jsonPrimitive?.boolean,
            )
        }

    @Test
    fun `GET identifiers returns 404 NotFound and 400 InvalidDid`() =
        testApplication {
            application {
                routing { configureDidResolverRoutes(testResolver) }
            }
            val notFound = client.get("/1.0/identifiers/did:example:missing")
            assertEquals(HttpStatusCode.NotFound, notFound.status)

            val invalid = client.get("/1.0/identifiers/not-a-did")
            assertEquals(HttpStatusCode.BadRequest, invalid.status)
        }

    @Test
    fun `GET identifiers dereferences DID URL fragment`() =
        testApplication {
            application {
                routing { configureDidResolverRoutes(testResolver) }
            }
            val response =
                client.get("/1.0/identifiers/did:example:active%23key-1") {
                    header(HttpHeaders.Accept, DidMediaTypes.DID_URL_DEREFERENCING)
                }
            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(response.headers[HttpHeaders.ContentType]?.startsWith(DidMediaTypes.DID_URL_DEREFERENCING) == true)
            val json = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            val stream = json["contentStream"] as JsonObject
            assertEquals("did:example:active#key-1", stream["id"]?.jsonPrimitive?.content)
        }

    @Test
    fun `POST identifiers accepts JSON resolution options`() =
        testApplication {
            application {
                routing { configureDidResolverRoutes(testResolver) }
            }
            val response =
                client.post("/1.0/identifiers/did:example:active") {
                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    setBody("""{"expandRelativeUrls":true}""")
                }
            assertEquals(HttpStatusCode.OK, response.status)
            val body = response.bodyAsText()
            assertTrue(body.contains("did:example:active"))
        }

    @Test
    fun `GET methods returns supported methods list`() =
        testApplication {
            application {
                routing {
                    configureDidResolverRoutes(testResolver, supportedMethods = { listOf("key", "web", "webvh") })
                }
            }
            val response = client.get("/1.0/methods")
            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(response.bodyAsText().contains("webvh"))
        }
}
