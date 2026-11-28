package org.trustweave.credential.mdl.engine

import com.upokecenter.cbor.CBORObject
import com.upokecenter.cbor.CBORType
import org.trustweave.credential.identifiers.StatusListId
import org.trustweave.credential.mdl.MdocException
import org.trustweave.credential.mdl.model.DeviceAuth
import org.trustweave.credential.mdl.model.DeviceKeyInfo
import org.trustweave.credential.mdl.model.DeviceSigned
import org.trustweave.credential.mdl.model.IssuerSigned
import org.trustweave.credential.mdl.model.IssuerSignedItem
import org.trustweave.credential.mdl.model.MobileDocument
import org.trustweave.credential.mdl.model.MobileSecurityObject
import org.trustweave.credential.mdl.model.ValidityInfo
import org.trustweave.credential.model.StatusPurpose
import org.trustweave.credential.model.vc.CredentialStatus
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.time.Instant

/**
 * CBOR encoding/decoding for ISO 18013-5 mDoc structures.
 *
 * Uses Peter Occil's cbor-java library which correctly handles tagged values,
 * indefinite-length encoding, and full CBOR tag compliance required by ISO 18013-5.
 */
internal object MdocCbor {
    private val random = SecureRandom()

    // CBOR tag 6 = CBOR-encoded data item (bstr-wrapped CBOR)
    private const val TAG_ENCODED_CBOR = 24

    // ---------------------------------------------------------------------------
    // IssuerSignedItem encoding
    // ---------------------------------------------------------------------------

    /** Encode a single [IssuerSignedItem] to CBOR bytes (for digest computation). */
    fun encodeIssuerSignedItem(item: IssuerSignedItem): ByteArray {
        val map = CBORObject.NewOrderedMap()
        map["digestID"] = CBORObject.FromObject(item.digestId)
        map["random"] = CBORObject.FromObject(item.random)
        map["elementIdentifier"] = CBORObject.FromObject(item.elementIdentifier)
        map["elementValue"] = toCborValue(item.elementValue)
        return map.EncodeToBytes()
    }

    /** Decode CBOR bytes back to an [IssuerSignedItem]. */
    fun decodeIssuerSignedItem(bytes: ByteArray): IssuerSignedItem =
        decoding("IssuerSignedItem") {
            val map = CBORObject.DecodeFromBytes(bytes)
            IssuerSignedItem(
                digestId = required(map, "digestID").AsInt32(),
                random = required(map, "random").GetByteString(),
                elementIdentifier = required(map, "elementIdentifier").AsString(),
                elementValue = fromCborValue(required(map, "elementValue")),
            )
        }

    /**
     * Encode a single [IssuerSignedItem] as Tag-24 wrapped `IssuerSignedItemBytes`
     * (`#6.24(bstr .cbor IssuerSignedItem)`) per ISO 18013-5 §8.3.2.1.2.2 for digest computation.
     */
    fun encodeIssuerSignedItemBytes(item: IssuerSignedItem): ByteArray =
        CBORObject.FromObjectAndTag(encodeIssuerSignedItem(item), TAG_ENCODED_CBOR).EncodeToBytes()

    /** Compute SHA-256 digest of an encoded IssuerSignedItemBytes. */
    fun digestItem(
        itemBytes: ByteArray,
        algorithm: String = "SHA-256",
    ): ByteArray = MessageDigest.getInstance(algorithm).digest(itemBytes)

    /** Generate a 16-byte random salt for an IssuerSignedItem. */
    fun generateSalt(): ByteArray {
        val salt = ByteArray(16)
        random.nextBytes(salt)
        return salt
    }

    // ---------------------------------------------------------------------------
    // MSO encoding
    // ---------------------------------------------------------------------------

