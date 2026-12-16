package org.trustweave.wallet.holder

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.trustweave.core.identifiers.Iri
import org.trustweave.credential.CredentialService
import org.trustweave.credential.exchange.CredentialExchangeProtocol
import org.trustweave.credential.exchange.ExchangeOperation
import org.trustweave.credential.exchange.capability.ExchangeProtocolCapabilities
import org.trustweave.credential.exchange.model.ExchangeMessageEnvelope
import org.trustweave.credential.exchange.model.ExchangeMessageType
import org.trustweave.credential.exchange.registry.ExchangeProtocolRegistries
import org.trustweave.credential.exchange.request.ExchangeRequest
import org.trustweave.credential.exchange.request.ProofExchangeRequest
import org.trustweave.credential.format.ProofSuiteId
import org.trustweave.credential.identifiers.CredentialId
import org.trustweave.credential.identifiers.ExchangeProtocolName
import org.trustweave.credential.model.CredentialType
import org.trustweave.credential.model.vc.CredentialSubject
import org.trustweave.credential.model.vc.Issuer
import org.trustweave.credential.model.vc.VerifiableCredential
import org.trustweave.credential.model.vc.VerifiablePresentation
import org.trustweave.credential.requests.IssuanceRequest
import org.trustweave.credential.requests.PresentationRequest
import org.trustweave.credential.requests.VerificationOptions
import org.trustweave.credential.results.CredentialStatusInfo
import org.trustweave.credential.results.IssuanceResult
import org.trustweave.credential.results.VerificationResult
import org.trustweave.credential.spi.proof.ProofEngineCapabilities
import org.trustweave.credential.trust.TrustEvaluator
import org.trustweave.did.identifiers.Did
import org.trustweave.testkit.credential.BasicWallet
import java.net.URLEncoder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration

/** A credential received through an OIDC4VCI offer must be verified and bound before it is stored. */
class WalletHolderOfferVerificationTest {
    private val holderDid = Did("did:key:z6MkHolder")
    private val issuerUrl = "https://issuer.example.com"
    private val issuerDid = "did:web:issuer.example.com"

    private val offerUrl =
        "openid-credential-offer://?credential_offer=" +
            URLEncoder.encode(
                """{"credential_issuer":"$issuerUrl","credential_configuration_ids":["UniversityDegree"]}""",
                Charsets.UTF_8,
            )

    private fun credential(
        issuer: String = issuerDid,
        subject: String? = holderDid.value,
    ) = VerifiableCredential(
        id = CredentialId("urn:uuid:issued-1"),
        type = listOf(CredentialType.VerifiableCredential, CredentialType.fromString("UniversityDegree")),
        issuer = Issuer.from(issuer),
        issuanceDate = Clock.System.now(),
        credentialSubject = CredentialSubject(id = subject?.let { Iri(it) }),
    )

    /** OIDC4VCI stand-in that hands back a fixed credential from issue(). */
    private class FixedIssuer(
        private val issued: (ExchangeRequest.Issue) -> VerifiableCredential,
    ) : CredentialExchangeProtocol {
        override val protocolName = ExchangeProtocolName.Oidc4Vci
        override val capabilities =
            ExchangeProtocolCapabilities(
                supportedOperations =
                    setOf(ExchangeOperation.OFFER_CREDENTIAL, ExchangeOperation.REQUEST_CREDENTIAL, ExchangeOperation.ISSUE_CREDENTIAL),
            )

        private fun envelope(
            type: ExchangeMessageType,
            key: String,
        ) = ExchangeMessageEnvelope(protocolName, type, JsonObject(emptyMap()), mapOf(key to JsonPrimitive("$key-1")))

        var lastOffer: ExchangeRequest.Offer? = null
        var lastRequest: ExchangeRequest.Request? = null

        override suspend fun offer(request: ExchangeRequest.Offer): ExchangeMessageEnvelope {
            lastOffer = request
            return envelope(ExchangeMessageType.Offer, "offerId")
        }

        override suspend fun request(request: ExchangeRequest.Request): ExchangeMessageEnvelope {
            lastRequest = request
            return envelope(ExchangeMessageType.Request, "requestId")
        }

        override suspend fun issue(request: ExchangeRequest.Issue) = issued(request) to envelope(ExchangeMessageType.Issue, "issueId")

        override suspend fun requestProof(request: ProofExchangeRequest.Request): ExchangeMessageEnvelope = error("not used")

        override suspend fun presentProof(
            request: ProofExchangeRequest.Presentation,
        ): Pair<VerifiablePresentation, ExchangeMessageEnvelope> = error("not used")
    }

