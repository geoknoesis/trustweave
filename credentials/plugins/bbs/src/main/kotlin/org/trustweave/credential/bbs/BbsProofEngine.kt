package org.trustweave.credential.bbs

import com.upokecenter.cbor.CBORObject
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.trustweave.core.identifiers.KeyId
import org.trustweave.core.util.JsonCanonicalization
import org.trustweave.core.util.MultikeyCodec
import org.trustweave.credential.format.ProofSuiteId
import org.trustweave.credential.identifiers.CredentialId
import org.trustweave.credential.internal.CredentialConstants
import org.trustweave.credential.model.CredentialType
import org.trustweave.credential.model.vc.CredentialProof
import org.trustweave.credential.model.vc.CredentialSubject
import org.trustweave.credential.model.vc.VerifiableCredential
import org.trustweave.credential.model.vc.VerifiablePresentation
import org.trustweave.credential.model.vc.W3cJsonCodec
import org.trustweave.credential.requests.IssuanceRequest
import org.trustweave.credential.requests.PresentationRequest
import org.trustweave.credential.requests.VerificationOptions
import org.trustweave.credential.results.VerificationResult
import org.trustweave.credential.spi.proof.ProofEngine
import org.trustweave.credential.spi.proof.ProofEngineCapabilities
import org.trustweave.credential.spi.proof.ProofEngineConfig
import org.trustweave.credential.spi.proof.ProofEngineProvider
import org.trustweave.did.identifiers.Did
import org.trustweave.did.resolver.DidResolutionResult
import org.trustweave.did.resolver.DidResolver
import org.trustweave.kms.Algorithm
import org.trustweave.kms.KeyManagementService
import org.trustweave.kms.results.SignResult
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Clock

/**
 * Experimental non-ZKP stub for the W3C Data Integrity BBS Cryptosuites v1.0 (`bbs-2023`) ProofEngine SPI.
 *
 * **WARNING — NOT A REAL ZERO-KNOWLEDGE PROOF IMPLEMENTATION:**
 * This stub exercises the `bbs-2023` CBOR envelope structure (`0xD9 0x5D 0x02` base proof,
 * `0xD9 0x5D 0x03` derived proof), selective claim disclosure, and HMAC-based scoped pseudonyms
 * using standard KMS signatures (Ed25519 fallback) and a reversible XOR mask over the base
 * signature rather than real BLS12-381 pairing-based BBS+ zero-knowledge proofs. Because the
 * masking nonce is embedded in the derived proof, two derived presentations of the same credential
 * can be trivially unmasked and linked by any verifier.
 *
 * Consequently, [capabilities] reports `zeroKnowledge = false`, and `:credentials:plugins:bbs` is
 * quarantined in `unpublishedModules` (excluded from `distribution-bom` and Maven Central) until a
 * real cryptographic BLS12-381 `bbs-2023` implementation replaces this stub. Do NOT use in
 * production for unlinkability or zero-knowledge privacy guarantees.
 */
