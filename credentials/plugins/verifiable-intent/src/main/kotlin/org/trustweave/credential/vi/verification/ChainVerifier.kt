package org.trustweave.credential.vi.verification

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.trustweave.credential.vi.crypto.Cnf
import org.trustweave.credential.vi.crypto.Es256
import org.trustweave.credential.vi.crypto.ViSdJwt
import org.trustweave.credential.vi.crypto.contentOrNull
import org.trustweave.credential.vi.crypto.sha256B64Url
import org.trustweave.credential.vi.model.Constraint
import org.trustweave.credential.vi.model.MandateMode
import org.trustweave.credential.vi.model.Vct

/**
 * Verifies the Verifiable Intent delegation chain L1 → L2 → L3 (autonomous mode).
 *
 * Ports the security-critical path of `verification/chain.py` for the common single mandate-pair
 * case. Implemented: L1/L2/L3 ES256 signatures, cross-layer `sd_hash` bindings, embedded-JWK key
 * resolution (L1.cnf→L2, L2.mandate.cnf→L3, L3 no-cnf, `kid` match), the L2 reference binding, the
 * L3 pair-identity binding, temporal checks (incl. L3 `exp − iat ≤ 1h`), payment required-fields and
 * the L2↔L3 `payment_instrument` cross-check, and constraint enforcement on both fulfilment sides.
 *
 * Multi-pair L2 fails closed. Autonomous checkout requires a verifier-provisioned CheckoutTrust policy.
 * Immediate mode, card-id matching and L3 cross-references are implemented within this profile.
 */
internal object ChainVerifier {
    private const val MAX_L3_LIFETIME_SECONDS = 3600L
    private val CURRENCY_CODE_REGEX = Regex("[A-Z]{3}")