    private class Verifier(
        private val valid: Boolean,
    ) : CredentialService {
        override suspend fun verify(
            credential: VerifiableCredential,
            trustPolicy: TrustEvaluator?,
            options: VerificationOptions,
        ): VerificationResult =
            if (valid) {
                VerificationResult.Valid(credential, credential.issuer.id, credential.credentialSubject.id, Clock.System.now(), null)
            } else {
                VerificationResult.Invalid.InvalidProof(credential, "bad signature", errors = listOf("bad signature"))
            }

        override suspend fun issue(request: IssuanceRequest): IssuanceResult = error("not used")

        override suspend fun createPresentation(
            credentials: List<VerifiableCredential>,
            request: PresentationRequest,
        ): VerifiablePresentation = error("not used")

        override suspend fun verifyPresentation(
            presentation: VerifiablePresentation,
            trustPolicy: TrustEvaluator?,
            options: VerificationOptions,
        ): VerificationResult = error("not used")

        override suspend fun status(
            credential: VerifiableCredential,
            clockSkewTolerance: Duration,
        ): CredentialStatusInfo = error("not used")

        override fun supports(format: ProofSuiteId) = true

        override fun supportedFormats() = listOf(ProofSuiteId.VC_LD)

        override fun supportsCapability(
            format: ProofSuiteId,
            capability: ProofEngineCapabilities.() -> Boolean,
        ) = false
    }

    private fun holder(
        wallet: BasicWallet,
        issued: (ExchangeRequest.Issue) -> VerifiableCredential,
        verifier: CredentialService? = Verifier(valid = true),
        policy: IssuerTrustPolicy? = IssuerTrustPolicy.allowList(setOf(issuerDid)),
    ): WalletHolder {
        val registry = ExchangeProtocolRegistries.default().apply { register(FixedIssuer(issued)) }
        return WalletHolder(wallet, holderDid, registry, null, verifier, policy)
    }

    @Test
    fun `a verified credential from the offer's issuer bound to the holder is stored`() =
        runBlocking<Unit> {
            val wallet = BasicWallet()
            val accepted = holder(wallet, { credential() }).acceptCredentialOffer(offerUrl)
            assertEquals(listOf(accepted), wallet.list())
        }

    @Test
    fun `a credential that fails verification is not stored`() =
        runBlocking<Unit> {
            val wallet = BasicWallet()
            assertFailsWith<CredentialRejectedException> {
                holder(wallet, { credential() }, Verifier(valid = false)).acceptCredentialOffer(offerUrl)
            }
            assertTrue(wallet.list().isEmpty())
        }

    @Test
    fun `a credential from a different issuer is not stored`() =
        runBlocking<Unit> {
            val wallet = BasicWallet()
            assertFailsWith<CredentialRejectedException> {
                holder(wallet, { credential(issuer = "did:web:evil.example.com") }).acceptCredentialOffer(offerUrl)
            }
            assertTrue(wallet.list().isEmpty())
        }

    @Test
    fun `a credential bound to someone else, or to no one, is not stored`() =
        runBlocking<Unit> {
            val wallet = BasicWallet()
            assertFailsWith<CredentialRejectedException> {
                holder(wallet, { credential(subject = "did:key:z6MkSomeoneElse") }).acceptCredentialOffer(offerUrl)
            }
            assertFailsWith<CredentialRejectedException> {
                holder(wallet, { credential(subject = null) }).acceptCredentialOffer(offerUrl)
            }
            assertTrue(wallet.list().isEmpty())
        }

