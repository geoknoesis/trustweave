package org.trustweave.hashicorpkms

import com.fasterxml.jackson.databind.JsonNode

/** Extracts the active public key PEM from a Vault Transit key read response (`data.keys[latest_version].public_key`). */
internal object VaultPublicKeyResponse {
    fun extract(response: VaultLogicalResponse): String? = extract(response.dataNode)

    fun extract(data: JsonNode?): String? {
        if (data == null || !data.isObject) return null
        val version = data.get("latest_version") ?: return null
        if (!version.isIntegralNumber) return null
        val number = version.asInt().takeIf { it > 0 } ?: return null
        val keys = data.get("keys")?.takeIf { it.isObject } ?: return null
        val entry = keys.get(number.toString())?.takeIf { it.isObject } ?: return null
        return entry
            .get("public_key")
            ?.takeIf { it.isTextual }
            ?.asText()
            ?.takeIf { it.isNotBlank() }
    }
}
