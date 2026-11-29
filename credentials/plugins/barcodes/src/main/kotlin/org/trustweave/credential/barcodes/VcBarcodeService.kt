package org.trustweave.credential.barcodes

import com.upokecenter.cbor.CBORObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.trustweave.core.identifiers.Iri
import org.trustweave.core.identifiers.KeyId
import org.trustweave.credential.identifiers.StatusListId
import org.trustweave.credential.model.CredentialType
import org.trustweave.credential.model.StatusPurpose
import org.trustweave.credential.model.vc.CredentialStatus
import org.trustweave.credential.model.vc.CredentialSubject
import org.trustweave.credential.model.vc.Issuer
import org.trustweave.credential.model.vc.VerifiableCredential
import org.trustweave.credential.revocation.CredentialRevocationManager
import org.trustweave.kms.Algorithm
import org.trustweave.kms.KeyManagementService
import org.trustweave.kms.results.SignResult
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import kotlin.time.Instant

/**
 * Optical barcode target format per W3C Verifiable Credential Barcodes v1.0 (`vc-barcodes`).
 */
enum class BarcodeFormat {
    QR,
    PDF417,
    MRZ,
}

/**
 * Compact optical barcode credential payload targeting `<150 bytes` binary CBOR representation
 * (or Base45/Base64url optical string) with integer-keyed CBOR-LD dictionary compression and
 * optional linked Bitstring Status List reference.
 *
 * Compact CBOR integer map keys:
 * - `0`: issuer compact ID (string or short URN)
 * - `1`: credential type code (integer or short string)
 * - `2`: validFrom epoch seconds (long)
 * - `3`: validUntil epoch seconds (long, optional)
 * - `4`: claims map (compact integer/string keys -> values)
 * - `5`: linked Bitstring Status List reference `[listId, index]` (optional)
 * - `6`: Ed25519 64-byte signature over CBOR(payload map without key 6)
 */
data class BarcodeCredential(
    val issuer: String,
    val type: String,
    val validFromEpochSeconds: Long,
    val validUntilEpochSeconds: Long? = null,
    val claims: Map<String, String> = emptyMap(),
    val statusListUrl: String? = null,
    val statusListIndex: Int? = null,
    val signature: ByteArray = ByteArray(0),
) {
    override fun equals(other: Any?): Boolean =
        other is BarcodeCredential &&
            issuer == other.issuer &&
            type == other.type &&
            validFromEpochSeconds == other.validFromEpochSeconds &&
            validUntilEpochSeconds == other.validUntilEpochSeconds &&
            claims == other.claims &&
            statusListUrl == other.statusListUrl &&
            statusListIndex == other.statusListIndex &&
            signature.contentEquals(other.signature)

    override fun hashCode(): Int {
        var result = issuer.hashCode()
        result = 31 * result + type.hashCode()
        result = 31 * result + validFromEpochSeconds.hashCode()
        result = 31 * result + (validUntilEpochSeconds?.hashCode() ?: 0)
        result = 31 * result + claims.hashCode()
        result = 31 * result + (statusListUrl?.hashCode() ?: 0)
        result = 31 * result + (statusListIndex ?: 0)
        result = 31 * result + signature.contentHashCode()
        return result
    }
}

/**
 * Verification outcome for a W3C `vc-barcodes` compact optical barcode credential.
 */
sealed class BarcodeVerificationResult {
    data class Valid(
        val credential: BarcodeCredential,
        val payloadSizeBytes: Int,
        val statusChecked: Boolean,
    ) : BarcodeVerificationResult()

    data class Invalid(
        val reason: String,
    ) : BarcodeVerificationResult()
}

/**
 * Encoder, signer, and verifier for W3C Verifiable Credential Barcodes v1.0 (`vc-barcodes`).
 *
 * Produces compact CBOR-encoded payloads (typically 100–145 bytes including a 64-byte Ed25519
 * signature) suitable for PDF417, QR, and MRZ optical encoding, and supports linked
 * Bitstring Status List revocation checks.
 */
