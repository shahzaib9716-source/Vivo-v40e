package com.sentra.helper

/**
 * Per-item evidence reconciliation.
 *
 * P0-03: submissions are reconciled by STABLE OPERATION ID ([OpId]), minted at the moment the
 * side effect is issued (Enforcer settings writes / Reviver package operations) and carried in
 * [EnforceOutcome.ops]. The legacy English-prefix classifier is retired from production: only
 * a deprecated shim kept for old pure-JVM tests still consults entry wording, and every NEW
 * op requires extending [OpId] — the exhaustive `when` below then fails to compile until the
 * mapping is decided explicitly.
 *
 * Verified-repair accounting (unchanged):
 *  - item verified    ⇔ the FINAL snapshot's tri-state for THAT op's target affirms the write
 *                       (a fresh matching observation; never an immediate readback);
 *  - item contradicted⇔ fresh affirmative disagreement → removed from verified, no credit;
 *  - item unresolved  ⇔ missing / stale / ambiguous / unreadable observation → no credit,
 *                       listed with its attempt preserved.
 *
 * SUSPENSION CONVENTION (documented, tested in both directions): Health.packageSuspensionTri
 * is INVERTED relative to our repair intent — Tri.YES means the child is NOT suspended
 * (i.e. an un-suspend repair reached its goal), Tri.NO means affirmatively still suspended
 * (contradiction). Null / non-affirmative ⇒ unresolved, never a guess.
 */
object ItemVerifier {

    /** Stable operation IDs. Exhaustive; adding one forces updating [typedReconcile]. */
    enum class OpId {
        /** Settings.Secure.ACCESSIBILITY_ENABLED master-switch write. */
        MASTER_A11Y_SWITCH,

        /** ENABLED_ACCESSIBILITY_SERVICES ledger merge for Pinardin's service. */
        A11Y_SERVICE_LEDGER,

        /** enabled_notification_listeners ledger merge for Pinardin's listener. */
        NOTIF_LISTENER_LEDGER,

        /** DPM.setApplicationHidden(pkg,false) un-hide operation. */
        PACKAGE_UNHIDE,

        /** DPM.setPackagesSuspended(pkg,false) un-suspend operation. */
        PACKAGE_UNSUSPEND,

        /** Non-repair maintenance entry with no own final observation (always unresolved). */
        MAINTENANCE_UNTYPED
    }

    /** Evidence DOMAIN of an operation — what a claim about it is actually about. */
    enum class Domain { SETTINGS, PACKAGE }

    /** One issued submission: stable ID + human-readable attempt label for every surface. */
    data class Attempt(val opId: OpId, val label: String) {
        /** Compatibility alias used where pass consumers speak of "changed" entries. */
        val text: String get() = label
    }

    /** One reconciled item set: the final evidence partitions (by attempt label). */
    data class Reconciled(
        val verified: List<String>,
        val contradicted: List<String>,
        val unverified: List<String>,
        /** Typed mirror of the partitions — the ONLY source for domain-scoped counts. */
        val verifiedOps: List<Attempt> = emptyList(),
        val contradictedOps: List<Attempt> = emptyList(),
        val unverifiedOps: List<Attempt> = emptyList()
    ) {
        /** Only verified items may increment the fix counter or announce restoration. */
        val hasVerified: Boolean get() = verified.isNotEmpty()

        /**
         * r49: SETTINGS-domain accounting carried with the reconciliation. A PACKAGE op is not
         * a settings submission — "settings verified/submitted" must ride these counts only.
         */
        val settingsAccepted: Int
            get() = (verifiedOps + contradictedOps + unverifiedOps)
                .count { it.opId.domain == Domain.SETTINGS }

        val settingsVerified: Int
            get() = verifiedOps.count { it.opId.domain == Domain.SETTINGS }
    }

