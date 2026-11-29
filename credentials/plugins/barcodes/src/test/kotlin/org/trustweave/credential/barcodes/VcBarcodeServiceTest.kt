package org.trustweave.credential.barcodes

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.trustweave.kms.Algorithm
import org.trustweave.kms.results.GenerateKeyResult
import org.trustweave.testkit.kms.InMemoryKeyManagementService
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class VcBarcodeServiceTest {
    @Test
    fun `issues compact under-150-byte CBOR optical barcode credential and verifies signature`() {
        runBlocking {
            val kms = InMemoryKeyManagementService()
            val gen = kms.generateKey(Algorithm.Ed25519) as GenerateKeyResult.Success
            val rawPub = Base64.getUrlDecoder().decode(gen.keyHandle.publicKeyJwk!!["x"] as String)

            val service = VcBarcodeService(kms = kms)
            val cred =
                BarcodeCredential(
                    issuer = "https://id.ex",
                    type = "ID",
                    validFromEpochSeconds = 1_760_000_000L,
                    validUntilEpochSeconds = 1_900_000_000L,
                    claims = mapOf("n" to "Alice", "b" to "1990-01-01"),
                    statusListUrl = "https://id.ex/s/1",
                    statusListIndex = 42,
                )

            val cborBytes = service.issueCompactCbor(cred, gen.keyHandle.id)
            assertTrue(cborBytes.size < 150, "Expected compact barcode payload < 150 bytes, got ${cborBytes.size}")

            val optical = service.encodeOpticalString(cborBytes, BarcodeFormat.PDF417)
            assertTrue(optical.startsWith("VCP1:"))
            val decodedBytes = service.decodeOpticalString(optical)

            val result =
                service.verifyCompactCbor(
                    bytes = decodedBytes,
                    ed25519RawPublicKey = rawPub,
                    nowEpochSeconds = 1_770_000_000L,
                    checkStatus = false,
                )
            val valid = assertIs<BarcodeVerificationResult.Valid>(result)
            assertEquals("Alice", valid.credential.claims["n"])
            assertEquals(42, valid.credential.statusListIndex)

            // Flipping a byte must fail signature verification
            val tampered = decodedBytes.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }
            assertIs<BarcodeVerificationResult.Invalid>(
                service.verifyCompactCbor(tampered, rawPub, nowEpochSeconds = 1_770_000_000L, checkStatus = false),
            )
        }
    }
}
