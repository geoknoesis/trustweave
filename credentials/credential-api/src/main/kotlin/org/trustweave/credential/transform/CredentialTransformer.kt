package org.trustweave.credential.transform

import kotlinx.serialization.json.JsonObject
import org.trustweave.credential.model.vc.VerifiableCredential

/**
 * Credential transformer for format conversion.
 *
 * This public class is a thin facade over
 * [org.trustweave.credential.internal.transform.CredentialTransformer], so both entry points
 * share one implementation (and one set of security rules).
 */
class CredentialTransformer {
    private val delegate =
        org.trustweave.credential.internal.transform
            .CredentialTransformer()

    /**
     * Convert credential to an *unsecured* JWT (`alg: none`) with the credential in the `vc`
     * claim. For signed JWTs, use `CredentialService.issue()`.
     */
    suspend fun toJwt(credential: VerifiableCredential): String = delegate.toJwt(credential)

    /**
     * Convert a JWS-secured JWT (or compact SD-JWT / W3C `vc+jwt`) to a credential (signature **not** verified).
     * Unsecured (`alg: none`) JWTs are rejected; see the overload with `allowUnsecured`.
     */
    suspend fun fromJwt(jwt: String): VerifiableCredential = delegate.fromJwt(jwt)

    /**
     * Convert a JWT to a credential, accepting unsecured (`alg: none`) JWTs only when
     * [allowUnsecured] is `true` — e.g. to read back the output of [toJwt].
     */
    suspend fun fromJwt(
        jwt: String,
        allowUnsecured: Boolean,
    ): VerifiableCredential = delegate.fromJwt(jwt, allowUnsecured)

    /** Convert credential to JSON-LD format. */
    suspend fun toJsonLd(credential: VerifiableCredential): JsonObject = delegate.toJsonLd(credential)

    /** Convert JSON-LD to credential. */
    suspend fun fromJsonLd(json: JsonObject): VerifiableCredential = delegate.fromJsonLd(json)

    /** Convert credential to CBOR (RFC 8949) bytes. */
    suspend fun toCbor(credential: VerifiableCredential): ByteArray = delegate.toCbor(credential)

    /** Convert CBOR bytes to credential. */
    suspend fun fromCbor(bytes: ByteArray): VerifiableCredential = delegate.fromCbor(bytes)
}
