package net.ryuya_dev.galaxycodectools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionInstallStateTest {
    private val bundled = BuildConfig.COMPANION_VERSION_CODE
    private val active = mapOf(SnapdragonGuard.COMPANION to "1")
    private val older = active + (SnapdragonGuard.COMPANION_VERSION to (bundled - 1).toString())

    @Test fun qhsNeedsLiveOrStagedCompanionWithNvmSupport() {
        assertTrue(InstallResult(RootResult(true, "! Hybrid Mount などのマウント用メタモジュールが見つかりません。"))
            .noMetamoduleWarning)
        val old = active + (SnapdragonGuard.COMPANION_VERSION to "29")
        assertFalse(canStageQhs(old, null))
        assertFalse(canStageQhs(emptyMap(), CompanionStage(29, 10)))
        assertTrue(canStageQhs(old, CompanionStage(30, 10)))
        assertTrue(canStageQhs(mapOf(SnapdragonGuard.COMPANION_VERSION to "30"), null))
    }

    @Test fun enablingInactiveQhsNeedsRebootUnlessCanceled() {
        assertEquals(10, nextQhsBootCount(enabled = true, currentlyActive = false, currentBootCount = 10))
        assertEquals(Int.MIN_VALUE, nextQhsBootCount(enabled = false, currentlyActive = false, currentBootCount = 10))
    }

    @Test fun disablingActiveQhsNeedsRebootUnlessCanceled() {
        assertEquals(10, nextQhsBootCount(enabled = false, currentlyActive = true, currentBootCount = 10))
        assertEquals(Int.MIN_VALUE, nextQhsBootCount(enabled = true, currentlyActive = true, currentBootCount = 10))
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
        for (state in listOf(QhsNvmState.AUTO_ROLLBACK, QhsNvmState.BT_FAILED)) {
            assertFalse(qhsPreference(true, null, state))
            assertTrue(qhsPreference(true, true, state))
        }
        assertFalse(qhsPreference(false, null, QhsNvmState.DISABLED))
        assertTrue(qhsPreference(true, null, QhsNvmState.PATCH_FAILED))
        assertFalse(qhsPreference(true, false, QhsNvmState.ACTIVE))
    }

    @Test fun pendingRebootTakesPrecedenceOverLiveHal() {
        for (props in listOf(emptyMap(), older, active, mapOf(SnapdragonGuard.COMPANION_STATE to "mount_failed"))) {
            val state = companionInstallState(props, pendingReboot = true)
            assertEquals(CompanionInstallState.PENDING, state)
            assertEquals(R.string.companion_reinstall, state.actionLabel)
            assertTrue(state.requiresConfirmation)
        }
    }

    @Test fun inactiveHalOffersImmediateInstallEvenAfterMountFailure() {
        for (failure in listOf("", "no_metamodule", "mount_failed", "patch_failed")) {
            val props = mapOf(SnapdragonGuard.COMPANION_STATE to failure)
            val state = companionInstallState(props, pendingReboot = false)
            assertEquals(CompanionInstallState.INACTIVE, state)
            assertEquals(R.string.companion_install, state.actionLabel)
            assertFalse(state.requiresConfirmation)
        }
    }

    @Test fun olderAndUnversionedActiveHalOfferImmediateUpdate() {
        for (props in listOf(older, active)) {
            val state = companionInstallState(props, pendingReboot = false)
            assertEquals(CompanionInstallState.OUTDATED, state)
            assertEquals(R.string.companion_update, state.actionLabel)
            assertFalse(state.requiresConfirmation)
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
            assertTrue(state.requiresConfirmation)
        }
    }
}