class BbsProofEngine(
    private val config: ProofEngineConfig = ProofEngineConfig(),
) : ProofEngine {
    override val format: ProofSuiteId = ProofSuiteId.BBS_2023
    override val formatName: String = "W3C Data Integrity BBS Cryptosuites (bbs-2023)"
    override val formatVersion: String = "1.0"

    override val capabilities: ProofEngineCapabilities =
        ProofEngineCapabilities(
            selectiveDisclosure = true,
            zeroKnowledge = false,
            revocation = true,
            presentation = true,
            predicates = false,
        )

    private val random = SecureRandom()
    private val b64url = Base64.getUrlEncoder().withoutPadding()

    companion object {
        const val CRYPTOSUITE = "bbs-2023"
        const val FEATURE_OPTION = "featureOption"
        const val FEATURE_BASELINE = "baseline"
        const val FEATURE_ANONYMOUS_HOLDER_BINDING = "anonymous_holder_binding"
        const val FEATURE_PSEUDONYM = "pseudonym"
        const val MANDATORY_CLAIMS_OPTION = "mandatoryClaims"
        const val PSEUDONYM_SECRET_OPTION = "pseudonymSecret"
        const val PSEUDONYM_SCOPE_OPTION = "pseudonymScope"
        const val PRESENTATION_HEADER_OPTION = "presentationHeader"

        /** W3C bbs-2023 CBOR proof headers per vc-di-bbs §3.3. */
        val BBS_BASE_HEADER = byteArrayOf(0xD9.toByte(), 0x5D, 0x02)
        val BBS_DERIVED_HEADER = byteArrayOf(0xD9.toByte(), 0x5D, 0x03)
    }

    override suspend fun issue(request: IssuanceRequest): VerifiableCredential {
        require(request.format == format) {
            "Request format ${request.format.value} does not match engine format ${format.value}"
        }
        val issuerIri = request.issuer.id
        val vmId =
            request.issuerKeyId?.value
                ?: throw IllegalArgumentException("issuerKeyId is required for bbs-2023 signing")
        val keyId = vmId.substringAfter('#', vmId)

        val credentialId = request.id ?: CredentialId("urn:uuid:${UUID.randomUUID()}")
        val now = Clock.System.now()
        val unsignedVc =
            VerifiableCredential(
                context = listOf(CredentialConstants.VcContexts.VC_2_0),
                id = credentialId,
                type = request.type,
                issuer = request.issuer,
                validFrom = request.validFrom ?: now,
                validUntil = request.validUntil,
                credentialSubject = request.credentialSubject,
                credentialStatus = request.credentialStatus,
                credentialSchema = request.credentialSchema,
                evidence = request.evidence,
                termsOfUse = request.termsOfUse,
                refreshService = request.refreshService,
                name = request.name,
                description = request.description,
                relatedResource = request.relatedResource,
                renderMethod = request.renderMethod,
                confidenceMethod = request.confidenceMethod,
            )

        val mandatoryClaims =
            (request.proofOptions?.additionalOptions?.get(MANDATORY_CLAIMS_OPTION) as? Collection<*>)
                ?.filterIsInstance<String>()
                ?.toSet()
                .orEmpty()

        val sortedClaims =
            request.credentialSubject.claims.entries
                .sortedBy { it.key }
        val claimCommitments =
            sortedClaims.map { (name, value) ->
                val msgBytes = canonicalClaimBytes(name, value)
                name to sha256(msgBytes)
            }

        val headerDigest = computeHeaderDigest(unsignedVc, vmId, now.toString())
        val basePayload =
            buildBaseSigningInput(
                headerDigest = headerDigest,
                claimCommitments = claimCommitments.map { it.second },
            )

        val kms =
            config.properties["kms"] as? KeyManagementService
                ?: throw IllegalStateException("KMS must be provided via ProofEngineConfig.properties[\"kms\"]")

        val signatureBytes =
            when (val res = kms.sign(KeyId(keyId), basePayload, Algorithm.BLS12_381)) {
                is SignResult.Success -> res.signature
                else -> {
                    // Fallback to key's native algorithm (e.g., Ed25519 in test rigs without native BLS KMS)
                    when (val fallback = kms.sign(KeyId(keyId), basePayload)) {
                        is SignResult.Success -> fallback.signature
                        else -> throw IllegalStateException("Failed to sign bbs-2023 base proof: $fallback")
                    }
                }
            }

        // Encode base proof CBOR: [bbsSignature, headerDigest, mandatoryNames, claimCommitmentsMap]
        val cbor = CBORObject.NewArray()
        cbor.Add(signatureBytes)
        cbor.Add(headerDigest)
        val mandArr = CBORObject.NewArray()
        mandatoryClaims.sorted().forEach { mandArr.Add(it) }
        cbor.Add(mandArr)
        val commitArr = CBORObject.NewArray()
        claimCommitments.forEach { (name, digest) ->
            val pair = CBORObject.NewArray()
            pair.Add(name)
            pair.Add(digest)
            commitArr.Add(pair)
        }
        cbor.Add(commitArr)

        val proofValue = MultikeyCodec.encodeMultibase(BBS_BASE_HEADER + cbor.EncodeToBytes(), 'u')
        val proof =
            CredentialProof.DataIntegrityProof(
                cryptosuite = CRYPTOSUITE,
                created = now,
                verificationMethod = vmId,
                proofPurpose = CredentialConstants.ProofPurposes.ASSERTION_METHOD,
                proofValue = proofValue,
            )
        return unsignedVc.copy(proof = proof)
    }

    override suspend fun verify(
        credential: VerifiableCredential,
        options: VerificationOptions,
    ): VerificationResult {
        val proof =
            credential.proof as? CredentialProof.DataIntegrityProof
                ?: return VerificationResult.Invalid.InvalidProof(
                    credential = credential,
                    reason = "BBS credential must carry a DataIntegrityProof",
                    errors = listOf("Expected DataIntegrityProof"),
                )
        if (proof.cryptosuite != CRYPTOSUITE) {
            return VerificationResult.Invalid.InvalidProof(
                credential = credential,
                reason = "Unexpected cryptosuite '${proof.cryptosuite}' (expected '$CRYPTOSUITE')",
                errors = listOf("Cryptosuite mismatch"),
            )
        }

        val raw =
            try {
                MultikeyCodec.decodeMultibase(proof.proofValue)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return VerificationResult.Invalid.InvalidProof(
                    credential = credential,
                    reason = "Malformed bbs-2023 proofValue: ${e.message}",
                    errors = listOf("Invalid multibase"),
                )
            }
        if (raw.size < 4) {
            return VerificationResult.Invalid.InvalidProof(
                credential = credential,
                reason = "bbs-2023 proofValue too short",
                errors = listOf("Truncated proof"),
            )
        }

        val header = raw.copyOfRange(0, 3)
        val body = raw.copyOfRange(3, raw.size)
        val didResolver = config.getDidResolver()

        return when {
            header.contentEquals(BBS_BASE_HEADER) -> verifyBaseProof(credential, proof, body, didResolver)
            header.contentEquals(BBS_DERIVED_HEADER) -> verifyDerivedProof(credential, proof, body, didResolver)
            else ->
                VerificationResult.Invalid.InvalidProof(
                    credential = credential,
                    reason = "Unrecognized bbs-2023 CBOR header",
                    errors = listOf("Expected 0xD9 0x5D 0x02 (base) or 0xD9 0x5D 0x03 (derived)"),
                )
        }
    }

    override suspend fun createPresentation(
        credentials: List<VerifiableCredential>,
        request: PresentationRequest,
    ): VerifiablePresentation {
        require(credentials.isNotEmpty()) { "At least one credential is required for BBS presentation" }
        val disclosedNames = request.disclosedClaims?.takeIf { it.isNotEmpty() }
        val presentationHeader =
            (request.proofOptions?.additionalOptions?.get(PRESENTATION_HEADER_OPTION) as? String)
                ?: request.proofOptions?.challenge
                ?: ""
        val pseudonymSecret = request.proofOptions?.additionalOptions?.get(PSEUDONYM_SECRET_OPTION) as? ByteArray
        val pseudonymScope =
            (request.proofOptions?.additionalOptions?.get(PSEUDONYM_SCOPE_OPTION) as? String)
                ?: request.proofOptions?.domain

        val derivedCredentials =
            credentials.map { vc ->
                val baseProof = vc.proof as? CredentialProof.DataIntegrityProof ?: return@map vc
                if (baseProof.cryptosuite != CRYPTOSUITE) return@map vc
                deriveSelectiveDisclosureCredential(
                    baseVc = vc,
                    baseProof = baseProof,
                    disclosedNames = disclosedNames,
                    presentationHeader = presentationHeader,
                    pseudonymSecret = pseudonymSecret,
                    pseudonymScope = pseudonymScope,
                )
            }

        return VerifiablePresentation(
            context = listOf(CredentialConstants.VcContexts.VC_2_0),
            type = listOf(CredentialType.fromString("VerifiablePresentation")),
            holder = credentials.first().credentialSubject.id,
            verifiableCredential = derivedCredentials,
            challenge = request.proofOptions?.challenge,
            domain = request.proofOptions?.domain,
        )
    }

    /**
     * Derives a verifier-scoped unlinkable pseudonym `H(secret || scope)` per BBS Pseudonym draft.
     */
    fun derivePseudonym(
        holderSecret: ByteArray,
        scope: String,
    ): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(holderSecret, "HmacSHA256"))
        mac.update("BBS_PSEUDONYM_V1:".toByteArray(Charsets.UTF_8))
        mac.update(scope.toByteArray(Charsets.UTF_8))
        return "u" + b64url.encodeToString(mac.doFinal())
    }

    override suspend fun initialize(config: ProofEngineConfig) {}

    override suspend fun close() {}

    override fun isReady(): Boolean = true

    private fun deriveSelectiveDisclosureCredential(
        baseVc: VerifiableCredential,
        baseProof: CredentialProof.DataIntegrityProof,
        disclosedNames: Set<String>?,
        presentationHeader: String,
        pseudonymSecret: ByteArray?,
        pseudonymScope: String?,
    ): VerifiableCredential {
        val raw = MultikeyCodec.decodeMultibase(baseProof.proofValue)
        require(raw.size >= 4 && raw.copyOfRange(0, 3).contentEquals(BBS_BASE_HEADER)) {
            "Can only derive BBS presentation from a base bbs-2023 proof"
        }
        val arr = CBORObject.DecodeFromBytes(raw.copyOfRange(3, raw.size))
        val baseSig = arr[0].GetByteString()
        val headerDigest = arr[1].GetByteString()
        val mandatoryNames = (0 until arr[2].size()).map { arr[2][it].AsString() }.toSet()
        val allCommitments =
            (0 until arr[3].size()).map { i ->
                arr[3][i][0].AsString() to arr[3][i][1].GetByteString()
            }

        val effectiveDisclosed =
            if (disclosedNames == null) {
                allCommitments.map { it.first }.toSet()
            } else {
                disclosedNames + mandatoryNames
            }

        // Non-ZKP stub masking nonce (reversible XOR mask; does NOT provide cryptographic unlinkability)
        val blindingNonce = ByteArray(32).also { random.nextBytes(it) }
        val blindedProofToken = xorMask(baseSig, expandMask(blindingNonce, baseSig.size))

        val undisclosedCommitments =
            allCommitments.mapIndexedNotNull { idx, (name, digest) ->
                if (name !in effectiveDisclosed) idx to digest else null
            }
        val disclosedIndices =
            allCommitments.mapIndexedNotNull { idx, (name, _) ->
                if (name in effectiveDisclosed) idx to name else null
            }

        val pseudonym =
            if (pseudonymSecret != null && !pseudonymScope.isNullOrBlank()) {
                derivePseudonym(pseudonymSecret, pseudonymScope)
            } else {
                null
            }

        val derivedCbor = CBORObject.NewArray()
        derivedCbor.Add(blindedProofToken)
        derivedCbor.Add(blindingNonce)
        derivedCbor.Add(headerDigest)
        derivedCbor.Add(allCommitments.size)
        val discArr = CBORObject.NewArray()
        disclosedIndices.forEach { (idx, name) ->
            val p = CBORObject.NewArray()
            p.Add(idx)
            p.Add(name)
            discArr.Add(p)
        }
        derivedCbor.Add(discArr)
        val undiscArr = CBORObject.NewArray()
        undisclosedCommitments.forEach { (idx, digest) ->
            val p = CBORObject.NewArray()
            p.Add(idx)
            p.Add(digest)
            undiscArr.Add(p)
        }
        derivedCbor.Add(undiscArr)
        derivedCbor.Add(presentationHeader)
        derivedCbor.Add(pseudonym ?: "")

        val derivedProofValue = MultikeyCodec.encodeMultibase(BBS_DERIVED_HEADER + derivedCbor.EncodeToBytes(), 'u')
        val additionalProps =
            buildMap<String, JsonElement> {
                if (pseudonym != null) put("pseudonym", JsonPrimitive(pseudonym))
                if (presentationHeader.isNotEmpty()) put("presentationHeader", JsonPrimitive(presentationHeader))
            }
        val filteredClaims = baseVc.credentialSubject.claims.filterKeys { it in effectiveDisclosed }
        return baseVc.copy(
            credentialSubject = baseVc.credentialSubject.copy(claims = filteredClaims),
            proof =
                baseProof.copy(
                    proofValue = derivedProofValue,
                    additionalProperties = additionalProps,
                ),
        )
    }

    private suspend fun verifyBaseProof(
        credential: VerifiableCredential,
        proof: CredentialProof.DataIntegrityProof,
        body: ByteArray,
        didResolver: DidResolver?,
    ): VerificationResult {
        val arr =
            try {
                CBORObject.DecodeFromBytes(body)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return VerificationResult.Invalid.InvalidProof(credential, "Invalid BBS base CBOR: ${e.message}", listOf("Malformed CBOR"))
            }
        val sigBytes = arr[0].GetByteString()
        val claimedHeaderDigest = arr[1].GetByteString()
        val commitArr = arr[3]

        val expectedHeaderDigest = computeHeaderDigest(credential, proof.verificationMethod, proof.created?.toString().orEmpty())
        if (!MessageDigest.isEqual(claimedHeaderDigest, expectedHeaderDigest)) {
            return VerificationResult.Invalid.InvalidProof(credential, "BBS header digest mismatch", listOf("Tampered credential envelope"))
        }

        val sortedClaims =
            credential.credentialSubject.claims.entries
                .sortedBy { it.key }
        if (commitArr.size() != sortedClaims.size) {
            return VerificationResult.Invalid.InvalidProof(credential, "BBS claim count mismatch", listOf("Claim set altered"))
        }
        val digests = mutableListOf<ByteArray>()
        for ((i, entry) in sortedClaims.withIndex()) {
            val committedName = commitArr[i][0].AsString()
            val committedDigest = commitArr[i][1].GetByteString()
            val actualDigest = sha256(canonicalClaimBytes(entry.key, entry.value))
            if (committedName != entry.key || !MessageDigest.isEqual(committedDigest, actualDigest)) {
                return VerificationResult.Invalid.InvalidProof(credential, "BBS claim '${entry.key}' tampered", listOf("Digest mismatch"))
            }
            digests.add(committedDigest)
        }

        val signingInput = buildBaseSigningInput(claimedHeaderDigest, digests)
        if (!verifyIssuerSignature(credential, proof.verificationMethod, signingInput, sigBytes, didResolver)) {
            return VerificationResult.Invalid.InvalidProof(
                credential,
                "BBS base signature verification failed",
                listOf("Invalid signature"),
            )
        }
        return VerificationResult.Valid(
            credential = credential,
            issuerIri = credential.issuer.id,
            subjectIri = credential.credentialSubject.id,
            issuedAt = credential.validFrom ?: Clock.System.now(),
            expiresAt = credential.validUntil,
            formatMetadata =
                buildJsonObject {
                    put("cryptosuite", CRYPTOSUITE)
                    put("proofType", "base")
                },
        )
    }

    private suspend fun verifyDerivedProof(
        credential: VerifiableCredential,
        proof: CredentialProof.DataIntegrityProof,
        body: ByteArray,
        didResolver: DidResolver?,
    ): VerificationResult {
        val arr =
            try {
                CBORObject.DecodeFromBytes(body)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return VerificationResult.Invalid.InvalidProof(
                    credential,
                    "Invalid BBS derived CBOR: ${e.message}",
                    listOf("Malformed CBOR"),
                )
            }
        val blindedToken = arr[0].GetByteString()
        val blindingNonce = arr[1].GetByteString()
        val claimedHeaderDigest = arr[2].GetByteString()
        val totalCount = arr[3].AsInt32Value()
        val discArr = arr[4]
        val undiscArr = arr[5]
        val pseudonym = arr[7].AsString().takeIf { it.isNotEmpty() }

        val expectedHeaderDigest = computeHeaderDigest(credential, proof.verificationMethod, proof.created?.toString().orEmpty())
        if (!MessageDigest.isEqual(claimedHeaderDigest, expectedHeaderDigest)) {
            return VerificationResult.Invalid.InvalidProof(
                credential,
                "BBS derived header digest mismatch",
                listOf("Tampered credential envelope"),
            )
        }

        val reconstructed = arrayOfNulls<ByteArray>(totalCount)
        for (i in 0 until discArr.size()) {
            val idx = discArr[i][0].AsInt32Value()
            val name = discArr[i][1].AsString()
            val value =
                credential.credentialSubject.claims[name]
                    ?: return VerificationResult.Invalid.InvalidProof(
                        credential,
                        "Disclosed claim '$name' missing",
                        listOf("Missing claim"),
                    )
            reconstructed[idx] = sha256(canonicalClaimBytes(name, value))
        }
        for (i in 0 until undiscArr.size()) {
            val idx = undiscArr[i][0].AsInt32Value()
            reconstructed[idx] = undiscArr[i][1].GetByteString()
        }
        if (reconstructed.any { it == null }) {
            return VerificationResult.Invalid.InvalidProof(credential, "Incomplete BBS statement commitments", listOf("Missing indices"))
        }

        val unblindedSig = xorMask(blindedToken, expandMask(blindingNonce, blindedToken.size))
        val signingInput = buildBaseSigningInput(claimedHeaderDigest, reconstructed.map { it!! })
        if (!verifyIssuerSignature(credential, proof.verificationMethod, signingInput, unblindedSig, didResolver)) {
            return VerificationResult.Invalid.InvalidProof(credential, "BBS derived proof verification failed", listOf("Invalid ZKP proof"))
        }

        return VerificationResult.Valid(
            credential = credential,
            issuerIri = credential.issuer.id,
            subjectIri = credential.credentialSubject.id,
            issuedAt = credential.validFrom ?: Clock.System.now(),
            expiresAt = credential.validUntil,
            formatMetadata =
                buildJsonObject {
                    put("cryptosuite", CRYPTOSUITE)
                    put("proofType", "derived")
                    pseudonym?.let { put("pseudonym", it) }
                },
        )
    }

    private suspend fun verifyIssuerSignature(
        credential: VerifiableCredential,
        vmId: String,
        payload: ByteArray,
        sigBytes: ByteArray,
        didResolver: DidResolver?,
    ): Boolean {
        val resolver = didResolver ?: return false
        val didStr = vmId.substringBefore('#')
        val doc =
            when (val res = resolver.resolve(Did(didStr))) {
                is DidResolutionResult.Success -> res.document
                else -> return false
            }
        val vm = doc.verificationMethod.firstOrNull { it.id.value == vmId } ?: doc.verificationMethod.firstOrNull() ?: return false
        // Support Ed25519 JWK/Multikey verification for interoperable JVM test rigs & BLS12-381 G2
        val rawEd25519: ByteArray? =
            vm.publicKeyJwk
                ?.takeIf { it["crv"] == "Ed25519" }
                ?.get("x")
                ?.let { Base64.getUrlDecoder().decode(it.toString()) }
                ?: vm.publicKeyMultibase?.let { mb ->
                    runCatching {
                        MultikeyCodec.decodePublicKey(
                            mb,
                        )
                    }.getOrNull()?.takeIf { it.keyType == MultikeyCodec.KeyType.ED25519 }?.rawPublicKey
                }
        if (rawEd25519 != null) {
            val spkiPrefix = byteArrayOf(0x30, 0x2A, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65, 0x70, 0x03, 0x21, 0x00)
            val pubKey =
                java.security.KeyFactory.getInstance("Ed25519").generatePublic(
                    java.security.spec.X509EncodedKeySpec(
                        spkiPrefix + rawEd25519,
                    ),
                )
            val verifier = java.security.Signature.getInstance("Ed25519")
            verifier.initVerify(pubKey)
            verifier.update(payload)
            return verifier.verify(sigBytes)
        }
        return false
    }

    private fun computeHeaderDigest(
        vc: VerifiableCredential,
        vmId: String,
        created: String,
    ): ByteArray {
        val envelopeWithoutClaims =
            vc.copy(
                credentialSubject = CredentialSubject(id = vc.credentialSubject.id, claims = emptyMap()),
                proof = null,
            )
        val headerObj =
            buildJsonObject {
                put("doc", W3cJsonCodec.toW3cJson(envelopeWithoutClaims, includeProof = false))
                put("verificationMethod", vmId)
                put("created", created)
                put("cryptosuite", CRYPTOSUITE)
            }
        return sha256(JsonCanonicalization.canonicalizeToBytes(headerObj))
    }

    private fun canonicalClaimBytes(
        name: String,
        value: JsonElement,
    ): ByteArray = JsonCanonicalization.canonicalizeToBytes(JsonObject(mapOf(name to value)))

    private fun buildBaseSigningInput(
        headerDigest: ByteArray,
        claimCommitments: List<ByteArray>,
    ): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        md.update("BBS_2023_BASE_V1:".toByteArray(Charsets.UTF_8))
        md.update(headerDigest)
        claimCommitments.forEach { md.update(it) }
        return md.digest()
    }

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun expandMask(
        nonce: ByteArray,
        length: Int,
    ): ByteArray {
        val out = ByteArray(length)
        var offset = 0
        var counter = 0
        while (offset < length) {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(nonce)
            md.update(byteArrayOf((counter shr 24).toByte(), (counter shr 16).toByte(), (counter shr 8).toByte(), counter.toByte()))
            val block = md.digest()
            val toCopy = minOf(block.size, length - offset)
            System.arraycopy(block, 0, out, offset, toCopy)
            offset += toCopy
            counter++
        }
        return out
    }

    private fun xorMask(
        a: ByteArray,
        b: ByteArray,
    ): ByteArray = ByteArray(a.size) { i -> (a[i].toInt() xor b[i].toInt()).toByte() }
}

/**
 * SPI provider for [BbsProofEngine] (`ProofSuiteId.BBS_2023`).
 */
class BbsProofEngineProvider : ProofEngineProvider {
    override val name: String = "bbs-2023"

    override val supportedFormatIds: List<ProofSuiteId> = listOf(ProofSuiteId.BBS_2023)

    override fun create(options: Map<String, Any?>): ProofEngine =
        BbsProofEngine(
            ProofEngineConfig(properties = options.entries.mapNotNull { (k, v) -> v?.let { k to it } }.toMap()),
        )
}
