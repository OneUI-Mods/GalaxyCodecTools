package net.ryuya_dev.galaxycodectools

import android.os.Bundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

internal val fullA2dpOffloadProperties = mapOf(
    SnapdragonGuard.A2DP_OFFLOAD_SUPPORTED to "true",
    SnapdragonGuard.A2DP_OFFLOAD_DISABLED to "false",
    SnapdragonGuard.A2DP_OFFLOAD_CAP to "sbc-aac-aptx-aptxhd-ldac",
    "persist.bluetooth.samsung.a2dp_offload.cap" to "sbc-aptx-ssc-hifi",
)

class A2dpOffloadTest {
    private val supported = SnapdragonGuard.A2DP_OFFLOAD_SUPPORTED
    private val disabled = SnapdragonGuard.A2DP_OFFLOAD_DISABLED
    private val cap = SnapdragonGuard.A2DP_OFFLOAD_CAP
    private val hidden = fullA2dpOffloadProperties.mapValues { "" }
    private val requested = CodecSettings(offloadAac = true, offloadLdac = true, unlockOpus = true)
    private val allOff = requested.copy(offloadAptxHd = false, offloadAac = false, offloadLdac = false)

    @Test fun nativeStatusIsReadBeforeConfigurationOnlyForActiveSbcXq() {
        val enabled = requested.copy(sbcXqMode = SbcXqMode.AUTO)
        for (settings in listOf(enabled.copy(sbcXqMode = SbcXqMode.OFF), enabled.copy(masterEnabled = false))) {
            val config = BluetoothConfiguration(settings, fullA2dpOffloadProperties)
            assertFalse(config.hasActiveSbcXqOffloadGate { error("SBC XQ が無効なときに状態を照会しました") })
        }

        val config = BluetoothConfiguration(enabled, fullA2dpOffloadProperties)
        for (ready in listOf(0, 1)) {
            var reads = 0
            val gate = config.hasActiveSbcXqOffloadGate {
                reads++
                "sbc_xq_offload_gate_ready=$ready"
            }
            assertEquals(1, reads)
            assertEquals(ready == 1, gate)
            assertEquals(if (ready == 1) SbcXqMode.AUTO else SbcXqMode.OFF,
                config.nativeForOffloading("0=8501", gate).sbcXqMode)
        }
    }

    @Test fun hiddenPropertiesStayUnknownUntilBluetoothReportsEvenIfOtherFieldsAreKnown() {
        val report = Snapshot(pid = 1, updatedAt = 42, hookReady = true)
        val local = hidden + ("ro.soc.manufacturer" to "Qualcomm")
        val pending = report.offloadCapabilities(local)
        assertEquals(A2dpOffloadState.UNKNOWN, pending.state)
        assertSame(requested, SnapdragonGuard.sanitizeUnsupportedOffload(requested, pending))
        for (token in listOf("aptxhd", "aac", "ldac")) {
            assertTrue(pending.isToggleAllowed(token))
            assertFalse(pending.supportsCodec(token))
            assertFalse(pending.isPermanentlyUnsupported(token))
        }

        val received = Snapshot.from(report.copy(properties = fullA2dpOffloadProperties.summary()).bundle())
        val props = SnapdragonGuard.deviceProperties(local, received.properties)
        val caps = received.offloadCapabilities(props)
        assertEquals(A2dpOffloadState.SUPPORTED, caps.state)
        assertEquals(setOf("sbc", "aac", "aptx", "aptxhd", "ldac"), caps.codecs)
        assertSame(requested, SnapdragonGuard.sanitizeUnsupportedOffload(requested, caps))
        assertEquals(requested, BluetoothConfiguration(requested, props).native)
    }

    @Test fun oldOrIncompleteReportsNeverEraseSavedChoices() {
        for (properties in listOf("", "ro.soc.manufacturer=Samsung", "$supported=true", "$disabled=false",
            "$cap=aac", "$supported=1\n$disabled=0", "$supported=true\npersist.bluetooth.samsung.a2dp_offload.cap=aac")) {
            val report = Snapshot.from(Snapshot(pid = 1, properties = properties).bundle())
            val props = SnapdragonGuard.deviceProperties(hidden, report.properties)
            val caps = report.offloadCapabilities(props)
            assertEquals(properties, A2dpOffloadState.UNKNOWN, caps.state)
            assertSame(requested, SnapdragonGuard.sanitizeUnsupportedOffload(requested, caps))
            assertTrue(caps.allowsAdaptive)
            val saved = Bundle()
            SnapdragonGuard.sanitizeUnsupportedOffload(requested, caps)
                .writeSettings(saved::putBoolean, saved::putString, saved::putInt)
            val restored = settingsFrom(saved)
            assertTrue(restored.offloadAptxHd && restored.offloadAac && restored.offloadLdac)
        }
    }