    @Test
    fun `a protocol that echoes the request envelope is rejected`() =
        runBlocking<Unit> {
            val wallet = BasicWallet()
            assertFailsWith<CredentialRejectedException> {
                holder(wallet, { it.credential }).acceptCredentialOffer(offerUrl)
            }
            assertTrue(wallet.list().isEmpty())
        }

    @Test
    fun `accepting offers without a verifier fails before contacting the issuer`() =
        runBlocking<Unit> {
            val wallet = BasicWallet()
            var contacted = false
            assertFailsWith<IllegalStateException> {
                holder(wallet, {
                    contacted = true
                    credential()
                }, verifier = null).acceptCredentialOffer(offerUrl)
            }
            assertTrue(!contacted && wallet.list().isEmpty())
        }

    @Test
    fun `accepting offers without an issuer trust policy fails closed before contacting the issuer`() =
        runBlocking<Unit> {
            val wallet = BasicWallet()
            var contacted = false
            val failure =
                assertFailsWith<IllegalStateException> {
                    holder(wallet, {
                        contacted = true
                        credential()
                    }, policy = null).acceptCredentialOffer(offerUrl)
                }
            assertTrue(failure.message!!.contains("IssuerTrustPolicy"))
            assertTrue(!contacted && wallet.list().isEmpty())
        }

    @Test
    fun `acceptAnyIssuer is an explicit opt in that accepts a verified credential from any issuer`() =
        runBlocking<Unit> {
            val wallet = BasicWallet()
            val offerFromOther =
                "openid-credential-offer://?credential_offer=" +
                    URLEncoder.encode(
                        """{"credential_issuer":"https://other.example.org","credential_configuration_ids":["UniversityDegree"]}""",
                        Charsets.UTF_8,
                    )
            holder(wallet, { credential(issuer = "did:web:other.example.org") }, policy = IssuerTrustPolicy.acceptAnyIssuer())
                .acceptCredentialOffer(offerFromOther)
            assertEquals(1, wallet.list().size)
        }

    @Test
    fun `issuer URLs use the raw path so encoded and plain slashes do not collide`() {
        assertEquals("did:web:h.example:a:b", issuerDidFor("https://h.example/a/b"))
        assertFailsWith<IllegalArgumentException> { issuerDidFor("https://h.example/a%2Fb") }
        assertFailsWith<IllegalArgumentException> { issuerDidFor("https://h.example/a%2fb") }
        assertFailsWith<IllegalArgumentException> { issuerDidFor("https://h.example/a%3Ab") }
        assertFailsWith<IllegalArgumentException> { issuerDidFor("https://h.example/a%5Cb") }
        assertFailsWith<IllegalArgumentException> { issuerDidFor("https://h.example/a%00b") }
        assertFailsWith<IllegalArgumentException> { issuerDidFor("https://h.example/%2e%2e/b") }
        assertFailsWith<IllegalArgumentException> { issuerDidFor("https://h.example/a%zzb") }
        assertFailsWith<IllegalArgumentException> { issuerDidFor("https://h.example/a%2") }
        assertFailsWith<IllegalArgumentException> { issuerDidFor("https://h.example/a//b") }
        assertFailsWith<IllegalArgumentException> { issuerDidFor("https://h.example/%FF") }
    }

    @Test
    fun `equivalent encodings of a path segment map to one canonical did`() {
        assertEquals("did:web:h.example:caf%C3%A9", issuerDidFor("https://h.example/caf%C3%A9"))
        assertEquals("did:web:h.example:caf%C3%A9", issuerDidFor("https://h.example/caf%c3%a9"))
        assertEquals("did:web:h.example:a~b", issuerDidFor("https://h.example/a%7Eb"))
        assertEquals("did:web:h.example:a%20b", issuerDidFor("https://h.example/a%20b"))
        // A double-encoded slash stays a literal percent sign, distinct from a real slash.
        assertEquals("did:web:h.example:a%252Fb", issuerDidFor("https://h.example/a%252Fb"))
    }

