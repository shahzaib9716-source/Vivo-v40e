package com.sentra.helper

import org.junit.Assert
import org.junit.BeforeClass
import org.junit.ClassRule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.net.URLClassLoader
import javax.tools.ToolProvider

/**
 * Exercise the Gradle-built app classes, not a recompilation against test-only APIs.
 * Compile the tiny Android doubles separately so they cannot shadow the SDK for other
 * suites. Each case gets fresh framework state AND fresh app singletons.
 */
class AuditReplayTest {
    companion object {
        @ClassRule @JvmField val tmp = TemporaryFolder(File(System.getenv("TMPDIR") ?: "build"))
        private val libraries = listOf(
            Remediation::class.java, R.string::class.java, android.util.Log::class.java, Pair::class.java,
            Assert::class.java, org.hamcrest.Matcher::class.java
        ).map { checkNotNull(it.protectionDomain?.codeSource?.location) { it.name } }

        @BeforeClass @JvmStatic fun prepare() {
            val sources = listOf("Context", "ContentResolver", "Settings", "DevicePolicyManager",
                "PackageManager", "Activity", "TextView", "Replay", "Network",
                "NetworkCapabilities", "ConnectivityManager", "NotificationManager").map { name ->
                val file = tmp.newFile("$name.java")
                checkNotNull(AuditReplayTest::class.java.getResourceAsStream("/audit/$name.java.fixture")) { name }
                    .use { input -> file.outputStream().use { input.copyTo(it) } }
                file.path
            }
            val cp = libraries.joinToString(File.pathSeparator) { File(it.toURI()).path }
            val compiler = checkNotNull(ToolProvider.getSystemJavaCompiler()) { "Run with a JDK" }
            val diagnostics = java.io.ByteArrayOutputStream()
            val exit = compiler.run(null, null, diagnostics, "-proc:none", "-encoding", "UTF-8",
                "-classpath", cp, "-d", tmp.root.path, *sources.toTypedArray())
            Assert.assertEquals("fixture compile failed:\n" + diagnostics, 0, exit)
        }
    }

    private fun replay(name: String) {
        val urls = listOf(tmp.root.toURI().toURL()) + libraries
        URLClassLoader(urls.toTypedArray(), ClassLoader.getSystemClassLoader().parent).use { loader ->
            try {
                loader.loadClass("audit.Replay").getMethod(name).invoke(null)
            } catch (e: InvocationTargetException) {
                throw AssertionError(e.targetException.toString(), e.targetException)
            }
        }
    }

    @Test fun acceptedMasterThenPolicyLookupThrows() = replay("abort")
    @Test fun refusedMasterAndListenerOnly() = replay("refused")
    @Test fun refusedSettingsThenIndependentRecovery() = replay("recoveredSettings")
    @Test fun acceptedMasterDeniedListener() = replay("deniedListener")
    @Test fun acceptedMasterRefusedListenerThenIndependentRecovery() = replay("recoveredListener")
    @Test fun acceptedMasterRefusedPackage() = replay("refusedPackage")
    @Test fun unavailableStorageMasksCountAndTimestamp() = replay("unavailable")
    @Test fun unavailableStorageIsNotAnEmptyHistory() = replay("unreadableHistory")
    @Test fun readableLogDoesNotCertifyUnreadableMetadata() = replay("metadata")
    @Test fun rejectedCommitCannotPublishSuccess() = replay("rejectedCommit")

    // ---- review 46: accepted-only partitions, rescue retention, snapshot rendering, net gate
    @Test fun absorbedPolicyFailureRetainsNegativesWithoutPartitioningThem() =
        replay("absorbedPolicyFailure")
    @Test fun emptyReadableStoreRendersZeroAndNever() = replay("emptyReadable")
    @Test fun malformedCounterRendersUnavailable() = replay("malformedCount")
    @Test fun wrongTypedCounterRendersUnavailable() = replay("wrongTypeCount")
    @Test fun counterOnlyFaultDoesNotMaskTheTimestamp() = replay("countFault")
    @Test fun timestampOnlyFaultDoesNotMaskTheCount() = replay("timestampFault")
    @Test fun unreadableHistoryMasksBothMetadataFields() = replay("historyFaultMasksMetadata")
    @Test fun negativeTimestampRendersUnavailable() = replay("negativeTimestamp")
    @Test fun transientCounterReadFailureDoesNotResurrectOne() = replay("transientCountFailureThenOk")
    @Test fun netReturnWithUnavailableFinalListenerDoesNotLaunch() =
        replay("netReturnGateUsesCombinedUncertainty")

