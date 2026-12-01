package org.trustweave.credential.verifier

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.trustweave.core.identifiers.Iri
import org.trustweave.core.identifiers.KeyId
import org.trustweave.core.util.JsonCanonicalization
import org.trustweave.core.util.MultikeyCodec
import org.trustweave.credential.format.ProofSuiteId
import org.trustweave.credential.internal.CredentialConstants
import org.trustweave.credential.model.CredentialType
import org.trustweave.credential.model.vc.CredentialSubject
import org.trustweave.credential.model.vc.Issuer
import org.trustweave.credential.model.vc.W3cJsonCodec
import org.trustweave.credential.proof.internal.engines.DataIntegrityProofEngine
import org.trustweave.credential.proof.proofOptions
import org.trustweave.credential.requests.IssuanceRequest
import org.trustweave.credential.spi.proof.ProofEngineConfig
import org.trustweave.did.identifiers.Did
import org.trustweave.did.identifiers.VerificationMethodId
import org.trustweave.kms.Algorithm
import org.trustweave.kms.results.GenerateKeyResult
import org.trustweave.kms.results.SignResult
import org.trustweave.testkit.kms.InMemoryKeyManagementService
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Security
import java.security.Signature
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class LeanVc2EddsaJcsVerifierTest {
    private val fixedNow = Instant.parse("2026-06-01T12:00:00Z")

    private data class Ed25519Identity(
        val keyPair: KeyPair,
        val rawPublicKey: ByteArray,
        val multibaseKey: String,
        val didKey: String,
        val verificationMethod: String,
    )

    private fun generateEd25519Identity(): Ed25519Identity {
        val kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val encoded = kp.public.encoded
        val rawPub = encoded.copyOfRange(encoded.size - 32, encoded.size)
        val multibase = MultikeyCodec.encodePublicKey(MultikeyCodec.KeyType.ED25519, rawPub)
        val did = "did:key:$multibase"
        return Ed25519Identity(
            keyPair = kp,
            rawPublicKey = rawPub,
            multibaseKey = multibase,
            didKey = did,
            verificationMethod = "$did#$multibase",
        )
    }

    private fun signEddsaJcsProof(
        docToSign: JsonObject,
        proofConfig: JsonObject,
        keyPair: KeyPair,
    ): JsonObject {
        val proofHash = MessageDigest.getInstance("SHA-256").digest(JsonCanonicalization.canonicalizeBytes(proofConfig))
        val docHash = MessageDigest.getInstance("SHA-256").digest(JsonCanonicalization.canonicalizeBytes(docToSign))
        val payload = proofHash + docHash
        val sigBytes =
            Signature.getInstance("Ed25519").run {
                initSign(keyPair.private)
                update(payload)
                sign()
            }
        val proofValue = MultikeyCodec.encodeMultibase(sigBytes, 'z')
        return buildJsonObject {
            proofConfig.forEach { (k, v) -> put(k, v) }
            put("proofValue", proofValue)
        }
    }

    private fun buildSignedCredential(
        identity: Ed25519Identity,
        issuerElement: JsonElement = JsonPrimitive(identity.didKey),
        verificationMethod: String = identity.verificationMethod,
        contexts: JsonElement? = buildJsonArray { add(JsonPrimitive(LeanVc2EddsaJcsVerifier.VC_2_0_CONTEXT)) },
        types: JsonElement =
            buildJsonArray {
                add(JsonPrimitive("VerifiableCredential"))
                add(JsonPrimitive("MembershipCredential"))
            },
        subjectId: String? = "did:key:z6MkHolderExample",
        claims: Map<String, JsonElement> = mapOf("role" to JsonPrimitive("engineer")),
        validFrom: Instant? = fixedNow - 1.hours,
        validUntil: Instant? = fixedNow + 24.hours,
        expirationDate: Instant? = null,
        proofPurpose: String = "assertionMethod",
        proofCreated: Instant = fixedNow - 5.minutes,
        proofExpires: Instant? = null,
        challenge: String? = null,
        domain: JsonElement? = null,
        proofId: String? = null,
        signingKeyPair: KeyPair = identity.keyPair,
    ): JsonObject {
        val unsecuredDoc =
            buildJsonObject {
                if (contexts != null) put("@context", contexts)
                put("id", "urn:uuid:cred-test-1")
                put("type", types)
                put("issuer", issuerElement)
                validFrom?.let { put("validFrom", it.toString()) }
                validUntil?.let { put("validUntil", it.toString()) }
                expirationDate?.let { put("expirationDate", it.toString()) }
                put(
                    "credentialSubject",
                    buildJsonObject {
                        subjectId?.let { put("id", it) }
                        claims.forEach { (k, v) -> put(k, v) }
                    },
                )
            }
        val proofConfig =
            buildJsonObject {
                proofId?.let { put("id", it) }
                put("type", LeanVc2EddsaJcsVerifier.DATA_INTEGRITY_PROOF_TYPE)
                put("cryptosuite", LeanVc2EddsaJcsVerifier.EDDSA_JCS_2022_CRYPTOSUITE)
                put("created", proofCreated.toString())
                put("verificationMethod", verificationMethod)
                put("proofPurpose", proofPurpose)
                proofExpires?.let { put("expires", it.toString()) }
                challenge?.let { put("challenge", it) }
                domain?.let { put("domain", it) }
            }
        val signedProof = signEddsaJcsProof(unsecuredDoc, proofConfig, signingKeyPair)
        return buildJsonObject {
            unsecuredDoc.forEach { (k, v) -> put(k, v) }
            put("proof", signedProof)
        }
    }

    @Test
    fun `end-to-end interop verifies credential issued by DataIntegrityProofEngine with did key`() =
        runBlocking {
            val kms = InMemoryKeyManagementService()
            val gen = assertIs<GenerateKeyResult.Success>(kms.generateKey(Algorithm.Ed25519))
            val jwk = requireNotNull(gen.keyHandle.publicKeyJwk)
            val rawPub = Base64.getUrlDecoder().decode(jwk["x"] as String)
            val multibase = MultikeyCodec.encodePublicKey(MultikeyCodec.KeyType.ED25519, rawPub)
            val issuerDid = "did:key:$multibase"
            val vmId = VerificationMethodId(Did(issuerDid), KeyId(multibase))

            val signer: suspend (ByteArray, String) -> ByteArray = { payload, _ ->
                when (val signed = kms.sign(gen.keyHandle.id, payload)) {
                    is SignResult.Success -> signed.signature
                    else -> error("Unexpected KMS sign result: $signed")
                }
            }
            val engine =
                DataIntegrityProofEngine(
                    config = ProofEngineConfig(properties = mapOf("signer" to signer)),
                )

            val issuedFrom = fixedNow - 10.minutes
            val issuedUntil = fixedNow + 2.hours
            val request =
                IssuanceRequest(
                    format = ProofSuiteId.DATA_INTEGRITY,
                    issuer = Issuer.IriIssuer(Iri(issuerDid)),
                    issuerKeyId = vmId,
                    credentialSubject =
                        CredentialSubject(
                            id = Iri("did:example:alice"),
                            claims =
                                mapOf(
                                    "name" to JsonPrimitive("Alice"),
                                    "clearance" to JsonPrimitive("L3"),
                                ),
                        ),
                    type =
                        listOf(
                            CredentialType.fromString("VerifiableCredential"),
                            CredentialType.fromString("AccessBadge"),
                        ),
                    issuedAt = issuedFrom,
                    validFrom = issuedFrom,
                    validUntil = issuedUntil,
                    proofOptions =
                        proofOptions {
                            option(
                                DataIntegrityProofEngine.CRYPTOSUITE_OPTION,
                                CredentialConstants.Cryptosuites.EDDSA_JCS_2022,
                            )
                        },
                )

            val vc = engine.issue(request)
            val vcJsonObj = W3cJsonCodec.toW3cJson(vc)
            val vcJsonString = vcJsonObj.toString()

            val previousBc = Security.getProvider("BC")
            if (previousBc != null) Security.removeProvider("BC")
            try {
                val options = LeanVc2VerificationOptions(now = fixedNow)
                val result = LeanVc2EddsaJcsVerifier.verify(vcJsonString, options)
                val valid = assertIs<LeanVc2VerificationResult.Valid>(result)
                assertTrue(valid.isValid)
                assertEquals(issuerDid, valid.issuer)
                assertEquals("did:example:alice", valid.subjectId)
                assertEquals(listOf("VerifiableCredential", "AccessBadge"), valid.types)
                assertEquals("eddsa-jcs-2022", valid.cryptosuite)
                assertEquals(vmId.value, valid.verificationMethod)
                assertEquals(issuedFrom, valid.validFrom)
                assertEquals(issuedUntil, valid.validUntil)
                assertEquals(1, valid.proofCount)
                assertEquals(vcJsonObj, valid.document)

                // Also verify JsonObject overload and configured instance
                val instanceResult = LeanVc2EddsaJcsVerifier(options).verify(vcJsonObj)
                assertIs<LeanVc2VerificationResult.Valid>(instanceResult)

                // Must never globally register BouncyCastle
                assertNull(Security.getProvider("BC"))
            } finally {
                if (previousBc != null && Security.getProvider("BC") == null) {
                    Security.addProvider(previousBc)
                }
            }
        }

    @Test
    fun `rejects tampered claim with INVALID_SIGNATURE`() {
        val issuer = generateEd25519Identity()
        val signed = buildSignedCredential(issuer)
        val tampered =
            buildJsonObject {
                signed.forEach { (k, v) ->
                    if (k == "credentialSubject") {
                        put(
                            k,
                            buildJsonObject {
                                (v as JsonObject).forEach { (ck, cv) -> put(ck, cv) }
                                put("role", "admin")
                            },
                        )
                    } else {
                        put(k, v)
                    }
                }
            }

        val result = LeanVc2EddsaJcsVerifier.verify(tampered, LeanVc2VerificationOptions(now = fixedNow))
        val invalid = assertIs<LeanVc2VerificationResult.Invalid>(result)
        assertFalse(invalid.isValid)
        assertEquals(LeanVc2VerificationResult.FailureCode.INVALID_SIGNATURE, invalid.code)
    }

    @Test
    fun `rejects tampered proof metadata with INVALID_SIGNATURE`() {
        val issuer = generateEd25519Identity()
        val signed = buildSignedCredential(issuer)
        val originalProof = signed["proof"] as JsonObject
        val tamperedProof =
            buildJsonObject {
                originalProof.forEach { (k, v) ->
                    if (k == "created") {
                        put(k, (fixedNow - 1.minutes).toString())
                    } else {
                        put(k, v)
                    }
                }
            }
        val tampered =
            buildJsonObject {
                signed.forEach { (k, v) -> put(k, if (k == "proof") tamperedProof else v) }
            }

        val result = LeanVc2EddsaJcsVerifier.verify(tampered, LeanVc2VerificationOptions(now = fixedNow))
        val invalid = assertIs<LeanVc2VerificationResult.Invalid>(result)
        assertEquals(LeanVc2VerificationResult.FailureCode.INVALID_SIGNATURE, invalid.code)
    }

    @Test
    fun `rejects cross-issuer verificationMethod spoofing and wrong resolver key`() {
        val victim = generateEd25519Identity()
        val attacker = generateEd25519Identity()

        // Attacker signs a credential claiming victim as issuer, but points verificationMethod to attacker's did:key
        val spoofed =
            buildSignedCredential(
                identity = victim,
                issuerElement = JsonPrimitive(victim.didKey),
                verificationMethod = attacker.verificationMethod,
                signingKeyPair = attacker.keyPair,
            )

        val spoofResult = LeanVc2EddsaJcsVerifier.verify(spoofed, LeanVc2VerificationOptions(now = fixedNow))
        val spoofInvalid = assertIs<LeanVc2VerificationResult.Invalid>(spoofResult)
        assertEquals(LeanVc2VerificationResult.FailureCode.KEY_RESOLUTION_FAILED, spoofInvalid.code)

        // Signed with attacker key, but verificationMethod claims victim key -> signature fails against victim's key
        val wrongKeySigned =
            buildSignedCredential(
                identity = victim,
                issuerElement = JsonPrimitive(victim.didKey),
                verificationMethod = victim.verificationMethod,
                signingKeyPair = attacker.keyPair,
            )
        val wrongKeyResult = LeanVc2EddsaJcsVerifier.verify(wrongKeySigned, LeanVc2VerificationOptions(now = fixedNow))
        val wrongKeyInvalid = assertIs<LeanVc2VerificationResult.Invalid>(wrongKeyResult)
        assertEquals(LeanVc2VerificationResult.FailureCode.INVALID_SIGNATURE, wrongKeyInvalid.code)
    }

    @Test
    fun `verifies custom publicKeyResolver for did web and bare did key verificationMethod`() {
        val webKey = generateEd25519Identity()
        val webIssuer = "did:web:issuer.example"
        val webVm = "$webIssuer#key-1"

        val webCred =
            buildSignedCredential(
                identity = webKey,
                issuerElement = JsonPrimitive(webIssuer),
                verificationMethod = webVm,
            )

        // Without resolver -> KEY_RESOLUTION_FAILED
        val noResolverResult = LeanVc2EddsaJcsVerifier.verify(webCred, LeanVc2VerificationOptions(now = fixedNow))
        assertEquals(
            LeanVc2VerificationResult.FailureCode.KEY_RESOLUTION_FAILED,
            assertIs<LeanVc2VerificationResult.Invalid>(noResolverResult).code,
        )

        // With matching custom publicKeyResolver -> Valid
        val withResolver =
            LeanVc2EddsaJcsVerifier.verify(
                webCred,
                LeanVc2VerificationOptions(
                    now = fixedNow,
                    publicKeyResolver = { vm, iss ->
                        if (vm == webVm && iss == webIssuer) webKey.rawPublicKey else null
                    },
                ),
            )
        val validWeb = assertIs<LeanVc2VerificationResult.Valid>(withResolver)
        assertEquals(webIssuer, validWeb.issuer)
        assertEquals(webVm, validWeb.verificationMethod)

        // Bare did:key verificationMethod (verificationMethod == issuer) + object-form issuer -> Valid
        val bareDidKeyCred =
            buildSignedCredential(
                identity = webKey,
                issuerElement =
                    buildJsonObject {
                        put("id", webKey.didKey)
                        put("name", "Example Organization")
                    },
                verificationMethod = webKey.didKey,
            )
        val bareValid =
            assertIs<LeanVc2VerificationResult.Valid>(
                LeanVc2EddsaJcsVerifier.verify(bareDidKeyCred, LeanVc2VerificationOptions(now = fixedNow)),
            )
        assertEquals(webKey.didKey, bareValid.issuer)
        assertEquals(webKey.didKey, bareValid.verificationMethod)
    }

    @Test
    fun `enforces requireVc2Context for missing VC 2 0 context`() {
        val issuer = generateEd25519Identity()

        val vc1ContextCred =
            buildSignedCredential(
                identity = issuer,
                contexts = buildJsonArray { add(JsonPrimitive("https://www.w3.org/2018/credentials/v1")) },
            )
        val noContextCred =
            buildSignedCredential(
                identity = issuer,
                contexts = null,
            )

        for (cred in listOf(vc1ContextCred, noContextCred)) {
            val strictResult =
                LeanVc2EddsaJcsVerifier.verify(
                    cred,
                    LeanVc2VerificationOptions(requireVc2Context = true, now = fixedNow),
                )
            assertEquals(
                LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
                assertIs<LeanVc2VerificationResult.Invalid>(strictResult).code,
            )

            val relaxedResult =
                LeanVc2EddsaJcsVerifier.verify(
                    cred,
                    LeanVc2VerificationOptions(requireVc2Context = false, now = fixedNow),
                )
            assertIs<LeanVc2VerificationResult.Valid>(relaxedResult)
        }
    }

    @Test
    fun `enforces temporal validity, clock skew, validity interval, and proof expires`() {
        val issuer = generateEd25519Identity()

        // 1. Expired validUntil -> EXPIRED
        val expiredValidUntil =
            buildSignedCredential(
                identity = issuer,
                validFrom = fixedNow - 48.hours,
                validUntil = fixedNow - 2.minutes,
            )
        assertEquals(
            LeanVc2VerificationResult.FailureCode.EXPIRED,
            assertIs<LeanVc2VerificationResult.Invalid>(
                LeanVc2EddsaJcsVerifier.verify(expiredValidUntil, LeanVc2VerificationOptions(now = fixedNow)),
            ).code,
        )

        // 2. Expired expirationDate -> EXPIRED
        val expiredExpirationDate =
            buildSignedCredential(
                identity = issuer,
                validFrom = fixedNow - 48.hours,
                validUntil = null,
                expirationDate = fixedNow - 2.minutes,
            )
        assertEquals(
            LeanVc2VerificationResult.FailureCode.EXPIRED,
            assertIs<LeanVc2VerificationResult.Invalid>(
                LeanVc2EddsaJcsVerifier.verify(expiredExpirationDate, LeanVc2VerificationOptions(now = fixedNow)),
            ).code,
        )

        // 3. Future validFrom beyond 60s skew -> NOT_YET_VALID
        val futureBeyondSkew =
            buildSignedCredential(
                identity = issuer,
                validFrom = fixedNow + 120.seconds,
                validUntil = fixedNow + 2.hours,
            )
        assertEquals(
            LeanVc2VerificationResult.FailureCode.NOT_YET_VALID,
            assertIs<LeanVc2VerificationResult.Invalid>(
                LeanVc2EddsaJcsVerifier.verify(futureBeyondSkew, LeanVc2VerificationOptions(now = fixedNow)),
            ).code,
        )

        // 4. Freshly issued validFrom within 60s skew -> Valid
        val withinSkew =
            buildSignedCredential(
                identity = issuer,
                validFrom = fixedNow + 30.seconds,
                validUntil = fixedNow + 2.hours,
            )
        assertIs<LeanVc2VerificationResult.Valid>(
            LeanVc2EddsaJcsVerifier.verify(withinSkew, LeanVc2VerificationOptions(now = fixedNow)),
        )

        // 5. Inverted validity interval (validFrom >= validUntil) -> INVALID_VALIDITY_INTERVAL
        val invertedInterval =
            buildSignedCredential(
                identity = issuer,
                validFrom = fixedNow,
                validUntil = fixedNow - 1.minutes,
            )
        assertEquals(
            LeanVc2VerificationResult.FailureCode.INVALID_VALIDITY_INTERVAL,
            assertIs<LeanVc2VerificationResult.Invalid>(
                LeanVc2EddsaJcsVerifier.verify(invertedInterval, LeanVc2VerificationOptions(now = fixedNow)),
            ).code,
        )

        // 6. Expired proof.expires -> PROOF_EXPIRED
        val expiredProof =
            buildSignedCredential(
                identity = issuer,
                proofExpires = fixedNow - 2.minutes,
            )
        assertEquals(
            LeanVc2VerificationResult.FailureCode.PROOF_EXPIRED,
            assertIs<LeanVc2VerificationResult.Invalid>(
                LeanVc2EddsaJcsVerifier.verify(expiredProof, LeanVc2VerificationOptions(now = fixedNow)),
            ).code,
        )

        // 7. checkTemporalValidity = false skips credential expiration
        assertIs<LeanVc2VerificationResult.Valid>(
            LeanVc2EddsaJcsVerifier.verify(
                expiredValidUntil,
                LeanVc2VerificationOptions(checkTemporalValidity = false, now = fixedNow),
            ),
        )
    }

    @Test
    fun `enforces challenge, domain, trustedIssuers, expectedHolderDid, and proofPurpose`() {
        val issuer = generateEd25519Identity()
        val holderDid = "did:key:z6MkExpectedHolder"
        val cred =
            buildSignedCredential(
                identity = issuer,
                subjectId = holderDid,
                challenge = "nonce-42",
                domain = JsonPrimitive("verifier.example"),
            )

        // Matching policy options -> Valid
        val allMatch =
            LeanVc2EddsaJcsVerifier.verify(
                cred,
                LeanVc2VerificationOptions(
                    now = fixedNow,
                    expectedChallenge = "nonce-42",
                    expectedDomain = "verifier.example",
                    trustedIssuers = setOf(issuer.didKey),
                    expectedHolderDid = holderDid,
                    expectedProofPurpose = "assertionMethod",
                ),
            )
        assertIs<LeanVc2VerificationResult.Valid>(allMatch)

        // Mismatched challenge
        assertEquals(
            LeanVc2VerificationResult.FailureCode.CHALLENGE_MISMATCH,
            assertIs<LeanVc2VerificationResult.Invalid>(
                LeanVc2EddsaJcsVerifier.verify(
                    cred,
                    LeanVc2VerificationOptions(now = fixedNow, expectedChallenge = "wrong-nonce"),
                ),
            ).code,
        )

        // Mismatched domain
        assertEquals(
            LeanVc2VerificationResult.FailureCode.DOMAIN_MISMATCH,
            assertIs<LeanVc2VerificationResult.Invalid>(
                LeanVc2EddsaJcsVerifier.verify(
                    cred,
                    LeanVc2VerificationOptions(now = fixedNow, expectedDomain = "other.example"),
                ),
            ).code,
        )

        // Untrusted issuer
        assertEquals(
            LeanVc2VerificationResult.FailureCode.UNTRUSTED_ISSUER,
            assertIs<LeanVc2VerificationResult.Invalid>(
                LeanVc2EddsaJcsVerifier.verify(
                    cred,
                    LeanVc2VerificationOptions(now = fixedNow, trustedIssuers = setOf("did:key:z6MkSomeoneElse")),
                ),
            ).code,
        )

        // Holder mismatch
        assertEquals(
            LeanVc2VerificationResult.FailureCode.HOLDER_MISMATCH,
            assertIs<LeanVc2VerificationResult.Invalid>(
                LeanVc2EddsaJcsVerifier.verify(
                    cred,
                    LeanVc2VerificationOptions(now = fixedNow, expectedHolderDid = "did:key:z6MkOtherHolder"),
                ),
            ).code,
        )

        // Proof purpose mismatch
        assertEquals(
            LeanVc2VerificationResult.FailureCode.INVALID_PROOF_PURPOSE,
            assertIs<LeanVc2VerificationResult.Invalid>(
                LeanVc2EddsaJcsVerifier.verify(
                    cred,
                    LeanVc2VerificationOptions(now = fixedNow, expectedProofPurpose = "authentication"),
                ),
            ).code,
        )
    }

    @Test
    fun `rejects unsupported eddsa-rdfc-2022 and non DataIntegrityProof proofs with UNSUPPORTED_PROOF`() {
        val issuer = generateEd25519Identity()
        val validCred = buildSignedCredential(issuer)

        val rdfcProof =
            buildJsonObject {
                (validCred["proof"] as JsonObject).forEach { (k, v) ->
                    put(k, if (k == "cryptosuite") JsonPrimitive("eddsa-rdfc-2022") else v)
                }
            }
        val rdfcCred =
            buildJsonObject {
                validCred.forEach { (k, v) -> put(k, if (k == "proof") rdfcProof else v) }
            }
        assertEquals(
            LeanVc2VerificationResult.FailureCode.UNSUPPORTED_PROOF,
            assertIs<LeanVc2VerificationResult.Invalid>(
                LeanVc2EddsaJcsVerifier.verify(rdfcCred, LeanVc2VerificationOptions(now = fixedNow)),
            ).code,
        )

        val legacyProof =
            buildJsonObject {
                put("type", "Ed25519Signature2020")
                put("created", fixedNow.toString())
                put("verificationMethod", issuer.verificationMethod)
                put("proofPurpose", "assertionMethod")
                put("proofValue", "z123456")
            }
        val legacyCred =
            buildJsonObject {
                validCred.forEach { (k, v) -> put(k, if (k == "proof") legacyProof else v) }
            }
        assertEquals(
            LeanVc2VerificationResult.FailureCode.UNSUPPORTED_PROOF,
            assertIs<LeanVc2VerificationResult.Invalid>(
                LeanVc2EddsaJcsVerifier.verify(legacyCred, LeanVc2VerificationOptions(now = fixedNow)),
            ).code,
        )
    }

    @Test
    fun `verifies valid previousProof chain and rejects broken or cyclic chains`() {
        val issuer = generateEd25519Identity()
        val unsecuredDoc =
            buildJsonObject {
                put("@context", buildJsonArray { add(JsonPrimitive(LeanVc2EddsaJcsVerifier.VC_2_0_CONTEXT)) })
                put("id", "urn:uuid:cred-chain-1")
                put("type", buildJsonArray { add(JsonPrimitive("VerifiableCredential")) })
                put("issuer", issuer.didKey)
                put("validFrom", (fixedNow - 1.hours).toString())
                put("validUntil", (fixedNow + 24.hours).toString())
                put(
                    "credentialSubject",
                    buildJsonObject {
                        put("id", "did:example:chained-holder")
                        put("status", "verified")
                    },
                )
            }

        val proof1Config =
            buildJsonObject {
                put("id", "urn:uuid:proof-1")
                put("type", LeanVc2EddsaJcsVerifier.DATA_INTEGRITY_PROOF_TYPE)
                put("cryptosuite", LeanVc2EddsaJcsVerifier.EDDSA_JCS_2022_CRYPTOSUITE)
                put("created", (fixedNow - 5.minutes).toString())
                put("verificationMethod", issuer.verificationMethod)
                put("proofPurpose", "assertionMethod")
            }
        val proof1 = signEddsaJcsProof(unsecuredDoc, proof1Config, issuer.keyPair)

        // Proof 2 chains onto proof 1 per W3C Data Integrity v1.0 §2.3
        val docWithProof1 =
            buildJsonObject {
                unsecuredDoc.forEach { (k, v) -> put(k, v) }
                put("proof", proof1)
            }
        val proof2Config =
            buildJsonObject {
                put("id", "urn:uuid:proof-2")
                put("type", LeanVc2EddsaJcsVerifier.DATA_INTEGRITY_PROOF_TYPE)
                put("cryptosuite", LeanVc2EddsaJcsVerifier.EDDSA_JCS_2022_CRYPTOSUITE)
                put("created", (fixedNow - 2.minutes).toString())
                put("verificationMethod", issuer.verificationMethod)
                put("proofPurpose", "assertionMethod")
                put("previousProof", "urn:uuid:proof-1")
            }
        val proof2 = signEddsaJcsProof(docWithProof1, proof2Config, issuer.keyPair)

        // Forward order [proof1, proof2] -> Valid with proofCount = 2
        val chainedForward =
            buildJsonObject {
                unsecuredDoc.forEach { (k, v) -> put(k, v) }
                put("proof", JsonArray(listOf(proof1, proof2)))
            }
        val validForward =
            assertIs<LeanVc2VerificationResult.Valid>(
                LeanVc2EddsaJcsVerifier.verify(chainedForward, LeanVc2VerificationOptions(now = fixedNow)),
            )
        assertEquals(2, validForward.proofCount)

        // Reversed order [proof2, proof1] -> topological sort resolves dependency -> Valid
        val chainedReversed =
            buildJsonObject {
                unsecuredDoc.forEach { (k, v) -> put(k, v) }
                put("proof", JsonArray(listOf(proof2, proof1)))
            }
        val validReversed =
            assertIs<LeanVc2VerificationResult.Valid>(
                LeanVc2EddsaJcsVerifier.verify(chainedReversed, LeanVc2VerificationOptions(now = fixedNow)),
            )
        assertEquals(2, validReversed.proofCount)

        // Missing previousProof dependency -> INVALID_CREDENTIAL_STRUCTURE
        val brokenChain =
            buildJsonObject {
                unsecuredDoc.forEach { (k, v) -> put(k, v) }
                put("proof", proof2)
            }
        assertEquals(
            LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
            assertIs<LeanVc2VerificationResult.Invalid>(
                LeanVc2EddsaJcsVerifier.verify(brokenChain, LeanVc2VerificationOptions(now = fixedNow)),
            ).code,
        )

        // Cyclic previousProof -> INVALID_CREDENTIAL_STRUCTURE
        val cyclicProof1 =
            buildJsonObject {
                proof1.forEach { (k, v) -> put(k, v) }
                put("previousProof", "urn:uuid:proof-2")
            }
        val cyclicCred =
            buildJsonObject {
                unsecuredDoc.forEach { (k, v) -> put(k, v) }
                put("proof", JsonArray(listOf(cyclicProof1, proof2)))
            }
        assertEquals(
            LeanVc2VerificationResult.FailureCode.INVALID_CREDENTIAL_STRUCTURE,
            assertIs<LeanVc2VerificationResult.Invalid>(
                LeanVc2EddsaJcsVerifier.verify(cyclicCred, LeanVc2VerificationOptions(now = fixedNow)),
            ).code,
        )
    }

    @Test
    fun `rejects oversized and malformed JSON inputs`() {
        val issuer = generateEd25519Identity()
        val credJson = buildSignedCredential(issuer).toString()

        val tooLarge =
            LeanVc2EddsaJcsVerifier.verify(
                credJson,
                LeanVc2VerificationOptions(maxDocumentBytes = 64, now = fixedNow),
            )
        assertEquals(
            LeanVc2VerificationResult.FailureCode.DOCUMENT_TOO_LARGE,
            assertIs<LeanVc2VerificationResult.Invalid>(tooLarge).code,
        )

        assertEquals(
            LeanVc2VerificationResult.FailureCode.MALFORMED_JSON,
            assertIs<LeanVc2VerificationResult.Invalid>(
                LeanVc2EddsaJcsVerifier.verify("{not-valid-json"),
            ).code,
        )

        assertEquals(
            LeanVc2VerificationResult.FailureCode.MALFORMED_JSON,
            assertIs<LeanVc2VerificationResult.Invalid>(
                LeanVc2EddsaJcsVerifier.verify("[1, 2, 3]"),
            ).code,
        )
    }
}
