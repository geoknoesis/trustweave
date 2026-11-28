package org.trustweave.kms.pkcs11

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.slf4j.LoggerFactory
import org.trustweave.core.identifiers.KeyId
import org.trustweave.core.util.encodeBase58
import org.trustweave.kms.Algorithm
import org.trustweave.kms.JwkKeyTypes
import org.trustweave.kms.JwkKeys
import org.trustweave.kms.KeyHandle
import org.trustweave.kms.KeyManagementService
import org.trustweave.kms.results.DeleteKeyResult
import org.trustweave.kms.results.GenerateKeyResult
import org.trustweave.kms.results.GetPublicKeyResult
import org.trustweave.kms.results.SignResult
import org.trustweave.kms.util.EcdsaSignatureCodec
import java.math.BigInteger
import java.security.AuthProvider
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.Provider
import java.security.PublicKey
import java.security.Security
import java.security.Signature
import java.security.cert.Certificate
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.security.auth.x500.X500Principal

/**
 * PKCS#11-backed [KeyManagementService].
 *
 * Implements the same SPI used by `InMemoryKeyManagementService`, `AwsKeyManagementService`, etc.,
 * but routes key generation, signing and (optionally) deletion to a PKCS#11 device via the JDK's
 * `SunPKCS11` provider. Keys are addressed by PKCS#11 *label* — the [KeyId.value] passed to
 * [sign] / [getPublicKey] / [deleteKey] must equal the label that was used at generation time.
 *
 * **JDK 21 compatibility.** The constructor uses the JDK 17+ `Provider.configure(String)` API
 * to load `SunPKCS11`. Earlier JDK 8/11 patterns using a constructor-with-config-file argument
 * are not used.
 *
 * **MVP caveats.**
 * - `Algorithm.Secp256k1` and `Algorithm.Custom` are rejected — most HSMs support secp256k1 but
 *   the standard JCA name differs by vendor, so we leave that mapping out of the MVP.
 * - The advertised algorithm set is the *upper bound* TrustWeave attempts; the actual support is
 *   discovered at key-generation time. A token that doesn't support `Ed25519` (for example) will
 *   fail at [generateKey] with [GenerateKeyResult.Failure.Error].
 * - Deletion semantics depend on the device. Many production HSMs forbid programmatic key
 *   destruction; see [Pkcs11Config.enableSoftDelete].
 *
 * See `docs/architecture/eidas-qes-design.md` §4.4 / §5.4.
 *
 * @param config PKCS#11 configuration. The SunPKCS11 provider is registered eagerly at
 *               construction so configuration errors surface immediately rather than at first use.
 */