    // ---- review 47: non-destructive push, absence vs invalid, wording, fail-closed doors
    @Test fun pushAfterUnreadablePriorKeepsStoredHistory() = replay("pushAfterUnreadablePrior")
    @Test fun liveCounterAndAbsentTimestampIsNotNever() = replay("countPresentLastAbsent")
    @Test fun absentCounterWithHistoryIsNotZero() = replay("countAbsentWithExistingHistory")
    @Test fun absentHistoryWithLiveMetadataIsNoFreshInstall() = replay("absentHistoryWithLiveMetadata")
    @Test fun refusedWriteDoesNotClaimNoSettingsChanged() = replay("refusedConfigurationFact")
    @Test fun quietPassKeepsNoSettingsChanged() = replay("quietPassConfigurationFact")
    @Test fun throwingFinalProbeBlocksNetReturnLaunchWithoutSubmissions() =
        replay("finalSuspensionProbeThrowsWithoutSubmissions")
    @Test fun throwingFinalProbeBlocksBothDoorwaysDespiteVerifiedSettings() =
        replay("finalSuspensionProbeThrowsWithSubmission")
    @Test fun multipleAcceptedWritesAreConserved() = replay("multiAcceptedWrites")
    @Test fun rescueAfterRefusalRetainsTheRefusal() = replay("rescueAfterRefusal")
    @Test fun mixedRescueConservesAcceptedOpAndRetainsRefusal() = replay("rescueMixedAcceptedAndRefused")

    // ---- review 48: settings/package domain separation, dashboard malformed, identity
    //      conservation, dedup, net-return launch evidence
    @Test fun refusedMasterWithAcceptedUnhideKeepsNegativeSettingsFact() =
        replay("refusedMasterAcceptedUnhide")
    @Test fun refusedMasterWithVerifiedUnsuspendKeepsSettingsOutOfTheTitle() =
        replay("refusedMasterRecoveredListenerVerifiedUnsuspend")
    @Test fun appliedThenThrewWriteKeepsNegativeSettingsFact() =
        replay("appliedThenThrewConfigurationFact")
    @Test fun encodingWithoutUsableEntriesIsMalformedNotFresh() = replay("malformedHistoryEncoding")
    @Test fun readableBrokenLegacyTimestampIsIncompleteNotUnreadable() =
        replay("brokenLegacyTimestamp")
    @Test fun conservationRejectsSameLabelIdSwap() = replay("conservationRejectsSameLabelIdSwap")
    @Test fun conservationRejectsRemovedChangedEntry() =
        replay("conservationRejectsRemovedChangedEntry")
    @Test fun conservationRejectsSameSizeSubstitution() =
        replay("conservationRejectsSameSizeSubstitution")
    @Test fun conservationRejectsWrongId() = replay("conservationRejectsWrongId")
    @Test fun netReturnLaunchLookupMissIsRecorded() = replay("netReturnLaunchLookupMissIsEvidence")

    // ---- r52 / P0-04: durable START vs completion, storage failure and restart honesty
    @Test fun rejectedCommitRendersNotSavedAndKeepsTheStart() = replay("unsavedResultIsRenderedAsUnsaved")
    @Test fun interruptedPassRendersThePriorResultAsHistorical() =
        replay("interruptedPassRendersPriorResultHistorical")
    @Test fun legacyTotalStaysSeparatedFromVerifiedCredit() = replay("legacyCountStaysSeparated")
    @Test fun netReturnLaunchStartThrowIsRecorded() = replay("netReturnLaunchStartThrowsIsEvidence")
    @Test fun bothLaunchPathsKeepEarlierEvidence() = replay("bothLaunchPathsKeepEarlierEvidence")