    /** Encode an [MobileSecurityObject] to CBOR bytes (the payload of COSE_Sign1). */
    fun encodeMso(
        mso: MobileSecurityObject,
        credentialStatus: CredentialStatus? = null,
    ): ByteArray {
        val map = CBORObject.NewOrderedMap()
        map["version"] = CBORObject.FromObject(mso.version)
        map["digestAlgorithm"] = CBORObject.FromObject(mso.digestAlgorithm)

        // valueDigests: namespace → { digestId → bstr }
        val vd = CBORObject.NewOrderedMap()
        mso.valueDigests.forEach { (ns, digests) ->
            val nsMap = CBORObject.NewOrderedMap()
            digests.forEach { (id, digest) ->
                nsMap[CBORObject.FromObject(id)] = CBORObject.FromObject(digest)
            }
            vd[ns] = nsMap
        }
        map["valueDigests"] = vd

        // deviceKeyInfo
        val dki = CBORObject.NewOrderedMap()
        dki["deviceKey"] =
            if (mso.deviceKeyInfo.deviceKey.isEmpty()) {
                CBORObject.NewOrderedMap() // empty COSE_Key placeholder when no device key is bound
            } else {
                CBORObject.DecodeFromBytes(mso.deviceKeyInfo.deviceKey)
            }
        map["deviceKeyInfo"] = dki

        map["docType"] = CBORObject.FromObject(mso.docType)

        // validityInfo
        val vi = CBORObject.NewOrderedMap()
        vi["signed"] = encodeInstant(mso.validityInfo.signed)
        vi["validFrom"] = encodeInstant(mso.validityInfo.validFrom)
        vi["validUntil"] = encodeInstant(mso.validityInfo.validUntil)
        mso.validityInfo.expectedUpdate?.let { vi["expectedUpdate"] = encodeInstant(it) }
        map["validityInfo"] = vi

        // Signed revocation status inside the MSO (draft-ietf-oauth-status-list §6.3 + W3C metadata)
        credentialStatus?.let { status ->
            val statusMap = CBORObject.NewOrderedMap()
            val idxLong =
                status.statusListIndex?.toLongOrNull()
                    ?: status.id.value
                        .substringAfter("#", "")
                        .toLongOrNull()
            val listUri =
                status.statusListCredential?.value
                    ?: status.id.value.substringBefore("#")
            if (idxLong != null && idxLong >= 0L && listUri.isNotBlank()) {
                val statusListMap = CBORObject.NewOrderedMap()
                statusListMap["idx"] = CBORObject.FromObject(idxLong)
                statusListMap["uri"] = CBORObject.FromObject(listUri)
                statusMap["status_list"] = statusListMap
            }
            val vcStatusMap = CBORObject.NewOrderedMap()
            vcStatusMap["id"] = CBORObject.FromObject(status.id.value)
            vcStatusMap["type"] = CBORObject.FromObject(status.type)
            vcStatusMap["statusPurpose"] = CBORObject.FromObject(status.statusPurpose.name.lowercase())
            status.statusListIndex?.let { vcStatusMap["statusListIndex"] = CBORObject.FromObject(it) }
            status.statusListCredential?.let { vcStatusMap["statusListCredential"] = CBORObject.FromObject(it.value) }
            statusMap["vc_status"] = vcStatusMap
            map["status"] = statusMap
        }

        // ISO 18013-5 §9.1.2.4: MobileSecurityObjectBytes = #6.24(bstr .cbor MobileSecurityObject)
        return CBORObject.FromObjectAndTag(map.EncodeToBytes(), TAG_ENCODED_CBOR).EncodeToBytes()
    }

