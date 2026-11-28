package org.trustweave.keydid

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.trustweave.core.identifiers.Iri
import org.trustweave.core.identifiers.KeyId
import org.trustweave.credential.CredentialServices
import org.trustweave.credential.format.ProofSuiteId
import org.trustweave.credential.model.CredentialType
import org.trustweave.credential.model.vc.CredentialProof
import org.trustweave.credential.model.vc.CredentialSubject
import org.trustweave.credential.model.vc.Issuer
import org.trustweave.credential.proof.KMS_KEY_ID_OPTION
import org.trustweave.credential.proof.ProofOptions
import org.trustweave.credential.requests.IssuanceRequest
import org.trustweave.credential.results.IssuanceResult
import org.trustweave.credential.results.VerificationResult
import org.trustweave.did.KeyAlgorithm
import org.trustweave.did.didCreationOptions
import org.trustweave.did.identifiers.Did
import org.trustweave.did.identifiers.VerificationMethodId
import org.trustweave.did.registry.DidMethodRegistry
import org.trustweave.did.resolver.RegistryBasedResolver
import org.trustweave.kms.Algorithm
import org.trustweave.kms.KeyHandle
import org.trustweave.kms.KeyManagementService
import org.trustweave.kms.results.DeleteKeyResult
import org.trustweave.kms.results.GenerateKeyResult
import org.trustweave.kms.results.GetPublicKeyResult
import org.trustweave.kms.results.SignResult
import org.trustweave.testkit.kms.InMemoryKeyManagementService
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Verifies that `did:key` signing succeeds when the underlying KMS stores keys under opaque IDs
 * (e.g. Vault Transit `transit/keys/key-<uuid>`) that differ from the W3C did:key §3.2
 * `verificationMethod.id` (`did:key:z6Mk...#z6Mk...`).
 */
class DidKeyKmsKeyIdSigningTest {
    /**
     * Simulates Vault Transit KMS: generated keys have IDs of the form `transit/keys/key-<uuid>`
     * rather than the multibase public key `z6Mk...`. Signing with a bare `z6Mk...` fails with
     * [SignResult.Failure.KeyNotFound].
     */
    private class VaultLikeKms(
        private val delegate: InMemoryKeyManagementService = InMemoryKeyManagementService(),
    ) : KeyManagementService {
        private val aliasToDelegateId = mutableMapOf<String, KeyId>()

        override suspend fun getSupportedAlgorithms(): Set<Algorithm> = delegate.getSupportedAlgorithms()

        override suspend fun generateKey(
            algorithm: Algorithm,
            options: Map<String, Any?>,
        ): GenerateKeyResult {
            val result = delegate.generateKey(algorithm, options)
            if (result !is GenerateKeyResult.Success) return result
            val vaultKeyId = KeyId("transit/keys/key-${UUID.randomUUID()}")
            aliasToDelegateId[vaultKeyId.value] = result.keyHandle.id
            val remapped =
                KeyHandle(
                    id = vaultKeyId,
                    algorithm = result.keyHandle.algorithm,
                    publicKeyJwk = result.keyHandle.publicKeyJwk,
                    publicKeyMultibase = result.keyHandle.publicKeyMultibase,
                )
            return GenerateKeyResult.Success(remapped)
        }

        override suspend fun getPublicKey(keyId: KeyId): GetPublicKeyResult {
            val delegateId =
                aliasToDelegateId[keyId.value]
                    ?: return GetPublicKeyResult.Failure.KeyNotFound(keyId)
            val result = delegate.getPublicKey(delegateId)
            return if (result is GetPublicKeyResult.Success) {
                GetPublicKeyResult.Success(
                    KeyHandle(
                        id = keyId,
                        algorithm = result.keyHandle.algorithm,
                        publicKeyJwk = result.keyHandle.publicKeyJwk,
                        publicKeyMultibase = result.keyHandle.publicKeyMultibase,
                    ),
                )
            } else {
                result
            }
        }

        override suspend fun sign(
            keyId: KeyId,
            data: ByteArray,
            algorithm: Algorithm?,
        ): SignResult {
            val delegateId =
                aliasToDelegateId[keyId.value]
                    ?: return SignResult.Failure.KeyNotFound(keyId)
            return delegate.sign(delegateId, data, algorithm)
        }

        override suspend fun deleteKey(keyId: KeyId): DeleteKeyResult {
            val delegateId =
                aliasToDelegateId.remove(keyId.value)
                    ?: return DeleteKeyResult.NotFound
            return delegate.deleteKey(delegateId)
        }
    }