    // ---- review 49: package/settings scoping in facts+counts+boot, conservation association
    @Test fun packageOnlyRefusalKeepsTheSettingsFactClean() =
        replay("refusedUnhideOnlyKeepsSettingsUntouched")
    @Test fun packageOnlyVerificationGetsPackageScopedWording() =
        replay("verifiedUnsuspendOnlyIsPackageScoped")
    @Test fun doubleRefusalWithVerifiedPackageKeepsItsCount() =
        replay("doubleRefusalWithVerifiedPackageKeepsItsCount")
    @Test fun refusedPackageNamesTheShortfallDomain() = replay("refusedPackageNamesTheShortfallDomain")
    @Test fun verifiedSettingAndPackageShowBothLabeledCounts() =
        replay("verifiedSettingAndPackageShowBothCounts")
    @Test fun conservationRejectsIdTranspositionWithLabelsRetained() =
        replay("conservationRejectsTranspositionWithAsymmetricEvidence")
    @Test fun conservationRejectsMasterReadbackRelabel() = replay("conservationRejectsMasterRelabel")

    // ---- review 50: evidence-scoped mixed title/boot, domain completeness, un-hide mapping
    @Test fun mixedVerificationWithThrownLaunchIsScoped() =
        replay("mixedVerificationWithThrownLaunchIsScoped")
    @Test fun quietBootWithFailedLaunchLookupIsNeutral() =
        replay("quietBootWithFailedLaunchLookupIsNeutral")
    @Test fun quietPassWithPolicyMutationIsNotContinuity() =
        replay("quietPassWithPolicyMutationIsNotContinuity")
    @Test fun quietPassWithSuccessfulLaunchCarriesUnknownEffect() =
        replay("quietPassWithSuccessfulLaunchCarriesUnknownEffect")

    // ---- review 52: quiet attribution wording, failures surfaced, immutable renders
    @Test fun quietMasterChangeZeroToOneKeepsAttributionWording() =
        replay("quietMasterChangeZeroToOneKeepsAttributionWording")
    @Test fun rejectedQuietPassSurfacesFailure() = replay("rejectedQuietPassSurfacesFailure")
    @Test fun renderTwiceDoesNotAccumulate() = replay("renderTwiceDoesNotAccumulate")
    @Test fun listenerContradictedAtFinalIsPartialSettings() =
        replay("listenerContradictedAtFinalIsPartialSettings")
    @Test fun listenerContradictedAndSuspendedKeepsSettingsPartial() =
        replay("listenerContradictedAndSuspendedKeepsSettingsPartial")
    @Test fun verifiedUnsuspendWithUnresolvedUnhideIsPartialPackage() =
        replay("verifiedUnsuspendWithUnresolvedUnhideIsPartialPackage")
    @Test fun verifiedUnsuspendWithRefusedUnhideIsPartialPackage() =
        replay("verifiedUnsuspendWithRefusedUnhideIsPartialPackage")
    @Test fun hideClearedPositivePassConserves() = replay("hideClearedPositivePassConserves")

    // ---- review 53 r56-B: RM8 honest result rendering, worker-built view model
    @Test fun rejectedFirstPassNeverClaimsStillRecorded() =
        replay("rejectedFirstPassNeverClaimsStillRecorded")
    @Test fun reconciledPassWithdrawsTheUnsavedWords() =
        replay("reconciledPassWithdrawsTheUnsavedWords")
    @Test fun viewModelIsBuiltOffTheCallingThread() =
        replay("viewModelIsBuiltOffTheCallingThread")

    // ---- r55 / P0-05: visible helper, understandable powers, notification health states
    @Test fun dashboardRendersWithNotificationsDenied() = replay("dashboardRendersWithNotificationsDenied")
    @Test fun postingFailureIsShownAsAFailedNotification() =
        replay("postingFailureIsShownAsAFailedNotification")
    @Test fun globallyDisabledNotificationsAreTheirOwnState() =
        replay("globallyDisabledNotificationsAreTheirOwnState")
    @Test fun mutedChannelIsItsOwnState() = replay("mutedChannelIsItsOwnState")
    @Test fun capabilityAndLimitWordingIsOnTheDashboard() =
        replay("capabilityAndLimitWordingIsOnTheDashboard")
    @Test fun launcherEntryIsVisibleAndStated() = replay("launcherEntryIsVisibleAndStated")
}
