package com.sentra.helper

/**
 * R13: THE single exhaustive reporting decision. Every surface (notification dispatch,
 * cancellation, manual toast, boot log, event-log summary) MUST call these functions —
 * no local title overrides, no overlapping when-branches.
 *
 * Inputs are the finalized outcome (with per-item partitions) and the post-pass snapshot.
 * The decision is total: every (outcome, after) pair maps to exactly one
 * [ReportingDecision.Action], one title and one body.
 */
object Reporter {

    enum class Action { BUMP_AND_ALERT, ALERT_ONLY, CANCEL_AND_QUIET, ALERT_STILL_DOWN, LISTENER_DOWN }

    data class Decision(val action: Action, val title: String, val body: String)

    /**
     * The production reporting decision. Rules, in priority order:
     *  1. postCheckUnknown / null snapshot → STATUS_UNKNOWN alert (never a success claim).
     *  2. Verified items exist:
     *     - a critical field affirmatively DOWN in the final snapshot → "partly restored
     *       (critical item still down)" + bump (item-level progress is real, aggregate isn't).
     *     - clean sweep AND affirmativelyHealthy → "restored (verified)" + bump + cancel.
     *     - verified items but unaffirmed aggregate (unknowns already excluded upstream; here
     *       it means listener/admin not affirmatively up) → "partly restored".
     *  3. SUBMITTED_UNVERIFIED → "repair uncertain" alert; if a critical field is affirmatively
     *     down the title qualifies — with zero verified items "partly restored" is impossible,
     *     so the title stays honest ("repair uncertain").
     *  4. No submissions, known-unhealthy snapshot → still-disabled alert (refreshes warnings).
     *  5. No submissions, affirmatively healthy → cancel + quiet.
     *  6. No submissions, unknown snapshot → status-unknown alert (never silent).
     */
    fun decide(finalized: EnforceOutcome, after: Health?): Decision {
        val criticalDown = after != null && !after.criticalHealthy
        // r14: secondary (listener) affirmatively down while the critical path is up is its
        // OWN honest state — not "unknown", not "healthy".
        val secondaryDown = after != null && after.criticalHealthy && !after.notifListenerOn

        // 1. verification impossible. Cause-neutral wording: "probes failed" would assert a
        //     probe ran and failed — crashes/manifest-defaults may never have probed (r16).
        if (finalized.postCheckUnknown || after == null) {
            return Decision(Action.ALERT_ONLY, "Pinardin status unknown",
                "status could not be verified — open the dashboard to retry")
        }

        // 2. at least one item verified by final evidence
        if (finalized.verifiedItems.isNotEmpty()) {
            val unresolved = finalized.contradictedItems.size + finalized.unclassifiedItems.size
            return when {
                criticalDown -> Decision(Action.BUMP_AND_ALERT,
                    "Pinardin partly restored (critical item still down)",
                    "${finalized.verifiedCount} verified item(s) · a critical item is still down")
                unresolved > 0 -> Decision(Action.BUMP_AND_ALERT,
                    "Pinardin partly restored (some items unresolved)",
                    "${finalized.verifiedCount} verified · $unresolved unresolved")
                secondaryDown -> Decision(Action.BUMP_AND_ALERT,
                    "Pinardin partly restored (listener still off)",
                    "${finalized.verifiedCount} verified · notification listener still off")
                after.affirmativelyHealthy -> Decision(Action.BUMP_AND_ALERT,
                    "Pinardin restored (verified)",
                    "${finalized.verifiedCount} verified repair(s)")
                else -> Decision(Action.BUMP_AND_ALERT, "Pinardin partly restored",
                    "${finalized.verifiedCount} verified · secondary checks pending")
            }
        }

        // 3. submissions exist but none verified
        if (finalized.changed.isNotEmpty()) {
            return if (criticalDown) Decision(Action.ALERT_ONLY,
                "Pinardin repair uncertain (critical item still down)",
                "changes submitted but unverified — check the dashboard")
            else if (secondaryDown) Decision(Action.ALERT_ONLY,
                "Pinardin repair uncertain (listener still off)",
                "changes submitted but unverified — check the dashboard")
            else Decision(Action.ALERT_ONLY, "Pinardin repair uncertain",
                "changes submitted but unverified — check the dashboard")
        }

        // 4. no submissions, affirmed-down field
        if (criticalDown) {
            return Decision(Action.ALERT_STILL_DOWN, "Pinardin still disabled",
                "a required protection is off — check the dashboard")
        }
        // r16: listener-only failure gets its OWN diagnosis — the whole app is NOT disabled;
        // notification destination matches the text (opens accessibility/notification-listen
        // settings, not the generic dashboard tap-through).
        if (secondaryDown) {
            return Decision(Action.LISTENER_DOWN, "Pinardin listener needs attention",
                "the notification listener is off — open Settings to re-enable it")
        }

        // 5. no submissions, affirmatively healthy
        if (after.affirmativelyHealthy) {
            return Decision(Action.CANCEL_AND_QUIET, "Pinardin quiet", "")
        }

        // 6. no submissions, snapshot readable but unknown evidence.
        return Decision(Action.ALERT_ONLY, "Pinardin status unknown",
            "some readings unverified — open the dashboard to retry")
    }

    /**
     * r14: FREEZE the decision into an immutable, carried-with-the-pass report. Once frozen,
     * no later re-probe can change the words any surface shows for this pass.
     */
    data class PassReport(val action: Action, val title: String, val body: String)

    fun freeze(finalized: EnforceOutcome, after: Health?): PassReport {
        val d = decide(finalized, after)
        return PassReport(d.action, d.title, d.body)
    }
}
