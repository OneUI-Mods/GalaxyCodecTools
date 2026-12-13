package net.ryuya_dev.galaxycodectools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionInstallStateTest {
    private val bundled = BuildConfig.COMPANION_VERSION_CODE
    private val active = mapOf(SnapdragonGuard.COMPANION to "1")
    private val older = active + (SnapdragonGuard.COMPANION_VERSION to (bundled - 1).toString())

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
