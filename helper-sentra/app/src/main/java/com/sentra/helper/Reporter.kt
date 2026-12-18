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

    enum class Action { BUMP_AND_ALERT, ALERT_ONLY, CANCEL_AND_QUIET, ALERT_STILL_DOWN, LISTENER_DOWN, ADMIN_OFF, PACKAGE_SUSPENDED }

    data class Decision(
        val action: Action,
        val title: String,
        val body: String,
        /** r36: machine-readable classification, assigned IN the producing branch. */
        val kind: Kind = Kind.OTHER,
        /** r36: primary structured reason ('' when the title/body already express it). */
        val reason: String = ""
    )

    /**
     * The production reporting decision. Rules, in priority order:
     *  1. postCheckUnknown / null snapshot → STATUS_UNKNOWN alert (never a success claim).
     *  2. Verified items exist:
     *     - a critical field affirmatively DOWN in the final snapshot → "partly verified
     *       (critical item down at final check)" + bump (item-level progress is real, the
     *       aggregate is not).
     *     - clean sweep AND affirmativelyHealthy → domain-scoped success ("settings + child
     *       app package state verified", or settings-only/package-only). NEVER a whole-app
     *       claim: the runtime is a separate, unverified axis (r51).
     *     - verified items but unaffirmed aggregate (unknowns already excluded upstream; here
     *       it means listener/admin not affirmatively up) → "partly verified", and only for
     *       the domains whose typed evidence is COMPLETE (r51).
     *  3. SUBMITTED_UNVERIFIED → "repair uncertain" alert; if a critical field is affirmatively
     *     down the title qualifies — with zero verified items "partly restored" is impossible,
     *     so the title stays honest ("repair uncertain").
     *  4. No submissions, known-unhealthy snapshot → still-disabled alert (refreshes warnings).
     *  5. No submissions, affirmatively healthy → cancel + quiet (neutral boot wording, r51).
     *  6. No submissions, unknown snapshot → status-unknown alert (never silent).
     */
    fun decide(finalized: EnforceOutcome, after: Health?): Decision {
        val d = decideInner(finalized, after)
        return d
    }

    /** r36: Kind/reason assigned IN the producing branches; classify only adds the
     *  independent suspension fact, deduplicated FACT-BY-FACT (r39) against the primary. */
    fun classify(finalized: EnforceOutcome, after: Health?, d: Decision): Pair<Kind, String> {
        val currentNo = after?.packageSuspensionTri == Enforcer.Tri.NO
        val episodeOpen = after != null && after.suspensionEpisode != "CLEAR"
        val suspensionFact = when {
            d.kind == Kind.SUSPENDED_CURRENT || d.kind == Kind.SUSPENSION_UNCONFIRMED -> ""
            currentNo -> "child app suspended (observed)"
            episodeOpen -> "suspension state unconfirmed"
            else -> ""
        }
        // r39: dedupe at FACT level — a primary reason listing a similar fact suppresses it.
        val primaryFacts = d.reason.split(" · ").map { it.trim().lowercase() }
        val extra = suspensionFact.takeUnless { it.isBlank() || primaryFacts.contains(it.lowercase()) } ?: ""
        val quals = (d.reason.split(" · ").filter { it.isNotBlank() } + listOfNotNull(extra.ifBlank { null }))
            .distinctBy { it.lowercase() }
        return d.kind to quals.joinToString(" · ")
    }

    /**
     * r50 (review 49 item 2): verified-count phrasing. BOTH domains are labeled so a
     * package-only verification can never read as "0 setting(s) verified" and a settings-only
     * one never inflates a bare total. Never called with zero verified items on arm 2.
     */
    private fun countsPhrase(settingsVerified: Int, packageVerified: Int): String = when {
        settingsVerified > 0 && packageVerified > 0 ->
            "$settingsVerified setting(s) + $packageVerified package op(s) verified"
        settingsVerified > 0 -> "$settingsVerified setting(s) verified"
        packageVerified > 0 -> "$packageVerified package op(s) verified"
        else -> "0 item(s) verified"
    }

    /** r50: short body suffix naming the failing DOMAIN(S) — package refusals are not settings. */
    private fun negativeShortPhrase(settingsNegative: Int, packageNegative: Int): String = when {
        settingsNegative > 0 && packageNegative > 0 ->
            "$settingsNegative setting write(s) + $packageNegative package op(s) failed/refused"
        settingsNegative > 0 -> "$settingsNegative failed/refused attempt(s)"
        packageNegative > 0 -> "$packageNegative package op(s) failed/refused"
        else -> ""
    }

    /** r50: persisted-log qualification — with the honesty suffix, domain-labeled. */
    private fun negativeFactPhrase(settingsNegative: Int, packageNegative: Int): String {
        val short = negativeShortPhrase(settingsNegative, packageNegative)
        return if (short.isBlank()) "" else "$short, effect not verified"
    }

    fun decideInner(finalized: EnforceOutcome, after: Health?): Decision {
        val criticalDown = after != null && !after.criticalHealthy
        // r14: secondary (listener) affirmatively down while the critical path is up is its
        // OWN honest state — not "unknown", not "healthy".
        val secondaryDown = after != null && after.criticalHealthy && !after.notifListenerOn
        // r17: KNOWN-inactive admin is an OBSERVED state, not unknown evidence. Only truly
        // unknown evidence (observationUnknown) forces the unknown diagnosis below.
        val adminObservedOff = after != null && after.criticalHealthy && !after.adminActive

        // 1. verification impossible — only genuine unknown evidence reaches here. A READABLE
        // snapshot with an observed-inactive admin must NOT claim unknown (r17).
        if (after == null || after.observationUnknown) {
            return Decision(Action.ALERT_ONLY, "Pinardin status unknown",
                "status could not be verified — open the dashboard to retry",
                Kind.STATUS_UNKNOWN, "")
        }
        // Defensive: postCheckUnknown without snapshot-unknown backing is still unverifiable.
        if (finalized.postCheckUnknown) {
            return Decision(Action.ALERT_ONLY, "Pinardin status unknown",
                "status could not be verified — open the dashboard to retry",
                Kind.STATUS_UNKNOWN, "")
        }

        // r25/r27: suspension reporting — DISTINCT cases, not one collapsed flag:
        //  OPEN_SUSPECTED  = affirmative NO observed (current or most recent solid evidence)
        //  OPEN_UNCONFIRMED= episode open but latest probe unavailable (do NOT assert current
        //                    suspension; say "unconfirmed")
        //  CLEAR           = affirmative YES or never-suspended.
        //  1|1 open WITH current NO → present tense; 1|1 open WITHOUT current NO (final probe
        //  unavailable or this-pass YES reversal) → unconfirmed; unconfirmed/root-less history
        //  → neutral wording ("suspension observed this pass; current state unverified" or
        //  "state unconfirmed"); NEVER "previous suspension" unless history-rooted 1|1 exists.
        val episodeName = after?.suspensionEpisode ?: "CLEAR"
        val finalSnapshot = after
        val currentNo = after?.packageSuspensionTri == Enforcer.Tri.NO
        // r33: current suspension CERTAINTY requires an affirmative final read (YES or NO).
        // A historical-cleared episode + unavailable final probe = aggregate health UNVERIFIED
        // (settings verified ≠ whole app verified). Drives the health-scoping below.
        val suspensionCertaintyUnknown = after != null &&
            after.packageSuspensionTri != Enforcer.Tri.YES &&
            after.packageSuspensionTri != Enforcer.Tri.NO
        val suspected = episodeName == "OPEN_SUSPECTED"
        val unconfirmed = episodeName == "OPEN_UNCONFIRMED"
        val packageSuspended = suspected || unconfirmed

        // 2. at least one item verified by final evidence
        if (finalized.verifiedItems.isNotEmpty()) {
            val unresolved = finalized.contradictedItems.size + finalized.unclassifiedItems.size
            // r47 (review 46): refused/failed attempts are NOT partition entries any more, so
            // they are accounted SEPARATELY here — a verified item next to a refusal can never
            // reach the clean-sweep guard below.
            val negativeCount = finalized.negativeAttempts.size
            // r49 (review 48 item 1): counts and "settings" titles ride SETTINGS evidence only.
            // A verified PACKAGE op proves nothing about the settings ledger.
            val settingsVerified = finalized.settingsVerified
            // r50 (review 49 item 2): the package count is the OTHER side of the verified set —
            // settings-only arithmetic reported "0 setting(s) verified" beside a verified
            // package op. Both sides are LABELED and never collapsed into one bare total.
            val packageVerified = finalized.packageVerified
            val verifiedWords = countsPhrase(settingsVerified, packageVerified)
            val negativeCountSettings = finalized.settingsNegativeCount
            val negativeCountPackage = finalized.packageNegativeCount
            // r51 (review 50 item 2): a title may only claim a domain it has COMPLETELY
            // verified. Completeness is typed evidence: something verified in the domain, no
            // contradiction/unresolved item there, no domain negative, and the domain's final
            // probe knew the state (settings affirmatively healthy / package tri affirmative).
            // A verified single item next to a contradicted listener is PARTIAL settings, not
            // "settings verified".
            val settingsDomainComplete = settingsVerified > 0 &&
                finalized.settingsContradicted == 0 && finalized.settingsUnclassified == 0 &&
                negativeCountSettings == 0 && after.settingsAffirmativelyHealthy
            val packageDomainComplete = packageVerified > 0 &&
                finalized.packageContradicted == 0 && finalized.packageUnclassified == 0 &&
                negativeCountPackage == 0 && after.packageSuspensionTri == Enforcer.Tri.YES
            val negativeShort = negativeShortPhrase(negativeCountSettings, negativeCountPackage)
            // r37: unresolved count is INDEPENDENT evidence — always appended when >0,
            // whichever primary diagnosis wins.
            val unresolvedFact = if (unresolved > 0) "$unresolved unresolved item(s)" else ""
            val negativeFact = negativeFactPhrase(negativeCountSettings, negativeCountPackage)
            val unresolvedSuffix = (if (unresolved > 0) " · $unresolved unresolved" else "") +
                (if (negativeShort.isNotBlank()) " · $negativeShort" else "")
            val negativeSuffix = if (negativeShort.isNotBlank()) " · $negativeShort" else ""
            // r50: a restoration claim requires SETTINGS evidence; a package-only verification
            // gets package-scoped wording instead of borrowing the settings headline.
            // r51 (review 50 item 1/2): every partial title is scoped to the domains that were
            // verified AND completely so. A mixed pass names both domains instead of the
            // whole app; a domain with outstanding evidence is "partly verified".
            fun scopedTitle(why: String): String = when {
                settingsVerified > 0 && packageVerified > 0 -> when {
                    settingsDomainComplete && packageDomainComplete ->
                        "Pinardin settings + child app package state verified ($why)"
                    settingsDomainComplete ->
                        "Pinardin settings verified, but the child app package state is only " +
                            "partly verified ($why)"
                    packageDomainComplete ->
                        "Pinardin child app package state verified, but settings are only " +
                            "partly verified ($why)"
                    else -> "Pinardin settings + child app package state partly verified ($why)"
                }
                settingsVerified > 0 ->
                    if (settingsDomainComplete) "Pinardin settings verified ($why)"
                    else "Pinardin settings partly verified ($why)"
                packageVerified > 0 ->
                    if (packageDomainComplete) "Pinardin child app package state verified ($why)"
                    else "Pinardin child app package state partly verified ($why)"
                else -> "Pinardin partly restored ($why)"
            }
            return when {
                criticalDown -> Decision(Action.BUMP_AND_ALERT,
                    scopedTitle("critical item down at final check"),
                    "$verifiedWords · a critical item is down at the final check" + unresolvedSuffix,
                    Kind.PARTIAL,
                    listOfNotNull("a critical item is down at the final check", unresolvedFact, negativeFact)
                        .filter { it.isNotBlank() }.distinct().joinToString(" · "))
                // r32: present-tense suspension ONLY on an affirmative final NO; everything
                // else open is neutral/unconfirmed.
                currentNo -> Decision(Action.BUMP_AND_ALERT,
                    scopedTitle("child app suspended"),
                    "$verifiedWords · child app is suspended" + unresolvedSuffix,
                    Kind.PARTIAL,
                    listOfNotNull("child app suspended (observed)", unresolvedFact, negativeFact)
                        .filter { it.isNotBlank() }.distinct().joinToString(" · "))
                packageSuspended -> Decision(Action.BUMP_AND_ALERT,
                    scopedTitle("suspension state unconfirmed"),
                    "$verifiedWords · suspension state could not be re-verified" + unresolvedSuffix,
                    Kind.PARTIAL,
                    listOfNotNull("suspension state unconfirmed", unresolvedFact, negativeFact)
                        .filter { it.isNotBlank() }.distinct().joinToString(" · "))
                secondaryDown -> Decision(Action.BUMP_AND_ALERT,
                    scopedTitle("listener off at final check"),
                    "$verifiedWords · notification listener off at final check" + unresolvedSuffix,
                    Kind.PARTIAL,
                    listOfNotNull("notification listener off at the final check", unresolvedFact, negativeFact)
                        .filter { it.isNotBlank() }.distinct().joinToString(" · "))
                adminObservedOff -> Decision(Action.BUMP_AND_ALERT,
                    scopedTitle("device admin off"),
                    "$verifiedWords · device-admin is inactive" + unresolvedSuffix,
                    Kind.PARTIAL,
                    listOfNotNull("device-admin inactive (observed)", unresolvedFact, negativeFact)
                        .filter { it.isNotBlank() }.distinct().joinToString(" · "))
                // r33/r39: historic-CLEAR + unavailable final suspension probe → aggregate
                // claim scoped to WHAT WAS VERIFIED; unresolved accounting in the BODY too.
                suspensionCertaintyUnknown -> Decision(Action.BUMP_AND_ALERT,
                    scopedTitle("overall status unconfirmed"),
                    "$verifiedWords · suspension state could not be re-verified" + unresolvedSuffix,
                    if (settingsDomainComplete && packageVerified == 0) Kind.SETTINGS_ONLY_VERIFIED
                    else Kind.PARTIAL,
                    listOfNotNull("suspension state could not be re-verified", unresolvedFact, negativeFact)
                        .filter { it.isNotBlank() }.distinct().joinToString(" · "))
                // r38 CLEAN-SWEEP GUARD: affirmative health + ZERO contradicted/unclassified
                // items and no refused/failed attempt — a mixed pass can NEVER wear
                // unqualified full-restoration wording.
                after.affirmativelyHealthy && unresolved == 0 && negativeCount == 0 ->
                    Decision(Action.BUMP_AND_ALERT,
                        when {
                            // r50: both domains verified → scoped both-domain claim.
                            // r51: never the whole app — the runtime was not verified.
                            settingsVerified > 0 && packageVerified > 0 ->
                                "Pinardin settings + child app package state verified"
                            settingsVerified > 0 -> "Pinardin settings restored (verified)"
                            else -> "Pinardin child app package state verified"
                        },
                        verifiedWords,
                        Kind.FIXED_VERIFIED, "")
                // Otherwise-healthy MIXED (e.g. accepted request with contradictory readback):
                // explicit PARTIAL with both counts, never a full-success banner.
                after.affirmativelyHealthy && unresolved > 0 -> Decision(Action.BUMP_AND_ALERT,
                    scopedTitle("some items unresolved"),
                    "$verifiedWords · $unresolved unresolved" + negativeSuffix,
                    Kind.PARTIAL,
                    listOfNotNull(unresolvedFact, negativeFact)
                        .filter { it.isNotBlank() }.distinct().joinToString(" · "))
                // r47: nothing unresolved but a refused/failed attempt — still never a
                // full-restoration banner. r49: keep this arm (and the negative wording) even
                // when PACKAGE ops were accepted/verified, and dedupe the negative fact: the
                // qualification carries it ONCE, without a second "effect ... not verified".
                // r50: when the shortfall is PACKAGE-only the title names that domain and does
                // NOT demote fully verified settings to "partly restored".
                after.affirmativelyHealthy && negativeCount > 0 -> Decision(Action.BUMP_AND_ALERT,
                    when {
                        // Settings verified AND a settings write failed → settings-scoped.
                        settingsVerified > 0 && negativeCountSettings > 0 ->
                            "Pinardin settings partly verified (attempt failed or refused)"
                        // Fully verified settings, package-only shortfall → name that domain;
                        // r51: torn package evidence makes it only PARTLY verified.
                        settingsVerified > 0 && packageVerified > 0 ->
                            "Pinardin settings verified, but the child app package state is " +
                                "only partly verified (attempt failed or refused)"
                        settingsVerified > 0 ->
                            "Pinardin settings verified, but the child app package attempt " +
                                "failed or refused"
                        // r51: the package domain decides its own completeness — a verified
                        // un-suspend next to REFUSED SETTINGS is still a complete package
                        // pass ("attempt failed or refused" names the settings refusals).
                        packageVerified > 0 -> if (packageDomainComplete)
                            "Pinardin child app package state verified (attempt failed or refused)"
                        else
                            "Pinardin child app package state partly verified " +
                                "(attempt failed or refused)"
                        else -> "Pinardin child app package state verified (attempt failed or refused)"
                    },
                    "$verifiedWords" + negativeSuffix + " · its effect is not verified",
                    Kind.PARTIAL,
                    listOfNotNull(negativeFact)
                        .filter { it.isNotBlank() }.distinct().joinToString(" · "))
                else -> Decision(Action.BUMP_AND_ALERT, "Pinardin partly restored",
                    "$verifiedWords · secondary checks pending",
                    Kind.PARTIAL,
                    listOfNotNull("secondary checks pending", unresolvedFact, negativeFact)
                        .filter { it.isNotBlank() }.distinct().joinToString(" · "))
            }
        }

        // 3. submissions exist but none verified
        if (finalized.changed.isNotEmpty()) {
            return when {
                criticalDown -> Decision(Action.ALERT_ONLY,
                    "Pinardin repair uncertain (critical item down at final check)",
                    "changes submitted but unverified — check the dashboard",
                    Kind.SUBMITTED_INCONCLUSIVE, "a critical item is down at the final check")
                // r32: present-tense only with affirmative final NO; otherwise neutral.
                currentNo -> Decision(Action.ALERT_ONLY,
                    "Pinardin repair uncertain (child app suspended)",
                    "changes submitted but unverified — child app is suspended",
                    Kind.SUBMITTED_INCONCLUSIVE, "child app suspended (observed)")
                packageSuspended -> Decision(Action.ALERT_ONLY,
                    "Pinardin repair uncertain (suspension state unconfirmed)",
                    "changes submitted but unverified — suspension state could not be re-verified",
                    Kind.SUBMITTED_INCONCLUSIVE, "suspension state unconfirmed")
                secondaryDown -> Decision(Action.ALERT_ONLY,
                    "Pinardin repair uncertain (listener off at final check)",
                    "changes submitted but unverified — check the dashboard",
                    Kind.SUBMITTED_INCONCLUSIVE, "notification listener off at the final check")
                adminObservedOff -> Decision(Action.ALERT_ONLY,
                    "Pinardin repair uncertain (device admin off)",
                    "changes submitted but unverified — device-admin is inactive",
                    Kind.SUBMITTED_INCONCLUSIVE, "device-admin inactive (observed)")
                else -> Decision(Action.ALERT_ONLY, "Pinardin repair uncertain",
                    "changes submitted but unverified — check the dashboard",
                    Kind.SUBMITTED_INCONCLUSIVE, "")
            }
        }

        // 4. no submissions, affirmed-down field — title SCOPED to the observed protection
        //     (r17): master-only failure doesn't disable the whole app.
        if (criticalDown) {
            val which = when {
                !after.a11yServiceOn && after.serviceTriState == false -> "accessibility service"
                after.masterTriState == false -> "accessibility master switch"
                after.componentTriState == Enforcer.Tri.NO -> "service component"
                else -> "a required protection"
            }
            return Decision(Action.ALERT_STILL_DOWN, "Pinardin protection off",
                "$which is off — check the dashboard", Kind.PROTECTION_OFF,
                // r42: the SPECIFIC protection must survive in the persisted summary.
                "$which off (observed at final check)")
        }
        // r16: listener-only failure gets its OWN diagnosis — the whole app is NOT disabled.
        if (secondaryDown) {
            return Decision(Action.LISTENER_DOWN, "Pinardin listener needs attention",
                "the notification listener is off — check the dashboard",
                Kind.LISTENER_OFF, "")
        }
        // r17: known-inactive admin (everything else healthy) is its OWN observed state too.
        if (adminObservedOff) {
            return Decision(Action.ADMIN_OFF, "Pinardin device-admin inactive",
                "the device-admin component is off — check the dashboard",
                Kind.ADMIN_OFF, "")
        }
        // r25: OBSERVED child suspension — its own no-submission diagnosis; healthy settings
        // snapshot is NOT proof the suspension cleared. r26: UNCONFIRMED (follow-up probe
        // unavailable) states the situation WITHOUT re-asserting suspension.
        if (packageSuspended) {
            // r32: PACKAGE_SUSPENDED (present tense) only on affirmative final NO; otherwise
            // a neutral unconfirmed alert. Bodies never mention "previous suspension".
            return if (currentNo) Decision(Action.PACKAGE_SUSPENDED, "Pinardin child app suspended",
                "the child app is suspended — check the dashboard",
                Kind.SUSPENDED_CURRENT, "")
            else Decision(Action.ALERT_ONLY, "Pinardin status unknown (suspension state unconfirmed)",
                "suspension state could not be re-verified — check the dashboard",
                Kind.SUSPENSION_UNCONFIRMED, "") // r40: headline already says it — no repeat
        }

        // 5. no submissions, affirmatively healthy
        if (after.affirmativelyHealthy) {
            // r43/A2-residual: a refusal/failure attempt in THIS pass's history means the
            // quiet-cancel arm may NOT silently swallow it as a routine healthy check.
            if (finalized.negativeAttempts.isNotEmpty()) {
                // r44b (audit replay): domain-agnostic wording — settings refusals triggered
                // this arm too, so 'package attempt' misattributed the diagnosis.
                // r47 (review 46): the headline is scoped to SETTINGS. These negatives are
                // settings writes; the runtime fact stays unverified on this arm, so an
                // unqualified "Pinardin healthy" claimed more than was observed. "not applied"
                // also over-claimed for a thrown exception (the shadow write may have landed).
                // r49: only claim the settings scope when a SETTINGS attempt actually failed —
                // a package-only refusal says nothing about the settings ledger.
                // r50: a package-only refusal gets its own neutral headline with NO whole-app
                // health claim at all.
                val settingsNegative = finalized.settingsNegativeCount
                val packageNegative = finalized.packageNegativeCount
                return Decision(Action.ALERT_ONLY,
                    if (settingsNegative > 0) "Pinardin settings healthy, but an attempt failed or was refused"
                    else "Pinardin child app package attempt failed or refused — settings untouched",
                    when {
                        settingsNegative > 0 && packageNegative > 0 ->
                            "settings and package attempts this pass failed or were refused — " +
                                "their effects are NOT verified; check the dashboard"
                        settingsNegative > 0 ->
                            "a settings attempt this pass failed or was refused — its effect is " +
                                "NOT verified; check the dashboard"
                        else ->
                            "a package attempt this pass failed or was refused — its effect is " +
                                "NOT verified; check the dashboard"
                    },
                    Kind.NEGATIVE_ATTEMPTS_REVIEW,
                    negativeFactPhrase(settingsNegative, packageNegative))
            }
            // r33: healthy-CANCEL also requires a certain suspension read.
            if (suspensionCertaintyUnknown) {
                return Decision(Action.ALERT_ONLY, "Pinardin settings verified (overall status unconfirmed)",
                    "suspension state could not be re-verified — check the dashboard",
                    Kind.SETTINGS_ONLY_VERIFIED, "suspension state could not be re-verified")
            }
            return Decision(Action.CANCEL_AND_QUIET, "Pinardin quiet", "",
                Kind.OK_HEALTHY, "")
        }

        // 6. no submissions, snapshot readable but unknown evidence.
        return Decision(Action.ALERT_ONLY, "Pinardin status unknown",
            "some readings unverified — open the dashboard to retry",
            Kind.STATUS_UNKNOWN, "")
    }

    /**
     * r14: FREEZE the decision into an immutable, carried-with-the-pass report. Once frozen,
     * no later re-probe can change the words any surface shows for this pass.
     */
    /**
     * r32/r34: THE frozen report carries a STRUCTURED classification + suspension
     * qualification. Consumers (summary/formatter) use these fields, never title substrings.
     */
    /** r34: machine-readable report classification for the summary formatter. */
    enum class Kind {
        OK_HEALTHY, FIXED_VERIFIED, SETTINGS_ONLY_VERIFIED, PARTIAL, SUSPENDED_CURRENT,
        SUSPENSION_UNCONFIRMED, SUBMITTED_INCONCLUSIVE, STATUS_UNKNOWN, PROTECTION_OFF,
        LISTENER_OFF, ADMIN_OFF,

        /** r44b: negative attempt(s) on an otherwise-healthy pass — non-quiet review alert. */
        NEGATIVE_ATTEMPTS_REVIEW,

        OTHER
    }

    // ---- P0-01: typed evidence axes. Every surface can name WHICH KIND of claim a sentence
    // makes — configuration evidence, package state, launch outcome, or runtime protection —
    // so a "settings verified" fact can never be worn as "the child app is running".

    enum class ClaimType { CONFIGURATION, PACKAGE_STATE, LAUNCH_OUTCOME, RUNTIME_PROTECTION }

    data class ScopedFact(val type: ClaimType, val text: String)

    /**
     * P0-01: the frozen report carries the four evidence axes explicitly. RUNTIME_PROTECTION
     * is ALWAYS unverified here: no legitimate fresh signal about the child app's live
     * operation exists in this helper, and none is manufactured.
     */
    fun scopeFacts(finalized: EnforceOutcome, after: Health?): List<ScopedFact> = listOf(
        ScopedFact(ClaimType.CONFIGURATION, when {
            // r49 (review 48 item 1): SETTINGS-domain counts only. Package ops no longer
            // masquerade as settings submissions/verifications.
            finalized.settingsVerified > 0 ->
                "${finalized.settingsVerified} setting item(s) verified against the final check"
            finalized.settingsAccepted > 0 ->
                "settings submitted, not verified against a final check"
            // r48 (review 47 item 3): "no settings changed" asserted continuity for a pass whose
            // write was REFUSED — and for one that was applied-then-threw (the shadow write may
            // have landed). Only a pass that attempted nothing may claim it.
            // r50 (review 49 item 1): consume the SETTINGS-only negative count — a refused
            // PACKAGE op is not evidence about the settings ledger and used to flip this fact.
            finalized.settingsNegativeCount > 0 ->
                "no accepted settings submission recorded; attempted effect unverified"
            // r54-b (review 52 M11): ATTRIBUTION-ONLY. A no-write pass does not claim the
            // master did not flip elsewhere (a replay had 0→1 with this exact fact frozen);
            // it only says THIS pass submitted nothing.
            else -> "no settings submission by this pass"
        }),
        ScopedFact(ClaimType.PACKAGE_STATE, when (after?.packageSuspensionTri) {
            Enforcer.Tri.NO -> "child app package suspended (observed at final check)"
            Enforcer.Tri.YES -> "child app package suspension cleared (observed at final check)"
            else -> "child app package state unverified (no fresh reading)"
        }),
        ScopedFact(ClaimType.LAUNCH_OUTCOME, if (finalized.launchOutcome.isBlank())
            "no child launch requested this pass" else finalized.launchOutcome),
        ScopedFact(ClaimType.RUNTIME_PROTECTION,
            "child app runtime protection unverified (no fresh legitimate signal)")
    )

    data class PassReport(
        val action: Action,
        val title: String,
        val body: String,
        /** machine-readable classification for summary formatting. */
        val kind: Kind = Kind.OTHER,
        /** why-qualifier text for the persisted log ('' = none). */
        val qualification: String = "",
        /** P0-01: scoped evidence facts, one per axis, frozen with the pass. */
        val facts: List<ScopedFact> = emptyList(),
        /** r50: frozen, domain-labeled verified count wording ('' = none derived). */
        val counts: String = "",
        /** r50: the boot-log line frozen with the report — boot re-derives NOTHING. */
        val bootLine: String = "",
        /** P0-04: the pass identity this report belongs to (0 = not pass-bound). */
        val passId: Long = 0L,
        /** P0-04: the outcome record could not be committed — never claim it was saved. */
        val saved: Boolean = true,
        /** r62-B (I6): persistence was readable but the durability barrier stayed unconfirmed. */
        val durabilityUnconfirmed: Boolean = false
    )

    fun freeze(finalized: EnforceOutcome, after: Health?, passId: Long = 0L): PassReport {
        val d = decide(finalized, after)
        val (kind, qualification) = classify(finalized, after, d)
        // r50: the counts and the boot line are FROZEN here — boot consumes this wording
        // instead of re-deriving a whole-pass count from the outcome.
        val settingsVerified = finalized.settingsVerified
        val packageVerified = finalized.packageVerified
        val counts = countsPhrase(settingsVerified, packageVerified)
        val bootLine = when (d.action) {
            Action.BUMP_AND_ALERT -> "boot: ${d.title} ($counts)"
            // r51 (review 50 item 1): a quiet pass was not "healthy" — the runtime launch is a
            // separate, unverified axis. r53 (review 51 item 1): it is not "nothing changed"
            // either — CANCEL_AND_QUIET only proves no tracked repair was accepted/refused,
            // while the pass still submits policy requests (uninstall-block harden) and may
            // launch the child. Claim only that the check ran; carry the launch evidence when
            // one was attempted.
            Action.CANCEL_AND_QUIET ->
                if (finalized.launchOutcome.isBlank()) "boot check done"
                else "boot check done (${finalized.launchOutcome})"
            else -> "boot: ${d.title}"
        }
        return PassReport(d.action, d.title, d.body, kind, qualification,
            scopeFacts(finalized, after), counts, bootLine, passId)
    }
}