    @Test fun bothReportedKeysMakeAnEmptyCodecListAuthoritative() {
        val report = Snapshot(pid = 1, properties = "$supported=true\n$cap=")
        val caps = report.offloadCapabilities(SnapdragonGuard.deviceProperties(hidden, report.properties))
        assertEquals(A2dpOffloadState.UNSUPPORTED, caps.state)
        assertEquals(allOff, SnapdragonGuard.sanitizeUnsupportedOffload(requested, caps))
        val defaults = settingsFrom(Bundle())
        assertTrue(defaults.offloadAptxHd)
        val sanitized = SnapdragonGuard.sanitizeUnsupportedOffload(defaults, caps)
        assertEquals(defaults.copy(offloadAptxHd = false), sanitized)
        val saved = Bundle()
        sanitized.writeSettings(saved::putBoolean, saved::putString, saved::putInt)
        val restored = settingsFrom(saved)
        assertEquals(sanitized, restored)
        assertSame(restored, SnapdragonGuard.sanitizeUnsupportedOffload(restored, caps))
    }

    @Test fun partialLocalVisibilityOnlyConfirmsExplicitResults() {
        val report = Snapshot(pid = 1)
        for (entry in listOf(supported to "true", disabled to "false", cap to "aac")) {
            val caps = report.offloadCapabilities(hidden + entry)
            assertEquals(A2dpOffloadState.UNKNOWN, caps.state)
            assertSame(requested, SnapdragonGuard.sanitizeUnsupportedOffload(requested, caps))
        }
        for (value in listOf("1", "true")) {
            assertEquals(A2dpOffloadState.DISABLED, report.offloadCapabilities(mapOf(disabled to value)).state)
            assertEquals(A2dpOffloadState.SUPPORTED, report.offloadCapabilities(mapOf(supported to value, cap to "aac")).state)
        }
        for (value in listOf("0", "false")) {
            assertEquals(A2dpOffloadState.UNSUPPORTED, report.offloadCapabilities(mapOf(supported to value)).state)
        }
        assertEquals(A2dpOffloadState.SUPPORTED, report.offloadCapabilities(fullA2dpOffloadProperties).state)
    }

    @Test fun missingSupportOrEmptyCodecListRequiresConfirmationButExplicitFalseDoesNot() {
        for (props in listOf(emptyMap(), hidden, mapOf(cap to "ldac"), mapOf(supported to "1"),
            mapOf(supported to "true", cap to " - , \t"))) {
            assertEquals(A2dpOffloadState.UNKNOWN, SnapdragonGuard.a2dpOffloadCapabilities(props, false).state)
            assertEquals(A2dpOffloadState.UNSUPPORTED, SnapdragonGuard.a2dpOffloadCapabilities(props, true).state)
        }
        for (value in listOf("false", "0")) {
            val props = fullA2dpOffloadProperties + (supported to value)
            assertEquals(A2dpOffloadState.UNSUPPORTED, SnapdragonGuard.a2dpOffloadCapabilities(props, false).state)
            assertEquals(allOff, BluetoothConfiguration(requested, props).native)
        }
    }

    @Test fun codecsAreCaseInsensitiveWholeTokensFromTheHardwareListOnly() {
        val props = mapOf(supported to "1", cap to "  SBC--aptX, aAc\tLDAC  aac, ",
            "persist.bluetooth.samsung.a2dp_offload.cap" to "aptxhd")
        val caps = SnapdragonGuard.a2dpOffloadCapabilities(props, true)
        assertEquals(setOf("sbc", "aptx", "aac", "ldac"), caps.codecs)
        assertTrue(caps.supportsCodec("AAC"))
        assertTrue(caps.isToggleAllowed("LdAc"))
        assertFalse(caps.isToggleAllowed("aptxhd"))
        assertTrue(caps.isPermanentlyUnsupported("aptXHD"))
        assertFalse(caps.isPermanentlyUnsupported("LdAc"))
        assertEquals(requested.copy(offloadAptxHd = false), BluetoothConfiguration(requested, props).native)
    }

