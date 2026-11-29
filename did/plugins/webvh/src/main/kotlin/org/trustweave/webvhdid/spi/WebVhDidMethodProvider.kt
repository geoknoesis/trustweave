package org.trustweave.webvhdid.spi

import org.trustweave.did.DidCreationOptions
import org.trustweave.did.DidMethod
import org.trustweave.did.base.AbstractDidMethodProvider
import org.trustweave.webvhdid.WebVhConfig
import org.trustweave.webvhdid.WebVhDidMethod

/**
 * SPI provider for the `did:webvh` v1.0 DID method.
 */
class WebVhDidMethodProvider : AbstractDidMethodProvider() {
    override val name: String = "webvh"

    override val supportedMethods: List<String> = listOf("webvh")

    override fun create(
        methodName: String,
        options: DidCreationOptions,
    ): DidMethod? {
        if (!methodName.equals("webvh", ignoreCase = true)) return null
        val kms = resolveKms(options)
        val allowHttp = (options.additionalProperties["allowHttpForTesting"] as? Boolean) ?: false
        val domain = (options.additionalProperties["defaultDomain"] as? String) ?: "example.com"
        return WebVhDidMethod(
            kms = kms,
            config = WebVhConfig(allowHttpForTesting = allowHttp, defaultDomain = domain),
        )
    }
}