class Pkcs11KeyManagementService(
    private val config: Pkcs11Config,
) : KeyManagementService,
    AutoCloseable {
    private val logger = LoggerFactory.getLogger(Pkcs11KeyManagementService::class.java)

    private val closed = AtomicBoolean(false)
    private val keyStoreLock = Any()
    private val inFlightLabels = ConcurrentHashMap.newKeySet<String>()

    /**
     * The SunPKCS11 provider configured for this service.
     *
     * Eagerly initialized so that misconfiguration (missing native library, bad slot id, etc.)
     * fails fast. Any underlying exception is wrapped in [Pkcs11Exception] so callers see a
     * single, well-documented type.
     */
    private val provider: Provider =
        try {
            installProvider(config)
        } catch (e: Throwable) {
            config.pin?.fill('\u0000')
            throw e
        }

    /**
     * The PKCS#11 keystore. Eagerly loaded so that PIN errors and token-not-present errors are
     * caught at construction.
     */
    private val keyStore: KeyStore =
        try {
            loadKeyStore(provider, config.pin?.copyOf())
        } catch (e: Throwable) {
            config.pin?.fill('\u0000')
            releaseProvider(provider)
            throw e
        }

    /**
     * Zeroes the configured PIN and releases this instance's reference to the SunPKCS11 provider.
     * Once no active [Pkcs11KeyManagementService] instance references the provider, logs out the
     * PKCS#11 session (when supported) and unregisters the provider. Safe to call multiple times.
     */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        config.pin?.fill('\u0000')
        releaseProvider(provider)
    }

    override suspend fun getSupportedAlgorithms(): Set<Algorithm> = SUPPORTED_ALGORITHMS

    override suspend fun generateKey(
        algorithm: Algorithm,
        options: Map<String, Any?>,
    ): GenerateKeyResult =
        withContext(Dispatchers.IO) {
            check(!closed.get()) { "Pkcs11KeyManagementService is closed" }
            if (algorithm is Algorithm.Custom || algorithm is Algorithm.Secp256k1) {
                return@withContext GenerateKeyResult.Failure.UnsupportedAlgorithm(
                    algorithm = algorithm,
                    supportedAlgorithms = SUPPORTED_ALGORITHMS,
                )
            }
            if (!supportsAlgorithm(algorithm)) {
                return@withContext GenerateKeyResult.Failure.UnsupportedAlgorithm(
                    algorithm = algorithm,
                    supportedAlgorithms = SUPPORTED_ALGORITHMS,
                )
            }

            val label =
                (options[OPTION_LABEL] as? String)?.takeIf { it.isNotBlank() }
                    ?: java.util.UUID
                        .randomUUID()
                        .toString()

            if (!inFlightLabels.add(label)) {
                return@withContext GenerateKeyResult.Failure.DuplicateKeyId(KeyId(label))
            }

            try {
                val (jcaName, paramSpec, keySize) =
                    mapAlgorithmForKeyGen(algorithm)
                        ?: return@withContext GenerateKeyResult.Failure.UnsupportedAlgorithm(
                            algorithm = algorithm,
                            supportedAlgorithms = SUPPORTED_ALGORITHMS,
                        )

                // setKeyEntry on an existing alias replaces the key on most tokens, destroying the old
                // private key. Synchronize alias checks and writes so concurrent generateKey calls
                // cannot race and overwrite an existing key.
                synchronized(keyStoreLock) {
                    if (keyStore.containsAlias(label)) {
                        return@withContext GenerateKeyResult.Failure.DuplicateKeyId(KeyId(label))
                    }
                }

                val kpg = KeyPairGenerator.getInstance(jcaName, provider)
                when {
                    paramSpec != null -> kpg.initialize(paramSpec)
                    keySize != null -> kpg.initialize(keySize)
                    else -> error("internal: neither keysize nor paramSpec provided for $algorithm")
                }
                val keyPair = kpg.generateKeyPair()

                // HSMs require a certificate to store a key entry. Generate a minimal self-signed
                // placeholder so the token accepts the setKeyEntry call. The certificate is *not*
                // a trust anchor — it exists only to satisfy the JCA KeyStore contract.
                val cert = buildPlaceholderCertificate(keyPair, jcaName, algorithm)

                synchronized(keyStoreLock) {
                    if (keyStore.containsAlias(label)) {
                        return@withContext GenerateKeyResult.Failure.DuplicateKeyId(KeyId(label))
                    }
                    keyStore.setKeyEntry(label, keyPair.private, null, arrayOf<Certificate>(cert))
                }
                logger.debug("Generated PKCS#11 key: label={}, algorithm={}", label, algorithm.name)

                val jwk = publicKeyToJwk(keyPair.public, algorithm)
                val multibase = publicKeyToMultibase(keyPair.public, algorithm)

                GenerateKeyResult.Success(
                    KeyHandle(
                        id = KeyId(label),
                        algorithm = algorithm.name,
                        publicKeyJwk = jwk,
                        publicKeyMultibase = multibase,
                    ),
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to generate PKCS#11 key: label=$label, algorithm=${algorithm.name}", e)
                GenerateKeyResult.Failure.Error(
                    algorithm = algorithm,
                    reason = "Failed to generate key on PKCS#11 device: ${e.message ?: e.javaClass.simpleName}",
                    cause = e,
                )
            } finally {
                inFlightLabels.remove(label)
            }
        }

    override suspend fun getPublicKey(keyId: KeyId): GetPublicKeyResult =
        withContext(Dispatchers.IO) {
            check(!closed.get()) { "Pkcs11KeyManagementService is closed" }
            try {
                val cert =
                    synchronized(keyStoreLock) {
                        if (!keyStore.containsAlias(keyId.value)) {
                            null
                        } else {
                            keyStore.getCertificate(keyId.value)
                        }
                    } ?: return@withContext GetPublicKeyResult.Failure.KeyNotFound(keyId = keyId)
                val publicKey = cert.publicKey
                val derivedAlgorithm = deriveKeyAlgorithm(publicKey)
                val algorithmName = derivedAlgorithm?.name ?: publicKey.algorithm ?: "unknown"
                val jwk = publicKeyToJwk(publicKey, derivedAlgorithm)
                val multibase = publicKeyToMultibase(publicKey, derivedAlgorithm)

                GetPublicKeyResult.Success(
                    KeyHandle(
                        id = keyId,
                        algorithm = algorithmName,
                        publicKeyJwk = jwk,
                        publicKeyMultibase = multibase,
                    ),
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to read PKCS#11 public key: keyId=${keyId.value}", e)
                GetPublicKeyResult.Failure.Error(
                    keyId = keyId,
                    reason = "Failed to read public key from PKCS#11 device: ${e.message ?: e.javaClass.simpleName}",
                    cause = e,
                )
            }
        }

    override suspend fun sign(
        keyId: KeyId,
        data: ByteArray,
        algorithm: Algorithm?,
    ): SignResult =
        withContext(Dispatchers.IO) {
            check(!closed.get()) { "Pkcs11KeyManagementService is closed" }
            try {
                val (privateKey, publicKey) =
                    synchronized(keyStoreLock) {
                        if (!keyStore.containsAlias(keyId.value)) {
                            return@withContext SignResult.Failure.KeyNotFound(keyId = keyId)
                        }
                        val priv =
                            try {
                                keyStore.getKey(keyId.value, null) as? java.security.PrivateKey
                                    ?: return@withContext SignResult.Failure.Error(
                                        keyId = keyId,
                                        reason = "PKCS#11 alias '${keyId.value}' does not resolve to a private key",
                                    )
                            } catch (e: KeyStoreException) {
                                // "no such alias" is reported here on some providers
                                return@withContext SignResult.Failure.KeyNotFound(
                                    keyId = keyId,
                                    reason = e.message,
                                )
                            }
                        priv to keyStore.getCertificate(keyId.value)?.publicKey
                    }

                // The key's own algorithm (EC curve, RSA modulus size) is authoritative. PKCS#11 does not
                // persist a TrustWeave Algorithm, so derive it from the key parameters; the placeholder
                // certificate carries the same public key when the private key hides its parameters.
                val resolution =
                    resolveSigning(algorithm, privateKey.algorithm, deriveKeyAlgorithm(privateKey) ?: deriveKeyAlgorithm(publicKey))
                val (signatureScheme, signingAlgorithm) =
                    when (resolution) {
                        is SigningResolution.Ready -> resolution.scheme to resolution.algorithm
                        is SigningResolution.Incompatible -> return@withContext SignResult.Failure.UnsupportedAlgorithm(
                            keyId = keyId,
                            requestedAlgorithm = algorithm,
                            keyAlgorithm = resolution.keyAlgorithm,
                            reason =
                                "Algorithm '${algorithm?.name}' is not compatible with key algorithm " +
                                    "'${resolution.keyAlgorithm.name}'",
                        )
                        is SigningResolution.Unsupported -> return@withContext SignResult.Failure.UnsupportedAlgorithm(
                            keyId = keyId,
                            requestedAlgorithm = algorithm,
                            keyAlgorithm =
                                resolution.keyAlgorithm
                                    ?: Algorithm.parse(privateKey.algorithm) ?: Algorithm.Custom(privateKey.algorithm),
                            reason =
                                "Cannot derive a PKCS#11 signature scheme for algorithm=${algorithm?.name} " +
                                    "keyType=${privateKey.algorithm}",
                        )
                    }

                val signer = Signature.getInstance(signatureScheme, provider)
                signer.initSign(privateKey)
                signer.update(data)
                val signature = signer.sign()
                // JCA/PKCS#11 ECDSA emits ASN.1 DER; the KeyManagementService contract requires
                // P1363 (raw r||s). The field size comes from the key's own curve.
                val normalized =
                    if (signatureScheme.contains("ECDSA")) {
                        if (signingAlgorithm != null) {
                            EcdsaSignatureCodec.normalize(signature, signingAlgorithm)
                        } else {
                            val fieldSizeBytes =
                                (privateKey as? java.security.interfaces.ECKey)
                                    ?.params
                                    ?.curve
                                    ?.field
                                    ?.fieldSize
                                    ?.let { (it + 7) / 8 }
                            if (fieldSizeBytes != null && EcdsaSignatureCodec.isDer(signature)) {
                                EcdsaSignatureCodec.derToP1363(signature, fieldSizeBytes)
                            } else {
                                signature
                            }
                        }
                    } else {
                        signature
                    }
                SignResult.Success(normalized)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to sign with PKCS#11 key: keyId=${keyId.value}", e)
                SignResult.Failure.Error(
                    keyId = keyId,
                    reason = "Failed to sign with PKCS#11 device: ${e.message ?: e.javaClass.simpleName}",
                    cause = e,
                )
            }
        }

    override suspend fun deleteKey(keyId: KeyId): DeleteKeyResult =
        withContext(Dispatchers.IO) {
            check(!closed.get()) { "Pkcs11KeyManagementService is closed" }
            synchronized(keyStoreLock) {
                // containsAlias may itself fail on a broken provider; treat any pre-delete failure as
                // a hard error so callers see what went wrong.
                val exists =
                    try {
                        keyStore.containsAlias(keyId.value)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.error("Failed to query PKCS#11 alias: keyId=${keyId.value}", e)
                        return@withContext DeleteKeyResult.Failure.Error(
                            keyId = keyId,
                            reason = "Failed to query PKCS#11 alias: ${e.message ?: e.javaClass.simpleName}",
                            cause = e,
                        )
                    }
                if (!exists) {
                    return@withContext DeleteKeyResult.NotFound
                }

                try {
                    keyStore.deleteEntry(keyId.value)
                    DeleteKeyResult.Deleted
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (config.enableSoftDelete) {
                        logger.warn(
                            "PKCS#11 device refused deleteEntry for '{}'; soft-delete enabled, returning Deleted",
                            keyId.value,
                            e,
                        )
                        DeleteKeyResult.Deleted
                    } else {
                        DeleteKeyResult.Failure.Error(
                            keyId = keyId,
                            reason =
                                "PKCS#11 device refused key deletion (set Pkcs11Config.enableSoftDelete=true " +
                                    "to ignore): ${e.message ?: e.javaClass.simpleName}",
                            cause = e,
                        )
                    }
                }
            }
        }

    /**
     * Maps a TrustWeave [Algorithm] to:
     *  - JCA `KeyPairGenerator` algorithm name,
     *  - optional `AlgorithmParameterSpec` (for EC curves),
     *  - optional RSA key size.
     *
     * Returns `null` for algorithms we don't attempt on PKCS#11.
     */
    private fun mapAlgorithmForKeyGen(algorithm: Algorithm): Triple<String, java.security.spec.AlgorithmParameterSpec?, Int?>? =
        when (algorithm) {
            Algorithm.Ed25519 -> Triple("Ed25519", null, null)
            Algorithm.P256 -> Triple("EC", ECGenParameterSpec("secp256r1"), null)
            Algorithm.P384 -> Triple("EC", ECGenParameterSpec("secp384r1"), null)
            Algorithm.P521 -> Triple("EC", ECGenParameterSpec("secp521r1"), null)
            is Algorithm.RSA -> Triple("RSA", null, algorithm.rsaKeySize)
            Algorithm.Secp256k1 -> null
            Algorithm.BLS12_381 -> null
            is Algorithm.Custom -> null
        }

    /**
     * Builds a minimal self-signed certificate sufficient to satisfy [KeyStore.setKeyEntry] on a
     * PKCS#11 token. Some token implementations require a real X.509 cert; we use BouncyCastle's
     * [org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder] to construct one.
     *
     * The cert is **not** intended as a trust anchor — production callers should replace it with
     * a CA-issued certificate via a separate enrollment flow.
     */
    private fun buildPlaceholderCertificate(
        keyPair: java.security.KeyPair,
        jcaKeyType: String,
        algorithm: Algorithm,
    ): X509Certificate {
        val subject = X500Principal("CN=trustweave-pkcs11-placeholder")
        val notBefore = Date(System.currentTimeMillis() - 60_000L)
        // 100 years; placeholder lifetime is irrelevant — the cert is overwritten or never trusted.
        val notAfter = Date(notBefore.time + 100L * 365 * 24 * 3600 * 1000)
        val serial = BigInteger(64, secureRandom)

        val sigAlg =
            when (algorithm) {
                Algorithm.Ed25519 -> "Ed25519"
                Algorithm.P256 -> "SHA256withECDSA"
                Algorithm.P384 -> "SHA384withECDSA"
                Algorithm.P521 -> "SHA512withECDSA"
                is Algorithm.RSA ->
                    when (algorithm.rsaKeySize) {
                        3072 -> "SHA384withRSA"
                        4096 -> "SHA512withRSA"
                        else -> "SHA256withRSA"
                    }
                else ->
                    when {
                        jcaKeyType.equals("Ed25519", ignoreCase = true) -> "Ed25519"
                        jcaKeyType.equals("EC", ignoreCase = true) -> "SHA256withECDSA"
                        jcaKeyType.equals("RSA", ignoreCase = true) -> "SHA256withRSA"
                        else -> throw Pkcs11Exception(
                            "internal: cannot build placeholder certificate for keyType=$jcaKeyType algorithm=$algorithm",
                        )
                    }
            }

        // Use BouncyCastle's certificate builder via reflection-free direct call. This keeps the
        // code path standard and avoids pulling in additional optional dependencies.
        val certBuilder =
            org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder(
                subject,
                serial,
                notBefore,
                notAfter,
                subject,
                keyPair.public,
            )
        // The placeholder is signed by the same private key through the PKCS#11 provider.
        val signer =
            org.bouncycastle.operator.jcajce
                .JcaContentSignerBuilder(sigAlg)
                .setProvider(provider)
                .build(keyPair.private)
        val holder = certBuilder.build(signer)
        return org.bouncycastle.cert.jcajce
            .JcaX509CertificateConverter()
            .getCertificate(holder)
    }

    companion object {
        private val secureRandom = java.security.SecureRandom()

        /**
         * Upper-bound algorithm set TrustWeave attempts on PKCS#11. Actual support is discovered
         * at key-generation time — a given token may support a strict subset.
         *
         * `Secp256k1` is intentionally omitted from the MVP because the JCA name differs by vendor
         * (`secp256k1` vs proprietary names) and would require per-vendor probing.
         */
        val SUPPORTED_ALGORITHMS: Set<Algorithm> =
            setOf(
                Algorithm.Ed25519,
                Algorithm.P256,
                Algorithm.P384,
                Algorithm.P521,
                Algorithm.RSA.RSA_2048,
                Algorithm.RSA.RSA_3072,
                Algorithm.RSA.RSA_4096,
            )

        /**
         * Option key used by [generateKey] to address a generated key by a caller-supplied label.
         * If absent, a random UUID is used. See [KeyId].
         */
        const val OPTION_LABEL: String = "label"

        /**
         * Resolves the JCA signature scheme name for the given (optional) requested algorithm and
         * the JCA key-type string reported by the token.
         *
         * Schemes follow the [KeyManagementService.sign] contract:
         * - ECDSA uses the hash that matches the curve (SHA-256/384/512 for P-256/384/521).
         * - RSA uses PKCS#1 v1.5 (`SHAxxxwithRSA`), with the hash sized to the key
         *   (2048→SHA-256, 3072→SHA-384, 4096→SHA-512) — consistent with the other KMS plugins.
         *
         * Internal for testability (mapping-level unit tests do not require an HSM).
         */
        internal fun signatureSchemeFor(
            requested: Algorithm?,
            keyType: String,
        ): String? {
            if (requested != null) {
                return when (requested) {
                    Algorithm.Ed25519 -> "Ed25519"
                    Algorithm.P256 -> "SHA256withECDSA"
                    Algorithm.P384 -> "SHA384withECDSA"
                    Algorithm.P521 -> "SHA512withECDSA"
                    is Algorithm.RSA ->
                        when (requested.rsaKeySize) {
                            2048 -> "SHA256withRSA"
                            3072 -> "SHA384withRSA"
                            4096 -> "SHA512withRSA"
                            else -> null
                        }
                    Algorithm.Secp256k1 -> null
                    Algorithm.BLS12_381 -> null
                    is Algorithm.Custom -> null
                }
            }
            // Fall back to JCA key type
            return when (keyType.uppercase()) {
                "ED25519", "EDDSA" -> "Ed25519"
                "EC" -> "SHA256withECDSA"
                "RSA" -> "SHA256withRSA"
                else -> null
            }
        }

        /**
         * Derives the TrustWeave [Algorithm] of a JCA key from its parameters: the EC curve (field size,
         * and `a == 0` to tell secp256k1 from P-256) or the RSA modulus size. Returns `null` when the key
         * does not expose enough to decide (or is not one of the supported kinds).
         */
        internal fun deriveKeyAlgorithm(key: java.security.Key?): Algorithm? =
            when {
                key == null -> null
                key is java.security.interfaces.ECKey -> {
                    val curve = key.params.curve
                    when (curve.field.fieldSize) {
                        256 -> if (curve.a.signum() == 0) Algorithm.Secp256k1 else Algorithm.P256
                        384 -> Algorithm.P384
                        521 -> Algorithm.P521
                        else -> null
                    }
                }
                key is java.security.interfaces.RSAKey ->
                    when (key.modulus.bitLength()) {
                        2048 -> Algorithm.RSA.RSA_2048
                        3072 -> Algorithm.RSA.RSA_3072
                        4096 -> Algorithm.RSA.RSA_4096
                        else -> null
                    }
                key.algorithm.equals("Ed25519", ignoreCase = true) || key.algorithm.equals("EdDSA", ignoreCase = true) ->
                    Algorithm.Ed25519
                else -> null
            }

        /**
         * Decides how to sign. A known [keyAlgorithm] is authoritative: an incompatible [requested] algorithm
         * is refused, and the hash follows the key (P-384 -> SHA384withECDSA, RSA-3072 -> SHA384withRSA)
         * even when nothing was requested. When the key's algorithm cannot be derived, the requested
         * algorithm (or the bare key type) decides, as before.
         */
        internal fun resolveSigning(
            requested: Algorithm?,
            keyType: String,
            keyAlgorithm: Algorithm?,
        ): SigningResolution {
            if (keyAlgorithm != null && requested != null && !requested.isCompatibleWith(keyAlgorithm)) {
                return SigningResolution.Incompatible(keyAlgorithm)
            }
            val effective = keyAlgorithm ?: requested
            val scheme = signatureSchemeFor(effective, keyType) ?: return SigningResolution.Unsupported(keyAlgorithm)
            return SigningResolution.Ready(scheme, effective)
        }

        /**
         * Converts a JCA [PublicKey] (Ed25519, EC P-256/P-384/P-521, or RSA) to a JWK map.
         * Returns `null` when the key type or curve is unsupported.
         */
        internal fun publicKeyToJwk(
            publicKey: PublicKey,
            algorithm: Algorithm? = deriveKeyAlgorithm(publicKey),
        ): Map<String, Any?>? {
            val effective = algorithm ?: deriveKeyAlgorithm(publicKey) ?: return null
            val base64Url = Base64.getUrlEncoder().withoutPadding()
            return when (effective) {
                Algorithm.Ed25519 -> {
                    val rawKey = extractEd25519RawKey(publicKey) ?: return null
                    mapOf(
                        JwkKeys.KTY to JwkKeyTypes.OKP,
                        JwkKeys.CRV to Algorithm.Ed25519.curveName,
                        JwkKeys.X to base64Url.encodeToString(rawKey),
                    )
                }
                Algorithm.P256, Algorithm.P384, Algorithm.P521, Algorithm.Secp256k1 -> {
                    val ecPublicKey = publicKey as? ECPublicKey ?: return null
                    val curveName = effective.curveName ?: return null
                    val coordinateLength = ecCoordinateLength(effective) ?: return null
                    val x = toFixedUnsignedBytes(ecPublicKey.w.affineX, coordinateLength)
                    val y = toFixedUnsignedBytes(ecPublicKey.w.affineY, coordinateLength)
                    mapOf(
                        JwkKeys.KTY to JwkKeyTypes.EC,
                        JwkKeys.CRV to curveName,
                        JwkKeys.X to base64Url.encodeToString(x),
                        JwkKeys.Y to base64Url.encodeToString(y),
                    )
                }
                is Algorithm.RSA -> {
                    val rsaPublicKey = publicKey as? RSAPublicKey ?: return null
                    mapOf(
                        JwkKeys.KTY to JwkKeyTypes.RSA,
                        JwkKeys.N to base64Url.encodeToString(toUnsignedBytes(rsaPublicKey.modulus)),
                        JwkKeys.E to base64Url.encodeToString(toUnsignedBytes(rsaPublicKey.publicExponent)),
                    )
                }
                else -> null
            }
        }

        /**
         * Converts a JCA [PublicKey] (Ed25519, EC P-256/P-384/P-521, or RSA) to a multibase
         * base58btc (`z`-prefixed) multicodec string.
         */
        internal fun publicKeyToMultibase(
            publicKey: PublicKey,
            algorithm: Algorithm? = deriveKeyAlgorithm(publicKey),
        ): String? {
            val effective = algorithm ?: deriveKeyAlgorithm(publicKey) ?: return null
            val prefixed: ByteArray =
                when (effective) {
                    Algorithm.Ed25519 -> {
                        val rawKey = extractEd25519RawKey(publicKey) ?: return null
                        byteArrayOf(0xed.toByte(), 0x01) + rawKey
                    }
                    Algorithm.P256, Algorithm.P384, Algorithm.P521, Algorithm.Secp256k1 -> {
                        val ecPublicKey = publicKey as? ECPublicKey ?: return null
                        val coordinateLength = ecCoordinateLength(effective) ?: return null
                        val prefix =
                            when (effective) {
                                Algorithm.P256 -> byteArrayOf(0x80.toByte(), 0x24)
                                Algorithm.P384 -> byteArrayOf(0x81.toByte(), 0x24)
                                Algorithm.P521 -> byteArrayOf(0x82.toByte(), 0x24)
                                Algorithm.Secp256k1 -> byteArrayOf(0xe7.toByte(), 0x01)
                                else -> return null
                            }
                        val x = toFixedUnsignedBytes(ecPublicKey.w.affineX, coordinateLength)
                        val compressedTag: Byte = if (ecPublicKey.w.affineY.testBit(0)) 0x03 else 0x02
                        prefix + byteArrayOf(compressedTag) + x
                    }
                    is Algorithm.RSA -> {
                        val encoded = publicKey.encoded ?: return null
                        val pkcs1 =
                            try {
                                SubjectPublicKeyInfo.getInstance(encoded).publicKeyData.bytes
                            } catch (_: Exception) {
                                return null
                            }
                        // Multicodec rsa-pub (0x1205) varint encoding: [0x85, 0x24]
                        byteArrayOf(0x85.toByte(), 0x24) + pkcs1
                    }
                    else -> return null
                }
            return "z${prefixed.encodeBase58()}"
        }

        private fun extractEd25519RawKey(publicKey: PublicKey): ByteArray? {
            val encoded = publicKey.encoded ?: return null
            return when {
                encoded.size >= 44 && encoded[0] == 0x30.toByte() ->
                    try {
                        SubjectPublicKeyInfo.getInstance(encoded).publicKeyData.bytes
                    } catch (_: Exception) {
                        null
                    }
                encoded.size == 32 -> encoded
                else -> null
            }
        }

        private fun ecCoordinateLength(algorithm: Algorithm): Int? =
            when (algorithm) {
                Algorithm.P256, Algorithm.Secp256k1 -> 32
                Algorithm.P384 -> 48
                Algorithm.P521 -> 66
                else -> null
            }

        private fun toUnsignedBytes(bigInt: BigInteger): ByteArray {
            val signed = bigInt.toByteArray()
            return if (signed.isNotEmpty() && signed[0] == 0.toByte()) {
                signed.copyOfRange(1, signed.size)
            } else {
                signed
            }
        }

        private fun toFixedUnsignedBytes(
            bigInt: BigInteger,
            length: Int,
        ): ByteArray {
            val bytes = toUnsignedBytes(bigInt)
            require(bytes.size <= length) {
                "EC coordinate too large after sign-byte strip: ${bytes.size} > $length"
            }
            val result = ByteArray(length)
            System.arraycopy(bytes, 0, result, length - bytes.size, bytes.size)
            return result
        }

        /** Providers registered by this class: effective provider name -> (library, slot). */
        internal val registeredProviders = ConcurrentHashMap<String, Pair<String, Int>>()

        /** Active instance reference count per effective provider name, guarded by [registeredProviders]. */
        internal val providerRefCounts = ConcurrentHashMap<String, Int>()

        /**
         * Validates a value interpolated into the SunPKCS11 inline configuration string to prevent
         * directive injection via line breaks or NUL bytes.
         */
        internal fun validateInlineConfigValue(
            fieldName: String,
            value: String,
        ) {
            if (value.isBlank() || value.any { it == '\n' || it == '\r' || it == '\u0000' }) {
                throw Pkcs11Exception(
                    "Invalid SunPKCS11 config value for '$fieldName': must be non-blank and contain no CR/LF or NUL characters",
                )
            }
        }

        /**
         * Decrements the active instance count for [provider] and unregisters it from [Security]
         * when no active [Pkcs11KeyManagementService] instances remain.
         */
        internal fun releaseProvider(provider: Provider) {
            val effectiveName = provider.name
            synchronized(registeredProviders) {
                val remaining = (providerRefCounts[effectiveName] ?: 0) - 1
                if (remaining <= 0) {
                    providerRefCounts.remove(effectiveName)
                    if (provider is AuthProvider) {
                        try {
                            provider.logout()
                        } catch (e: Exception) {
                            LoggerFactory
                                .getLogger(Pkcs11KeyManagementService::class.java)
                                .warn("Error logging out PKCS#11 session for provider '{}'", provider.name, e)
                        }
                    }
                    if (registeredProviders.remove(effectiveName) != null) {
                        Security.removeProvider(effectiveName)
                    }
                } else {
                    providerRefCounts[effectiveName] = remaining
                }
            }
        }

        /**
         * A provider is bound to one library and slot. Reusing one registered under the same name for a
         * different library/slot would silently sign with the wrong token, so an existing provider is reused
         * only when the registration is this plugin's and identical; otherwise this fails and asks for a
         * distinct name. Returns `null` when no provider of that name exists yet.
         */
        internal fun reuseOrReject(
            effectiveName: String,
            config: Pkcs11Config,
        ): Provider? {
            val existing = Security.getProvider(effectiveName) ?: return null
            val registered = registeredProviders[effectiveName]
            if (registered == (config.libraryPath to config.slot)) return existing
            throw Pkcs11Exception(
                "A SunPKCS11 provider named '$effectiveName' is already registered " +
                    (
                        if (registered != null) {
                            "for library='${registered.first}' slot=${registered.second}"
                        } else {
                            "outside this plugin"
                        }
                    ) +
                    ", which differs from the requested library='${config.libraryPath}' slot=${config.slot}. " +
                    "Use a distinct Pkcs11Config.providerName per library/slot.",
            )
        }

        /**
         * Installs (or reuses) a SunPKCS11 provider for the given configuration.
         *
         * Uses the JDK 17+ approach: `Provider.configure(String)` on the prototype `SunPKCS11`
         * instance, returning a *new* provider. The provider name is reused across calls so that
         * the JVM keeps a single registered instance per `Pkcs11Config.providerName`.
         */
        private fun installProvider(config: Pkcs11Config): Provider {
            validateInlineConfigValue("providerName", config.providerName)
            validateInlineConfigValue("libraryPath", config.libraryPath)

            // Use SunPKCS11's standard inline configuration format (each directive on its own line).
            // The leading "--" tells SunPKCS11 to treat the argument as inline config rather than a
            // path to a config file.
            val configString =
                buildString {
                    append("--")
                    append('\n')
                    append("name=").append(config.providerName).append('\n')
                    append("library=").append(config.libraryPath).append('\n')
                    append("slot=").append(config.slot).append('\n')
                }

            // SunPKCS11's effective registered name is the prefix "SunPKCS11-" + configured name.
            val effectiveName = "SunPKCS11-${config.providerName}"
            synchronized(registeredProviders) {
                reuseOrReject(effectiveName, config)?.let { existing ->
                    providerRefCounts[effectiveName] = (providerRefCounts[effectiveName] ?: 0) + 1
                    return existing
                }
            }

            // JDK 17+ approach: obtain a prototype SunPKCS11 provider, then call
            // Provider.configure(String) which returns a *new* configured Provider. The prototype
            // is shipped in every mainstream JDK 17+ distribution but is not necessarily
            // auto-registered in java.security — so we fall back to reflective instantiation if
            // Security.getProvider("SunPKCS11") returns null.
            val prototype: Provider =
                Security.getProvider("SunPKCS11")
                    ?: try {
                        @Suppress("UNCHECKED_CAST")
                        val cls = Class.forName("sun.security.pkcs11.SunPKCS11") as Class<out Provider>
                        cls.getDeclaredConstructor().newInstance()
                    } catch (e: Exception) {
                        throw Pkcs11Exception(
                            "SunPKCS11 provider is not available in this JDK; PKCS#11 support requires " +
                                "OpenJDK 17+ with the sun.security.pkcs11 module on the classpath.",
                            e,
                        )
                    }

            val configured =
                try {
                    prototype.configure(configString)
                } catch (e: Exception) {
                    throw Pkcs11Exception(
                        "Failed to configure SunPKCS11 provider (libraryPath='${config.libraryPath}', " +
                            "slot=${config.slot}): ${e.message ?: e.javaClass.simpleName}",
                        e,
                    )
                }
            synchronized(registeredProviders) {
                // Another thread may have registered the same name while we configured ours.
                reuseOrReject(effectiveName, config)?.let { existing ->
                    providerRefCounts[effectiveName] = (providerRefCounts[effectiveName] ?: 0) + 1
                    return existing
                }
                Security.addProvider(configured)
                registeredProviders[effectiveName] = config.libraryPath to config.slot
                providerRefCounts[effectiveName] = 1
            }
            return configured
        }

        /** Opens the keystore and always zeroes [pin] (which the caller must not reuse) afterwards. */
        internal fun loadKeyStore(
            provider: Provider,
            pin: CharArray?,
        ): KeyStore =
            try {
                val ks = KeyStore.getInstance("PKCS11", provider)
                ks.load(null, pin)
                ks
            } catch (e: Exception) {
                throw Pkcs11Exception(
                    "Failed to open PKCS#11 keystore via provider '${provider.name}': " +
                        "${e.message ?: e.javaClass.simpleName}",
                    e,
                )
            } finally {
                pin?.fill('\u0000')
            }
    }
}

/** Outcome of [Pkcs11KeyManagementService.resolveSigning]. */
internal sealed interface SigningResolution {
    /** Sign with JCA [scheme]; [algorithm] is the effective TrustWeave algorithm when known. */
    data class Ready(
        val scheme: String,
        val algorithm: Algorithm?,
    ) : SigningResolution

    /** The requested algorithm does not match the key. */
    data class Incompatible(
        val keyAlgorithm: Algorithm,
    ) : SigningResolution

    /** No signature scheme exists for the key or requested algorithm. */
    data class Unsupported(
        val keyAlgorithm: Algorithm?,
    ) : SigningResolution
}