    @Test fun permanentCleanupAndNativeGuardOnlyRemoveUnadvertisedCodecs() {
        for ((codecs, expected) in listOf(
            "sbc-aac" to allOff.copy(offloadAac = true),
            "sbc-aptxhd" to allOff.copy(offloadAptxHd = true),
            "sbc-ldac" to allOff.copy(offloadLdac = true),
            "sbc" to allOff,
        )) {
            val props = fullA2dpOffloadProperties + (cap to codecs)
            val config = BluetoothConfiguration(requested, props)
            assertSame(requested, config.requested)
            assertEquals(expected, config.nativeForOffloading(""))
            val cleaned = SnapdragonGuard.sanitizeUnsupportedOffload(requested, config.offloadCapabilities)
            assertEquals(expected, cleaned)
            assertSame(cleaned, SnapdragonGuard.sanitizeUnsupportedOffload(cleaned, config.offloadCapabilities))
        }
        assertEquals(allOff, BluetoothConfiguration(allOff, fullA2dpOffloadProperties).native)
    }

    @Test fun bluetoothAlwaysGuardsLegacyRequestsWithoutWaitingForTheApp() {
        val config = BluetoothConfiguration(requested, emptyMap())
        assertEquals(A2dpOffloadState.UNSUPPORTED, config.offloadCapabilities.state)
        assertSame(requested, config.requested)
        assertEquals(allOff, config.native)
        for (index in listOf(1, 3, 4)) {
            assertEquals(false, CodecPolicy.isOffloadAllowedForCodecIndex(config.native, index))
            assertFalse(CodecPolicy.resolveOffloadAdvanceMode(config.native, index, true))
        }
    }

    @Test fun disabledTakesPrecedenceAndKeepsEvenUnadvertisedRequests() {
        for (props in listOf(
            fullA2dpOffloadProperties + (disabled to "true"),
            mapOf(supported to "true", disabled to "true", cap to "sbc-aac"),
            mapOf(supported to "0", disabled to "1", cap to "sbc-aac"),
            mapOf(disabled to "1"),
        )) {
            val config = BluetoothConfiguration(requested, props)
            val report = Snapshot(pid = 1, properties = props.summary())
            val caps = report.offloadCapabilities(SnapdragonGuard.deviceProperties(hidden, report.properties))
            assertEquals(A2dpOffloadState.DISABLED, caps.state)
            assertEquals(config.offloadCapabilities, caps)
            if (props[cap] == "sbc-aac") assertEquals(setOf("sbc", "aac"), caps.codecs)
            assertEquals(allOff, config.native)
            assertSame(requested, SnapdragonGuard.sanitizeUnsupportedOffload(requested, caps))
            for (token in listOf("aptxhd", "aac", "ldac")) {
                assertFalse(caps.isToggleAllowed(token))
                assertFalse(caps.isPermanentlyUnsupported(token))
            }
        }
    }

    @Test fun togglingDeveloperOptionReconfiguresNativeWithoutChangingRequests() {
        val native = NativeConfiguration()
        val calls = mutableListOf<CodecSettings>()
        for (value in listOf("false", "true", "true", "false")) {
            val config = BluetoothConfiguration(requested, fullA2dpOffloadProperties + (disabled to value))
            native.apply(config.native) { calls.add(it) }
        }
        assertEquals(listOf(requested, allOff, requested), calls)
    }

    @Test fun renderingOffAndRestoringTheSavedChoiceNeverTriggersSave() {
        val changes = mutableListOf<Boolean>()
        val displayed = mutableListOf<Triple<Boolean, Boolean, Int>>()
        lateinit var binding: OffloadToggleBinding
        binding = OffloadToggleBinding("aptxhd", R.string.offload_hd, { changes.add(it) }) { checked, enabled, summary ->
            displayed.add(Triple(checked, enabled, summary))
            // スイッチのチェック変更に伴うリスナーの同期呼び出しを再現する。
            binding.select(checked)
        }
        val full = SnapdragonGuard.a2dpOffloadCapabilities(fullA2dpOffloadProperties, true)
        binding.update(SnapdragonGuard.a2dpOffloadCapabilities(hidden, false), true, true)
        binding.update(full.copy(state = A2dpOffloadState.DISABLED), true, true)
        binding.update(full, true, false)
        binding.update(full, true, true)
        binding.update(full.copy(codecs = setOf("aac")), true, true)
        binding.update(full.copy(state = A2dpOffloadState.UNSUPPORTED), true, true)
        binding.update(full, false, true)
        assertEquals(listOf(
            Triple(true, true, R.string.offload_hd),
            Triple(false, false, R.string.offload_disabled),
            Triple(true, false, R.string.offload_hd),
            Triple(true, true, R.string.offload_hd),
            Triple(false, false, R.string.offload_unsupported),
            Triple(false, false, R.string.offload_unsupported),
            Triple(false, true, R.string.offload_hd),
        ), displayed)
        assertTrue(changes.isEmpty())
        binding.select(true)
        assertEquals(listOf(true), changes)
    }
}
