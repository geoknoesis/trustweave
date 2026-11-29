package org.trustweave.credential.vcapi

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.trustweave.credential.CredentialServices
import org.trustweave.did.identifiers.Did
import org.trustweave.did.resolver.DidResolutionResult
import org.trustweave.did.resolver.DidResolver
import org.trustweave.testkit.did.DidKeyMockMethod
import org.trustweave.testkit.kms.InMemoryKeyManagementService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class VcalmRoutesTest {
    @Test
    fun `supports VCALM workflows, stateful exchanges, multi-protocol discovery, DID resolve, and OAuth2 scopes`() =
        testApplication {
            val kms = InMemoryKeyManagementService()
            val didMethod = DidKeyMockMethod(kms)
            val doc = didMethod.createDid()
            val resolver =
                object : DidResolver {
                    override suspend fun resolve(did: Did): DidResolutionResult = didMethod.resolveDid(did)
                }
            val service = CredentialServices.createCredentialService(kms = kms, didResolver = resolver)
            val store = VcalmWorkflowStore()
            val authorizer =
                VcalmAuthorizer.fromTokenScopes(
                    mapOf(
                        "admin-tok" to
                            setOf(VcalmScopes.MANAGE_WORKFLOWS, VcalmScopes.PARTICIPATE_EXCHANGES, VcalmScopes.RESOLVE_IDENTIFIERS),
                        "holder-tok" to setOf(VcalmScopes.PARTICIPATE_EXCHANGES),
                    ),
                )

            application {
                install(ContentNegotiation) { json() }
                routing {
                    configureVcalmRoutes(
                        service = service,
                        store = store,
                        didResolver = resolver,
                        authorizer = authorizer,
                        baseUrl = "https://vcalm.example",
                    )
                }
            }

            // Unauthorized workflow creation fails with 403
            val unauth =
                client.post("/workflows") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"id":"wf-1","name":"Degree Issuance","type":"issuance"}""")
                }
            assertEquals(HttpStatusCode.Forbidden, unauth.status)

            // Authorized workflow creation succeeds
            val createdWf =
                client.post("/workflows") {
                    header("Authorization", "Bearer admin-tok")
                    contentType(ContentType.Application.Json)
                    setBody("""{"id":"wf-1","name":"Degree Issuance","type":"issuance"}""")
                }
            assertEquals(HttpStatusCode.Created, createdWf.status)

            // Create stateful exchange
            val exResp =
                client.post("/workflows/wf-1/exchanges") {
                    header("Authorization", "Bearer admin-tok")
                    contentType(ContentType.Application.Json)
                    setBody("""{"ttlSeconds":300}""")
                }
            assertEquals(HttpStatusCode.Created, exResp.status)
            val exId =
                Json
                    .parseToJsonElement(exResp.bodyAsText())
                    .jsonObject["id"]!!
                    .jsonPrimitive.content

            // Multi-protocol discovery advertises vcapi + OID4VCI + OID4VP
            val protoResp = client.get("/workflows/wf-1/exchanges/$exId/protocols")
            assertEquals(HttpStatusCode.OK, protoResp.status)
            val protocols = Json.parseToJsonElement(protoResp.bodyAsText()).jsonObject["protocols"]!!.jsonObject
            assertTrue(protocols.containsKey("vcapi"))
            assertTrue(protocols.containsKey("OID4VCI"))
            assertTrue(protocols.containsKey("OID4VP"))

            // Holder advances exchange using holder-tok
            val step1 =
                client.post("/workflows/wf-1/exchanges/$exId") {
                    header("Authorization", "Bearer holder-tok")
                    contentType(ContentType.Application.Json)
                    setBody("""{"verifiablePresentation":{"type":["VerifiablePresentation"]}}""")
                }
            assertEquals(HttpStatusCode.OK, step1.status)
            assertEquals(
                "active",
                Json
                    .parseToJsonElement(step1.bodyAsText())
                    .jsonObject["state"]!!
                    .jsonPrimitive.content,
            )

            // DID resolve endpoint works
            val resolved =
                client.get("/vc-api/resolve/${doc.id.value}") {
                    header("Authorization", "Bearer admin-tok")
                }
            assertEquals(HttpStatusCode.OK, resolved.status)
            assertTrue(resolved.bodyAsText().contains(doc.id.value))
        }
}
