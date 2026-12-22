package net.ryuya_dev.galaxycodectools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SnapdragonGuardTest {
    @Test fun nvmNameMustBeASingleSafeBasename() {
        assertEquals("gngbtnv20.b3f", SnapdragonGuard.extractBtNvmFileName("WCN7881 | 20 | gngbtnv20.b3f \r\n"))
        assertEquals("A_b-1.0", SnapdragonGuard.extractBtNvmFileName("A_b-1.0"))
        for (raw in listOf(null, "", "x | ", "/vendor/firmware/nvm", "a..b", "../nvm", "x|.hidden",
            "-n", "_bad", "bad file", "a'\n", "a\nb", "a;id", "x|日本語", "gngbtfw20.mbn",
            "aptx_adaptive_enc_module.so.1")) {
            assertEquals(null, SnapdragonGuard.extractBtNvmFileName(raw))
        }
    }

    @Test fun qhsStateRequiresLiveVerificationAndKeepsFailureReasons() {
        val key = SnapdragonGuard.QHS_NVM
        val state = SnapdragonGuard.QHS_NVM_STATE
        val file = SnapdragonGuard.QHS_NVM_FILE
        val current = mapOf(key to "", state to "", file to "")
        val props = SnapdragonGuard.deviceProperties(current, "$key=1\n$state=active\n$file=gngbtnv20.b3f")
        assertEquals(current, props)
        assertFalse(SnapdragonGuard.qhsNvmActive(props))
        for (value in listOf("active", "pending_mount", "unknown", "disabled")) {
            assertEquals(QhsNvmState.DISABLED, SnapdragonGuard.qhsNvmState(mapOf(key to "0", state to value)))
        }
        assertTrue(SnapdragonGuard.qhsNvmActive(mapOf(key to "1")))
        assertEquals(QhsNvmState.ACTIVE, SnapdragonGuard.qhsNvmState(mapOf(key to "1", state to "active")))
        for (failure in QhsNvmState.entries - setOf(QhsNvmState.ACTIVE, QhsNvmState.DISABLED)) {
            assertEquals(failure, SnapdragonGuard.qhsNvmState(mapOf(key to "0", state to failure.name.lowercase())))
        }
    }

    @Test fun staleReportCannotReactivateApmOrRestoreItsProcessState() {
        val key = SnapdragonGuard.APM_FAST_SWITCH
        val state = SnapdragonGuard.APM_FAST_SWITCH_STATE
        val proc = SnapdragonGuard.APM_FAST_SWITCH_PROC
        val report = "$key=1\n$state=active\n$proc=verified"
        val current = mapOf(key to "", state to "", proc to "")
        assertEquals(current, SnapdragonGuard.deviceProperties(current, report))
        assertFalse(SnapdragonGuard.apmFastSwitchActive(emptyMap()))
        for (value in listOf("", "0", "true", "active", " 1")) {
            assertFalse(SnapdragonGuard.apmFastSwitchActive(mapOf(key to value, state to "active")))
        }
        val live = mapOf(key to "1", state to "active", proc to "verified")
        assertTrue(SnapdragonGuard.apmFastSwitchActive(SnapdragonGuard.deviceProperties(live, "$key=0")))
    }

    @Test fun apmAloneEnablesUpdateChecksWithoutEnablingTheHal() {
        val props = mapOf(SnapdragonGuard.APM_FAST_SWITCH to "1", SnapdragonGuard.COMPANION to "0")
        val version = SnapdragonGuard.COMPANION_VERSION
        assertFalse(SnapdragonGuard.canSetAptxAdaptive(true, props))
        assertEquals(CompanionState.INACTIVE, SnapdragonGuard.companionState(props))
        assertTrue(SnapdragonGuard.isCompanionOutdated(props, 33, false))
        assertTrue(SnapdragonGuard.isCompanionOutdated(props + (version to "32"), 33, false))
        assertFalse(SnapdragonGuard.isCompanionOutdated(props + (version to "32"), 33, true))
        assertFalse(SnapdragonGuard.isCompanionOutdated(props + (version to "33"), 33, false))
        assertFalse(SnapdragonGuard.isCompanionOutdated(props + (version to "34"), 33, false))
    }

    @Test fun companionVersionAcceptsOnlyIntegerProperties() {
        val key = SnapdragonGuard.COMPANION_VERSION
        assertEquals(0, SnapdragonGuard.companionVersionCode(emptyMap()))
        for (value in listOf("", "  ", "v0.3.2", "2147483648")) {
            assertEquals(0, SnapdragonGuard.companionVersionCode(mapOf(key to value)))
        }
        assertEquals(14, SnapdragonGuard.companionVersionCode(mapOf(key to " 14\n")))
    }

    @Test fun onlyActiveOlderCompanionNeedsUpdateBeforeStaging() {
        val active = mapOf(SnapdragonGuard.COMPANION to "1")
        val key = SnapdragonGuard.COMPANION_VERSION
        assertTrue(SnapdragonGuard.isCompanionOutdated(active, 14, false))
        assertTrue(SnapdragonGuard.isCompanionOutdated(active + (key to "13"), 14, false))
        assertFalse(SnapdragonGuard.isCompanionOutdated(active, 14, true))
        assertFalse(SnapdragonGuard.isCompanionOutdated(active + (key to "14"), 14, false))
        assertFalse(SnapdragonGuard.isCompanionOutdated(active + (key to "15"), 14, false))
        assertFalse(SnapdragonGuard.isCompanionOutdated(mapOf(key to "13"), 14, false))
    }

    @Test fun staleReportCannotHideLegacyCompanion() {
        val key = SnapdragonGuard.COMPANION_VERSION
        val active = mapOf(SnapdragonGuard.COMPANION to "1")
        for (current in listOf(active, active + (key to ""))) {
            val props = SnapdragonGuard.deviceProperties(current, "$key=14")
            assertEquals(0, SnapdragonGuard.companionVersionCode(props))
            assertTrue(SnapdragonGuard.isCompanionOutdated(props, 14, false))
        }
    }

    @Test fun companionStateUsesLegacyFlagForActiveHal() {
        val active = mapOf(SnapdragonGuard.COMPANION to "1")
        assertEquals(CompanionState.ACTIVE, SnapdragonGuard.companionState(active))
        val verified = active + (SnapdragonGuard.COMPANION_STATE to "active")
        assertEquals(CompanionState.ACTIVE, SnapdragonGuard.companionState(verified))
        assertEquals(CompanionState.ACTIVE_R22,
            SnapdragonGuard.companionState(verified + (SnapdragonGuard.APTX_R22 to "true")))
        assertEquals(CompanionState.INACTIVE, SnapdragonGuard.companionState(emptyMap()))
    }

    @Test fun inactiveCompanionExplainsOnlyKnownFailures() {
        for ((state, expected) in mapOf(
            "no_metamodule" to CompanionState.NO_METAMODULE,
            "mount_failed" to CompanionState.MOUNT_FAILED,
            "patch_failed" to CompanionState.PATCH_FAILED,
            "" to CompanionState.INACTIVE,
            "active" to CompanionState.INACTIVE,
            "pending_mount" to CompanionState.INACTIVE,
            "unknown" to CompanionState.INACTIVE,
        )) {
            val props = mapOf(SnapdragonGuard.COMPANION to "0", SnapdragonGuard.COMPANION_STATE to state)
            assertEquals(state, expected, SnapdragonGuard.companionState(props))
            assertFalse(SnapdragonGuard.canSetAptxAdaptive(true, props))
        }
    }

    @Test fun staleReportCannotRestoreOldCompanionFailure() {
        val key = SnapdragonGuard.COMPANION_STATE
        val process = SnapdragonGuard.COMPANION_PROC
        val report = "${SnapdragonGuard.COMPANION}=1\n$key=no_metamodule\n$process=unpatched_in_proc"
        val current = mapOf(SnapdragonGuard.COMPANION to "", key to "", process to "")
        assertEquals("", SnapdragonGuard.deviceProperties(current, report)[process])
        assertEquals("verified", SnapdragonGuard.deviceProperties(current + (process to "verified"), report)[process])
        val props = SnapdragonGuard.deviceProperties(current, report)
        assertEquals("", props[key])
        assertEquals(CompanionState.INACTIVE, SnapdragonGuard.companionState(props))
        val failed = SnapdragonGuard.deviceProperties(current + (key to "patch_failed"), report)
        assertEquals(CompanionState.PATCH_FAILED, SnapdragonGuard.companionState(failed))
    }

    @Test fun enablingAdaptiveRequiresCompanionButNotR22() {
        assertTrue(SnapdragonGuard.canSetAptxAdaptive(true, mapOf(SnapdragonGuard.COMPANION to "1")))
        assertFalse(SnapdragonGuard.canSetAptxAdaptive(true, emptyMap()))
        assertFalse(SnapdragonGuard.canSetAptxAdaptive(true, mapOf(SnapdragonGuard.APTX_R22 to "true")))
    }

    @Test fun disablingAdaptiveIsAlwaysAllowed() {
        assertTrue(SnapdragonGuard.canSetAptxAdaptive(false, mapOf(SnapdragonGuard.COMPANION to "1")))
        assertTrue(SnapdragonGuard.canSetAptxAdaptive(false, emptyMap()))
    }

    @Test fun staleReportCannotReactivateRemovedCompanion() {
        val key = SnapdragonGuard.COMPANION
        for (current in listOf(emptyMap(), mapOf(key to ""), mapOf(key to "0"))) {
            val props = SnapdragonGuard.deviceProperties(current, "$key=1")
            assertFalse(SnapdragonGuard.aptxAdaptiveCompanionActive(props))
            assertFalse(SnapdragonGuard.canSetAptxAdaptive(true, props))
            assertTrue(SnapdragonGuard.canSetAptxAdaptive(false, props))
        }
    }

    @Test fun newlyActiveCompanionTakesPrecedenceOverOldReport() {
        val key = SnapdragonGuard.COMPANION
        val props = SnapdragonGuard.deviceProperties(mapOf(key to "1"), "$key=0")
        assertTrue(SnapdragonGuard.aptxAdaptiveCompanionActive(props))
        assertTrue(SnapdragonGuard.canSetAptxAdaptive(true, props))
    }

    @Test fun reportStillFillsMissingDeviceDetails() {
        val props = SnapdragonGuard.deviceProperties(
            mapOf("ro.board.platform" to "", "ro.soc.model" to "SM8750"),
            "ro.board.platform=sun\nro.soc.model=SM8650",
        )
        assertEquals("sun", props["ro.board.platform"])
        assertEquals("SM8750", props["ro.soc.model"])
    }

    @Test fun losslessNeedsActiveCompanionAndR22Property() {
        val companion = mapOf(SnapdragonGuard.COMPANION to "1")
        val r22 = "persist.vendor.qcom.bluetooth.aptxadaptiver2_2_support"
        assertFalse(SnapdragonGuard.aptxLosslessR22Active(mapOf(r22 to "true")))
        assertFalse(SnapdragonGuard.aptxLosslessR22Active(companion))
        assertFalse(SnapdragonGuard.aptxLosslessR22Active(companion + (r22 to "false")))
        assertTrue(SnapdragonGuard.aptxLosslessR22Active(companion + (r22 to "true")))
    }

    @Test fun samsungSnapdragonGenerations() {
        for (board in listOf("kalama", "pineapple", "sun", "canoe")) {
            val props = mapOf("ro.soc.manufacturer" to "Qualcomm", "ro.board.platform" to board,
                "ro.hardware" to "qcom", "persist.vendor.qcom.bluetooth.soc" to "wcn")
            assertTrue(board, isSamsungSnapdragon("Samsung", props))
            assertFalse(board, isSamsungSnapdragon("Google", props))
            for (model in listOf("Exynos 2400", "MT6989", "Tensor G3")) {
                assertFalse(model, isSamsungSnapdragon("samsung", props + ("ro.soc.model" to model)))
            }
            assertTrue(board, isSnapdragonEnvironment("Qualcomm", "", board))
            assertTrue(board, isSnapdragonEnvironment("QTI", "wcn", board))
        }
        for (board in listOf("exynos2400", "mt6989", "tensor", "gs201", "s5e9945")) {
            assertFalse(board, isSnapdragonEnvironment("QTI", "wcn", board))
        }
    }

    @Test fun qualcommOrRadio() {
        assertTrue(isSnapdragonEnvironment("QTI", "", "ganges"))
        assertTrue(isSnapdragonEnvironment(" Qualcomm Technologies, Inc. ", "", ""))
        assertTrue(isSnapdragonEnvironment("", "wcn", "ganges"))
        assertTrue(isSnapdragonEnvironment("qti", "", ""))
    }

    @Test fun otherChipsOverrideRadioHint() {
        for ((vendor, board) in listOf("Samsung" to "exynos", "MediaTek" to "mt6991",
            "Google" to "Tensor", "" to "s5e9945", "" to "gs201", "" to "zuma",
            "Exynos" to "", "" to "mt6983", "" to "tensor")) {
            assertFalse(isSnapdragonEnvironment(vendor, "qcom", board))
        }
    }

    @Test fun missingProperties() {
        assertFalse(isSnapdragonEnvironment("", "", ""))
        assertFalse(isSnapdragonEnvironment("unknown", " ", "ganges"))
    }
}
