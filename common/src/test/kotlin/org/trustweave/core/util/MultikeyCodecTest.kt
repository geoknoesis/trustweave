package org.trustweave.core.util

import org.junit.jupiter.api.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MultikeyCodecTest {
    @Test
    fun `round trips all classical and post-quantum multikey types`() {
        for (keyType in MultikeyCodec.KeyType.entries) {
            val raw = ByteArray(keyType.expectedRawLength) { idx -> ((idx * 31 + keyType.ordinal) and 0xFF).toByte() }
            val encoded = MultikeyCodec.encodePublicKey(keyType, raw)
            val expectedPrefix =
                if (keyType in
                    setOf(
                        MultikeyCodec.KeyType.ML_DSA_44,
                        MultikeyCodec.KeyType.ML_DSA_65,
                        MultikeyCodec.KeyType.ML_DSA_87,
                    )
                ) {
                    'u'
                } else {
                    'z'
                }
            assertEquals(expectedPrefix, encoded.first(), "Expected prefix '$expectedPrefix' for ${keyType.algorithmName}")

            val decoded = MultikeyCodec.decodePublicKey(encoded)
            assertEquals(keyType, decoded.keyType)
            assertContentEquals(raw, decoded.rawPublicKey)
        }
    }

    @Test
    fun `supports explicit multibase prefix u and z`() {
        val raw = ByteArray(32) { it.toByte() }
        val base58 = MultikeyCodec.encodePublicKey(MultikeyCodec.KeyType.ED25519, raw, 'z')
        val base64 = MultikeyCodec.encodePublicKey(MultikeyCodec.KeyType.ED25519, raw, 'u')
        assertTrue(base58.startsWith("z"))
        assertTrue(base64.startsWith("u"))
        assertEquals(MultikeyCodec.decodePublicKey(base58), MultikeyCodec.decodePublicKey(base64))
    }

    @Test
    fun `rejects wrong key length and unknown multicodec prefix`() {
        assertFailsWith<IllegalArgumentException> {
            MultikeyCodec.encodePublicKey(MultikeyCodec.KeyType.ED25519, ByteArray(31))
        }
        val badCodec = MultikeyCodec.encodeMultibase(byteArrayOf(0xFF.toByte(), 0x7F.toByte()) + ByteArray(32), 'z')
        assertFailsWith<IllegalArgumentException> {
            MultikeyCodec.decodePublicKey(badCodec)
        }
        assertFailsWith<IllegalArgumentException> {
            MultikeyCodec.decodeMultibase("mInvalidPrefix")
        }
    }

    @Test
    fun `digestSRI computes and verifies sha256, sha384, sha512 and multi-digest strings`() {
        val payload = "hello verifiable credentials".toByteArray(Charsets.UTF_8)
        val sri256 = MultikeyCodec.computeDigestSri(payload, "sha256")
        val sri384 = MultikeyCodec.computeDigestSri(payload, "sha384")
        val sri512 = MultikeyCodec.computeDigestSri(payload, "sha512")

        assertTrue(sri256.startsWith("sha256-"))
        assertTrue(sri384.startsWith("sha384-"))
        assertTrue(sri512.startsWith("sha512-"))

        assertTrue(MultikeyCodec.verifyDigestSri(payload, sri256))
        assertTrue(MultikeyCodec.verifyDigestSri(payload, sri384))
        assertTrue(MultikeyCodec.verifyDigestSri(payload, sri512))
        assertTrue(MultikeyCodec.verifyDigestSri(payload, "$sri256 $sri384"))
        assertFalse(MultikeyCodec.verifyDigestSri("tampered".toByteArray(Charsets.UTF_8), sri256))
        // Strongest algorithm must match per W3C SRI
        assertFalse(MultikeyCodec.verifyDigestSri(payload, "$sri256 sha384-AAAA"))
    }

    @Test
    fun `digestMultibase computes and verifies sha256 and sha384 with u and z prefixes`() {
        val payload = "vcdm 2.0 related resource".toByteArray(Charsets.UTF_8)
        val mb256u = MultikeyCodec.computeDigestMultibase(payload, "SHA-256", 'u')
        val mb256z = MultikeyCodec.computeDigestMultibase(payload, "SHA-256", 'z')
        val mb384u = MultikeyCodec.computeDigestMultibase(payload, "SHA-384", 'u')

        assertTrue(mb256u.startsWith("u"))
        assertTrue(mb256z.startsWith("z"))
        assertTrue(mb384u.startsWith("u"))

        assertTrue(MultikeyCodec.verifyDigestMultibase(payload, mb256u))
        assertTrue(MultikeyCodec.verifyDigestMultibase(payload, mb256z))
        assertTrue(MultikeyCodec.verifyDigestMultibase(payload, mb384u))
        assertFalse(MultikeyCodec.verifyDigestMultibase("tampered".toByteArray(Charsets.UTF_8), mb256u))
        assertFalse(MultikeyCodec.verifyDigestMultibase(payload, "uINVALID"))
    }
}