    /**
     * Extracts the issuer-signed `status` entry from CBOR-encoded MSO bytes (Tag-24 wrapped or raw).
     *
     * Supports standard IETF OAuth Token Status List (`status.status_list = { idx, uri }`) as well
     * as TrustWeave's `status.vc_status` metadata. Fails closed with [MdocException] when a `status`
     * entry is present in the signed MSO but malformed, contradictory, or uses an unsupported
     * mechanism.
     */
    fun decodeMsoStatus(bytes: ByteArray): CredentialStatus? =
        decoding("MobileSecurityObject.status") {
            val decoded = CBORObject.DecodeFromBytes(bytes)
            val map =
                if (decoded.HasMostOuterTag(TAG_ENCODED_CBOR)) {
                    CBORObject.DecodeFromBytes(decoded.GetByteString())
                } else {
                    decoded
                }
            if (map.type != CBORType.Map || !map.ContainsKey("status")) {
                return@decoding null
            }
            val statusObj = map["status"]
            if (statusObj.type != CBORType.Map) {
                throw MdocException("MALFORMED_MSO_STATUS", "MSO 'status' entry must be a CBOR map")
            }

            val hasStatusList = statusObj.ContainsKey("status_list")
            val hasVcStatus = statusObj.ContainsKey("vc_status")
            if (!hasStatusList && !hasVcStatus) {
                throw MdocException(
                    "UNSUPPORTED_MSO_STATUS",
                    "Signed MSO carries a 'status' entry with no supported status mechanism (expected 'status_list')",
                )
            }

            var statusListIdx: Long? = null
            var statusListUri: String? = null
            if (hasStatusList) {
                val sl = statusObj["status_list"]
                if (sl.type != CBORType.Map) {
                    throw MdocException("MALFORMED_MSO_STATUS", "MSO 'status.status_list' must be a CBOR map")
                }
                val idxObj = required(sl, "idx")
                if (idxObj.type != CBORType.Integer) {
                    throw MdocException("MALFORMED_MSO_STATUS", "MSO 'status.status_list.idx' must be an integer")
                }
                val idx = idxObj.AsInt64Value()
                if (idx < 0L) {
                    throw MdocException("MALFORMED_MSO_STATUS", "MSO 'status.status_list.idx' must be non-negative")
                }
                val uriObj = required(sl, "uri")
                if (uriObj.type != CBORType.TextString || uriObj.AsString().isBlank()) {
                    throw MdocException("MALFORMED_MSO_STATUS", "MSO 'status.status_list.uri' must be a non-blank string")
                }
                statusListIdx = idx
                statusListUri = uriObj.AsString()
            }

            if (hasVcStatus) {
                val vc = statusObj["vc_status"]
                if (vc.type != CBORType.Map) {
                    throw MdocException("MALFORMED_MSO_STATUS", "MSO 'status.vc_status' must be a CBOR map")
                }
                val id = required(vc, "id").AsString().takeIf { it.isNotBlank() }
                    ?: throw MdocException("MALFORMED_MSO_STATUS", "MSO 'status.vc_status.id' must be non-blank")
                val type = required(vc, "type").AsString().takeIf { it.isNotBlank() }
                    ?: throw MdocException("MALFORMED_MSO_STATUS", "MSO 'status.vc_status.type' must be non-blank")
                val purposeName = vc["statusPurpose"]?.AsString()
                val purpose =
                    purposeName?.let { name ->
                        StatusPurpose.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
                            ?: throw MdocException("MALFORMED_MSO_STATUS", "Unknown MSO statusPurpose '$name'")
                    } ?: StatusPurpose.REVOCATION
                val vcIdx = vc["statusListIndex"]?.AsString()
                val vcListCred = vc["statusListCredential"]?.AsString()

                // If both status_list and vc_status are present, verify they agree.
                if (statusListIdx != null && vcIdx != null && vcIdx != statusListIdx.toString()) {
                    throw MdocException("MALFORMED_MSO_STATUS", "MSO status_list.idx contradicts vc_status.statusListIndex")
                }
                if (statusListUri != null && vcListCred != null && vcListCred != statusListUri) {
                    throw MdocException("MALFORMED_MSO_STATUS", "MSO status_list.uri contradicts vc_status.statusListCredential")
                }

                return@decoding CredentialStatus(
                    id = StatusListId(id),
                    type = type,
                    statusPurpose = purpose,
                    statusListIndex = vcIdx,
                    statusListCredential = vcListCred?.let { StatusListId(it) },
                )
            }

            // Standard IETF OAuth Token Status List MSO status_list only
            val uri = statusListUri!!
            val idx = statusListIdx!!
            CredentialStatus(
                id = StatusListId("$uri#$idx"),
                type = "TokenStatusListEntry",
                statusPurpose = StatusPurpose.REVOCATION,
                statusListIndex = idx.toString(),
                statusListCredential = StatusListId(uri),
            )
        }

    /** Decode an [MobileSecurityObject] from CBOR bytes (Tag-24 wrapped MSO or legacy raw map). */
    fun decodeMso(bytes: ByteArray): MobileSecurityObject =
        decoding("MobileSecurityObject") {
            val decoded = CBORObject.DecodeFromBytes(bytes)
            val map =
                if (decoded.HasMostOuterTag(TAG_ENCODED_CBOR)) {
                    CBORObject.DecodeFromBytes(decoded.GetByteString())
                } else {
                    decoded
                }
            val vd = required(map, "valueDigests")
            val valueDigests = mutableMapOf<String, Map<Int, ByteArray>>()
            vd.entries.forEach { entry ->
                val ns = entry.key.AsString()
                val digestMap = mutableMapOf<Int, ByteArray>()
                entry.value.entries.forEach { d ->
                    digestMap[d.key.AsInt32()] = d.value.GetByteString()
                }
                valueDigests[ns] = digestMap
            }
            val dki = required(map, "deviceKeyInfo")
            val deviceKey = required(dki, "deviceKey").EncodeToBytes()
            val vi = required(map, "validityInfo")
            MobileSecurityObject(
                version = required(map, "version").AsString(),
                digestAlgorithm = required(map, "digestAlgorithm").AsString(),
                valueDigests = valueDigests,
                deviceKeyInfo = DeviceKeyInfo(deviceKey = deviceKey),
                docType = required(map, "docType").AsString(),
                validityInfo =
                    ValidityInfo(
                        signed = decodeInstant(required(vi, "signed")),
                        validFrom = decodeInstant(required(vi, "validFrom")),
                        validUntil = decodeInstant(required(vi, "validUntil")),
                        expectedUpdate = vi["expectedUpdate"]?.let { decodeInstant(it) },
                    ),
            )
        }