    /**
     * FINAL-evidence mapping per operation type. Returns:
     *  true  → the fresh observation AFFIRMS the intended state (verified);
     *  false → the fresh observation affirmatively DISAGREES (contradicted);
     *  null  → observation missing/stale/ambiguous/unavailable (unresolved).
     */
    private fun finalEvidenceFor(opId: OpId, after: Health?): Boolean? {
        if (after == null || after.observationUnknown) return null // snapshot cannot arbitrate ANY op
        return when (opId) {
            OpId.MASTER_A11Y_SWITCH -> after.masterTriState
            OpId.A11Y_SERVICE_LEDGER -> after.serviceTriState
            OpId.NOTIF_LISTENER_LEDGER -> after.listenerTriState
            // SUSPENSION INVERSION: Tri.YES == NOT suspended ⇒ the un-suspend intent held.
            OpId.PACKAGE_UNSUSPEND -> when (after.packageSuspensionTri) {
                Enforcer.Tri.YES -> true
                Enforcer.Tri.NO -> false
                else -> null
            }
            // The hidden/unhidden package state has no legitimate fresh reader in Health:
            // report the attempt as unresolved instead of manufacturing evidence.
            OpId.PACKAGE_UNHIDE -> null

            // Maintenance records are kept visible but never arbitrated by any snapshot.
            OpId.MAINTENANCE_UNTYPED -> null
        }
    }

    /**
     * Partition every issued attempt by its OWN final observation. Aggregates never leak in:
     * each attempt is judged only by [finalEvidenceFor]'s per-target tri-state.
     */
    fun typedReconcile(attempts: List<Attempt>, after: Health?): Reconciled {
        val verified = mutableListOf<String>()
        val contradicted = mutableListOf<String>()
        val unverified = mutableListOf<String>()
        val verifiedOps = mutableListOf<Attempt>()
        val contradictedOps = mutableListOf<Attempt>()
        val unverifiedOps = mutableListOf<Attempt>()
        for (attempt in attempts) {
            when (val final = finalEvidenceFor(attempt.opId, after)) {
                true -> { verified += attempt.label; verifiedOps += attempt }
                false -> { contradicted += attempt.label; contradictedOps += attempt }
                null -> { unverified += attempt.label; unverifiedOps += attempt }
            }
        }
        return Reconciled(verified, contradicted, unverified,
            verifiedOps, contradictedOps, unverifiedOps)
    }

    /*
     * DEPRECATED string classifier — used only by legacy pure-JVM tests that predate stable
     * op IDs. Production passes via [typedReconcile] on EnforceOutcome.ops. Do not extend.
     */
    @Deprecated("P0-03: use typedReconcile with stable OpIds carried in EnforceOutcome.ops")
    fun reconcile(changed: List<String>, after: Health?): Reconciled {
        val legacyAttempts = changed.map(::classifyLegacy)
        return typedReconcile(legacyAttempts, after)
    }

    private fun classifyLegacy(entry: String): Attempt = when {
        // The OLD matcher recognised exactly these prefixes; everything else was unresolved.
        entry.startsWith("a11y service") -> Attempt(OpId.A11Y_SERVICE_LEDGER, entry)
        entry.startsWith("notification listener") -> Attempt(OpId.NOTIF_LISTENER_LEDGER, entry)
        entry.startsWith("accessibility master") -> Attempt(OpId.MASTER_A11Y_SWITCH, entry)
        else -> Attempt(OpId.MAINTENANCE_UNTYPED, entry)
    }
}

/**
 * r49: SETTINGS ops feed CONFIGURATION claims, PACKAGE ops only PACKAGE_STATE ones. Top-level so
 * both the verifier and every pass consumer read the SAME mapping.
 */
val ItemVerifier.OpId.domain: ItemVerifier.Domain
    get() = when (this) {
        ItemVerifier.OpId.MASTER_A11Y_SWITCH, ItemVerifier.OpId.A11Y_SERVICE_LEDGER,
        ItemVerifier.OpId.NOTIF_LISTENER_LEDGER, ItemVerifier.OpId.MAINTENANCE_UNTYPED ->
            ItemVerifier.Domain.SETTINGS
        ItemVerifier.OpId.PACKAGE_UNHIDE, ItemVerifier.OpId.PACKAGE_UNSUSPEND ->
            ItemVerifier.Domain.PACKAGE
    }
