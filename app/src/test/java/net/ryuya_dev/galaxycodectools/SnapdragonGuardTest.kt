package net.ryuya_dev.galaxycodectools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SnapdragonGuardTest {
    private val radio = mapOf(SnapdragonGuard.QCOM_BT_SOC to "wcn")
    private val exynos = mapOf("ro.soc.manufacturer" to "Samsung", "ro.soc.model" to "Exynos 2600",
        "ro.board.platform" to "s5e", "ro.hardware" to "exynos", "ro.product.model" to "SM-S942N")
    private val hal = mapOf(
        SnapdragonGuard.COMPANION to "1", SnapdragonGuard.COMPANION_STATE to "active",
        SnapdragonGuard.COMPANION_VERSION to "40", SnapdragonGuard.SBC_XQ_HAL to "1",
        SnapdragonGuard.APM_FAST_SWITCH to "1", SnapdragonGuard.APTX_R22 to "true",
        "persist.vendor.qcom.bluetooth.aptxadaptiver2_1_support" to "true",
        SnapdragonGuard.QHS_NVM to "0", SnapdragonGuard.QHS_NVM_STATE to "disabled",
        SnapdragonGuard.QHS_NVM_FILE to "none",
    )
    private val requested = CodecSettings(
        unlockAptxAdaptive = true, lowLatencyMode = true, ultraLowLatencyMode = true,
        sbcXqMode = SbcXqMode.AUTO, offloadLdac = true, offloadAac = true, unlockAptxLl = true,
        disableBluetoothMic = true, keepHighQualityInVoip = true, leAudioEnabled = true, a2dpSinkMode = true,
    )

    @Test fun propertyCacheReadsOnlyImmutableKeysOnceAndPreservesDiagnosticOrder() {
        val supported = SnapdragonGuard.A2DP_OFFLOAD_SUPPORTED
        val companion = SnapdragonGuard.COMPANION
        val disabled = SnapdragonGuard.A2DP_OFFLOAD_DISABLED
        val vendor = SnapdragonGuard.BT_NV_VER
        val keys = listOf(supported, disabled, companion, "ro.hardware", vendor)
        val reads = mutableMapOf<String, Int>()
        val cache = SystemPropertyCache(keys) { key ->
            val count = reads.getOrDefault(key, 0) + 1
            reads[key] = count
            when {
                key == "ro.hardware" && count == 1 -> ""
                key == companion && count > 1 -> ""
                else -> count.toString()
            }
        }
        assertTrue(reads.isEmpty())
        val first = cache.properties()
        val second = cache.properties()
        assertEquals(keys, first.keys.toList())
        assertEquals(keys, second.keys.toList())
        assertEquals(listOf("1", "1", "1", "", "1"), first.values.toList())
        assertEquals(listOf("1", "2", "", "", "2"), second.values.toList())
        assertEquals(mapOf(supported to 1, disabled to 2, companion to 2, "ro.hardware" to 1, vendor to 2), reads)
    }

    @Test fun sbcOffloadRequiresBothLiveHalFlags() {
        val key = SnapdragonGuard.SBC_XQ_HAL
        val active = mapOf(SnapdragonGuard.COMPANION to "1", key to "1")
        assertTrue(SnapdragonGuard.sbcXqOffloadCompanionActive(SnapdragonGuard.deviceProperties(active, "$key=0")))
        for (flag in active.keys) {
            assertFalse(SnapdragonGuard.sbcXqOffloadCompanionActive(active - flag))
            for (value in listOf("", "0", "true", " 1")) {
                val live = SnapdragonGuard.deviceProperties(active + (flag to value), "$flag=1")
                assertFalse(SnapdragonGuard.sbcXqOffloadCompanionActive(live))
            }
        }
    }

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
        for (halState in listOf("", "patch_failed", "mount_failed", "no_metamodule")) {
            val apm = props + (SnapdragonGuard.COMPANION_STATE to halState)
            assertTrue(SnapdragonGuard.companionActive(apm))
            assertEquals(CompanionState.APM_ONLY, SnapdragonGuard.companionState(apm))
            assertFalse(SnapdragonGuard.companionState(apm).failed)
            assertFalse(SnapdragonGuard.aptxAdaptiveCompanionActive(apm))
            assertEquals(CompanionState.ACTIVE, SnapdragonGuard.companionState(apm + (SnapdragonGuard.COMPANION to "1")))
        }
        assertTrue(CompanionState.PATCH_FAILED.failed)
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
            SnapdragonGuard.companionState(verified + radio + (SnapdragonGuard.APTX_R22 to "true")))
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
        assertTrue(SnapdragonGuard.canSetAptxAdaptive(true, radio + (SnapdragonGuard.COMPANION to "1")))
        assertFalse(SnapdragonGuard.canSetAptxAdaptive(true, radio))
        assertFalse(SnapdragonGuard.canSetAptxAdaptive(true, mapOf(SnapdragonGuard.COMPANION to "1")))
        assertFalse(SnapdragonGuard.canSetAptxAdaptive(true, emptyMap()))
        assertFalse(SnapdragonGuard.canSetAptxAdaptive(true, mapOf(SnapdragonGuard.APTX_R22 to "true")))
    }

    @Test fun adaptiveRequiresOffloadEvenWithActiveCompanionAndPreservesTheRequest() {
        val available = radio + hal + fullA2dpOffloadProperties
        assertTrue(BluetoothConfiguration(requested, available).native.unlockAptxAdaptive)
        for (props in listOf(available + (SnapdragonGuard.A2DP_OFFLOAD_DISABLED to "true"),
            available + (SnapdragonGuard.A2DP_OFFLOAD_SUPPORTED to "false"),
            available + (SnapdragonGuard.A2DP_OFFLOAD_CAP to ""))) {
            val config = BluetoothConfiguration(requested, props)
            assertTrue(config.adaptiveCompanion && config.requested.unlockAptxAdaptive)
            assertFalse(config.native.unlockAptxAdaptive)
            val caps = Snapshot(pid = 0, properties = props.summary()).offloadCapabilities(props)
            assertFalse(caps.allowsAdaptive)
            assertFalse(SnapdragonGuard.canSetAptxAdaptive(true, props, caps))
            assertTrue(SnapdragonGuard.canSetAptxAdaptive(false, props, caps))
        }
        val partial = radio + hal
        val unknown = Snapshot(pid = 0, properties = partial.summary()).offloadCapabilities(partial)
        assertEquals(A2dpOffloadState.UNKNOWN, unknown.state)
        assertTrue(SnapdragonGuard.canSetAptxAdaptive(true, partial, unknown))
        assertFalse(BluetoothConfiguration(requested, partial).native.unlockAptxAdaptive)
        assertTrue(SnapdragonGuard.canSetAptxAdaptive(true, available))
    }

    @Test fun disablingAdaptiveIsAlwaysAllowed() {
        assertTrue(SnapdragonGuard.canSetAptxAdaptive(false, mapOf(SnapdragonGuard.COMPANION to "1")))
        assertTrue(SnapdragonGuard.canSetAptxAdaptive(false, emptyMap()))
    }

    @Test fun staleReportCannotReactivateRemovedCompanion() {
        val key = SnapdragonGuard.COMPANION
        for (current in listOf(emptyMap(), mapOf(key to ""), mapOf(key to "0"))) {
            val props = SnapdragonGuard.deviceProperties(current + radio, "$key=1")
            assertFalse(SnapdragonGuard.aptxAdaptiveCompanionActive(props))
            assertFalse(SnapdragonGuard.canSetAptxAdaptive(true, props))
            assertTrue(SnapdragonGuard.canSetAptxAdaptive(false, props))
        }
    }

    @Test fun newlyActiveCompanionTakesPrecedenceOverOldReport() {
        val key = SnapdragonGuard.COMPANION
        val props = SnapdragonGuard.deviceProperties(radio + (key to "1"), "$key=0")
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
        val companion = radio + (SnapdragonGuard.COMPANION to "1")
        val r22 = "persist.vendor.qcom.bluetooth.aptxadaptiver2_2_support"
        assertFalse(SnapdragonGuard.aptxLosslessR22Active(mapOf(r22 to "true")))
        assertFalse(SnapdragonGuard.aptxLosslessR22Active(companion))
        assertFalse(SnapdragonGuard.aptxLosslessR22Active(companion + (r22 to "false")))
        assertTrue(SnapdragonGuard.aptxLosslessR22Active(companion + (r22 to "true")))
    }

    @Test fun sharedHalDoesNotEnableAdaptiveOnDevicesWithoutQualcommBluetooth() {
        val devices = listOf(
            exynos,
            exynos + ("ro.soc.model" to "Exynos 1480"),
            mapOf("ro.soc.manufacturer" to "MediaTek", "ro.board.platform" to "mt6991"),
            mapOf("ro.soc.manufacturer" to "Google", "ro.soc.model" to "Tensor"),
            mapOf("ro.soc.manufacturer" to "Qualcomm", "ro.hardware" to "qcom"),
            emptyMap(),
        )
        for (device in devices) {
            val props = device + hal
            assertFalse(SnapdragonGuard.hasQualcommBluetooth(props))
            assertFalse(SnapdragonGuard.canSetAptxAdaptive(true, props))
            assertTrue(SnapdragonGuard.canSetAptxAdaptive(false, props))
            assertFalse(SnapdragonGuard.aptxLosslessR22Active(props))
            assertFalse(canStageQhs(props, CompanionStage(40, 1)))
            assertTrue(SnapdragonGuard.sbcXqOffloadCompanionActive(props))
            assertTrue(SnapdragonGuard.apmFastSwitchActive(props))
            assertTrue(SnapdragonGuard.companionActive(props))
            assertEquals(CompanionState.ACTIVE, SnapdragonGuard.companionState(props))
            val bundled = props + (SnapdragonGuard.COMPANION_VERSION to BuildConfig.COMPANION_VERSION_CODE.toString())
            assertEquals(CompanionInstallState.CURRENT, companionInstallState(bundled, false))
            for (current in listOf(device, props)) {
                val config = BluetoothConfiguration(requested, current + fullA2dpOffloadProperties)
                assertEquals(requested, config.requested)
                assertEquals(requested.copy(unlockAptxAdaptive = false, ultraLowLatencyMode = false), config.native)
                assertTrue(config.native.sbcXqActive && config.native.lowLatencyEnabled)
                assertTrue(config.native.disableBluetoothMicActive && config.native.fastSampleRateSwitch)
                assertTrue(CodecPolicy.unlock(config.native, 3) && CodecPolicy.unlock(config.native, 7))
                assertFalse(CodecPolicy.unlock(config.native, 5))
            }
        }
    }

    @Test fun exynosLabelUsesManufacturerBeforeModelOrPlatform() {
        val vendor = "ro.soc.manufacturer"
        for (name in listOf("Samsung", " Samsung Electronics ", "SLSI")) {
            assertTrue(SnapdragonGuard.isExynosSoc(mapOf(vendor to name)))
        }
        for (name in listOf("Qualcomm", "QTI", "Samsung Qualcomm", "MediaTek", "Google")) {
            assertFalse(SnapdragonGuard.isExynosSoc(exynos + (vendor to name)))
        }
        assertFalse(SnapdragonGuard.isExynosSoc(mapOf(vendor to "Google", "ro.soc.model" to "Tensor G4")))
        assertFalse(SnapdragonGuard.isExynosSoc(mapOf("ro.soc.model" to "Snapdragon 8 Elite")))
        assertFalse(SnapdragonGuard.isExynosSoc(emptyMap()))
    }

    @Test fun exynosLabelRecognizesPlatformCodesOnlyWithMissingManufacturer() {
        for (key in listOf("ro.soc.model", "ro.board.platform", "ro.hardware")) {
            for (value in listOf("s5e9945", " S5E9955 ", "s5e8845", "Exynos 2600", "Samsung EXYNOS")) {
                assertTrue(SnapdragonGuard.isExynosSoc(mapOf(key to value)))
                assertTrue(SnapdragonGuard.isExynosSoc(mapOf("ro.soc.manufacturer" to " Unknown ", key to value)))
            }
            assertFalse(SnapdragonGuard.isExynosSoc(mapOf(key to "other-s5e9945")))
        }
    }

    @Test fun radioWorksIndependentlyOfSocAndDeviceBrand() {
        for (device in listOf(exynos, mapOf("ro.soc.manufacturer" to "MediaTek"), emptyMap())) {
            val props = device + radio
            assertFalse(SnapdragonGuard.isSnapdragonSoc(props))
            assertTrue(SnapdragonGuard.hasQualcommBluetooth(props))
            assertFalse(SnapdragonGuard.canSetAptxAdaptive(true, props))
            assertFalse(canStageQhs(props, null))
            val active = props + hal + fullA2dpOffloadProperties
            assertTrue(SnapdragonGuard.canSetAptxAdaptive(true, active))
            assertTrue(canStageQhs(active, null))
            assertEquals(CompanionState.ACTIVE_R22, SnapdragonGuard.companionState(active))
            assertFalse(SnapdragonGuard.qhsNvmActive(active))
            assertEquals(requested, BluetoothConfiguration(requested, active).native)
        }
    }

    @Test fun snapdragonWithQualcommRadioKeepsCompanionAndOptInBehavior() {
        for (vendor in listOf("Qualcomm", " Qualcomm Technologies, Inc. ", "QTI")) {
            val props = hal + fullA2dpOffloadProperties + mapOf("ro.soc.manufacturer" to vendor, "ro.hardware" to "qcom",
                SnapdragonGuard.QCOM_BT_SOC to "ganges", SnapdragonGuard.BT_NV_VER to "WCN7881 | 20 | gngbtnv20.b3f")
            assertTrue(SnapdragonGuard.isSnapdragonSoc(props))
            assertEquals(requested, BluetoothConfiguration(requested, props).native)
            assertTrue(SnapdragonGuard.aptxLosslessR22Active(props))
            assertTrue(canStageQhs(props, null))
            assertEquals(QhsNvmState.DISABLED, SnapdragonGuard.qhsNvmState(props))
            assertEquals(QhsNvmState.ACTIVE, SnapdragonGuard.qhsNvmState(props + (SnapdragonGuard.QHS_NVM to "1")))
            assertFalse(SnapdragonGuard.isCompanionOutdated(props, 40, false))
        }
    }

    @Test fun nvmEvidenceWorksWhenRadioPropertyIsHidden() {
        for (evidence in listOf(
            SnapdragonGuard.QHS_NVM to "1",
            SnapdragonGuard.QHS_NVM_FILE to "gngbtnv20.b3f",
            SnapdragonGuard.BT_NV_VER to "WCN7881 | 20 | gngbtnv20.b3f",
            SnapdragonGuard.BT_NV_VER to "hmtnv20.bin",
        )) {
            val props = exynos + hal + evidence
            assertTrue(SnapdragonGuard.hasQualcommBluetooth(props))
            assertTrue(canStageQhs(props, null))
            assertTrue(SnapdragonGuard.aptxAdaptiveCompanionActive(props))
        }
    }

    @Test fun invalidAndStaleNvmValuesDoNotIdentifyTheRadio() {
        for (value in listOf("", " ", "0", "unknown", "NONE", "false", "disabled")) {
            val props = hal + mapOf(SnapdragonGuard.QCOM_BT_SOC to value, SnapdragonGuard.QHS_NVM_FILE to value)
            assertFalse(SnapdragonGuard.hasQualcommBluetooth(props))
        }
        for (value in listOf("1.2.3", "firmware.bin", "x|../hmtnv20.bin", "gngbtfw20.mbn", "lib.so")) {
            assertFalse(SnapdragonGuard.hasQualcommBluetooth(hal + (SnapdragonGuard.BT_NV_VER to value)))
        }
        val report = "${SnapdragonGuard.QHS_NVM}=1\n${SnapdragonGuard.QHS_NVM_FILE}=gngbtnv20.b3f"
        assertFalse(SnapdragonGuard.hasQualcommBluetooth(SnapdragonGuard.deviceProperties(hal, report)))
        val current = hal + (SnapdragonGuard.QCOM_BT_SOC to "")
        val reported = SnapdragonGuard.deviceProperties(current, "${SnapdragonGuard.QCOM_BT_SOC}=wcn")
        assertTrue(SnapdragonGuard.aptxAdaptiveCompanionActive(reported))
    }
}