    /**
     * @param l2RoutedForPayment the exact L2 selective presentation the L3a `sd_hash` binds to
     *        (required when [l3Payment] is supplied).
     * @param l2RoutedForCheckout likewise for [l3Checkout].
     * @param now verification time (epoch seconds); inject for reproducible tests.
     */
    fun verify(
        l1: ViSdJwt,
        l2: ViSdJwt,
        issuerJwk: JsonObject,
        l3Payment: ViSdJwt? = null,
        l3Checkout: ViSdJwt? = null,
        l2RoutedForPayment: String? = null,
        l2RoutedForCheckout: String? = null,
        /**
         * Verification time, epoch seconds. Defaults to this host's clock so the safe reading is
         * also the default one - a caller that simply omits it cannot accidentally pin
         * verification to a time of the presenter's choosing. Injected in tests and by callers
         * with a trusted time source.
         */
        now: Long = System.currentTimeMillis() / 1000,
        clockSkewSeconds: Long = 300,
        expectedL1Vct: String = Vct.L1_CARD,
        expectedL2Aud: String? = null,
        expectedL2Nonce: String? = null,
        strictness: StrictnessMode = StrictnessMode.PERMISSIVE,
        requireReplayProtection: Boolean = true,
        allowMissingTemporalClaims: Boolean = false,
        expectedL3PaymentAud: String? = null,
        expectedL3PaymentNonce: String? = null,
        expectedL3CheckoutAud: String? = null,
        expectedL3CheckoutNonce: String? = null,
        checkoutTrust: CheckoutTrust? = null,
        budgetLedger: PostgresIntentLedger? = null,
    ): ChainVerificationResult {
        val pendingBudgets = if (budgetLedger != null) mutableListOf<BudgetReservation>() else null
        val performed = mutableListOf<String>()
        if (budgetLedger != null && (!requireReplayProtection || allowMissingTemporalClaims || l3Payment == null)) {
            return fail("Budget authorization requires a payment and strict replay and temporal checks", performed)
        }
        val skipped = mutableListOf<String>()
        if (now < 0 || clockSkewSeconds < 0) return fail("Verification time and skew must be non-negative", performed)
        if (requireReplayProtection && (expectedL2Aud.isNullOrBlank() || expectedL2Nonce.isNullOrBlank())) {
            return fail("Expected L2 audience and nonce are required for presentation verification", performed)
        }
        if (!requireReplayProtection) skipped += "replay_protection_not_required (explicit offline audit policy)"
        for ((label, token) in listOf("L1" to l1, "L2" to l2)) {
            temporalShape(token.payload, label, allowMissingTemporalClaims)?.let { return fail(it, performed) }
            if (allowMissingTemporalClaims && (token.payload["iat"] == null || token.payload["exp"] == null)) {
                skipped += "$label temporal claims absent (explicit audit policy)"
            }
        }

        // --- L1: header, signature, vct, temporal ---
        header(l1.header, "L1", Vct.Typ.L1)?.let { return fail(it, performed) }
        if (!Es256.verify(l1.jwt, issuerJwk)) return fail("L1 signature verification failed", performed)
        val l1Vct = l1.payload["vct"]?.contentOrNull()
        if (l1Vct != expectedL1Vct) return fail("L1 vct must be '$expectedL1Vct', got '$l1Vct'", performed)
        sdAlg(l1.payload, "L1")?.let { return fail(it, performed) }
        expired(l1.payload["exp"], now, clockSkewSeconds)?.let { return fail("L1 $it", performed) }
        future(l1.payload["iat"], now, clockSkewSeconds)?.let { return fail("L1 iat $it", performed) }

        // --- L2: user-key signature + sd_hash binding to L1 ---
        val userJwk = Cnf.jwk(l1.payload) ?: return fail("L1 missing cnf.jwk (user public key)", performed)
        if (!Es256.verify(l2.jwt, userJwk)) return fail("L2 signature verification failed (user key mismatch)", performed)
        val l2SdHash =
            l2.payload["sd_hash"]?.contentOrNull()
                ?: return fail("L2 missing required sd_hash binding to L1", performed)
        if (l2SdHash != sha256B64Url(l1.compact.toByteArray(Charsets.US_ASCII))) {
            return fail("L2 sd_hash does not match L1 serialized form", performed)
        }
        sdAlg(l2.payload, "L2")?.let { return fail(it, performed) }
        future(l2.payload["iat"], now, clockSkewSeconds)?.let { return fail("L2 iat $it", performed) }
        expired(l2.payload["exp"], now, clockSkewSeconds)?.let { return fail("L2 $it", performed) }
        audNonce("l2", l2.payload, expectedL2Aud, expectedL2Nonce, performed, skipped)?.let { return fail(it, performed) }

        for ((label, token, expected) in listOf(
            Triple("l3_payment", l3Payment, expectedL3PaymentAud to expectedL3PaymentNonce),
            Triple("l3_checkout", l3Checkout, expectedL3CheckoutAud to expectedL3CheckoutNonce),
        )) {
            if (token == null) continue
            if (requireReplayProtection && (expected.first.isNullOrBlank() || expected.second.isNullOrBlank())) {
                return fail("Expected $label audience and nonce are required for presentation verification", performed)
            }
            audNonce(label, token.payload, expected.first, expected.second, performed, skipped)?.let { return fail(it, performed) }
        }

        // --- Resolve L2, infer mode ---
        val l2Resolved = l2.resolve()
        val resolvedDelegates = l2Resolved["delegate_payload"] as? JsonArray ?: JsonArray(emptyList())
        val mode =
            inferMode(resolvedDelegates) ?: return fail(
                "L2 contains both open (autonomous) and final (immediate) mandate VCTs",
                performed,
            )
        val expectedL2Typ = if (mode == MandateMode.AUTONOMOUS) Vct.Typ.L2_AUTONOMOUS else Vct.Typ.L2_IMMEDIATE
        header(l2.header, "L2", expectedL2Typ)?.let { return fail(it, performed) }

        // --- Extract & pair mandates (single-pair scaffold) ---
        val discByHash = l2.discStringByHash()
        val rawDelegates = l2.rawDelegatePayload
        val checkouts = mutableListOf<MandateInfo>()
        val payments = mutableListOf<MandateInfo>()
        val seenRefs = mutableSetOf<String>()
        var duplicateRef = false
        resolvedDelegates.forEachIndexed { i, resolvedItem ->
            val obj = resolvedItem as? JsonObject ?: return@forEachIndexed
            val vct = obj["vct"]?.contentOrNull() ?: return@forEachIndexed
            val refHash = (rawDelegates.getOrNull(i) as? JsonObject)?.get("...")?.contentOrNull()
            if (refHash != null && !seenRefs.add(refHash)) {
                duplicateRef = true
                return@forEachIndexed
            }
            val info = MandateInfo(obj, refHash, refHash?.let { discByHash[it] })
            when (vct) {
                in Vct.CHECKOUT_VCTS -> checkouts += info
                in Vct.PAYMENT_VCTS -> payments += info
            }
        }
        if (duplicateRef) {
            return fail("L2 delegate_payload contains duplicate disclosure reference (mandate smuggling)", performed)
        }
        if (checkouts.size > 1 || payments.size > 1) {
            return fail(
                "Multi-pair L2 (more than one checkout or payment mandate) is not supported; refusing to verify the chain",
                performed,
            )
        }
        val checkout = checkouts.firstOrNull()
        val payment = payments.firstOrNull()
        if (checkout == null && payment == null) {
            return fail("L2 delegate_payload resolved zero mandate disclosures", performed)
        }

        // L1 card_id (SHOULD) must match the authorized payment_instrument.id, when present.
        val cardId = l1.payload["card_id"]?.contentOrNull()
        if (!cardId.isNullOrEmpty()) {
            val piId = (payment?.resolved?.get("payment_instrument") as? JsonObject)?.get("id")?.contentOrNull()
            if (piId != null && piId != cardId) {
                return fail("L1 card_id ($cardId) does not match payment_instrument.id ($piId)", performed)
            }
            performed += "l1_card_id_cross_check"
        } else {
            skipped += "l1_card_id_cross_check"
        }

        // --- Immediate mode: 2-layer, finalized values, no L3 ---
        if (mode == MandateMode.IMMEDIATE) {
            if (l3Payment != null || l3Checkout != null) {
                return fail("Immediate mode does not permit L3 credentials", performed)
            }
            verifyImmediate(checkout, payment, performed)?.let { return fail(it, performed) }
            return ChainVerificationResult(
                valid = true,
                l1Claims = l1.resolve(),
                l2Claims = l2Resolved,
                checksPerformed = performed,
                checksSkipped = skipped,
            )
        }

        // Open-mandate structural requirements
        checkout?.let {
            if (!hasConstraint(it.resolved, Constraint.LineItems.TYPE)) {
                return fail("Open checkout mandate must contain a mandate.checkout.line_items constraint", performed)
            }
            performed += "open_checkout_contains_line_items"
        }
        payment?.let {
            val instrument =
                it.resolved["payment_instrument"] as? JsonObject
                    ?: return fail("Open payment mandate missing authorized payment_instrument", performed)
            if (instrument["id"]?.contentOrNull().isNullOrBlank() || instrument["type"]?.contentOrNull().isNullOrBlank()) {
                return fail("Open payment mandate payment_instrument requires id and type", performed)
            }
            if (!hasConstraint(it.resolved, Constraint.Reference.TYPE)) {
                return fail("Open payment mandate must contain a mandate.payment.reference constraint", performed)
            }
            performed += "open_payment_contains_reference"
        }

        // L2 reference binding (when both mandates present)
        if (checkout != null && payment != null) {
            val discB64 =
                checkout.discB64
                    ?: return fail("L2 checkout disclosure string missing (required for reference binding)", performed)
            val (ok, err) = IntegrityChecker.l2ReferenceBinding(payment.resolved, discB64)
            if (!ok) return fail("L2 reference binding failed: $err", performed)
            performed += "l2_reference_binding"
        }

        // --- Agent delegation key (identical across open mandates) ---
        val openMandates =
            listOfNotNull(checkout, payment).filter {
                it.resolved["vct"]?.contentOrNull() in setOf(Vct.CHECKOUT_OPEN, Vct.PAYMENT_OPEN)
            }
        val agentJwks =
            openMandates.map {
                Cnf.jwk(it.resolved)
                    ?: return fail("L2 mandates missing cnf.jwk for agent delegation", performed)
            }
        val agentJwk =
            agentJwks.firstOrNull()
                ?: return fail("L2 mandates missing cnf.jwk for agent delegation", performed)
        val publicKeyFields = listOf("kty", "crv", "x", "y")
        if (agentJwks.any { key -> publicKeyFields.any { key[it] != agentJwk[it] } }) {
            return fail("L2 mandate cnf.jwk values must be identical across mandates but differ", performed)
        }
        val agentKid = Cnf.kid(agentJwk)

        // An L3 fulfilment is only meaningful against its authorizing L2 open mandate. A malicious
        // agent can selectively present an L2 that withholds an open mandate (so it resolves to
        // null), which would otherwise silently skip that side's constraint / payee /
        // payment_instrument / pair-identity checks below. Refuse such a chain — fail closed rather
        // than accept an unconstrained L3.
        if (l3Payment != null && payment == null) {
            return fail("L3 payment presented without its authorizing L2 payment mandate", performed)
        }
        if (l3Checkout != null && checkout == null) {
            return fail("L3 checkout presented without its authorizing L2 checkout mandate", performed)
        }

        // --- Verify supplied L3s ---
        var l3PaymentResolved: JsonObject? = null
        var l3CheckoutResolved: JsonObject? = null
        if (l3Payment != null) {
            val routed = l2RoutedForPayment ?: return fail("l2RoutedForPayment required to verify L3a", performed)
            verifyL3(
                l3 = l3Payment,
                label = "L3a (payment)",
                agentJwk = agentJwk,
                agentKid = agentKid,
                routedL2 = routed,
                expectedPairDisc = payment?.discB64,
                requiredVct = Vct.PAYMENT_FINAL,
                l2PaymentMandate = payment?.resolved,
                now = now,
                skew = clockSkewSeconds,
                performed = performed,
            )?.let { return fail(it, performed) }
            val resolved = l3Payment.resolve()
            l3PaymentResolved = resolved
            checkConstraints(
                checkNotNull(payment).resolved,
                resolved,
                Vct.PAYMENT_FINAL,
                strictness,
                discByHash,
                performed,
                checkoutTrust,
                now,
                clockSkewSeconds,
                pendingBudgets,
            )?.let { return fail(it, performed) }
        }
        if (l3Checkout != null) {
            val routed = l2RoutedForCheckout ?: return fail("l2RoutedForCheckout required to verify L3b", performed)
            verifyL3(
                l3 = l3Checkout,
                label = "L3b (checkout)",
                agentJwk = agentJwk,
                agentKid = agentKid,
                routedL2 = routed,
                expectedPairDisc = checkout?.discB64,
                requiredVct = Vct.CHECKOUT_FINAL,
                l2PaymentMandate = payment?.resolved,
                now = now,
                skew = clockSkewSeconds,
                performed = performed,
            )?.let { return fail(it, performed) }
            l3CheckoutResolved = l3Checkout.resolve()
            checkConstraints(
                checkNotNull(checkout).resolved,
                l3CheckoutResolved,
                Vct.CHECKOUT_FINAL,
                strictness,
                discByHash,
                performed,
                checkoutTrust,
                now,
                clockSkewSeconds,
                pendingBudgets,
            )?.let { return fail(it, performed) }
        }
        // When both L3s are presented together, they must agree on the cross-reference value.
        if (l3PaymentResolved != null && l3CheckoutResolved != null) {
            val (ok, err) = IntegrityChecker.l3CrossReference(l3PaymentResolved, l3CheckoutResolved)
            if (!ok) return fail("L3 cross-reference check failed: $err", performed)
            performed += "l3_cross_reference"
        }

        if (budgetLedger != null) {
            val budget = pendingBudgets?.singleOrNull() ?: return fail("Exactly one supported payment budget is required", performed)
            val paymentFinal =
                finalMandate(checkNotNull(l3PaymentResolved), Vct.PAYMENT_FINAL)
                    ?: return fail("Missing payment fulfillment", performed)
            budget.merchantRecurrence?.let { terms ->
                val cart =
                    l3CheckoutResolved?.let { finalMandate(it, Vct.CHECKOUT_FINAL) }
                        ?: return fail("Merchant recurrence requires authenticated checkout metadata", performed)
                try {
                    val authenticated = checkoutTrust?.authenticatedFulfillment(cart, now, clockSkewSeconds)
                    val metadata =
                        authenticated?.get("merchant_recurrence") as? JsonObject
                            ?: return fail("Missing signed merchant recurrence metadata", performed)
                    RecurrenceRules.merchant(terms, metadata)
                } catch (invalid: IllegalArgumentException) {
                    return fail(invalid.message ?: "Invalid merchant recurrence", performed)
                }
                performed += "authenticated_merchant_recurrence"
            }
            val transaction =
                (paymentFinal["transaction_id"] as? JsonPrimitive)
                    ?.takeIf { it.isString }
                    ?.content
                    ?.takeIf { it.isNotBlank() } ?: return fail("Payment transaction ID is required", performed)
            val challenge = JsonArray(listOf(JsonPrimitive(expectedL3PaymentAud), JsonPrimitive(expectedL3PaymentNonce))).toString()
            val reserved =
                try {
                    budgetLedger.reserve(
                        sha256B64Url(l2.jwt.toByteArray(Charsets.US_ASCII)),
                        sha256B64Url(transaction.toByteArray(Charsets.UTF_8)),
                        sha256B64Url(challenge.toByteArray(Charsets.UTF_8)),
                        budget,
                    )
                } catch (failure: java.sql.SQLException) {
                    return fail("Budget authorization storage unavailable or commit outcome uncertain", performed)
                } catch (rejected: IllegalStateException) {
                    // The ledger scopes an account by the L2 JWT alone, so one signed L2 carrying
                    // two payment-mandate disclosures with different budgets resolves to the same
                    // account under different presentations. That is presenter-controlled input,
                    // and the documented contract of this function is a result, not a throw.
                    return fail("Budget policy differs from the stored mandate", performed)
                } catch (rejected: IllegalArgumentException) {
                    return fail("Budget reservation rejected: unsupported budget policy", performed)
                }
            if (!reserved) return fail("Budget exhausted or transaction/challenge already consumed", performed)
            performed += "durable_budget_and_challenge_reserved"
        }

        return ChainVerificationResult(
            valid = true,
            l1Claims = l1.resolve(),
            l2Claims = l2Resolved,
            l3Claims = l3PaymentResolved ?: l3CheckoutResolved,
            checksPerformed = performed,
            checksSkipped = skipped,
        )
    }