class VcBarcodeService(
    private val kms: KeyManagementService? = null,
    private val revocationManager: CredentialRevocationManager? = null,
) {
    companion object {
        const val KEY_ISSUER = 0
        const val KEY_TYPE = 1
        const val KEY_VALID_FROM = 2
        const val KEY_VALID_UNTIL = 3
        const val KEY_CLAIMS = 4
        const val KEY_STATUS = 5
        const val KEY_SIGNATURE = 6

        private val ED25519_SPKI_PREFIX =
            byteArrayOf(0x30, 0x2A, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65, 0x70, 0x03, 0x21, 0x00)
    }

    private val b64url = Base64.getUrlEncoder().withoutPadding()
    private val b64urlDec = Base64.getUrlDecoder()

    /**
     * Signs [credential] using [keyId] in KMS (Ed25519) and returns the compact CBOR byte array.
     */
    suspend fun issueCompactCbor(
        credential: BarcodeCredential,
        keyId: KeyId,
    ): ByteArray {
        val activeKms = kms ?: throw IllegalStateException("KMS is required to issue barcode credentials")
        val unsignedBytes = encodePayloadWithoutSignature(credential)
        val sigBytes =
            when (val res = activeKms.sign(keyId, unsignedBytes, Algorithm.Ed25519)) {
                is SignResult.Success -> res.signature
                else -> throw IllegalStateException("Failed to sign barcode credential: $res")
            }
        val full = buildCborMap(credential, sigBytes)
        return full.EncodeToBytes()
    }

    /** Encodes compact CBOR bytes as an optical-safe URI string (`vc1:<base64url>`). */
    fun encodeOpticalString(
        cborBytes: ByteArray,
        format: BarcodeFormat = BarcodeFormat.QR,
    ): String {
        val prefix =
            when (format) {
                BarcodeFormat.QR -> "VC1:"
                BarcodeFormat.PDF417 -> "VCP1:"
                BarcodeFormat.MRZ -> "VCM1:"
            }
        return prefix + b64url.encodeToString(cborBytes)
    }

    /** Decodes an optical string (`VC1:...`, `VCP1:...`, `VCM1:...`) back to compact CBOR bytes. */
    fun decodeOpticalString(optical: String): ByteArray {
        val body =
            when {
                optical.startsWith("VC1:") -> optical.removePrefix("VC1:")
                optical.startsWith("VCP1:") -> optical.removePrefix("VCP1:")
                optical.startsWith("VCM1:") -> optical.removePrefix("VCM1:")
                else -> optical
            }
        return b64urlDec.decode(body)
    }

    /** Decodes compact CBOR bytes into a [BarcodeCredential]. */
    fun decodeCompactCbor(bytes: ByteArray): BarcodeCredential {
        val obj = CBORObject.DecodeFromBytes(bytes)
        val issuer = obj[KEY_ISSUER].AsString()
        val type = obj[KEY_TYPE].AsString()
        val validFrom = obj[KEY_VALID_FROM].AsInt64Value()
        val validUntil = if (obj.ContainsKey(KEY_VALID_UNTIL)) obj[KEY_VALID_UNTIL].AsInt64Value() else null
        val claims =
            if (obj.ContainsKey(KEY_CLAIMS)) {
                val map = obj[KEY_CLAIMS]
                map.keys.associate { k -> k.AsString() to map[k].AsString() }
            } else {
                emptyMap()
            }
        var statusUrl: String? = null
        var statusIdx: Int? = null
        if (obj.ContainsKey(KEY_STATUS)) {
            val st = obj[KEY_STATUS]
            statusUrl = st[0].AsString()
            statusIdx = st[1].AsInt32Value()
        }
        val sig = if (obj.ContainsKey(KEY_SIGNATURE)) obj[KEY_SIGNATURE].GetByteString() else ByteArray(0)
        return BarcodeCredential(
            issuer = issuer,
            type = type,
            validFromEpochSeconds = validFrom,
            validUntilEpochSeconds = validUntil,
            claims = claims,
            statusListUrl = statusUrl,
            statusListIndex = statusIdx,
            signature = sig,
        )
    }

    /**
     * Verifies signature, temporal validity, and optional linked Bitstring Status List revocation.
     */
    suspend fun verifyCompactCbor(
        bytes: ByteArray,
        ed25519RawPublicKey: ByteArray,
        nowEpochSeconds: Long =
            kotlin.time.Clock.System
                .now()
                .epochSeconds,
        checkStatus: Boolean = true,
    ): BarcodeVerificationResult {
        val cred =
            try {
                decodeCompactCbor(bytes)
            } catch (e: Exception) {
                return BarcodeVerificationResult.Invalid("Malformed CBOR barcode payload: ${e.message}")
            }

        if (cred.signature.size != 64) {
            return BarcodeVerificationResult.Invalid("Invalid Ed25519 signature length: ${cred.signature.size}")
        }
        val unsignedBytes = encodePayloadWithoutSignature(cred)
        val verified =
            try {
                val pubKey: PublicKey =
                    KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(ED25519_SPKI_PREFIX + ed25519RawPublicKey))
                val verifier = Signature.getInstance("Ed25519")
                verifier.initVerify(pubKey)
                verifier.update(unsignedBytes)
                verifier.verify(cred.signature)
            } catch (e: Exception) {
                return BarcodeVerificationResult.Invalid("Signature verification error: ${e.message}")
            }
        if (!verified) {
            return BarcodeVerificationResult.Invalid("Barcode cryptographic signature is invalid")
        }

        if (nowEpochSeconds < cred.validFromEpochSeconds) {
            return BarcodeVerificationResult.Invalid("Barcode credential is not yet valid")
        }
        if (cred.validUntilEpochSeconds != null && nowEpochSeconds > cred.validUntilEpochSeconds) {
            return BarcodeVerificationResult.Invalid("Barcode credential has expired")
        }

        var statusChecked = false
        if (checkStatus && cred.statusListUrl != null && cred.statusListIndex != null) {
            val mgr =
                revocationManager
                    ?: return BarcodeVerificationResult.Invalid("Barcode carries status reference but no revocationManager is configured")
            val syntheticVc = toVerifiableCredential(cred)
            val status = mgr.checkRevocationStatus(syntheticVc)
            if (status.revoked) {
                return BarcodeVerificationResult.Invalid("Barcode credential has been revoked")
            }
            if (status.suspended) {
                return BarcodeVerificationResult.Invalid("Barcode credential is suspended")
            }
            statusChecked = true
        }

        return BarcodeVerificationResult.Valid(
            credential = cred,
            payloadSizeBytes = bytes.size,
            statusChecked = statusChecked,
        )
    }

    /** Projects a [BarcodeCredential] to a VCDM 2.0 [VerifiableCredential] for status/policy checks. */
    fun toVerifiableCredential(cred: BarcodeCredential): VerifiableCredential {
        val status =
            if (cred.statusListUrl != null && cred.statusListIndex != null) {
                CredentialStatus(
                    id = StatusListId("${cred.statusListUrl}#${cred.statusListIndex}"),
                    type = "BitstringStatusListEntry",
                    statusPurpose = StatusPurpose.REVOCATION,
                    statusListIndex = cred.statusListIndex.toString(),
                    statusListCredential = StatusListId(cred.statusListUrl),
                )
            } else {
                null
            }
        return VerifiableCredential(
            type = listOf(CredentialType.fromString("VerifiableCredential"), CredentialType.fromString(cred.type)),
            issuer = Issuer.IriIssuer(Iri(cred.issuer)),
            validFrom = Instant.fromEpochSeconds(cred.validFromEpochSeconds),
            validUntil = cred.validUntilEpochSeconds?.let { Instant.fromEpochSeconds(it) },
            credentialSubject =
                CredentialSubject(
                    claims = cred.claims.mapValues<String, String, JsonElement> { (_, v) -> JsonPrimitive(v) },
                ),
            credentialStatus = status,
        )
    }

    private fun encodePayloadWithoutSignature(cred: BarcodeCredential): ByteArray = buildCborMap(cred, null).EncodeToBytes()

    private fun buildCborMap(
        cred: BarcodeCredential,
        signature: ByteArray?,
    ): CBORObject {
        val map = CBORObject.NewMap()
        map.Add(KEY_ISSUER, cred.issuer)
        map.Add(KEY_TYPE, cred.type)
        map.Add(KEY_VALID_FROM, cred.validFromEpochSeconds)
        cred.validUntilEpochSeconds?.let { map.Add(KEY_VALID_UNTIL, it) }
        if (cred.claims.isNotEmpty()) {
            val claimsMap = CBORObject.NewMap()
            cred.claims.toSortedMap().forEach { (k, v) -> claimsMap.Add(k, v) }
            map.Add(KEY_CLAIMS, claimsMap)
        }
        if (cred.statusListUrl != null && cred.statusListIndex != null) {
            val statusArr = CBORObject.NewArray()
            statusArr.Add(cred.statusListUrl)
            statusArr.Add(cred.statusListIndex)
            map.Add(KEY_STATUS, statusArr)
        }
        if (signature != null) {
            map.Add(KEY_SIGNATURE, signature)
        }
        return map
    }
}
