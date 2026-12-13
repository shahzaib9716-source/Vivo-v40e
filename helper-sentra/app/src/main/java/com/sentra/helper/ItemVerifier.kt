package com.sentra.helper

/**
 * Per-item evidence reconciliation (r10 fix for the "aggregate criticalHealthy certifies
 * contradicted listener" bug).
 *
 * Each submitted item claims exactly one Pinardin piece. Its verdict is decided by the FINAL
 * post-pass snapshot's own tri-state for THAT field — never by the aggregate criticalHealthy,
 * which famously excludes notifListenerOn (the r10-reported contradiction).
 *
 * Verified-repair accounting:
 *  - item counted as verified  ⇔ its final tri-state AFFIRMATIVELY agrees with the write;
 *  - item contradicted         ⇔ final tri-state affirmatively disagrees → listed as blocked,
 *                                removed from verified, never counter-credited;
 *  - item unknown              ⇔ final snapshot could not read it (or overall unknown) →
 *                                listed as unverified, never counter-credited.
 */
object ItemVerifier {

    /** One reconciled item: the human label plus its finalized evidence class. */
    data class Reconciled(
        val verified: List<String>,
        val contradicted: List<String>,
        val unverified: List<String>
    ) {
        /** Only verified items may increment the fix counter or announce restoration. */
        val hasVerified: Boolean get() = verified.isNotEmpty()
    }

    /**
     * Map each submitted `changed` entry onto its final-snapshot tri-state and partition.
     * Entry naming convention (owned by Enforcer): entries start with the field label
     * ("a11y service ", "notification listener ", "accessibility master ").
     */
    fun reconcile(changed: List<String>, after: Health?): Reconciled {
        if (after == null || after.observationUnknown) {
            // The snapshot cannot arbitrate ANY item this pass — everything stays unverified.
            return Reconciled(emptyList(), emptyList(), changed.toList())
        }
        val verified = mutableListOf<String>()
        val contradicted = mutableListOf<String>()
        val unverified = mutableListOf<String>()
        for (entry in changed) {
            val final: Boolean? = when {
                entry.startsWith("a11y service") -> after.serviceTriState
                entry.startsWith("notification listener") -> after.listenerTriState
                entry.startsWith("accessibility master") -> after.masterTriState
                else -> null
            }
            when (final) {
                true -> verified += entry
                false -> contradicted += entry
                null -> unverified += entry
            }
        }
        return Reconciled(verified, contradicted, unverified)
    }
}
