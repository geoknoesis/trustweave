package org.trustweave.core.util

import java.security.MessageDigest
import java.util.Base64

/**
 * Codec for W3C Controlled Identifiers v1.0 (`cid-1.0`) Multikey / Multibase / Multicodec keys,
 * plus VCDM 2.0 cryptographic digest verification (`digestSRI` and `digestMultibase`).
 *
 * Multicodec varint prefixes follow the Multiformats multicodec table and W3C Controlled
 * Identifiers / Data Integrity Cryptosuites specifications:
 * - Ed25519 public key: `0xed 0x01` (code `0xed`, 32 raw bytes)
 * - X25519 public key: `0xec 0x01` (code `0xec`, 32 raw bytes)
 * - secp256k1 compressed public key: `0xe7 0x01` (code `0xe7`, 33 bytes)
 * - P-256 compressed public key: `0x80 0x24` (code `0x1200`, 33 bytes)
 * - P-384 compressed public key: `0x81 0x24` (code `0x1201`, 49 bytes)
 * - P-521 compressed public key: `0x82 0x24` (code `0x1202`, 67 bytes)
 * - BLS12-381 G2 compressed public key: `0xeb 0x01` (code `0xeb`, 96 bytes)
 * - ML-DSA-44 public key (W3C Quantum-Resistant Cryptosuites v1.0): `0x90 0x24` (code `0x1210`, 1312 bytes)
 * - ML-DSA-65 public key: `0x91 0x24` (code `0x1211`, 1952 bytes)
 * - ML-DSA-87 public key: `0x92 0x24` (code `0x1212`, 2592 bytes)
 */
object MultikeyCodec {
    /** Key families supported by W3C Controlled Identifiers v1.0 & Quantum-Resistant Cryptosuites. */
    enum class KeyType(
        val codecCode: Int,
        val varintPrefix: ByteArray,
        val expectedRawLength: Int,
        val algorithmName: String,
    ) {
        ED25519(0xED, byteArrayOf(0xED.toByte(), 0x01), 32, "Ed25519"),
        X25519(0xEC, byteArrayOf(0xEC.toByte(), 0x01), 32, "X25519"),
        SECP256K1(0xE7, byteArrayOf(0xE7.toByte(), 0x01), 33, "secp256k1"),
        P256(0x1200, byteArrayOf(0x80.toByte(), 0x24), 33, "P-256"),
        P384(0x1201, byteArrayOf(0x81.toByte(), 0x24), 49, "P-384"),
        P521(0x1202, byteArrayOf(0x82.toByte(), 0x24), 67, "P-521"),
        BLS12_381_G2(0xEB, byteArrayOf(0xEB.toByte(), 0x01), 96, "BLS12-381"),
        ML_DSA_44(0x1210, byteArrayOf(0x90.toByte(), 0x24), 1312, "ML-DSA-44"),
        ML_DSA_65(0x1211, byteArrayOf(0x91.toByte(), 0x24), 1952, "ML-DSA-65"),
        ML_DSA_87(0x1212, byteArrayOf(0x92.toByte(), 0x24), 2592, "ML-DSA-87"),
    }

    /** Result of decoding a multibase + multicodec public key. */
    data class DecodedMultikey(
        val keyType: KeyType,
        val rawPublicKey: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean =
            other is DecodedMultikey && keyType == other.keyType && rawPublicKey.contentEquals(other.rawPublicKey)

        override fun hashCode(): Int = 31 * keyType.hashCode() + rawPublicKey.contentHashCode()
    }

    private val base64UrlNoPad = Base64.getUrlEncoder().withoutPadding()
    private val base64UrlDecoder = Base64.getUrlDecoder()
    private val base64Std = Base64.getEncoder()

    /**
     * Encodes a raw public key with its multicodec varint prefix into a multibase string.
     *
     * Classical keys default to base58-btc (`z` prefix, per CID v1.0 / `did:key`).
     * Post-quantum ML-DSA keys default to base64url-no-pad (`u` prefix, per W3C Quantum-Resistant
     * Cryptosuites v1.0) unless [multibasePrefix] is specified explicitly.
     */
    fun encodePublicKey(
        keyType: KeyType,
        rawPublicKey: ByteArray,
        multibasePrefix: Char =
            if (keyType in setOf(KeyType.ML_DSA_44, KeyType.ML_DSA_65, KeyType.ML_DSA_87)) 'u' else 'z',
    ): String {
        require(rawPublicKey.size == keyType.expectedRawLength) {
            "Expected ${keyType.expectedRawLength} bytes for ${keyType.algorithmName}, got ${rawPublicKey.size}"
        }
        val prefixed = keyType.varintPrefix + rawPublicKey
        return encodeMultibase(prefixed, multibasePrefix)
    }

    /**
     * Decodes a multibase-encoded multicodec public key string (`z...` or `u...`).
     *
     * @throws IllegalArgumentException if the prefix, multicodec header, or key length is invalid.
     */
    fun decodePublicKey(publicKeyMultibase: String): DecodedMultikey {
        val bytes = decodeMultibase(publicKeyMultibase)
        require(bytes.size >= 3) { "Multikey payload too short: ${bytes.size} bytes" }
        val b0 = bytes[0]
        val b1 = bytes[1]
        val matched =
            KeyType.entries.firstOrNull {
                it.varintPrefix.size == 2 && it.varintPrefix[0] == b0 && it.varintPrefix[1] == b1
            } ?: throw IllegalArgumentException(
                "Unrecognized multicodec prefix: 0x${(b0.toInt() and 0xFF).toString(16)} " +
                    "0x${(b1.toInt() and 0xFF).toString(16)}",
            )
        val raw = bytes.copyOfRange(matched.varintPrefix.size, bytes.size)
        require(raw.size == matched.expectedRawLength) {
            "Invalid ${matched.algorithmName} key length: expected ${matched.expectedRawLength}, got ${raw.size}"
        }
        return DecodedMultikey(matched, raw)
    }

