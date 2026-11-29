package org.trustweave.credential.model.vc

import org.trustweave.credential.format.ProofSuiteId
import org.trustweave.credential.internal.CredentialConstants

/**
 * Get the proof suite ID from a [CredentialProof].
 *
 * Maps proof types to their corresponding proof suite identifiers:
 * - [CredentialProof.DataIntegrityProof] → `BBS_2023` (for `bbs-2023`) or `DATA_INTEGRITY`
 * - [CredentialProof.LinkedDataProof] → `VC_LD`
 * - [CredentialProof.JwtProof] → `VC_JWT`
 * - [CredentialProof.CoseProof] → `VC_COSE`
 * - [CredentialProof.SdJwtVcProof] → `VC_SD_JWT` (W3C profile) or `SD_JWT_VC` (IETF profile)
 * - [CredentialProof.MdocProof] → `MDOC`
 * - [CredentialProof.JAdES] → `JADES`
 */
fun CredentialProof.getFormatId(): ProofSuiteId =
    when (this) {
        is CredentialProof.DataIntegrityProof ->
            if (cryptosuite == CredentialConstants.Cryptosuites.BBS_2023) {
                ProofSuiteId.BBS_2023
            } else {
                ProofSuiteId.DATA_INTEGRITY
            }
        is CredentialProof.LinkedDataProof -> ProofSuiteId.VC_LD
        is CredentialProof.JwtProof -> ProofSuiteId.VC_JWT
        is CredentialProof.CoseProof -> ProofSuiteId.VC_COSE
        is CredentialProof.SdJwtVcProof ->
            if (profile == SdJwtProfile.W3C_VC_SD_JWT) {
                ProofSuiteId.VC_SD_JWT
            } else {
                ProofSuiteId.SD_JWT_VC
            }
        is CredentialProof.MdocProof -> ProofSuiteId.MDOC
        is CredentialProof.JAdES -> ProofSuiteId.JADES
    }