    @Test
    fun `issuer URLs map to did web per the did web spec`() {
        assertEquals("did:web:issuer.example.com", issuerDidFor("https://issuer.example.com/"))
        assertEquals("did:web:issuer.example.com%3A8443:tenants:a", issuerDidFor("https://issuer.example.com:8443/tenants/a"))
        assertEquals("did:key:z6Mk", issuerDidFor("did:key:z6Mk"))
        assertFailsWith<IllegalArgumentException> { issuerDidFor("http://issuer.example.com") }
    }

    @Test
    fun `an issuer rejected by the trust policy is not stored even though it verifies`() =
        runBlocking<Unit> {
            val wallet = BasicWallet()
            assertFailsWith<CredentialRejectedException> {
                holder(wallet, { credential() }, policy = IssuerTrustPolicy.allowList(setOf("did:web:other.example.com")))
                    .acceptCredentialOffer(offerUrl)
            }
            assertTrue(wallet.list().isEmpty())
        }

    @Test
    fun `an issuer allowed by the trust policy is stored`() =
        runBlocking<Unit> {
            val wallet = BasicWallet()
            holder(wallet, { credential() }, policy = IssuerTrustPolicy.allowList(setOf(issuerDid))).acceptCredentialOffer(offerUrl)
            assertEquals(1, wallet.list().size)
        }

    @Test
    fun `a lookup based trust policy is consulted with the credential issuer`() =
        runBlocking<Unit> {
            val wallet = BasicWallet()
            val seen = mutableListOf<String>()
            holder(
                wallet,
                { credential() },
                policy =
                    IssuerTrustPolicy.fromLookup {
                        seen += it
                        true
                    },
            ).acceptCredentialOffer(offerUrl)
            assertEquals(listOf(issuerDid), seen)
        }

    @Test
    fun `issuer host is lowercased, IPv6 is encoded and userinfo is rejected`() {
        assertEquals("did:web:issuer.example.com", issuerDidFor("https://Issuer.EXAMPLE.com"))
        assertEquals("did:web:%5B%3A%3A1%5D%3A8443", issuerDidFor("https://[::1]:8443"))
        assertEquals("did:web:%5B2001%3Adb8%3A%3A1%5D", issuerDidFor("https://[2001:DB8::1]/"))
        assertFailsWith<IllegalArgumentException> { issuerDidFor("https://user:pw@issuer.example.com") }
        assertFailsWith<IllegalArgumentException> { issuerDidFor("https://issuer.example.com@evil.example.com") }
        assertFailsWith<IllegalArgumentException> { issuerDidFor("https://issuer.example.com/?x=1") }
    }

    @Test
    fun `acceptCredentialOffer forwards grants and txCode to exchange protocol`() =
        runBlocking<Unit> {
            val wallet = BasicWallet()
            val protocol = FixedIssuer { credential() }
            val registry = ExchangeProtocolRegistries.default().apply { register(protocol) }
            val walletHolder =
                WalletHolder(
                    wallet = wallet,
                    holderDid = holderDid,
                    exchangeRegistry = registry,
                    credentialVerifier = Verifier(valid = true),
                    issuerTrustPolicy = IssuerTrustPolicy.allowList(setOf(issuerDid)),
                )
            val offerWithTxCode =
                "openid-credential-offer://?credential_offer=" +
                    URLEncoder.encode(
                        """{"credential_issuer":"https://issuer.example.com","credential_configuration_ids":["UniversityDegree"],"grants":{"urn:ietf:params:oauth:grant-type:pre-authorized_code":{"pre-authorized_code":"code-xyz","tx_code":{"input_mode":"numeric","length":6}}}}""",
                        Charsets.UTF_8,
                    )

            walletHolder.acceptCredentialOffer(offerWithTxCode, txCode = "654321")

            assertTrue(protocol.lastOffer!!.options.metadata.containsKey("grants"))
            assertEquals(
                JsonPrimitive("654321"),
                protocol.lastRequest!!.options.metadata["txCodeValue"],
            )
            assertEquals(1, wallet.list().size)
        }
}
