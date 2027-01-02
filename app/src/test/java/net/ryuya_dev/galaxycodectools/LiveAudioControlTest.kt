package net.ryuya_dev.galaxycodectools

import android.os.Bundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveAudioControlTest {
    private fun reportResponse(active: Boolean) = Bundle().apply { putBoolean("active", active) }

    @Test fun livePushWaitsForACommandAndStopsWhenObserversLeave() {
        val gate = LiveAudioPushGate()
        assertFalse(gate.isActive)
        gate.onCommandReceived()
        assertTrue(gate.isActive)
        gate.onReportResponse(gate.beginReport(), reportResponse(true))
        assertTrue(gate.isActive)
        gate.onReportResponse(gate.beginReport(), reportResponse(false))
        assertFalse(gate.isActive)
        gate.onCommandReceived()
        assertTrue(gate.isActive)
    }

    @Test fun newCommandInvalidatesResponsesFromEarlierReports() {
        val gate = LiveAudioPushGate()
        gate.onCommandReceived()
        val previous = gate.beginReport()
        gate.onCommandReceived()
        gate.onReportResponse(previous, reportResponse(false))
        assertTrue(gate.isActive)
        gate.onReportResponse(previous, null)
        assertTrue(gate.isActive)
        gate.onReportResponse(gate.beginReport(), reportResponse(false))
        gate.onReportResponse(previous, reportResponse(true))
        assertFalse(gate.isActive)
    }

    @Test fun livePushSurvivesReloadAndLegacyResponsesButStopsOnMissingResponse() {
        val gate = LiveAudioPushGate(initialActive = true)
        assertTrue(gate.isActive)
        gate.onReportResponse(gate.beginReport(), Bundle())
        assertTrue(gate.isActive)
        gate.onReportResponse(gate.beginReport(), null)
        assertFalse(gate.isActive)
    }

    @Test fun forcedReplyCanResumePushAfterAnEarlierReportStoppedIt() {
        for (response in listOf(reportResponse(true), Bundle())) {
            val gate = LiveAudioPushGate()
            gate.onCommandReceived()
            gate.onReportResponse(gate.beginReport(), reportResponse(false))
            assertFalse(gate.isActive)
            gate.onReportResponse(gate.beginReport(), response)
            assertTrue(gate.isActive)
        }
    }

    @Test fun lhdcToggleUsesMeasuredFirmwareAndOnlyEnablesAfterConfirmation() {
        fun ui(status: String, sdk: Int) = Snapshot(pid = 1, nativeStatus = status).lhdcv5Ui(sdk)
        val initial = CodecSettings()
        val beta = ui("", 36)
        assertEquals(Lhdcv5Ui(false, true), beta)
        assertEquals(beta, ui("state=waiting_library;gates=0x0;sink_sbc_idx=-1", 36))
        assertEquals(beta, ui("gates=0x9;sink_sbc_idx=12", 37))
        assertEquals(false, beta.enabled(initial))
        val saved = beta.confirmBeta(initial)
        assertEquals(initial.copy(unlockLhdcv5Beta = true), saved)
        assertEquals(true, beta.enabled(saved))
        val stock = ui("gates=0xf;sink_sbc_idx=13", 36)
        assertEquals(stock, ui("gates=0x0", 37))
        assertEquals(true, stock.enabled(initial))
        assertEquals(false, stock.enabled(saved.copy(unlockLhdcv5 = false)))
        assertEquals(initial, stock.confirmBeta(initial))
        assertEquals(initial, ui("gates=0x9;sink_sbc_idx=11", 35).confirmBeta(initial))
        assertEquals(initial, ui("gates=0x9;sink_sbc_idx=12", 35).confirmBeta(initial))
        assertEquals(initial, ui("gates=0x9;sink_sbc_idx=11", 36).confirmBeta(initial))
        assertEquals(initial, ui("gates=0x9;sink_sbc_idx=12;rva_loop_patch=0x0", 36).confirmBeta(initial))
        val disabled = initial.copy(masterEnabled = false)
        assertEquals(disabled, beta.confirmBeta(disabled))
        assertEquals(A2dpSetting.LHDC_BITRATE, LiveAudioState(a2dpConnected = true,
            a2dpCurrent = A2dpCodecEntry(11, "LHDC V5")).inlineA2dpSetting)
        assertNull(LiveAudioState(a2dpConnected = true,
            a2dpCurrent = A2dpCodecEntry(7, "Samsung Seamless Codec")).inlineA2dpSetting)
    }

    private val current = A2dpCodecEntry(4, "LDAC", 2852204031L, 8, 4, 2,
        LDAC_QUALITY_ABR, Long.MAX_VALUE, Long.MIN_VALUE, 47L, 500)
    @Test fun activationChecksEveryPlaybackParameterButIgnoresPriorityAndDisplayName() {
        assertEquals(true, current.matchesPlayback(current.copy(priority = 0, name = "ldac")))
        for (changed in listOf(null, current.copy(index = 5), current.copy(sampleRate = 2),
            current.copy(bitsPerSample = 2), current.copy(channelMode = 1),
            current.copy(codecSpecific1 = 0), current.copy(codecSpecific2 = 0),
            current.copy(codecSpecific3 = 0), current.copy(codecSpecific4 = 0))) {
            assertEquals(false, current.matchesPlayback(changed))
        }
    }

    private val ldac = current.copy(sampleRate = 15, bitsPerSample = 7, channelMode = 3)
    private val sbc = A2dpCodecEntry(0, "SBC", 0L, 3, 1, 3, codecSpecific1 = 71L, priority = 100)
    private val output = LeAudioCodecSpec(255, 1_000_000, 512, 8, 2, 2, 130, 30, 150, "aptX Adaptive LE")
    private val input = LeAudioCodecSpec(0, -1, 32, 1, 1, 1, 60)

    private val buds = LiveAudioDevice(
        key = "00:00:00:00:00:AA", label = "Galaxy Buds2", a2dpConnected = true, a2dpActive = true,
        a2dpCurrent = sbc, a2dpSelectable = listOf(sbc, ldac),
    )
    private val earphones = LiveAudioDevice(
        key = "00:00:00:00:00:BB", label = "EarFun Air Pro 4",
        leAudioDeviceSupported = true, leAudioDeviceEnabled = true, leAudioConnected = true, leAudioGroupId = 1,
        leAudioCurrentOut = output, leAudioCurrentIn = input, leAudioSelectableOut = listOf(output, input),
    )

    @Test fun multiDeviceStatePreservesIndependentProfilesAndStandbyCodecs() {
        val state = LiveAudioState(bluetoothOn = true, leAudioServiceAvailable = true,
            devices = listOf(buds, earphones)).withPrimaryDevice(buds)
        val data = state.toBundle()
        assertNull(data.getString("key"))
        assertEquals(earphones.key, data.getBundle("dev1")?.getString("key"))
        val restored = LiveAudioState.fromBundle(data)
        assertEquals(state, restored)
        assertEquals(buds.label, restored.deviceLabel)
        assertEquals(false, restored.leAudioDeviceEnabled)
        assertEquals(-1, restored.leAudioGroupId)
        assertNull(restored.leAudioCurrentOut)
        assertEquals(true, earphones.isConnected)
        assertEquals(false, earphones.isActive)
        assertEquals(true, earphones.useLeAudio)
        assertEquals(false, earphones.copy(a2dpActive = true).useLeAudio)
        assertEquals(true, earphones.copy(a2dpActive = true, leAudioActive = true).useLeAudio)
    }

    @Test fun deviceAndCapabilityLimitsApplyInBothDirections() {
        val device = earphones.copy(a2dpSelectable = List(65) { sbc.copy(index = it) },
            leAudioSelectableOut = List(65) { output.copy(octetsPerFrame = it) })
        val data = LiveAudioState(devices = List(17) { device.copy(key = "device$it") }).toBundle()
        val first = requireNotNull(data.getBundle("dev0"))
        assertNull(data.getBundle("dev16"))
        assertNull(first.getLongArray("a2dp64"))
        assertNull(first.getIntArray("le64"))
        data.putBundle("dev16", first)
        first.putLongArray("a2dp64", first.getLongArray("a2dp0"))
        first.putIntArray("le64", first.getIntArray("le0"))
        val restored = LiveAudioState.fromBundle(data).devices
        assertEquals(16, restored.size)
        assertEquals(device.a2dpSelectable.take(64), restored.first().a2dpSelectable)
        assertEquals(device.leAudioSelectableOut.take(64), restored.first().leAudioSelectableOut)
    }

    @Test fun selectionPrefersTheRequestedDeviceThenActiveThenFirst() {
        val state = LiveAudioState(devices = listOf(earphones, buds))
        assertEquals(earphones, state.selectedDevice(earphones.key))
        for (key in listOf(null, "", "absent")) assertEquals(buds, state.selectedDevice(key))
        val idle = state.copy(devices = listOf(earphones, buds.copy(a2dpActive = false)))
        assertEquals(earphones, idle.selectedDevice("absent"))
        assertEquals(buds, state.copy(devices = listOf(buds)).selectedDevice(earphones.key))
        assertNull(LiveAudioState().selectedDevice(buds.key))
        assertEquals(buds.copy(key = ""), LiveAudioState().withPrimaryDevice(buds).resolveDevices().single())
        for (legacy in listOf(LiveAudioState(deviceLabel = "機器"), LiveAudioState(leAudioDeviceSupported = true),
            LiveAudioState(leAudioDeviceEnabled = true), LiveAudioState(leAudioConnected = true))) {
            assertEquals("", legacy.resolveDevices().single().key)
        }
    }

    @Test fun inlineSettingsUseOnlyTheSelectedDevice() {
        val headphones = buds.copy(key = "second", a2dpActive = false, a2dpCurrent = A2dpCodecEntry(11, "LHDC V5"))
        val state = LiveAudioState(devices = listOf(headphones, buds, earphones))
        assertEquals(A2dpSetting.SBC_XQ, state.inlineA2dpSetting)
        assertEquals(A2dpSetting.LHDC_BITRATE, state.selectedDevice(headphones.key)?.inlineA2dpSetting)
        assertNull(state.selectedDevice(earphones.key)?.inlineA2dpSetting)
    }

    @Test fun targetKeysAreNormalizedAndCanUseAnAddresslessGroup() {
        assertEquals(buds.key, liveAudioDeviceKey(" 00:00:00:00:00:aa ", 7))
        assertEquals("le:0", liveAudioDeviceKey("", 0))
        assertEquals("le:7", liveAudioDeviceKey(null, 7))
    }

    @Test fun onlyAdaptiveNeedsQualcommBluetoothForLiveSelection() {
        for (entry in listOf(sbc, ldac, A2dpCodecEntry(5, "LC3"), A2dpCodecEntry(3, "aptX HD"))) {
            assertEquals(true, entry.selectableOn(false))
        }
        for (entry in listOf(A2dpCodecEntry(5, "aptX Adaptive"),
            A2dpCodecEntry(5, "vendor", SettingsCodecListPolicy.CODEC_ID_APTX_ADAPTIVE))) {
            assertEquals(false, entry.selectableOn(false))
            assertEquals(true, entry.selectableOn(true))
        }
    }

    @Test fun stateRoundTripsAllProfilesAndResultWithoutFrameworkObjects() {
        val state = LiveAudioState(
            updatedAt = 5_000_000_000L, bluetoothOn = true, deviceLabel = "テスト用ヘッドホン",
            a2dpConnected = true, a2dpActive = true, dualPlayActive = true,
            a2dpCurrent = current, a2dpSelectable = listOf(sbc, ldac),
            leAudioServiceAvailable = true, leAudioDeviceSupported = true, leAudioDeviceEnabled = true,
            leAudioGameModeAvailable = true, leAudioInGame = true,
            leAudioConnected = true, leAudioActive = true, leAudioGroupId = 15,
            leAudioCurrentOut = output, leAudioCurrentIn = input, leAudioSelectableOut = listOf(output, input),
            lastCommandSeq = Long.MAX_VALUE, lastCommandOk = false, lastCommandReason = "dual_play",
        )
        assertEquals(state, LiveAudioState.fromBundle(state.toBundle()))
        val gameOff = state.copy(leAudioInGame = false)
        assertEquals(gameOff, LiveAudioState.fromBundle(gameOff.toBundle()))
        assertEquals(LiveAudioState(), LiveAudioState.fromBundle(Bundle()))
        assertEquals(LiveAudioState(), LiveAudioState.fromBundle(LiveAudioState().toBundle()))
    }

    @Test fun bundleReadsAtMost64EntriesPerProfileBeforeMergingCapabilities() {
        val a2dp = List(64) { sbc.copy(index = it) }
        val le = List(65) { output.copy(octetsPerFrame = 60 + it) }
        val state = LiveAudioState(
            a2dpSelectable = a2dp + sbc.copy(sampleRate = 8),
            leAudioSelectableOut = le,
        )
        val restored = LiveAudioState.fromBundle(state.toBundle())
        assertEquals(a2dp, restored.a2dpSelectable)
        assertEquals(le.take(64), restored.leAudioSelectableOut)
    }

    @Test fun inlineA2dpSettingFollowsTheConnectedCodecAndExcludesLegacyIndices() {
        val connected = LiveAudioState(a2dpConnected = true, a2dpCurrent = sbc)
        fun settingFor(index: Int, name: String) =
            connected.copy(a2dpCurrent = A2dpCodecEntry(index, name)).inlineA2dpSetting

        assertEquals(A2dpSetting.SBC_XQ, connected.inlineA2dpSetting)
        assertEquals(A2dpSetting.LHDC_BITRATE, settingFor(7, "LHDC v5"))
        assertEquals(A2dpSetting.LATENCY, settingFor(5, "aptX Adaptive"))
        assertNull(settingFor(7, "Samsung ssc"))
        assertNull(settingFor(5, "lc3"))
        assertNull(settingFor(4, "LDAC"))
        assertNull(connected.copy(a2dpCurrent = null).inlineA2dpSetting)
        assertNull(connected.copy(a2dpConnected = false).inlineA2dpSetting)
    }

    @Test fun a2dpControlsFollowLatestSettingsWithoutSavingDuringRefresh() {
        var settings = CodecSettings()
        val saved = mutableListOf<CodecSettings>()
        val binding = A2dpSettingsBinding({ settings }) {
            saved.add(it)
            settings = it
        }
        val displayed = mutableListOf<CodecSettings>()
        fun refresh() = binding.update { current ->
            displayed.add(current)
            // 表示更新に伴い異なる値が通知されても、どの設定も書き戻さない。
            binding.selectBitrate(LhdcBitrate.HIGH_1000)
            binding.selectSbcXq(SbcXqMode.XQ_452)
            binding.selectLowLatency(!current.lowLatencyMode)
            binding.selectUltraLowLatency(!current.ultraLowLatencyMode)
        }

        refresh()
        val latest = CodecSettings(lhdcBitrate = LhdcBitrate.HIGH_900, sbcXqMode = SbcXqMode.MAX_3M,
            lowLatencyMode = true, ultraLowLatencyMode = true, unlockOpus = true)
        settings = latest
        refresh()
        assertEquals(listOf(CodecSettings(), latest), displayed)
        assertEquals(emptyList<CodecSettings>(), saved)

        binding.selectBitrate(LhdcBitrate.MID_500)
        binding.selectSbcXq(SbcXqMode.XQ_551)
        binding.selectUltraLowLatency(false)
        binding.selectLowLatency(false)
        val bitrate = latest.copy(lhdcBitrate = LhdcBitrate.MID_500)
        val xq = bitrate.copy(sbcXqMode = SbcXqMode.XQ_551)
        val ultraOff = xq.copy(ultraLowLatencyMode = false)
        val latencyOff = ultraOff.copy(lowLatencyMode = false)
        refresh()
        assertEquals(latencyOff, displayed.last())
        assertEquals(listOf(bitrate, xq, ultraOff, latencyOff), saved)
    }

    @Test fun allCommandsRoundTripIncludingAutomaticOutput() {
        val commands = listOf(
            AudioControlCommand.Refresh(1L),
            AudioControlCommand.SetA2dpPreference(2L, 4, 8, 4, 2, LDAC_QUALITY_HQ, 5000000000L, -1L, Long.MIN_VALUE),
            AudioControlCommand.SetLeAudioDeviceEnabled(3L, true),
            AudioControlCommand.SetLeAudioDeviceEnabled(4L, false),
            AudioControlCommand.SetLeAudioOutput(5L, output),
            AudioControlCommand.SetLeAudioGameMode(6L, true),
            AudioControlCommand.SetLeAudioGameMode(7L, false),
            AudioControlCommand.SetLeAudioOutput(Long.MAX_VALUE, null),
        )
        for (command in commands) assertEquals(command, AudioControlCommand.fromBundle(command.toBundle()))
    }

    @Test fun incompleteCommandsCannotSilentlyResetPreferences() {
        assertNull(AudioControlCommand.fromBundle(Bundle()))
        val a2dp = AudioControlCommand.SetA2dpPreference(5L, 4, 8, 4, 2, LDAC_QUALITY_SQ, 0L, 0L, 0L).toBundle()
        a2dp.remove("codecIndex")
        assertNull(AudioControlCommand.fromBundle(a2dp))
        val toggle = AudioControlCommand.SetLeAudioDeviceEnabled(1L, true).toBundle()
        toggle.remove("enabled")
        assertNull(AudioControlCommand.fromBundle(toggle))
        val game = AudioControlCommand.SetLeAudioGameMode(3L, true).toBundle()
        assertEquals("game", game.getString("command"))
        game.remove("enabled")
        assertNull(AudioControlCommand.fromBundle(game))
        val manual = AudioControlCommand.SetLeAudioOutput(2L, output).toBundle()
        manual.putIntArray("output", intArrayOf(0))
        assertNull(AudioControlCommand.fromBundle(manual))
    }

    @Test fun commandsKeepTheirTargetsAndReadLegacyRequests() {
        val preference = AudioControlCommand.SetA2dpPreference(1L, 4, 8, 4, 2, 0, 0, 0, 0, buds.key)
        val toggle = AudioControlCommand.SetLeAudioDeviceEnabled(2L, false, earphones.key)
        val manual = AudioControlCommand.SetLeAudioOutput(3L, output, 1)
        val automatic = AudioControlCommand.SetLeAudioOutput(4L, null, 0)
        val activate = AudioControlCommand.SetActiveDevice(5L, earphones.key)
        for (command in listOf(preference, toggle, manual, automatic, activate)) {
            assertEquals(command, AudioControlCommand.fromBundle(command.toBundle()))
        }
        assertEquals("activate", activate.toBundle().getString("command"))
        fun legacy(command: AudioControlCommand, field: String) =
            AudioControlCommand.fromBundle(command.toBundle().apply { remove(field) })
        assertEquals(preference.copy(targetKey = ""), legacy(preference, "targetKey"))
        assertEquals(toggle.copy(targetKey = ""), legacy(toggle, "targetKey"))
        assertEquals(manual.copy(groupId = -1), legacy(manual, "groupId"))
        assertNull(legacy(activate, "targetKey"))
        for (key in listOf("", " ", null)) {
            assertNull(AudioControlCommand.fromBundle(activate.toBundle().apply { putString("targetKey", key) }))
        }
        assertNull(AudioControlCommand.fromBundle(toggle.toBundle().apply { putInt("targetKey", 1) }))
        assertNull(AudioControlCommand.fromBundle(manual.toBundle().apply { putString("groupId", "1") }))
        assertNull(AudioControlCommand.fromBundle(automatic.copy(groupId = -2).toBundle()))
    }

    @Test fun duplicateIndicesMergeMasksInOriginalOrder() {
        val first = current.copy(sampleRate = 3, bitsPerSample = 1, channelMode = 1)
        val second = current.copy(sampleRate = 12, bitsPerSample = 6, channelMode = 2, priority = 2)
        val split = listOf(first, sbc, second, first)
        assertEquals(listOf(ldac, sbc), mergeSelectableCapabilities(split))
        val state = LiveAudioState(a2dpSelectable = split)
        assertEquals(listOf(ldac, sbc), LiveAudioState.fromBundle(state.toBundle()).a2dpSelectable)
        assertEquals(emptyList<A2dpCodecEntry>(), mergeSelectableCapabilities(emptyList()))
    }

    @Test fun switchingCodecNeverInheritsOldValuesOrCapabilitySpecifics() {
        val expected = A2dpCodecEntry(0, "SBC", 0L, priority = 1_000_000)
        assertEquals(expected, buildA2dpPreferenceParams(current, listOf(sbc, ldac), targetCodecIndex = 0))
        assertEquals(expected, buildA2dpPreferenceParams(null, listOf(sbc), targetCodecIndex = 0))
        assertNull(buildA2dpPreferenceParams(current, listOf(ldac), targetCodecIndex = 0))
        assertNull(buildA2dpPreferenceParams(null, listOf(ldac), targetSampleRate = 2))
    }

    @Test fun switchingToLdacUsesOnlyAdvertisedDefaults() {
        val expected = A2dpCodecEntry(4, "LDAC", ldac.extendedId, 8, 4, 2, priority = 1_000_000)
        assertEquals(expected, buildA2dpPreferenceParams(sbc, listOf(ldac), targetCodecIndex = 4))
        val partial = ldac.copy(sampleRate = 3, bitsPerSample = 1)
        assertEquals(expected.copy(sampleRate = 0, bitsPerSample = 0),
            buildA2dpPreferenceParams(sbc, listOf(partial), targetCodecIndex = 4))
        assertEquals(expected.copy(sampleRate = 0, bitsPerSample = 0, channelMode = 0),
            buildA2dpPreferenceParams(sbc, listOf(partial.copy(channelMode = 0)), targetCodecIndex = 4))
    }

    @Test fun editingOneParameterPreservesEveryOtherValue() {
        val expected = current.copy(priority = 1_000_000)
        val entries = listOf(ldac)
        assertEquals(expected.copy(sampleRate = 2),
            buildA2dpPreferenceParams(current, entries, targetCodecIndex = 4, targetSampleRate = 2))
        assertEquals(expected.copy(bitsPerSample = 2),
            buildA2dpPreferenceParams(current, entries, targetBitsPerSample = 2))
        assertEquals(expected.copy(channelMode = 1),
            buildA2dpPreferenceParams(current, entries, targetChannelMode = 1))
        val qualities = listOf(LDAC_QUALITY_HQ, LDAC_QUALITY_SQ, LDAC_QUALITY_MQ, LDAC_QUALITY_ABR)
        assertEquals((1000L..1003L).toList(), qualities)
        for (quality in qualities) {
            assertEquals(expected.copy(codecSpecific1 = quality),
                buildA2dpPreferenceParams(current, entries, targetCodecSpecific1 = quality))
        }
    }

    @Test fun unsupportedOrCompositeValuesAreRejectedEvenWithUnknownMasks() {
        val limited = listOf(current)
        assertNull(buildA2dpPreferenceParams(current, limited, targetSampleRate = 1))
        assertNull(buildA2dpPreferenceParams(current, limited, targetBitsPerSample = 2))
        assertNull(buildA2dpPreferenceParams(current, limited, targetChannelMode = 1))
        val unknown = listOf(A2dpCodecEntry(4, "LDAC"))
        assertEquals(current.copy(sampleRate = 1, bitsPerSample = 2, channelMode = 1, priority = 1_000_000),
            buildA2dpPreferenceParams(current, unknown, targetSampleRate = 1, targetBitsPerSample = 2, targetChannelMode = 1))
        for (invalid in listOf(0, 3, -1, Int.MIN_VALUE)) {
            assertNull(buildA2dpPreferenceParams(current, unknown, targetSampleRate = invalid))
            assertNull(buildA2dpPreferenceParams(current, unknown, targetBitsPerSample = invalid))
            assertNull(buildA2dpPreferenceParams(current, unknown, targetChannelMode = invalid))
        }
    }

    @Test fun labelsUseA2dpBitValues() {
        assertEquals(listOf("44.1 kHz", "48 kHz", "88.2 kHz", "96 kHz", "176.4 kHz", "192 kHz"),
            a2dpSampleRates.map(::sampleRateLabel))
        assertEquals(listOf("16 bit", "24 bit", "32 bit"), a2dpBitDepths.map(::bitsPerSampleLabel))
        assertEquals(listOf("モノラル", "ステレオ"), a2dpChannelModes.map { channelModeLabel(it, "モノラル", "ステレオ") })
        assertEquals("—", channelModeLabel(0))
    }
}