    @Test
    fun `did-key VC-LD and SD-JWT-VC signing succeed when kmsKeyId differs from verificationMethod fragment`() =
        runBlocking {
            val kms = VaultLikeKms()
            val keyDidMethod = KeyDidMethod(kms)
            val registry = DidMethodRegistry.of(keyDidMethod)
            val resolver = RegistryBasedResolver(registry)

            val doc = keyDidMethod.createDid(didCreationOptions { algorithm = KeyAlgorithm.ED25519 })
            val issuerDid = doc.id
            val vmId = doc.verificationMethod.first().id

            // W3C did:key §3.2: fragment is the multibase public key, NOT the Vault key path
            assertTrue(vmId.value.startsWith("${issuerDid.value}#z6Mk"))

            // DidMethodRegistry wraps methods in TelemetryDidMethod; kmsKeyIdFor must delegate through it
            val kmsKeyId = registry["key"]?.kmsKeyIdFor(issuerDid)
            assertNotNull(kmsKeyId)
            assertTrue(kmsKeyId.value.startsWith("transit/keys/key-"))

            // Also verify registerKmsKeyId works on a fresh KeyDidMethod instance (e.g. after restart)
            val freshMethod = KeyDidMethod(kms)
            freshMethod.registerKmsKeyId(issuerDid, kmsKeyId)
            assertEquals(kmsKeyId, freshMethod.kmsKeyIdFor(issuerDid))

            val credentialService = CredentialServices.createCredentialService(kms = kms, didResolver = resolver)

            // 1. VC-LD issuance + verification
            val vcLdRequest =
                IssuanceRequest(
                    format = ProofSuiteId.VC_LD,
                    issuer = Issuer.from(issuerDid.value),
                    issuerKeyId = VerificationMethodId.parse(vmId.value),
                    credentialSubject = CredentialSubject.fromIri(Iri("did:example:holder")),
                    type = listOf(CredentialType.VerifiableCredential),
                    proofOptions =
                        ProofOptions(
                            verificationMethod = vmId.value,
                            additionalOptions = mapOf(KMS_KEY_ID_OPTION to kmsKeyId.value),
                        ),
                )
            val vcLdIssueResult = credentialService.issue(vcLdRequest)
            val issuedVcLd = assertIs<IssuanceResult.Success>(vcLdIssueResult).credential
            val ldProof = assertIs<CredentialProof.LinkedDataProof>(issuedVcLd.proof)
            // Proof verificationMethod MUST remain the W3C did:key#z6Mk... URI, not transit/keys/...
            assertEquals(vmId.value, ldProof.verificationMethod)
            assertIs<VerificationResult.Valid>(credentialService.verify(issuedVcLd))

            // 2. SD-JWT-VC issuance + verification
            val sdJwtRequest =
                IssuanceRequest(
                    format = ProofSuiteId.SD_JWT_VC,
                    issuer = Issuer.from(issuerDid.value),
                    issuerKeyId = VerificationMethodId.parse(vmId.value),
                    credentialSubject = CredentialSubject.fromIri(Iri("did:example:holder")),
                    type = listOf(CredentialType.VerifiableCredential),
                    proofOptions =
                        ProofOptions(
                            verificationMethod = vmId.value,
                            additionalOptions = mapOf(KMS_KEY_ID_OPTION to kmsKeyId.value),
                        ),
                )
            val sdJwtIssueResult = credentialService.issue(sdJwtRequest)
            val issuedSdJwt = assertIs<IssuanceResult.Success>(sdJwtIssueResult).credential
            assertIs<VerificationResult.Valid>(credentialService.verify(issuedSdJwt))
        }
}
