package org.trustweave.kms.inmemory

import kotlinx.coroutines.runBlocking
import org.trustweave.kms.Algorithm
import org.trustweave.kms.results.GenerateKeyResult
import org.trustweave.kms.results.SignResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PostQuantumKmsTest {
    @Test
    fun `generates keys and signs with FIPS 204 ML-DSA-44, ML-DSA-65, ML-DSA-87 and FIPS 205 SLH-DSA`() =
        runBlocking {
            val kms = InMemoryKeyManagementService()
            val payload = "W3C Quantum-Resistant Cryptosuites v1.0 test message".toByteArray(Charsets.UTF_8)

            val algorithms =
                listOf(
                    Algorithm.MlDsa44,
                    Algorithm.MlDsa65,
                    Algorithm.MlDsa87,
                    Algorithm.SlhDsa,
                )

            for (alg in algorithms) {
                val gen = assertIs<GenerateKeyResult.Success>(kms.generateKey(alg))
                assertEquals(alg.name, gen.keyHandle.algorithm)
                assertEquals("AKP", gen.keyHandle.publicKeyJwk?.get("kty"))
                assertNotNull(gen.keyHandle.publicKeyJwk?.get("pub"))

                val signed = assertIs<SignResult.Success>(kms.sign(gen.keyHandle.id, payload))
                assertTrue(signed.signature.isNotEmpty(), "Expected non-empty signature for ${alg.name}")
            }
        }
}
