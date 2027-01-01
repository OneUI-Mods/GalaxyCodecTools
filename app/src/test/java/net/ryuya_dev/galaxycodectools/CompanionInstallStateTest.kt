package net.ryuya_dev.galaxycodectools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionInstallStateTest {
    private val bundled = BuildConfig.COMPANION_VERSION_CODE
    private val radio = mapOf(SnapdragonGuard.QCOM_BT_SOC to "wcn")
    private val active = radio + (SnapdragonGuard.COMPANION to "1")
    private val older = active + (SnapdragonGuard.COMPANION_VERSION to (bundled - 1).toString())

    @Test fun qhsNeedsLiveOrStagedCompanionWithNvmSupport() {
        assertTrue(InstallResult(RootResult(true, "! Hybrid Mount などのマウント用メタモジュールが見つかりません。"))
            .noMetamoduleWarning)
        val old = active + (SnapdragonGuard.COMPANION_VERSION to "29")
        assertFalse(canStageQhs(old, null))
        assertFalse(canStageQhs(emptyMap(), CompanionStage(29, 10)))
        assertTrue(canStageQhs(old, CompanionStage(30, 10)))
        assertTrue(canStageQhs(radio + (SnapdragonGuard.COMPANION_VERSION to "30"), null))
        assertFalse(canStageQhs(mapOf(SnapdragonGuard.COMPANION_VERSION to "30"), null))
        assertFalse(canStageQhs(mapOf(SnapdragonGuard.COMPANION to "1"), CompanionStage(bundled, 10)))
    }

    @Test fun liveInstallKeepsMetamoduleWarningInSnackbarWithoutStagingAReboot() {
        val stage = CompanionStage(bundled, 10, true)
        assertTrue(stage.isPendingReboot(10, bundled))
        for ((mode, label) in listOf(
            "GCT_PERSISTED" to R.string.companion_live_applied,
            "GCT_LIVE_ONLY_ROOT" to R.string.companion_live_only,
            "GCT_INSTALL_FAILED" to R.string.companion_live_unsaved,
        )) {
            val live = InstallResult(RootResult(true, "$mode\nNo mount metamodule\nGCT_LIVE_APPLIED"))
            assertTrue(live.success && live.liveApplied)
            assertEquals(listOf(label, R.string.companion_metamodule_warning), live.liveMessageLabels())
            assertEquals(null, live.pendingModule(bundled, 10))
        }
        val fallback = InstallResult(RootResult(true, "No mount metamodule\nGCT_PERSISTED"))
        assertEquals(stage, fallback.pendingModule(bundled, 10))
        assertTrue(fallback.liveMessageLabels().isEmpty())
        assertEquals(null, InstallResult(RootResult(false, "GCT_INSTALL_FAILED")).pendingModule(bundled, 10))
    }

    @Test fun liveInstallShowsBothRollbackAndMetamoduleWarningOnlyWhenReported() {
        val normal = InstallResult(RootResult(true, "GCT_PERSISTED\nGCT_LIVE_APPLIED"))
        assertEquals(listOf(R.string.companion_live_applied), normal.liveMessageLabels())
        val result = InstallResult(RootResult(true,
            "GCT_PERSISTED\nGCT_QHS_BT_FAILED\nGCT_LIVE_APPLIED\n! Hybrid Mount などのマウント用メタモジュールが見つかりません。"))
        assertEquals(listOf(R.string.companion_live_applied, R.string.qhs_live_rollback,
            R.string.companion_metamodule_warning), result.liveMessageLabels())
        assertEquals(null, result.pendingModule(bundled, 10))
    }

    @Test fun rebootFailureIsKeptUntilTheNextScreenConsumesItOnce() {
        val failure = RootResult(false, "再起動失敗")
        CompanionSession.recordRebootResult(failure)
        assertEquals(failure, CompanionSession.takeRebootFailure())
        assertEquals(null, CompanionSession.takeRebootFailure())
        CompanionSession.recordRebootResult(RootResult(true, ""))
        assertEquals(null, CompanionSession.takeRebootFailure())
    }

    @Test fun onlyExplicitRebootMarkerStagesQhs() {
        val live = QhsToggleResult.from(RootResult(true, "GCT_LIVE_APPLIED"))
        val failed = QhsToggleResult.from(RootResult(false, "GCT_QHS_BT_FAILED"))
        for (result in listOf(live, failed)) {
            val boot = result.bootCountForChange(10, enabled = true, active = false)
            assertEquals(Int.MIN_VALUE, boot)
            val stage = CompanionStage(0, -1, qhsEnabled = result.success, qhsBootCount = boot)
            assertFalse(stage.isPendingReboot(10, bundled))
        }
        val pending = QhsToggleResult.from(RootResult(true, "GCT_NEEDS_REBOOT"))
        val stage = CompanionStage(0, -1, qhsEnabled = false,
            qhsBootCount = pending.bootCountForChange(10, enabled = false, active = true))
        assertEquals(false, stage.forBoot(10, bundled)?.qhsEnabled)
        assertFalse(stage.isPendingReboot(11, bundled))
    }

    @Test fun returningToActualQhsStateClearsOnlyTheQhsReservation() {
        val pending = QhsToggleResult.from(RootResult(true, "GCT_NEEDS_REBOOT"))
        for (active in listOf(false, true)) {
            assertEquals(10, pending.bootCountForChange(10, !active, active))
            val cleared = pending.bootCountForChange(10, active, active)
            assertEquals(Int.MIN_VALUE, cleared)
            val stage = CompanionStage(0, -1, qhsEnabled = active, qhsBootCount = cleared)
            assertEquals(null, stage.forBoot(10, bundled))
            val module = stage.copy(stagedVersionCode = bundled, stagedBootCount = 10)
            val remaining = requireNotNull(module.forBoot(10, bundled))
            assertTrue(remaining.modulePending)
            assertEquals(null, remaining.qhsEnabled)
        }
    }

    @Test fun qhsRebootBannerIsIndependentOfModuleUpdate() {
        for (requested in listOf(false, true)) {
            val stage = CompanionStage(bundled, 9, true, requested, 10)
            val pending = requireNotNull(stage.forBoot(10, bundled))
            assertFalse(pending.modulePending)
            assertFalse(pending.noMetamoduleWarning)
            assertEquals(requested, pending.qhsEnabled)
            // QHS だけの再起動待ちは、稼働中のモジュールの対応可否を変えない。
            assertFalse(canStageQhs(active + (SnapdragonGuard.COMPANION_VERSION to "29"), pending))
            assertTrue(canStageQhs(active + (SnapdragonGuard.COMPANION_VERSION to "30"), pending))
            assertTrue(stage.isPendingReboot(10, bundled))
            assertFalse(stage.isPendingReboot(11, bundled))
            val both = requireNotNull(stage.copy(stagedBootCount = 10).forBoot(10, bundled))
            assertTrue(both.modulePending && both.noMetamoduleWarning)
            assertEquals(requested, both.qhsEnabled)
            assertEquals(null, stage.forBoot(9, bundled)?.qhsEnabled)
        }
    }

    @Test fun rollbackClearsOptInUnlessUserHasExplicitlyStagedAnotherChange() {
        val pending = CompanionStage(0, -1, qhsEnabled = true, qhsBootCount = 10)
        for (state in listOf("auto_rollback", "bt_failed", "disabled")) {
            val props = mapOf(SnapdragonGuard.QHS_NVM_STATE to state)
            assertFalse(qhsPreference(true, null, props))
            assertTrue(qhsPreference(true, pending, props))
        }
        assertFalse(qhsPreference(false, null, emptyMap()))
        assertTrue(qhsPreference(true, null, mapOf(SnapdragonGuard.QHS_NVM_STATE to "patch_failed")))
        assertFalse(qhsPreference(true, pending.copy(qhsEnabled = false), mapOf(SnapdragonGuard.QHS_NVM to "1")))
    }

    @Test fun missingCompanionClearsSavedQhsOnlyWithoutLiveOrPendingState() {
        val pending = CompanionStage(bundled, 10)
        val blank = mapOf(SnapdragonGuard.QHS_NVM_STATE to "  ")
        assertFalse(qhsPreference(true, null, emptyMap()))
        assertFalse(qhsPreference(true, pending.forBoot(11, bundled), blank))
        assertTrue(qhsPreference(true, pending, blank))
        assertTrue(qhsPreference(true, null, active))
        assertTrue(qhsPreference(true, null, mapOf(SnapdragonGuard.APM_FAST_SWITCH to "1")))
        assertTrue(qhsPreference(false, null, mapOf(SnapdragonGuard.QHS_NVM to "1")))
        assertTrue(qhsPreference(true, null, mapOf(SnapdragonGuard.QHS_NVM_STATE to "pending_mount")))
    }

    @Test fun unsavedInstallCanBeRetriedImmediatelyOnlyDuringItsBoot() {
        for ((marker, issue) in listOf(
            "GCT_LIVE_ONLY_ROOT" to LiveInstallIssue.LIVE_ONLY_ROOT,
            "GCT_INSTALL_FAILED" to LiveInstallIssue.PERSISTENCE_FAILED,
        )) {
            val result = InstallResult(RootResult(true, "$marker\nGCT_LIVE_APPLIED"))
            assertEquals(issue, result.liveIssue)
            assertEquals(issue.label, result.liveMessageLabels().single())
            val current = LiveInstallIssue.forBoot(issue.name, 10, 10)
            assertEquals(issue, current)
            assertFalse(CompanionInstallState.CURRENT.requiresConfirmation(current))
            assertEquals(null, LiveInstallIssue.forBoot(issue.name, 10, 11))
            assertEquals(null, InstallResult(RootResult(false, marker)).liveIssue)
        }
        assertEquals(null, InstallResult(RootResult(true, "GCT_PERSISTED")).liveIssue)
        assertEquals(null, InstallResult(RootResult(true, "GCT_PERSISTED\nGCT_LIVE_APPLIED")).liveIssue)
    }

    @Test fun pendingRebootTakesPrecedenceOverLiveHal() {
        for (props in listOf(emptyMap(), older, active, mapOf(SnapdragonGuard.COMPANION_STATE to "mount_failed"))) {
            val state = companionInstallState(props, pendingReboot = true)
            assertEquals(CompanionInstallState.PENDING, state)
            assertEquals(R.string.companion_reinstall, state.actionLabel)
            assertTrue(state.requiresConfirmation(null))
        }
    }

    @Test fun inactiveHalOffersImmediateInstallEvenAfterMountFailure() {
        for (failure in listOf("", "no_metamodule", "mount_failed", "patch_failed")) {
            val props = mapOf(SnapdragonGuard.COMPANION_STATE to failure)
            val state = companionInstallState(props, pendingReboot = false)
            assertEquals(CompanionInstallState.INACTIVE, state)
            assertEquals(R.string.companion_install, state.actionLabel)
            assertFalse(state.requiresConfirmation(null))
        }
    }

    @Test fun olderAndUnversionedActiveHalOfferImmediateUpdate() {
        for (props in listOf(older, active)) {
            val state = companionInstallState(props, pendingReboot = false)
            assertEquals(CompanionInstallState.OUTDATED, state)
            assertEquals(R.string.companion_update, state.actionLabel)
            assertFalse(state.requiresConfirmation(null))
        }
    }

    @Test fun apmOnlyCompanionOffersUpdateOrReinstallAccordingToVersion() {
        val apm = mapOf(SnapdragonGuard.APM_FAST_SWITCH to "1", SnapdragonGuard.COMPANION_STATE to "patch_failed")
        val version = SnapdragonGuard.COMPANION_VERSION
        assertEquals(CompanionInstallState.OUTDATED, companionInstallState(apm + (version to "${bundled - 1}"), false))
        assertEquals(CompanionInstallState.CURRENT, companionInstallState(apm + (version to bundled.toString()), false))
        assertEquals(CompanionInstallState.PENDING, companionInstallState(apm, true))
    }

    @Test fun sameOrNewerVersionRequiresExplicitReinstall() {
        for (version in listOf(bundled, bundled + 1)) {
            val props = active + (SnapdragonGuard.COMPANION_VERSION to version.toString())
            val state = companionInstallState(props, pendingReboot = false)
            assertEquals(CompanionInstallState.CURRENT, state)
            assertEquals(R.string.companion_reinstall, state.actionLabel)
            assertTrue(state.requiresConfirmation(null))
        }
    }
}
