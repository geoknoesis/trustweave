package org.trustweave.credential.render

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.trustweave.core.util.MultikeyCodec
import org.trustweave.credential.model.vc.RenderMethod
import org.trustweave.credential.model.vc.VerifiableCredential
import org.trustweave.credential.model.vc.W3cJsonCodec

/**
 * Pluggable fetcher for external `renderMethod.id` templates (e.g. HTTPS or bundled store).
 */
fun interface RenderTemplateFetcher {
    suspend fun fetchTemplate(uri: String): ByteArray?
}

/**
 * Result of rendering a [VerifiableCredential] using a W3C VC Render Method (`vc-render-method`).
 */
sealed class RenderResult {
    data class Success(
        val content: String,
        val mediaType: String,
        val renderMethod: RenderMethod,
        val digestVerified: Boolean,
    ) : RenderResult()

    data class Failure(
        val reason: String,
        val code: String,
    ) : RenderResult()
}

/**
 * W3C Verifiable Credential Render Method (`vc-render-method`) renderer with Render Method
 * Threat Model defenses:
 *
 * 1. **Template integrity:** When `digestMultibase` is declared on the [RenderMethod] (or when
 *    [requireDigest] is `true`), verifies the raw template bytes against `digestMultibase` via
 *    [MultikeyCodec.verifyDigestMultibase] before rendering; mismatches fail closed.
 * 2. **XSS / Content Injection Defense:** HTML-escapes all substituted credential claim values
 *    (`&`, `<`, `>`, `"`, `'`) and strips dangerous active content from rendered SVG/HTML
 *    (`<script>`, `<foreignObject>`, `<iframe>`, `javascript:` URLs, `on*=` event handlers).
 * 3. **Safe Mustache-style templating:** Supports `{{credentialSubject.name}}`, `{{issuer}}`,
 *    `{{validFrom}}`, `{{validUntil}}`, and nested dot-paths over [W3cJsonCodec.toW3cJson].
 */
class CredentialRenderService(
    private val templateFetcher: RenderTemplateFetcher? = null,
    private val requireDigest: Boolean = true,
) {
    companion object {
        const val SUITE_SVG_MUSTACHE = "svg-mustache"
        const val SUITE_HTML_MUSTACHE = "html-mustache"

        private val PLACEHOLDER_REGEX = Regex("\\{\\{\\s*([a-zA-Z0-9_.-]+)\\s*\\}\\}")
        private val SCRIPT_TAG_REGEX =
            Regex("<\\s*script\\b[^>]*>.*?<\\s*/\\s*script\\s*>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val FOREIGN_OBJ_REGEX =
            Regex("<\\s*foreignObject\\b[^>]*>.*?<\\s*/\\s*foreignObject\\s*>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val IFRAME_TAG_REGEX =
            Regex("<\\s*iframe\\b[^>]*>.*?<\\s*/\\s*iframe\\s*>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val EVENT_ATTR_REGEX = Regex("\\s+on[a-zA-Z]+\\s*=\\s*(\"[^\"]*\"|'[^']*'|[^\\s>]+)", RegexOption.IGNORE_CASE)
        private val JS_URI_REGEX = Regex("javascript\\s*:", RegexOption.IGNORE_CASE)
    }

    /**
     * Renders [credential] using the first matching [RenderMethod] (or [selectedMethod] if supplied).
     */
    suspend fun render(
        credential: VerifiableCredential,
        selectedMethod: RenderMethod? = null,
    ): RenderResult {
        val method =
            selectedMethod
                ?: credential.renderMethod?.firstOrNull()
                ?: return RenderResult.Failure("Credential declares no renderMethod", "NO_RENDER_METHOD")

        val rawTemplateBytes: ByteArray =
            when {
                method.template != null -> method.template!!.toByteArray(Charsets.UTF_8)
                method.id != null && templateFetcher != null ->
                    templateFetcher.fetchTemplate(method.id!!.value)
                        ?: return RenderResult.Failure("Could not fetch render template from '${method.id!!.value}'", "TEMPLATE_NOT_FOUND")
                else -> return RenderResult.Failure(
                    "RenderMethod has neither inline template nor reachable template id",
                    "TEMPLATE_MISSING",
                )
            }

        val digest = method.digestMultibase
        if (digest != null) {
            if (!MultikeyCodec.verifyDigestMultibase(rawTemplateBytes, digest)) {
                return RenderResult.Failure(
                    "Render template failed digestMultibase integrity check (possible template tampering)",
                    "DIGEST_MISMATCH",
                )
            }
        } else if (requireDigest) {
            return RenderResult.Failure(
                "RenderMethod is missing required digestMultibase integrity protection",
                "DIGEST_REQUIRED",
            )
        }

        val templateText = String(rawTemplateBytes, Charsets.UTF_8)
        val vcJson = W3cJsonCodec.toW3cJson(credential, includeProof = false)

        val substituted =
            PLACEHOLDER_REGEX.replace(templateText) { match ->
                val path = match.groupValues[1]
                val resolved = resolvePath(vcJson, path)
                escapeXmlHtml(resolved ?: "")
            }

        val sanitized = sanitizeActiveContent(substituted)
        val mediaType =
            when (method.renderSuite?.lowercase()) {
                SUITE_SVG_MUSTACHE -> "image/svg+xml"
                SUITE_HTML_MUSTACHE -> "text/html"
                else -> if (sanitized.trimStart().startsWith("<svg", ignoreCase = true)) "image/svg+xml" else "text/html"
            }

        return RenderResult.Success(
            content = sanitized,
            mediaType = mediaType,
            renderMethod = method,
            digestVerified = digest != null,
        )
    }

    private fun resolvePath(
        root: JsonObject,
        path: String,
    ): String? {
        var current: JsonElement? = root
        for (segment in path.split('.')) {
            current =
                when (val cur = current) {
                    is JsonObject -> cur[segment]
                    is JsonArray -> segment.toIntOrNull()?.let { cur.getOrNull(it) }
                    else -> null
                } ?: return null
        }
        return when (val final = current) {
            is JsonPrimitive -> final.contentOrNull
            else -> final?.toString()
        }
    }

    private fun escapeXmlHtml(input: String): String =
        buildString(input.length) {
            for (ch in input) {
                when (ch) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&#39;")
                    else -> append(ch)
                }
            }
        }

    private fun sanitizeActiveContent(markup: String): String =
        markup
            .replace(SCRIPT_TAG_REGEX, "")
            .replace(FOREIGN_OBJ_REGEX, "")
            .replace(IFRAME_TAG_REGEX, "")
            .replace(EVENT_ATTR_REGEX, "")
            .replace(JS_URI_REGEX, "blocked:")
}