    // ---------------------------------------------------------------------------
    // MobileDocument encoding
    // ---------------------------------------------------------------------------

    /**
     * Encode a [MobileDocument] inside an ISO 18013-5 `DeviceResponse` envelope:
     * `{ version: "1.0", documents: [MobileDocument], status: 0 }`.
     */
    fun encodeDeviceResponse(doc: MobileDocument): ByteArray {
        val response = CBORObject.NewOrderedMap()
        response["version"] = CBORObject.FromObject("1.0")
        val docs = CBORObject.NewArray()
        docs.Add(encodeMobileDocumentObject(doc))
        response["documents"] = docs
        response["status"] = CBORObject.FromObject(0)
        return response.EncodeToBytes()
    }

    /** Encode a [MobileDocument] to CBOR bytes (the DeviceResponse document entry). */
    fun encodeMobileDocument(doc: MobileDocument): ByteArray = encodeMobileDocumentObject(doc).EncodeToBytes()

    private fun encodeMobileDocumentObject(doc: MobileDocument): CBORObject {
        val map = CBORObject.NewOrderedMap()
        map["docType"] = CBORObject.FromObject(doc.docType)

        // issuerSigned
        val issuerSignedMap = CBORObject.NewOrderedMap()
        val nsMap = CBORObject.NewOrderedMap()
        doc.issuerSigned.nameSpaces.forEach { (ns, items) ->
            val arr = CBORObject.NewArray()
            items.forEach { item ->
                // Each item is a tagged bstr (tag 24 = CBOR-encoded item)
                val taggedObj =
                    item.rawItemBytes?.let { CBORObject.DecodeFromBytes(it) }
                        ?: CBORObject.FromObjectAndTag(encodeIssuerSignedItem(item), TAG_ENCODED_CBOR)
                arr.Add(taggedObj)
            }
            nsMap[ns] = arr
        }
        issuerSignedMap["nameSpaces"] = nsMap
        issuerSignedMap["issuerAuth"] = CBORObject.DecodeFromBytes(doc.issuerSigned.issuerAuth)
        map["issuerSigned"] = issuerSignedMap

        doc.deviceSigned?.let { ds ->
            val deviceSignedMap = CBORObject.NewOrderedMap()
            val decodedNs = CBORObject.DecodeFromBytes(ds.nameSpaces)
            deviceSignedMap["nameSpaces"] =
                if (decodedNs.HasMostOuterTag(TAG_ENCODED_CBOR)) {
                    decodedNs
                } else {
                    CBORObject.FromObjectAndTag(ds.nameSpaces, TAG_ENCODED_CBOR)
                }
            val da = CBORObject.NewOrderedMap()
            ds.deviceAuth.deviceSignature?.let { da["deviceSignature"] = CBORObject.DecodeFromBytes(it) }
            ds.deviceAuth.deviceMac?.let { da["deviceMac"] = CBORObject.DecodeFromBytes(it) }
            deviceSignedMap["deviceAuth"] = da
            map["deviceSigned"] = deviceSignedMap
        }

        return map
    }