    // ---------------------------------------------------------------------------------------------

    private fun checkConstraints(
        mandate: JsonObject,
        resolved: JsonObject,
        vct: String,
        strictness: StrictnessMode,
        disclosures: Map<String, String>,
        performed: MutableList<String>,
        checkoutTrust: CheckoutTrust?,
        now: Long,
        clockSkewSeconds: Long,
        pendingBudgets: MutableList<BudgetReservation>?,
    ): String? {
        val raw = mandate["constraints"] as? JsonArray ?: return "Mandate constraints must be an array"
        if (raw.any { it !is JsonObject }) return "Malformed mandate constraint entry"
        val constraints = raw.map { Constraint.parse(it as JsonObject) }
        var fulfillment = finalMandate(resolved, vct) ?: return "L3 missing final mandate: $vct"
        if (vct == Vct.CHECKOUT_FINAL) {
            val policy = checkoutTrust ?: return "Checkout requires authenticated cart binding policy"
            fulfillment =
                try {
                    policy.authenticatedFulfillment(fulfillment, now, clockSkewSeconds)
                } catch (invalid: IllegalArgumentException) {
                    return invalid.message ?: "Invalid authenticated checkout"
                }
            performed += "authenticated_checkout_cart"
        }
        val budgets = constraints.filterIsInstance<Constraint.Budget>()
        if (pendingBudgets != null && budgets.isNotEmpty()) {
            if (vct != Vct.PAYMENT_FINAL || budgets.size != 1) return "Only one payment budget is supported"
            val budget = budgets.single()
            if (budget.min != null && budget.min <= 0L) return "Budget minimum must be positive"
            if (budget.raw.keys.any { it !in setOf("type", "currency", "max", "min") }) return "Unsupported budget fields"
            val amount = fulfillment["payment_amount"] as? JsonObject ?: return "Missing budget payment amount"
            val value =
                (amount["amount"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
                    ?: return "Invalid budget payment amount"
            val currency = (amount["currency"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (value < 0 || currency != budget.currency) return "Budget amount or currency mismatch"
            if (budget.min != null && value < budget.min) return "Payment below budget minimum"
            val agentRules = constraints.filterIsInstance<Constraint.AgentRecurrence>()
            val merchantRules = constraints.filterIsInstance<Constraint.Recurrence>()
            if (agentRules.size + merchantRules.size > 1) return "Only one recurrence mode is supported"
            val maximumOccurrences =
                if (agentRules.isNotEmpty()) {
                    if (constraints.none { it is Constraint.AmountRange }) return "Agent recurrence requires amount_range"
                    try {
                        RecurrenceRules.agent(agentRules.single().raw, now)
                    } catch (invalid: IllegalArgumentException) {
                        return invalid.message ?: "Invalid agent recurrence"
                    }
                } else {
                    1L
                }
            pendingBudgets += BudgetReservation(budget.currency, budget.max, value, maximumOccurrences, merchantRules.singleOrNull()?.raw)
        }
        val evaluated =
            if (pendingBudgets != null && budgets.isNotEmpty()) {
                constraints.filterNot { it is Constraint.Budget || it is Constraint.AgentRecurrence || it is Constraint.Recurrence }
            } else {
                constraints
            }
        val result = ConstraintChecker.check(evaluated, fulfillment, strictness, isOpenMandate = true, disclosuresByHash = disclosures)
        performed += result.checked.map { "constraint:$it" }
        if (!result.satisfied) return "Constraints not satisfied: ${result.violations}"
        performed += "constraints_satisfied"
        return null
    }

    private fun temporalShape(
        payload: JsonObject,
        label: String,
        allowMissing: Boolean,
    ): String? {
        for (key in listOf("iat", "exp")) {
            val claim = payload[key]
            if (claim == null && allowMissing) continue
            val primitive = claim as? JsonPrimitive
            val value = primitive?.longOrNull
            if (primitive == null || primitive.isString || value == null || value < 0) {
                return "$label requires a non-negative integer $key claim"
            }
        }
        val iat = (payload["iat"] as? JsonPrimitive)?.longOrNull
        val exp = (payload["exp"] as? JsonPrimitive)?.longOrNull
        if (iat != null && exp != null && exp <= iat) return "$label exp must be after iat"
        return null
    }

    private data class MandateInfo(
        val resolved: JsonObject,
        val refHash: String?,
        val discB64: String?,
    )

    /** Immediate-mode validation: both final mandates, no `cnf`, and the checkout-hash binding. */
    private fun verifyImmediate(
        checkout: MandateInfo?,
        payment: MandateInfo?,
        performed: MutableList<String>,
    ): String? {
        if (checkout == null || payment == null) {
            return "Immediate mode requires both checkout and payment mandate disclosures"
        }
        val cm = checkout.resolved
        val pm = payment.resolved
        if (cm.containsKey("cnf") || pm.containsKey("cnf")) {
            return "Immediate mode mandates must not contain cnf (cnf is for autonomous delegation only)"
        }
        for (f in listOf("checkout_jwt", "checkout_hash")) {
            if (cm[f]?.contentOrNull().isNullOrEmpty()) return "Closed checkout mandate missing required field: $f"
        }
        paymentRequiredFields(pm, "Closed payment mandate")?.let { return it }
        val (ok, err) = IntegrityChecker.checkoutHashBinding(cm, pm)
        if (!ok) return "L2 checkout-payment binding failed: $err"
        performed += "l2_checkout_payment_binding"
        return null
    }

    private fun verifyL3(
        l3: ViSdJwt,
        label: String,
        agentJwk: JsonObject,
        agentKid: String?,
        routedL2: String,
        expectedPairDisc: String?,
        requiredVct: String,
        l2PaymentMandate: JsonObject?,
        now: Long,
        skew: Long,
        performed: MutableList<String>,
    ): String? {
        if (l3.payload.containsKey("cnf")) return "$label payload MUST NOT contain cnf claim"
        if (!Es256.verify(l3.jwt, agentJwk)) return "$label signature verification failed (agent key mismatch)"
        header(l3.header, label, Vct.Typ.L3)?.let { return it }
        val sdHash = l3.payload["sd_hash"]?.contentOrNull() ?: return "$label missing required sd_hash binding to L2"
        if (sdHash != sha256B64Url(routedL2.toByteArray(Charsets.US_ASCII))) {
            return "$label sd_hash does not match L2 selective presentation"
        }
        if (expectedPairDisc != null && expectedPairDisc !in routedL2.split("~")) {
            return "$label L2 presentation does not include the mandate-pair disclosure (identity mismatch)"
        }
        performed += "${tag(label)}_identity_binding"
        sdAlg(l3.payload, label)?.let { return it }
        temporalShape(l3.payload, label, false)?.let { return it }
        future(l3.payload["iat"], now, skew)?.let { return "$label iat $it" }
        expired(l3.payload["exp"], now, skew)?.let { return "$label $it" }
        val iat = (l3.payload["iat"] as? JsonPrimitive)?.longOrNull
        val exp = (l3.payload["exp"] as? JsonPrimitive)?.longOrNull
        if (iat != null && exp != null && exp - iat > MAX_L3_LIFETIME_SECONDS) {
            return "$label exp MUST NOT exceed 1 hour from iat"
        }
        val headerKid = l3.header["kid"]?.contentOrNull()
        if (headerKid.isNullOrEmpty()) return "$label header missing required kid parameter"
        if (agentKid != null && headerKid != agentKid) {
            return "$label header kid '$headerKid' does not match L2 cnf.jwk.kid '$agentKid'"
        }
        val l3Resolved = l3.resolve()
        val mandate =
            finalMandate(l3Resolved, requiredVct)
                ?: return "$label missing required Layer 3 mandate disclosure: $requiredVct"
        if (requiredVct == Vct.PAYMENT_FINAL) {
            paymentRequiredFields(mandate, label)?.let { return it }
            paymentInstrumentCrossCheck(mandate, l2PaymentMandate, label)?.let { return it }
        } else {
            for (f in listOf("checkout_jwt", "checkout_hash")) {
                if (mandate[f]?.contentOrNull().isNullOrEmpty()) return "$label checkout mandate missing required field: $f"
            }
        }
        performed += "${tag(label)}_structural_chain"
        return null
    }

    private fun finalMandate(
        l3Claims: JsonObject,
        vct: String,
    ): JsonObject? =
        (l3Claims["delegate_payload"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?.firstOrNull { it["vct"]?.contentOrNull() == vct }

    private fun paymentRequiredFields(
        m: JsonObject,
        label: String,
    ): String? {
        if (m["transaction_id"]?.contentOrNull().isNullOrEmpty()) return "$label payment mandate missing transaction_id"
        val payee = m["payee"] as? JsonObject ?: return "$label payment mandate missing payee"
        if (payee["name"]?.contentOrNull().isNullOrEmpty()) return "$label payee missing name"
        if (payee["website"]?.contentOrNull().isNullOrEmpty()) return "$label payee missing website"
        val pa = m["payment_amount"] as? JsonObject ?: return "$label missing payment_amount"
        // Schema checks must apply even in immediate mode or without an amount_range constraint.
        val currency = (pa["currency"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (currency == null || !CURRENCY_CODE_REGEX.matches(currency)) {
            return "$label payment_amount currency must be an uppercase three-letter string"
        }
        val amount = (pa["amount"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
        if (amount == null || amount < 0) {
            return "$label payment_amount amount must be a non-negative integer in signed 64-bit range"
        }
        val pi = m["payment_instrument"] as? JsonObject ?: return "$label missing payment_instrument"
        if (pi["id"]?.contentOrNull().isNullOrEmpty() || pi["type"]?.contentOrNull().isNullOrEmpty()) {
            return "$label payment_instrument requires id and type"
        }
        return null
    }

    private fun paymentInstrumentCrossCheck(
        l3Mandate: JsonObject,
        l2Payment: JsonObject?,
        label: String,
    ): String? {
        val l2Pi = (l2Payment?.get("payment_instrument") as? JsonObject) ?: return "$label L2 mandate missing authorized payment_instrument"
        val l3Pi = l3Mandate["payment_instrument"] as? JsonObject ?: return null
        if (l3Pi["id"]?.contentOrNull() != l2Pi["id"]?.contentOrNull() ||
            l3Pi["type"]?.contentOrNull() != l2Pi["type"]?.contentOrNull()
        ) {
            return "$label payment_instrument does not match L2 authorized value"
        }
        return null
    }

    private fun inferMode(resolvedDelegates: JsonArray): MandateMode? {
        var hasOpen = false
        var hasFinal = false
        for (item in resolvedDelegates) {
            val vct = (item as? JsonObject)?.get("vct")?.contentOrNull() ?: continue
            if (vct == Vct.CHECKOUT_OPEN || vct == Vct.PAYMENT_OPEN) hasOpen = true
            if (vct == Vct.CHECKOUT_FINAL || vct == Vct.PAYMENT_FINAL) hasFinal = true
        }
        if (hasOpen && hasFinal) return null
        return if (hasOpen) MandateMode.AUTONOMOUS else MandateMode.IMMEDIATE
    }

    private fun hasConstraint(
        mandate: JsonObject,
        type: String,
    ): Boolean =
        (mandate["constraints"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?.any { it["type"]?.contentOrNull() == type } ?: false

    private fun header(
        header: JsonObject,
        layer: String,
        expectedTyp: String,
    ): String? {
        val alg = header["alg"]?.contentOrNull()
        if (alg != Vct.ALG) return "$layer header alg must be ${Vct.ALG}, got '$alg'"
        val typ = header["typ"]?.contentOrNull()
        if (typ != expectedTyp) return "$layer header typ must be '$expectedTyp', got '$typ'"
        return null
    }

    private fun sdAlg(
        payload: JsonObject,
        layer: String,
    ): String? {
        val alg = payload["_sd_alg"]?.contentOrNull() ?: return null
        return if (alg != Vct.SD_ALG) "$layer _sd_alg must be ${Vct.SD_ALG}, got '$alg'" else null
    }

    private fun expired(
        exp: JsonElement?,
        now: Long,
        skew: Long,
    ): String? {
        val v = (exp as? JsonPrimitive)?.longOrNull ?: return null
        return if (now > v && now - v > skew) "expired at $v" else null
    }

    private fun future(
        iat: JsonElement?,
        now: Long,
        skew: Long,
    ): String? {
        val v = (iat as? JsonPrimitive)?.longOrNull ?: return null
        return if (v > now && v - now > skew) "is in the future: $v" else null
    }

    private fun audNonce(
        layer: String,
        payload: JsonObject,
        expectedAud: String?,
        expectedNonce: String?,
        performed: MutableList<String>,
        skipped: MutableList<String>,
    ): String? {
        val aud = payload["aud"]?.contentOrNull()
        if (expectedAud != null) {
            if (aud != expectedAud) return "$layer aud mismatch: expected '$expectedAud', got '$aud'"
            performed += "${layer}_aud"
        } else if (!aud.isNullOrEmpty()) {
            skipped += "${layer}_aud (no expected value provided)"
        }
        val nonce = payload["nonce"]?.contentOrNull()
        if (expectedNonce != null) {
            if (nonce != expectedNonce) return "$layer nonce mismatch: expected '$expectedNonce', got '$nonce'"
            performed += "${layer}_nonce"
        } else if (!nonce.isNullOrEmpty()) {
            skipped += "${layer}_nonce (no expected value provided)"
        }
        return null
    }

    private fun tag(label: String): String =
        label
            .lowercase()
            .replace(" ", "_")
            .replace("(", "")
            .replace(")", "")

    private fun fail(
        error: String,
        performed: List<String>,
    ): ChainVerificationResult = ChainVerificationResult(valid = false, errors = listOf(error), checksPerformed = performed)
}
