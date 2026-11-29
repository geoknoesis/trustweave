package org.trustweave.credential.proof.internal.engines

import org.trustweave.core.identifiers.KeyId
import org.trustweave.kms.Algorithm
import org.trustweave.kms.KeyHandle
import org.trustweave.kms.KeyManagementService
import org.trustweave.kms.results.DeleteKeyResult
import org.trustweave.kms.results.GenerateKeyResult
import org.trustweave.kms.results.GetPublicKeyResult
import org.trustweave.kms.results.SignResult
import org.trustweave.kms.util.EcdsaSignatureCodec
import org.trustweave.testkit.kms.InMemoryKeyManagementService
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Test-only [KeyManagementService] supporting Ed25519, secp256k1, P-256, and P-384.
 */
internal class MultiAlgTestKms : KeyManagementService {
    private val delegate = InMemoryKeyManagementService()
    private val ecKeys = ConcurrentHashMap<String, Pair<KeyPair, Algorithm>>()
    private val ecHandles = ConcurrentHashMap<String, KeyHandle>()
    private val b64url = Base64.getUrlEncoder().withoutPadding()

    override suspend fun getSupportedAlgorithms(): Set<Algorithm> =
        delegate.getSupportedAlgorithms() + setOf(Algorithm.P256, Algorithm.P384)

    override suspend fun generateKey(
        algorithm: Algorithm,
        options: Map<String, Any?>,
    ): GenerateKeyResult {
        if (algorithm != Algorithm.P256 && algorithm != Algorithm.P384) {
            return delegate.generateKey(algorithm, options)
        }
        val (curveName, crv, coordLen) =
            if (algorithm == Algorithm.P256) Triple("secp256r1", "P-256", 32) else Triple("secp384r1", "P-384", 48)
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec(curveName))
        val kp = kpg.generateKeyPair()
        val pub = kp.public as ECPublicKey
        val xBytes = unsignedFixed(pub.w.affineX, coordLen)
        val yBytes = unsignedFixed(pub.w.affineY, coordLen)
        val keyIdStr = "key-${UUID.randomUUID()}"
        val keyId = KeyId(keyIdStr)
        val jwk =
            mapOf<String, Any?>(
                "kty" to "EC",
                "crv" to crv,
                "x" to b64url.encodeToString(xBytes),
                "y" to b64url.encodeToString(yBytes),
            )
        val handle = KeyHandle(id = keyId, algorithm = algorithm.name, publicKeyJwk = jwk)
        ecKeys[keyIdStr] = kp to algorithm
        ecHandles[keyIdStr] = handle
        return GenerateKeyResult.Success(handle)
    }

    override suspend fun getPublicKey(keyId: KeyId): GetPublicKeyResult =
        ecHandles[keyId.value]?.let { GetPublicKeyResult.Success(it) } ?: delegate.getPublicKey(keyId)

    override suspend fun sign(
        keyId: KeyId,
        data: ByteArray,
        algorithm: Algorithm?,
    ): SignResult {
        val entry = ecKeys[keyId.value] ?: return delegate.sign(keyId, data, algorithm)
        val (kp, alg) = entry
        val (jcaAlg, coordLen) =
            if (alg == Algorithm.P256) "SHA256withECDSA" to 32 else "SHA384withECDSA" to 48
        val sig = Signature.getInstance(jcaAlg)
        sig.initSign(kp.private)
        sig.update(data)
        val der = sig.sign()
        val raw = EcdsaSignatureCodec.normalize(der, alg)
        return SignResult.Success(raw)
    }

    override suspend fun deleteKey(keyId: KeyId): DeleteKeyResult {
        if (ecKeys.remove(keyId.value) != null) {
            ecHandles.remove(keyId.value)
            return DeleteKeyResult.Deleted
        }
        return delegate.deleteKey(keyId)
    }

    private fun unsignedFixed(
        value: BigInteger,
        length: Int,
    ): ByteArray {
        val raw = value.toByteArray()
        val out = ByteArray(length)
        val srcPos = if (raw.size > length) raw.size - length else 0
        val copyLen = minOf(raw.size, length)
        System.arraycopy(raw, srcPos, out, length - copyLen, copyLen)
        return out
    }
}