    /**
     * Decode a [MobileDocument] from CBOR bytes. Accepts both ISO 18013-5 `DeviceResponse`
     * envelopes (`{ version, documents: [...], status }`) and legacy bare `MobileDocument` maps.
     */
    fun decodeMobileDocument(bytes: ByteArray): MobileDocument =
        decoding("MobileDocument") {
            val root = CBORObject.DecodeFromBytes(bytes)
            val map =
                if (root.type == CBORType.Map && root.ContainsKey("documents")) {
                    val docs = root["documents"]
                    if (docs.type != CBORType.Array || docs.size() == 0) {
                        throw IllegalStateException("DeviceResponse.documents must be a non-empty array")
                    }
                    docs[0]
                } else {
                    root
                }
            val docType = required(map, "docType").AsString()
            val issuerSignedMap = required(map, "issuerSigned")
            val nsMap = required(issuerSignedMap, "nameSpaces")
            val nameSpaces = mutableMapOf<String, List<IssuerSignedItem>>()
            nsMap.entries.forEach { entry ->
                val ns = entry.key.AsString()
                val items =
                    (0 until entry.value.size()).map { i ->
                        val taggedItem = entry.value[i]
                        val (itemBytes, rawTaggedBytes) =
                            if (taggedItem.HasMostOuterTag(TAG_ENCODED_CBOR)) {
                                taggedItem.GetByteString() to taggedItem.EncodeToBytes()
                            } else {
                                val raw = taggedItem.EncodeToBytes()
                                raw to CBORObject.FromObjectAndTag(raw, TAG_ENCODED_CBOR).EncodeToBytes()
                            }
                        decodeIssuerSignedItem(itemBytes).copy(rawItemBytes = rawTaggedBytes)
                    }
                nameSpaces[ns] = items
            }
            val issuerAuthBytes = required(issuerSignedMap, "issuerAuth").EncodeToBytes()
            val issuerSigned = IssuerSigned(nameSpaces = nameSpaces, issuerAuth = issuerAuthBytes)

            val deviceSigned =
                map["deviceSigned"]?.let { ds ->
                    val da = ds["deviceAuth"]
                    val nsObj = ds["nameSpaces"]
                    val nsBytes =
                        if (nsObj.HasMostOuterTag(TAG_ENCODED_CBOR)) {
                            nsObj.GetByteString()
                        } else {
                            nsObj.EncodeToBytes()
                        }
                    DeviceSigned(
                        nameSpaces = nsBytes,
                        deviceAuth =
                            DeviceAuth(
                                deviceSignature = da["deviceSignature"]?.EncodeToBytes(),
                                deviceMac = da["deviceMac"]?.EncodeToBytes(),
                            ),
                    )
                }
            MobileDocument(docType = docType, issuerSigned = issuerSigned, deviceSigned = deviceSigned)
        }

    // ---------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------

    /** Runs a decoder, turning any structural failure (missing field, wrong type, bad CBOR) into a typed [MdocException]. */
    private inline fun <T> decoding(
        what: String,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (e: MdocException) {
            throw e
        } catch (e: RuntimeException) {
            throw MdocException.malformed(what, e)
        }

    /** The value at [key]; a missing field is an error, never a silent null. */
    private fun required(
        map: CBORObject,
        key: String,
    ): CBORObject {
        if (map.type != CBORType.Map) throw IllegalStateException("expected a CBOR map when reading '$key'")
        return map[key] ?: throw IllegalStateException("missing required field '$key'")
    }

    private fun toCborValue(value: Any): CBORObject =
        when (value) {
            is String -> CBORObject.FromObject(value)
            is Int -> CBORObject.FromObject(value)
            is Long -> CBORObject.FromObject(value)
            is Boolean -> CBORObject.FromObject(value)
            is ByteArray -> CBORObject.FromObject(value)
            is Double -> CBORObject.FromObject(value)
            is Float -> CBORObject.FromObject(value)
            else -> CBORObject.FromObject(value.toString())
        }

    private fun fromCborValue(obj: CBORObject): Any =
        when {
            obj.type == CBORType.TextString -> obj.AsString()
            obj.type == CBORType.Integer -> obj.AsInt64Value()
            obj.type == CBORType.Boolean -> obj.AsBoolean()
            obj.type == CBORType.ByteString -> obj.GetByteString()
            obj.type == CBORType.FloatingPoint -> obj.AsDouble()
            else -> obj.ToJSONString()
        }

    // ISO 8601 full-date encoding: CBOR tdate (tag 0) or full-date string
    private fun encodeInstant(instant: Instant): CBORObject =
        CBORObject.FromObjectAndTag(instant.toString(), 0) // tag 0 = ISO 8601 datetime string

    private fun decodeInstant(obj: CBORObject): Instant =
        Instant.parse(if (obj.HasMostOuterTag(0)) obj.Untag().AsString() else obj.AsString())
}
