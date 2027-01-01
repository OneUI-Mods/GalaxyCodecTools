package net.ryuya_dev.galaxycodectools

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AdspTelemetryTest {
    private fun parse(vararg lines: String) = AdspTelemetryParser.parse(
        lines.asSequence().map { "ADSP:[AS]: aptX Adaptive $it" }, capturedAtMs = 1234L,
    )

    @Test fun diagMaskHasTwoEscapedFramesWithLittleEndianCrc() {
        val config = AdspTelemetryParser.buildDiagMaskConfig()
        assertEquals(28, config.size)
        assertEquals(2, config.count { it.toInt() == 0x7e })
        // 各ペイロードの CRC は 0x4d3d と 0x302c。第 2 フレーム先頭の 0x7d はエスケープする。
        assertArrayEquals(byteArrayOf(
            0x73, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x3d, 0x4d, 0x7e,
            0x7d, 0x5d, 5, 0, 0, 0x1f, 0, 0, 0, 0x2c, 0x30, 0x7e,
        ), config)
    }

    @Test fun r21At48KhzNormalizesBitrateAndReadsTheRadio() {
        val data = parse(
            "48000 Hz QHS support is 0", "IMCL br_level = 3",
            "aptXEncode_SetBitRate() set to desired value 270000 kbps",
            "COP_SIDEBAND_ID_ENCODER_MODE_FEEDBACK mode value is 4096",
            "raw RSSI is -58", "Wi-fi 2.4GHz is 1",
        )
        assertEquals(1234L, data.capturedAtMs)
        assertEquals(false, data.qhsSupport)
        assertEquals(3, data.btLevel)
        assertEquals("R2.1", data.encoderFamily)
        assertEquals(270, data.bitrateKbps)
        assertEquals("HQ", data.encoderMode)
        assertEquals(-58, data.rssiDbm)
        assertEquals(true, data.wifi24GhzActive)
        assertNull(data.encoderLevel)
        assertFalse(data.losslessActive)
        assertEquals(6, data.matchedLineCount)
    }

    @Test fun r21At96KhzTracksResetAndModeFeedback() {
        val reset = "After Reset Level selected is 5, After Reset Bitrate selected is 320"
        assertEquals(320, parse(reset).bitrateKbps)
        for ((value, mode) in listOf(8192 to "LL", 16384 to "ULL", 123 to "123")) {
            val data = parse(
                "96000 Hz QHS support is 1", "br_level=0", reset,
                "aptXEncode_SetBitRate() set to desired value 340000kbps",
                "COP_SIDEBAND_ID_ENCODER_MODE_FEEDBACK mode value is $value",
                "raw RSSI is -45, Wi-fi 2.4GHz is 0",
            )
            assertEquals("R2.1", data.encoderFamily)
            assertEquals(true, data.qhsSupport)
            assertEquals(0, data.btLevel)
            assertEquals(5, data.encoderLevel)
            assertFalse(data.losslessActive)
            assertEquals(340, data.bitrateKbps)
            assertEquals(mode, data.encoderMode)
            assertEquals(-45, data.rssiDbm)
            assertEquals(false, data.wifi24GhzActive)
            assertEquals(6, data.matchedLineCount)
        }
    }

    @Test fun r22At44100HzKeepsTheCapWhenExitingAtAnotherLevel() {
        val data = parse(
            "44100 Hz QHS support is 1", "quality level received is 3",
            "encLevelHqStateMachine - entry HQ state level 2, rfLevelCap 3",
            "encLevelHqStateMachine exit HQ state level 4", "STATE_ENCLEVEL_4",
            "Packet size is 970. Payload size is 950", "Bitrate selected is 420",
        )
        assertEquals(true, data.qhsSupport)
        assertEquals("R2.2/R3", data.encoderFamily)
        assertEquals(3, data.btLevel)
        assertEquals(3, data.rfLevelCap)
        assertEquals(4, data.encoderLevel)
        assertEquals("STATE_ENCLEVEL_4", data.encoderStateName)
        assertFalse(data.losslessActive)
        assertEquals(970, data.packetSizeBytes)
        assertEquals(950, data.payloadSizeBytes)
        assertEquals(420, data.bitrateKbps)
    }

    @Test fun r22DistinguishesLosslessFromQhsSupport() {
        val entry = "encLevelHqStateMachine - entry HQ state level 5, rfLevelCap 5"
        assertTrue(parse(entry).losslessActive)
        val name = "STATE_ENCLEVEL_5_LOSSLESS"
        val data = parse("QHS support is 1", "quality level received is 5", entry, name, "State12")
        assertEquals(name, data.encoderStateName)
        assertEquals(5, data.encoderLevel)
        assertTrue(data.losslessActive)
        for (state in listOf(name, "State12", "state12")) {
            assertTrue(parse(state).losslessActive)
            val after = parse("QHS support is 1", state, "encLevelHqStateMachine exit HQ state level 4")
            assertFalse(after.losslessActive)
            assertEquals(4, after.encoderLevel)
            assertEquals("", after.encoderStateName)
        }
    }

    @Test fun s26UltraState12IsLosslessUntilLevelDrops() {
        val lines = arrayOf(
            "QHS support is 1",
            "quality level received is 5",
            "encLevelHqStateMachine - entry HQ state level 12, rfLevelCap 5",
            "Packet size is 968. Payload size is 960",
        )
        val data = parse(*lines)
        assertTrue(data.losslessActive)
        assertEquals(12, data.encoderLevel)
        assertEquals("", data.encoderStateName)
        assertEquals(5, data.btLevel)
        assertEquals(5, data.rfLevelCap)
        assertEquals(968, data.packetSizeBytes)
        assertEquals(960, data.payloadSizeBytes)
        assertEquals(12, parse(*lines, "state12").encoderLevel)

        val after = parse(*lines, "encLevelHqStateMachine - entry HQ state level 3, rfLevelCap 4")
        assertFalse(after.losslessActive)
        assertEquals(3, after.encoderLevel)
        assertEquals(4, after.rfLevelCap)
    }

    @Test fun lastValidReadingWinsWithinAndAcrossLines() {
        val data = parse(
            "QHS support is 0", "quality level received is 5", "STATE_ENCLEVEL_5_LOSSLESS",
            "QHS support is 1", "quality level received is 2", "quality level received is 99",
            "STATE_ENCLEVEL_5_LOSSLESS -> STATE_ENCLEVEL_2",
            "mode value is 8192, mode value is 4096", "mode value is 9999999999999",
            "raw RSSI is -30", "raw RSSI is -64",
        )
        assertEquals(true, data.qhsSupport)
        assertEquals(2, data.btLevel)
        assertEquals(2, data.encoderLevel)
        assertEquals("STATE_ENCLEVEL_2", data.encoderStateName)
        assertEquals("HQ", data.encoderMode)
        assertEquals(-64, data.rssiDbm)
        assertFalse(data.losslessActive)
        assertEquals(9, data.matchedLineCount)
    }

    @Test fun changingFamiliesDoesNotKeepStaleLosslessOrPacketInformation() {
        val data = parse("STATE_ENCLEVEL_5_LOSSLESS", "Packet size is 1000 Payload size is 990",
            "br_level=4", "aptXEncode_SetBitRate() set to desired value 340 kbps")
        assertEquals("R2.1", data.encoderFamily)
        assertEquals(340, data.bitrateKbps)
        assertNull(data.encoderLevel)
        assertNull(data.packetSizeBytes)
        assertNull(data.payloadSizeBytes)
        assertFalse(data.losslessActive)
    }

    @Test fun emptyAndUnrelatedInputAreNotMeasurements() {
        for (data in listOf(parse(), parse("QHS support is 10", "br_level = 6", "IMCL", "Wi-fi 2.4GHz is 12"))) {
            assertEquals(0, data.matchedLineCount)
            assertTrue(data.sampleLines.isEmpty())
            assertNull(data.qhsSupport)
            assertNull(data.btLevel)
            assertEquals("", data.encoderFamily)
            assertFalse(data.losslessActive)
        }
    }

    @Test fun captureCommandUsesPrivateShellOwnedWorkspaceAndFindsNestedLogs() {
        val config = File("/data/user/0/net.ryuya_dev.galaxycodectools/cache/diag.cfg")
        val command = AdspTelemetryReader.captureCommand(config, durationSeconds = 3)
        val lines = command.lines()

        assertFalse(Regex("""gct_adsp_diag[._]\d+""").containsMatchIn(command))
        assertFalse("/sdcard/" in command || "/storage/" in command)
        assertEquals("WORK=$(mktemp -d /data/local/tmp/gct_adsp_diag.XXXXXX) || exit 1",
            lines.single { it.startsWith("WORK=") })
        assertTrue($$"""trap 'rm -rf "$WORK"' EXIT""" in lines)
        assertTrue($$"""trap 'rm -f "$RAW"; rm -rf "$WORK"' EXIT""" in lines)
        assertTrue($$"""CFG="$WORK/diag.cfg"""" in lines)
        assertTrue($$"""chmod 0700 "$WORK" && chmod 0600 "$CFG" && chown 2000:2000 "$CFG" "$WORK" || exit 1""" in lines)
        val reader = command.substringAfter("su 2000 -c", "").substringBefore($$"""' > "$RAW" || exit 1""")
        assertTrue($$"""[ "$(id -u)" = 2000 ] || exit 1""" in reader)
        assertTrue("strings <" in reader)
        assertTrue($$"""find "$WORK" -maxdepth 3 -type f \( -name "*.qmdl" -o -name "*.qmdl2" \)""" in reader)
        assertTrue($$"""[ -f "$file" ] && [ ! -L "$file" ] || continue""" in command)
    }

    @Test fun readerExitCodeIsCheckedBeforeFilteringAndEmptyMatchesRemainValid() {
        val command = AdspTelemetryReader.captureCommand(File("diag.cfg"), 3)
        val creation = command.indexOf("RAW=$(mktemp /data/local/gct_adsp_raw.XXXXXX) || exit 1")
        val reader = command.indexOf("su 2000 -c")
        val checked = command.indexOf($$"""' > "$RAW" || exit 1""")
        val filter = command.indexOf($$"""grep -Eo 'ADSP:[[:space:]]*\[AS\]:.*' "$RAW" |""")
        assertTrue(command.indexOf("umask 077") in 0 until creation)
        assertTrue(creation < reader && reader < checked && checked < filter)
        assertFalse("' | grep" in command)
        assertFalse("exit 1" in command.substring(filter))
        assertTrue(command.endsWith("tail -n 250 | cut -b 1-1024"))
    }

    @Test fun captureDistinguishesPermissionToolAndAudioFailures() {
        fun result(root: RootResult) = AdspTelemetryReader.captureResult(root)
        assertTrue(result(RootResult(false, "", rootDenied = true)).rootDenied)
        assertTrue(result(RootResult(false, "GCT_DIAG_UNAVAILABLE")).toolUnavailable)
        val error = result(RootResult(false, "計測失敗"))
        assertFalse(error.noAudioData)
        assertFalse(error.success)
        assertTrue(error.errorDetail.isNotBlank())
        val empty = result(RootResult(true, "ADSP:[AS]: IMCL"))
        assertTrue(empty.noAudioData)
        assertFalse(empty.success)
        assertNull(empty.snapshot)
        val measured = result(RootResult(true, "ADSP:[AS]: QHS support is 0"))
        assertTrue(measured.success)
        assertEquals(false, measured.snapshot?.qhsSupport)
    }

    @Test fun reportIncludesOnlyTheLatestEightSanitizedSamplesWhenProvided() {
        val address = "AB:cd:EF:01:02:03"
        val data = AdspTelemetryParser.parse((1..10).asSequence().map {
            "ADSP:[AS]: raw RSSI is -$it\u0000peer=$address"
        }, 42L)
        assertEquals(10, data.matchedLineCount)
        assertEquals(8, data.sampleLines.size)
        assertTrue("RSSI is -3" in data.sampleLines.first())
        assertTrue("RSSI is -10" in data.sampleLines.last())
        assertTrue(data.sampleLines.all { "<MAC>" in it && '\u0000' !in it && address !in it })
        fun report(last: AdspTelemetrySnapshot?) = DiagnosticReportBuilder.build(
            "0.3.20", 32, emptyMap(), CodecSettings(), Snapshot(pid = 1), emptyList(), adspTelemetry = last,
        )
        assertFalse("[ADSP Live Telemetry]" in report(null))
        val text = report(data)
        assertTrue("[ADSP Live Telemetry]" in text)
        assertTrue("capturedAtMs=42" in text)
        assertTrue("matchedLineCount=10" in text)
        assertTrue("rssiDbm=-10" in text)
        assertEquals(8, text.lineSequence().count { it.startsWith("sample=") })
        assertFalse(address in text)
    }

    @Test fun switchingEncoderFamiliesClearsBluetoothLevelUntilNewMeasurement() {
        val rate = "aptXEncode_SetBitRate() set to desired value 340 kbps"
        val state = "STATE_ENCLEVEL_2"
        val quality = "quality level received is 3"
        val level = "br_level=4"
        assertNull(parse(quality, rate).btLevel)
        assertNull(parse(level, state).btLevel)
        assertEquals(3, parse(quality, state).btLevel)
        assertEquals(4, parse(level, rate).btLevel)
        assertEquals(4, parse(quality, rate, level).btLevel)
        assertEquals(3, parse(level, state, quality).btLevel)
    }
}
