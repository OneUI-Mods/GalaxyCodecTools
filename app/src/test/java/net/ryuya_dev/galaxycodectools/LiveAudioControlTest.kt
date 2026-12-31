package net.ryuya_dev.galaxycodectools

import android.os.Bundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LiveAudioControlTest {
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
    private val ldac = current.copy(sampleRate = 15, bitsPerSample = 7, channelMode = 3)
    private val sbc = A2dpCodecEntry(0, "SBC", 0L, 3, 1, 3, codecSpecific1 = 71L, priority = 100)
    private val output = LeAudioCodecSpec(255, 1_000_000, 512, 8, 2, 2, 130, 30, 150, "aptX Adaptive LE")
    private val input = LeAudioCodecSpec(0, -1, 32, 1, 1, 1, 60)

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
