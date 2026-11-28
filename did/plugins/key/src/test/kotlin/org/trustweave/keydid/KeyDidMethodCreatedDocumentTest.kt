package org.trustweave.keydid

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.trustweave.did.DidCreationOptions
import org.trustweave.did.resolver.DidResolutionResult
import org.trustweave.testkit.kms.InMemoryKeyManagementService
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Per W3C did:key v0.7 §3.2, `verificationMethod.id` is always `$did#$multibaseEncoded` both
 * on creation and on resolution (same instance or cross-process), while the internal KMS key ID
 * mapping is maintained separately.
 */
class KeyDidMethodCreatedDocumentTest {
    @Test
    fun `creating and resolving a did emits W3C did-key multibase verificationMethod fragment`() =
        runBlocking {
            val method = KeyDidMethod(InMemoryKeyManagementService())
            val created = method.createDid(DidCreationOptions())
            val multibase = created.id.value.substringAfter("did:key:")
            val expectedVmId = "${created.id.value}#$multibase"

            assertEquals(
                expectedVmId,
                created.verificationMethod
                    .first()
                    .id.value,
                "createDid must emit \$did#\$multibaseEncoded per W3C did:key §3.2",
            )
            assertTrue(
                method.kmsKeyIdFor(created.id) != null,
                "internal did -> kmsKeyId mapping must be recorded on createDid",
            )

            val resolved = method.resolveDid(created.id)

            assertTrue(resolved is DidResolutionResult.Success, "expected Success, got $resolved")
            assertEquals(
                expectedVmId,
                resolved.document.verificationMethod
                    .first()
                    .id.value,
                "resolution must return the W3C did:key §3.2 verificationMethod.id",
            )
        }

    @Test
    fun `resolving a did that was not created here is derived from the did itself`() =
        runBlocking {
            val creator = KeyDidMethod(InMemoryKeyManagementService())
            val did = creator.createDid(DidCreationOptions()).id
            val other = KeyDidMethod(InMemoryKeyManagementService())

            val first = other.resolveDid(did)
            val second = other.resolveDid(did)

            assertTrue(first is DidResolutionResult.Success)
            assertTrue(second is DidResolutionResult.Success)
            // Derived from the DID itself: the fragment is the multibase key, deterministically, on every call.
            val fragment = did.value.substringAfter("did:key:")
            assertEquals(
                "${did.value}#$fragment",
                first.document.verificationMethod
                    .first()
                    .id.value,
            )
            assertEquals(
                first.document.verificationMethod
                    .first()
                    .id.value,
                second.document.verificationMethod
                    .first()
                    .id.value,
            )
        }
}
