package org.trustweave.hashicorpkms

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class VaultPublicKeyResponseTest {
    private fun response(data: String): VaultLogicalResponse {
        val root = VaultHttpClient.objectMapper.readTree("""{"data":$data}""")
        val dataNode = root.get("data")
        @Suppress("UNCHECKED_CAST")
        val dataMap =
            if (dataNode != null && dataNode.isObject) {
                VaultHttpClient.objectMapper.convertValue(dataNode, Map::class.java) as Map<String, Any?>
            } else {
                emptyMap()
            }
        return VaultLogicalResponse(
            statusCode = 200,
            data = dataMap,
            dataNode = dataNode,
            rawBody = """{"data":$data}""",
        )
    }

    @Test
    fun `structured response preserves nested versioned keys and selects latest_version`() {
        val parsed = response("""{"latest_version":2,"keys":{"1":{"public_key":"old"},"2":{"public_key":"current"}}}""")
        assertEquals("current", VaultPublicKeyResponse.extract(parsed))
    }

    @Test
    fun `missing malformed and ambiguous versions never fall back to an old key`() {
        for (data in listOf(
            "{}",
            """{"keys":{"1":{"public_key":"old"}}}""",
            """{"latest_version":"1","keys":{"1":{"public_key":"old"}}}""",
            """{"latest_version":1.5,"keys":{"1":{"public_key":"old"}}}""",
            """{"latest_version":0,"keys":{}}""",
            """{"latest_version":2,"keys":{"1":{"public_key":"old"}}}""",
            """{"latest_version":1,"keys":"not-an-object"}""",
            """{"latest_version":1,"keys":{"1":{"public_key":null}}}""",
            """{"latest_version":1,"keys":{"1":{"public_key":" "}}}""",
        )) {
            assertNull(VaultPublicKeyResponse.extract(response(data)), data)
        }
    }
}