    /**
     * Encodes raw bytes with a multibase prefix: `'z'` (base58-btc) or `'u'` (base64url no padding).
     */
    fun encodeMultibase(
        bytes: ByteArray,
        prefix: Char = 'z',
    ): String =
        when (prefix) {
            'z' -> "z" + bytes.encodeBase58()
            'u' -> "u" + base64UrlNoPad.encodeToString(bytes)
            else -> throw IllegalArgumentException("Unsupported multibase prefix '$prefix'; expected 'z' or 'u'")
        }

    /**
     * Decodes a multibase string (`'z'` base58-btc or `'u'` base64url-no-pad).
     */
    fun decodeMultibase(multibase: String): ByteArray {
        require(multibase.length >= 2) { "Multibase string too short" }
        return when (multibase[0]) {
            'z' -> multibase.substring(1).decodeBase58()
            'u' -> base64UrlDecoder.decode(multibase.substring(1))
            else -> throw IllegalArgumentException(
                "Unsupported multibase prefix '${multibase[0]}'; expected 'z' or 'u'",
            )
        }
    }

    // -------------------------------------------------------------------------
    // VCDM 2.0 §5.3 Related Resource / Render Method Digest Verification
    // -------------------------------------------------------------------------

    /**
     * Computes a W3C Subresource Integrity (`digestSRI`) string such as `sha256-<base64>` or
     * `sha384-<base64>`.
     */
    fun computeDigestSri(
        content: ByteArray,
        algorithm: String = "sha256",
    ): String {
        val jcaAlg =
            when (algorithm.lowercase()) {
                "sha256" -> "SHA-256"
                "sha384" -> "SHA-384"
                "sha512" -> "SHA-512"
                else -> throw IllegalArgumentException("Unsupported SRI hash algorithm: '$algorithm'")
            }
        val digest = MessageDigest.getInstance(jcaAlg).digest(content)
        return "${algorithm.lowercase()}-${base64Std.encodeToString(digest)}"
    }

    /**
     * Verifies [content] against a W3C Subresource Integrity (`digestSRI`) value (supporting
     * space-separated multiple digests per W3C SRI; succeeds if the strongest supported hash matches).
     */
    fun verifyDigestSri(
        content: ByteArray,
        digestSri: String,
    ): Boolean {
        val entries = digestSri.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (entries.isEmpty()) return false
        val strength = mapOf("sha512" to 3, "sha384" to 2, "sha256" to 1)
        val parsed =
            entries.mapNotNull { entry ->
                val dash = entry.indexOf('-')
                if (dash <= 0) return@mapNotNull null
                val alg = entry.substring(0, dash).lowercase()
                val expected = entry.substring(dash + 1)
                if (alg in strength) Triple(alg, expected, strength.getValue(alg)) else null
            }
        if (parsed.isEmpty()) return false
        val maxStrength = parsed.maxOf { it.third }
        return parsed.filter { it.third == maxStrength }.any { (alg, expected, _) ->
            val actual = computeDigestSri(content, alg).substringAfter('-')
            MessageDigest.isEqual(actual.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
        }
    }

    /**
     * Computes a Multihash-encoded `digestMultibase` string per VCDM 2.0 §5.3 / Multihash:
     * - SHA-256: multihash header `0x12 0x20` + 32-byte digest, multibase `u` (or `z`).
     * - SHA-384: multihash header `0x20 0x30` + 48-byte digest, multibase `u` (or `z`).
     */
    fun computeDigestMultibase(
        content: ByteArray,
        algorithm: String = "SHA-256",
        multibasePrefix: Char = 'u',
    ): String {
        val (header, digest) =
            when (algorithm.uppercase()) {
                "SHA-256", "SHA256" ->
                    byteArrayOf(0x12, 0x20) to MessageDigest.getInstance("SHA-256").digest(content)
                "SHA-384", "SHA384" ->
                    byteArrayOf(0x20, 0x30) to MessageDigest.getInstance("SHA-384").digest(content)
                else -> throw IllegalArgumentException("Unsupported digestMultibase algorithm: '$algorithm'")
            }
        return encodeMultibase(header + digest, multibasePrefix)
    }

    /**
     * Verifies [content] against a `digestMultibase` string (supports `u`/`z` multibase with
     * SHA-256 `0x12 0x20`, SHA-384 `0x20 0x30`, or raw 32-byte SHA-256 legacy digests).
     */
    fun verifyDigestMultibase(
        content: ByteArray,
        digestMultibase: String,
    ): Boolean {
        val decoded =
            try {
                decodeMultibase(digestMultibase)
            } catch (_: Exception) {
                return false
            }
        return when {
            decoded.size == 34 && decoded[0] == 0x12.toByte() && decoded[1] == 0x20.toByte() -> {
                val expected = decoded.copyOfRange(2, 34)
                val actual = MessageDigest.getInstance("SHA-256").digest(content)
                MessageDigest.isEqual(actual, expected)
            }
            decoded.size == 50 && decoded[0] == 0x20.toByte() && decoded[1] == 0x30.toByte() -> {
                val expected = decoded.copyOfRange(2, 50)
                val actual = MessageDigest.getInstance("SHA-384").digest(content)
                MessageDigest.isEqual(actual, expected)
            }
            decoded.size == 32 -> {
                // Fallback for legacy raw SHA-256 multibase digests without multihash header
                val actual = MessageDigest.getInstance("SHA-256").digest(content)
                MessageDigest.isEqual(actual, decoded)
            }
            else -> false
        }
    }
}
