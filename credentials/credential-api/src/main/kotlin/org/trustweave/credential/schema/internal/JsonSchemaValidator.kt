package org.trustweave.credential.schema.internal

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.trustweave.credential.model.Claims
import org.trustweave.credential.model.SchemaFormat
import org.trustweave.credential.model.vc.VerifiableCredential
import org.trustweave.credential.model.vc.W3cJsonCodec
import org.trustweave.credential.schema.SchemaValidationError
import org.trustweave.credential.schema.SchemaValidationResult
import org.trustweave.credential.schema.SchemaValidator

/**
 * JSON Schema validator.
 *
 * Supports a practical subset of JSON Schema Draft 7 / 2020-12 sufficient for
 * W3C Verifiable Credential subject schemas:
 * - `type`, `enum`, `const`
 * - `required`, `properties`, `additionalProperties`
 * - `minLength`, `maxLength`, `pattern` (string)
 * - `minimum`, `maximum`, `exclusiveMinimum`, `exclusiveMaximum`, `multipleOf` (number)
 * - `minItems`, `maxItems`, `items` (array)
 * - `anyOf`, `oneOf`, `allOf`, `not`
 * - `format` heuristics: `email`, `uri`, `date`, `date-time`, `uuid`
 * - Recursive nested object validation
 */
internal class JsonSchemaValidator : SchemaValidator {
    companion object {
        private const val MAX_PATTERN_CACHE_ENTRIES = 128
        private const val MAX_PATTERN_LENGTH = 256
        private const val MAX_DEPTH = 64

        private val EMAIL_REGEX = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")
        private val URI_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9+\\-.]*:.*")
        private val DATE_REGEX = Regex("^\\d{4}-\\d{2}-\\d{2}$")
        private val DATE_TIME_REGEX = Regex("^\\d{4}-\\d{2}-\\d{2}T.*")
        private val UUID_REGEX = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

        private val patternCache =
            object : LinkedHashMap<String, Regex>(16, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Regex>?): Boolean = size > MAX_PATTERN_CACHE_ENTRIES
            }

        private fun compilePattern(pattern: String): Regex {
            synchronized(patternCache) {
                patternCache[pattern]?.let { return it }
            }
            val compiled = Regex(pattern)
            return synchronized(patternCache) {
                patternCache.getOrPut(pattern) { compiled }
            }
        }
    }

    override val schemaFormat = SchemaFormat.JSON_SCHEMA

    override suspend fun validate(
        credential: VerifiableCredential,
        schema: JsonObject,
    ): SchemaValidationResult {
        val errors = mutableListOf<SchemaValidationError>()

        if (!credential.type.any { it.value == "VerifiableCredential" }) {
            errors.add(
                SchemaValidationError(
                    path = "/type",
                    message = "Credential must include 'VerifiableCredential' in type",
                    code = "missing_type",
                ),
            )
        }

        // If schema is a W3C JsonSchemaCredential wrapper, extract its credentialSubject.jsonSchema
        val effectiveSchema = extractJsonSchemaFromCredential(schema)

        // Full-VC validation per W3C VC JSON Schema (type = "JsonSchema") when the schema declares
        // top-level VC properties (e.g. credentialSubject / issuer / @context)
        val schemaProps = effectiveSchema["properties"] as? JsonObject
        val targetsFullVc =
            schemaProps != null &&
                (schemaProps.containsKey("credentialSubject") || schemaProps.containsKey("issuer") || schemaProps.containsKey("@context"))

        if (targetsFullVc) {
            val fullVcJson = W3cJsonCodec.toW3cJson(credential, includeProof = false)
            errors.addAll(validateValue(fullVcJson, effectiveSchema, "/", depth = 0, rootSchema = effectiveSchema))
        } else {
            // Backward-compatible subject-claims-only validation
            val claimsResult = validateClaims(credential.credentialSubject.claims, effectiveSchema)
            errors.addAll(claimsResult.errors)
        }

        return SchemaValidationResult(valid = errors.isEmpty(), errors = errors, warnings = emptyList())
    }

    /**
     * Extracts the inner JSON Schema object when [schema] is a W3C `JsonSchemaCredential`
     * (`credentialSubject.jsonSchema`).
     */
    internal fun extractJsonSchemaFromCredential(schema: JsonObject): JsonObject {
        val types =
            (schema["type"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        if ("JsonSchemaCredential" in types) {
            val subj = schema["credentialSubject"] as? JsonObject
            val inner = subj?.get("jsonSchema") as? JsonObject
            if (inner != null) return inner
        }
        return schema
    }

    override suspend fun validateClaims(
        claims: Claims,
        schema: JsonObject,
    ): SchemaValidationResult {
        val claimsObject = buildJsonObject { claims.forEach { (k, v) -> put(k, v) } }
        val errors = validateValue(claimsObject, schema, "/", depth = 0, rootSchema = schema)
        return SchemaValidationResult(valid = errors.isEmpty(), errors = errors, warnings = emptyList())
    }

    // -------------------------------------------------------------------------
    // Core recursive validation (JSON Schema Draft 2020-12)
    // -------------------------------------------------------------------------

    private fun resolveRef(
        ref: String,
        rootSchema: JsonObject,
    ): JsonObject? {
        if (!ref.startsWith("#/")) return null
        val segments = ref.removePrefix("#/").split("/")
        var current: JsonElement = rootSchema
        for (rawSeg in segments) {
            val seg = rawSeg.replace("~1", "/").replace("~0", "~")
            current = (current as? JsonObject)?.get(seg) ?: return null
        }
        return current as? JsonObject
    }

    private fun validateValue(
        value: JsonElement,
        schema: JsonObject,
        path: String,
        depth: Int = 0,
        rootSchema: JsonObject = schema,
    ): List<SchemaValidationError> {
        if (depth > MAX_DEPTH) {
            return listOf(err(path, "Maximum validation recursion depth ($MAX_DEPTH) exceeded", "max_depth_exceeded"))
        }
        val errors = mutableListOf<SchemaValidationError>()

        // $ref resolution (JSON Schema Draft 2020-12 $defs / definitions / internal JSON Pointer)
        val refStr = schema["\$ref"]?.jsonPrimitive?.contentOrNull
        if (refStr != null) {
            val target = resolveRef(refStr, rootSchema)
            if (target == null) {
                errors.add(err(path, "Unresolvable schema \$ref: '$refStr'", "unresolved_ref"))
            } else {
                errors.addAll(validateValue(value, target, path, depth + 1, rootSchema))
            }
        }

        // if / then / else (Draft 2020-12)
        val ifSchema = schema["if"] as? JsonObject
        if (ifSchema != null) {
            val ifErrors = validateValue(value, ifSchema, path, depth + 1, rootSchema)
            if (ifErrors.isEmpty()) {
                (schema["then"] as? JsonObject)?.let { thenSchema ->
                    errors.addAll(validateValue(value, thenSchema, path, depth + 1, rootSchema))
                }
            } else {
                (schema["else"] as? JsonObject)?.let { elseSchema ->
                    errors.addAll(validateValue(value, elseSchema, path, depth + 1, rootSchema))
                }
            }
        }

        // const
        val const = schema["const"]
        if (const != null && value != const) {
            errors.add(err(path, "Value must equal const $const", "const_mismatch"))
        }

        // enum
        val enumArr = schema["enum"]?.jsonArray
        if (enumArr != null && value !in enumArr) {
            errors.add(err(path, "Value must be one of: ${enumArr.joinToString()}", "enum_mismatch"))
        }

        // type check
        val expectedType = schema["type"]?.jsonPrimitive?.contentOrNull
        if (expectedType != null) {
            val actualType = jsonType(value)
            if (!typeCompatible(actualType, expectedType)) {
                errors.add(err(path, "Expected type '$expectedType', got '$actualType'", "type_mismatch"))
                return errors // type mismatch makes further validation unreliable
            }
        }

        // Composition keywords
        errors.addAll(validateComposition(value, schema, path, depth))

        // Type-specific validation
        when (value) {
            is JsonObject -> errors.addAll(validateObject(value, schema, path, depth, rootSchema))
            is JsonArray -> errors.addAll(validateArray(value, schema, path, depth, rootSchema))
            is JsonPrimitive -> errors.addAll(validatePrimitive(value, schema, path))
        }

        return errors
    }

    private fun validateObject(
        obj: JsonObject,
        schema: JsonObject,
        path: String,
        depth: Int = 0,
        rootSchema: JsonObject = schema,
    ): List<SchemaValidationError> {
        if (depth > MAX_DEPTH) {
            return listOf(err(path, "Maximum validation recursion depth ($MAX_DEPTH) exceeded", "max_depth_exceeded"))
        }
        val errors = mutableListOf<SchemaValidationError>()
        val properties = schema["properties"]?.jsonObject
        val patternProperties = schema["patternProperties"]?.jsonObject
        val required = schema["required"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
        val additionalProperties = schema["additionalProperties"]

        // Required fields
        for (field in required) {
            if (!obj.containsKey(field)) {
                errors.add(err("$path/$field", "Required field '$field' is missing", "required"))
            }
        }

        val forbidsAdditional = additionalProperties is JsonPrimitive && additionalProperties.booleanOrNull == false
        val additionalPropSchema = additionalProperties as? JsonObject
        for ((key, value) in obj.entries) {
            var matched = false
            val propSchema = properties?.get(key)?.jsonObject
            if (propSchema != null) {
                matched = true
                errors.addAll(validateValue(value, propSchema, "$path/$key", depth + 1, rootSchema))
            }
            if (patternProperties != null) {
                for ((pattern, pSchemaEl) in patternProperties.entries) {
                    if (pattern.length <= MAX_PATTERN_LENGTH && compilePattern(pattern).containsMatchIn(key)) {
                        matched = true
                        (pSchemaEl as? JsonObject)?.let { pSchema ->
                            errors.addAll(validateValue(value, pSchema, "$path/$key", depth + 1, rootSchema))
                        }
                    }
                }
            }
            if (!matched) {
                if (forbidsAdditional) {
                    errors.add(err("$path/$key", "Additional property '$key' is not allowed", "additional_properties"))
                } else if (additionalPropSchema != null) {
                    errors.addAll(validateValue(value, additionalPropSchema, "$path/$key", depth + 1, rootSchema))
                }
            }
        }

        // minProperties / maxProperties
        schema["minProperties"]?.jsonPrimitive?.intOrNull?.let { min ->
            if (obj.size < min) errors.add(err(path, "Object must have at least $min properties", "min_properties"))
        }
        schema["maxProperties"]?.jsonPrimitive?.intOrNull?.let { max ->
            if (obj.size > max) errors.add(err(path, "Object must have at most $max properties", "max_properties"))
        }

        return errors
    }

    private fun validateArray(
        arr: JsonArray,
        schema: JsonObject,
        path: String,
        depth: Int = 0,
        rootSchema: JsonObject = schema,
    ): List<SchemaValidationError> {
        if (depth > MAX_DEPTH) {
            return listOf(err(path, "Maximum validation recursion depth ($MAX_DEPTH) exceeded", "max_depth_exceeded"))
        }
        val errors = mutableListOf<SchemaValidationError>()

        schema["minItems"]?.jsonPrimitive?.intOrNull?.let { min ->
            if (arr.size < min) errors.add(err(path, "Array must have at least $min items", "min_items"))
        }
        schema["maxItems"]?.jsonPrimitive?.intOrNull?.let { max ->
            if (arr.size > max) errors.add(err(path, "Array must have at most $max items", "max_items"))
        }

        val itemsSchema = schema["items"]?.jsonObject
        if (itemsSchema != null) {
            arr.forEachIndexed { index, item ->
                errors.addAll(validateValue(item, itemsSchema, "$path/$index", depth + 1, rootSchema))
            }
        }

        // uniqueItems
        if (schema["uniqueItems"]?.jsonPrimitive?.booleanOrNull == true) {
            if (arr.toSet().size != arr.size) {
                errors.add(err(path, "Array items must be unique", "unique_items"))
            }
        }

        return errors
    }

    private fun validatePrimitive(
        value: JsonPrimitive,
        schema: JsonObject,
        path: String,
    ): List<SchemaValidationError> {
        val errors = mutableListOf<SchemaValidationError>()

        if (value.isString) {
            val str = value.content

            schema["minLength"]?.jsonPrimitive?.intOrNull?.let { min ->
                if (str.length < min) errors.add(err(path, "String length must be >= $min", "min_length"))
            }
            schema["maxLength"]?.jsonPrimitive?.intOrNull?.let { max ->
                if (str.length > max) errors.add(err(path, "String length must be <= $max", "max_length"))
            }
            schema["pattern"]?.jsonPrimitive?.contentOrNull?.let { pattern ->
                if (pattern.length > MAX_PATTERN_LENGTH) {
                    errors.add(
                        err(
                            path,
                            "Schema pattern exceeds maximum allowed length of $MAX_PATTERN_LENGTH characters",
                            "pattern_too_long",
                        ),
                    )
                } else {
                    val regex =
                        try {
                            compilePattern(pattern)
                        } catch (e: java.util.regex.PatternSyntaxException) {
                            errors.add(err(path, "Invalid regex pattern '$pattern': ${e.description}", "invalid_pattern"))
                            null
                        }
                    if (regex != null && !regex.containsMatchIn(str)) {
                        errors.add(err(path, "String does not match pattern: $pattern", "pattern"))
                    }
                }
            }
            schema["format"]?.jsonPrimitive?.contentOrNull?.let { format ->
                errors.addAll(validateFormat(str, format, path))
            }
        } else {
            val num = value.doubleOrNull
            if (num != null) {
                schema["minimum"]?.jsonPrimitive?.doubleOrNull?.let { min ->
                    if (num < min) errors.add(err(path, "Value must be >= $min", "minimum"))
                }
                schema["maximum"]?.jsonPrimitive?.doubleOrNull?.let { max ->
                    if (num > max) errors.add(err(path, "Value must be <= $max", "maximum"))
                }
                schema["exclusiveMinimum"]?.jsonPrimitive?.doubleOrNull?.let { min ->
                    if (num <= min) errors.add(err(path, "Value must be > $min", "exclusive_minimum"))
                }
                schema["exclusiveMaximum"]?.jsonPrimitive?.doubleOrNull?.let { max ->
                    if (num >= max) errors.add(err(path, "Value must be < $max", "exclusive_maximum"))
                }
                schema["multipleOf"]?.jsonPrimitive?.doubleOrNull?.let { divisor ->
                    if (divisor != 0.0 && num % divisor != 0.0) {
                        errors.add(err(path, "Value must be multiple of $divisor", "multiple_of"))
                    }
                }
            }
        }

        return errors
    }

    private fun validateComposition(
        value: JsonElement,
        schema: JsonObject,
        path: String,
        depth: Int = 0,
    ): List<SchemaValidationError> {
        val errors = mutableListOf<SchemaValidationError>()

        schema["allOf"]?.jsonArray?.let { schemas ->
            for (s in schemas) {
                errors.addAll(validateValue(value, s.jsonObject, path, depth + 1))
            }
        }

        schema["anyOf"]?.jsonArray?.let { schemas ->
            val allInvalid = schemas.all { s -> validateValue(value, s.jsonObject, path, depth + 1).isNotEmpty() }
            if (allInvalid) errors.add(err(path, "Value must match at least one of anyOf schemas", "any_of"))
        }

        schema["oneOf"]?.jsonArray?.let { schemas ->
            val matchCount = schemas.count { s -> validateValue(value, s.jsonObject, path, depth + 1).isEmpty() }
            if (matchCount != 1) errors.add(err(path, "Value must match exactly one of oneOf schemas (matched $matchCount)", "one_of"))
        }

        schema["not"]?.jsonObject?.let { notSchema ->
            if (validateValue(value, notSchema, path, depth + 1).isEmpty()) {
                errors.add(err(path, "Value must NOT match the 'not' schema", "not"))
            }
        }

        return errors
    }

    private fun validateFormat(
        str: String,
        format: String,
        path: String,
    ): List<SchemaValidationError> {
        val errors = mutableListOf<SchemaValidationError>()
        when (format) {
            "email" ->
                if (!str.matches(EMAIL_REGEX)) {
                    errors.add(err(path, "Value must be a valid email address", "format_email"))
                }
            "uri", "iri" ->
                if (!str.matches(URI_REGEX)) {
                    errors.add(err(path, "Value must be a valid URI", "format_uri"))
                }
            "date" ->
                if (!str.matches(DATE_REGEX)) {
                    errors.add(err(path, "Value must be a valid date (YYYY-MM-DD)", "format_date"))
                }
            "date-time" ->
                if (!str.matches(DATE_TIME_REGEX)) {
                    errors.add(err(path, "Value must be a valid date-time (ISO 8601)", "format_date_time"))
                }
            "uuid" ->
                if (!str.matches(UUID_REGEX)) {
                    errors.add(err(path, "Value must be a valid UUID", "format_uuid"))
                }
        }
        return errors
    }

    // -------------------------------------------------------------------------
    // Utilities
    // -------------------------------------------------------------------------

    private fun jsonType(element: JsonElement): String =
        when (element) {
            is JsonObject -> "object"
            is JsonArray -> "array"
            is JsonNull -> "null"
            is JsonPrimitive ->
                when {
                    element.isString -> "string"
                    element.booleanOrNull != null -> "boolean"
                    element.longOrNull != null -> "integer"
                    element.doubleOrNull != null -> "number"
                    else -> "string"
                }
        }

    private fun typeCompatible(
        actual: String,
        expected: String,
    ): Boolean =
        when {
            actual == expected -> true
            actual == "integer" && expected == "number" -> true
            else -> false
        }

    private fun err(
        path: String,
        message: String,
        code: String,
    ) = SchemaValidationError(path = path, message = message, code = code)
}
