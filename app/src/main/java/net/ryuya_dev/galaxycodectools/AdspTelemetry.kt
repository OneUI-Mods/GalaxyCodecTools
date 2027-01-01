package net.ryuya_dev.galaxycodectools

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File

internal data class AdspTelemetrySnapshot(
    val capturedAtMs: Long,
    val qhsSupport: Boolean? = null,
    val btLevel: Int? = null,
    val rfLevelCap: Int? = null,
    val encoderFamily: String = "",
    val encoderLevel: Int? = null,
    val encoderStateName: String = "",
    val losslessActive: Boolean = false,
    val bitrateKbps: Int? = null,
    val encoderMode: String = "",
    val packetSizeBytes: Int? = null,
    val payloadSizeBytes: Int? = null,
    val rssiDbm: Int? = null,
    val wifi24GhzActive: Boolean? = null,
    val matchedLineCount: Int = 0,
    val sampleLines: List<String> = emptyList(),
)

internal data class AdspCaptureResult(
    val success: Boolean,
    val snapshot: AdspTelemetrySnapshot? = null,
    val rootDenied: Boolean = false,
    val toolUnavailable: Boolean = false,
    val noAudioData: Boolean = false,
    val errorDetail: String = "",
)

internal object AdspTelemetryParser {
    private const val R21 = "R2.1"
    private const val R22 = "R2.2/R3"

    fun buildDiagMaskConfig(): ByteArray {
        val output = ByteArrayOutputStream(28)
        fun writeEscaped(value: Int) {
            if (value == 0x7d || value == 0x7e) {
                output.write(0x7d)
                output.write(value xor 0x20)
            } else {
                output.write(value)
            }
        }
        fun writeFrame(payload: ByteArray) {
            var crc = 0xffff
            for (byte in payload) {
                val value = byte.toInt() and 0xff
                crc = crc xor value
                repeat(8) {
                    crc = (crc ushr 1) xor (if (crc and 1 != 0) 0x8408 else 0)
                }
                writeEscaped(value)
            }
            // CRC はエスケープ前のデータから求め、下位バイトから送る。
            crc = crc xor 0xffff
            writeEscaped(crc and 0xff)
            writeEscaped(crc ushr 8)
            output.write(0x7e)
        }

        // 全ログマスクを無効にし、F3 のリアルタイムメッセージだけを有効にする。
        writeFrame(byteArrayOf(0x73) + ByteArray(12))
        writeFrame(byteArrayOf(0x7d, 5, 0, 0, 0x1f, 0, 0, 0))
        return output.toByteArray()
    }

    // 同じ行に複数の値や遷移元と遷移先が並ぶ場合も、出現順に適用する。
    private val reading = Regex(listOf(
        """QHS support is\s+(?<qhs>[01])\b""",
        """br_level\s*=\s*(?<br>\d+)\b""",
        """quality level received is\s+(?<quality>\d+)\b""",
        """encLevelHqStateMachine\s*-\s*entry HQ state level\s+(?<entry>\d+),\s*rfLevelCap\s+(?<cap>\d+)\b""",
        """encLevelHqStateMachine\s+exit HQ state level\s+(?<exit>\d+)\b""",
        """(?<state>STATE_ENCLEVEL_[A-Z0-9_]+|\bstate12\b)""",
        """Packet size is\s+(?<packet>\d+)\.?\s*Payload size is\s+(?<payload>\d+)\b""",
        """aptXEncode_SetBitRate\(\)\s+set to desired value\s+(?<rate>\d+)\s*kbps""",
        """After Reset Level selected is\s+(?<resetLevel>\d+)\b""",
        """After Reset Bitrate selected is\s+(?<resetRate>\d+)\b""",
        """Bitrate selected is\s+(?<selectedRate>\d+)\b""",
        """mode value is\s+(?<mode>\d+)\b""",
        """raw RSSI is\s+(?<rssi>-?\d+)\b""",
        """Wi-fi 2\.4GHz is\s+(?<wifi>[01])\b""",
    ).joinToString("|"), RegexOption.IGNORE_CASE)

    fun parse(
        lines: Sequence<String>,
        capturedAtMs: Long = System.currentTimeMillis(),
    ): AdspTelemetrySnapshot {
        var latest = AdspTelemetrySnapshot(capturedAtMs)
        val samples = ArrayDeque<String>(8)
        var count = 0
        for (line in lines) {
            var matched = false
            for (match in reading.findAll(line)) {
                latest = latest.withReading(match) ?: continue
                matched = true
            }
            if (!matched) continue
            count++
            if (samples.size == 8) samples.removeFirst()
            samples.addLast(DiagnosticText.line(line).trim())
        }
        return latest.copy(
            losslessActive = latest.encoderStateName.contains("LOSSLESS", ignoreCase = true) ||
                (latest.encoderFamily == R22 && (latest.encoderLevel == 5 || latest.encoderLevel == 12 ||
                    latest.encoderStateName.equals("state12", ignoreCase = true))),
            matchedLineCount = count,
            sampleLines = samples.toList(),
        )
    }

    private fun AdspTelemetrySnapshot.forFamily(family: String): AdspTelemetrySnapshot {
        if (encoderFamily == family) return this
        // 再生中に方式が変わったら旧方式のレベルやパケット情報を引き継がない。
        return copy(encoderFamily = family, btLevel = btLevel.takeIf { encoderFamily.isEmpty() },
            encoderLevel = null, encoderStateName = "",
            rfLevelCap = null, bitrateKbps = null, packetSizeBytes = null, payloadSizeBytes = null)
    }

    private fun AdspTelemetrySnapshot.withLevel(level: Int): AdspTelemetrySnapshot =
        copy(encoderLevel = level, encoderStateName = if (level == encoderLevel) encoderStateName else "")

    private fun AdspTelemetrySnapshot.withReading(match: MatchResult): AdspTelemetrySnapshot? {
        fun value(name: String) = match.groups[name]?.value
        fun number(name: String) = value(name)?.toIntOrNull()
        fun kbps(rate: Int) = if (rate >= 10_000) rate / 1000 else rate

        number("qhs")?.let { return copy(qhsSupport = it == 1) }
        number("br")?.takeIf { it in 0..5 }?.let { return forFamily(R21).copy(btLevel = it) }
        number("quality")?.takeIf { it in 0..5 }?.let { return forFamily(R22).copy(btLevel = it) }
        number("entry")?.let {
            val cap = number("cap") ?: return null
            return forFamily(R22).withLevel(it).copy(rfLevelCap = cap)
        }
        number("exit")?.let { return forFamily(R22).withLevel(it) }
        value("state")?.let { state ->
            val current = forFamily(R22)
            if (state.equals("state12", ignoreCase = true)) {
                // State 12 は Level 5 の Lossless 状態。ログに出た数値と詳細名を保持する。
                if (current.encoderStateName.contains("LOSSLESS", ignoreCase = true)) return current
                return current.copy(
                    encoderStateName = state,
                    encoderLevel = current.encoderLevel?.takeIf { it == 5 || it == 12 },
                )
            }
            val level = state.drop("STATE_ENCLEVEL_".length).substringBefore('_').toIntOrNull()
            return current.copy(encoderLevel = level, encoderStateName = state)
        }
        number("packet")?.let {
            val payload = number("payload") ?: return null
            return forFamily(R22).copy(packetSizeBytes = it, payloadSizeBytes = payload)
        }
        number("rate")?.let { return forFamily(R21).copy(bitrateKbps = kbps(it)) }
        number("resetLevel")?.let { return forFamily(R21).withLevel(it) }
        number("resetRate")?.let { return forFamily(R21).copy(bitrateKbps = kbps(it)) }
        number("selectedRate")?.let { return forFamily(R22).copy(bitrateKbps = kbps(it)) }
        number("mode")?.let {
            val mode = when (it) {
                4096 -> "HQ"
                8192 -> "LL"
                16384 -> "ULL"
                else -> it.toString()
            }
            return copy(encoderMode = mode)
        }
        number("rssi")?.let { return copy(rssiDbm = it) }
        number("wifi")?.let { return copy(wifi24GhzActive = it == 1) }
        return null
    }
}

internal object AdspTelemetryReader {
    private const val UNAVAILABLE = "GCT_DIAG_UNAVAILABLE"

    fun capture(context: Context, durationSeconds: Int = 3): AdspCaptureResult {
        if (durationSeconds <= 0) return AdspCaptureResult(false, errorDetail = "計測時間が不正です。")
        return try {
            val config = File.createTempFile("gct_adsp_", ".cfg", context.cacheDir)
            try {
                config.writeBytes(AdspTelemetryParser.buildDiagMaskConfig())
                val result = CompanionModuleInstaller.runRoot(
                    captureCommand(config, durationSeconds), durationSeconds + 30L,
                    // 末尾 250 行を各 1024 バイトに制限し、マーカーと改行の分も確保する。
                    maxOutputBytes = 256 * 1024,
                )
                captureResult(result)
            } finally {
                java.nio.file.Files.deleteIfExists(config.toPath())
            }
        } catch (_: Exception) {
            AdspCaptureResult(false, errorDetail = "ADSP の計測処理に失敗しました。")
        }
    }

    internal fun captureResult(result: RootResult): AdspCaptureResult {
        if (result.rootDenied) return AdspCaptureResult(false, rootDenied = true)
        if (!result.success) {
            if (result.output.lineSequence().any { it.trim() == UNAVAILABLE })
                return AdspCaptureResult(false, toolUnavailable = true)
            return AdspCaptureResult(false, errorDetail = "ADSP の診断ログを取得できませんでした。")
        }
        val snapshot = AdspTelemetryParser.parse(result.output.lineSequence())
        if (snapshot.matchedLineCount == 0) return AdspCaptureResult(false, noAudioData = true)
        return AdspCaptureResult(true, snapshot)
    }

    internal fun captureCommand(config: File, durationSeconds: Int): String {
        val source = config.absolutePath.replace("'", "'\\''")
        // diag_mdlog は起動後に shell 権限へ移るため、計測ごとの作業領域と設定を shell 所有にする。
        return $$"""
            [ -x /vendor/bin/diag_mdlog ] || { echo $$UNAVAILABLE; exit 1; }
            command -v timeout >/dev/null 2>&1 || exit 1
            export LC_ALL=C
            umask 077
            WORK=$(mktemp -d /data/local/tmp/gct_adsp_diag.XXXXXX) || exit 1
            trap 'rm -rf "$WORK"' EXIT
            trap 'exit 1' HUP INT TERM PIPE
            CFG="$WORK/diag.cfg"
            cp '$$source' "$CFG" || exit 1
            chmod 0700 "$WORK" && chmod 0600 "$CFG" && chown 2000:2000 "$CFG" "$WORK" || exit 1
            timeout -k 2 $$durationSeconds /vendor/bin/diag_mdlog -f "$CFG" -o "$WORK" -s 10 -n 2 >/dev/null 2>&1 || true

            # shell 所有の計測先とは分け、読み出し結果は root だけが読める一時ファイルに保存する。
            RAW=$(mktemp /data/local/gct_adsp_raw.XXXXXX) || exit 1
            trap 'rm -f "$RAW"; rm -rf "$WORK"' EXIT
            # @Fexture69 さんの指摘に感謝。計測先の探索と読み取りは所有者の shell 権限で行う。
            su 2000 -c "WORK='$WORK'"'
                [ "$(id -u)" = 2000 ] || exit 1
                find "$WORK" -maxdepth 3 -type f \( -name "*.qmdl" -o -name "*.qmdl2" \) 2>/dev/null | sort |
                while IFS= read -r file; do
                    [ -f "$file" ] && [ ! -L "$file" ] || continue
                    if command -v strings >/dev/null 2>&1; then
                        strings < "$file" || exit 1
                    else
                        tr "\000\015" "\012\012" < "$file" || exit 1
                    fi
                done
            ' > "$RAW" || exit 1
            # 抽出対象がない場合は正常な空の計測結果として扱う。
            grep -Eo 'ADSP:[[:space:]]*\[AS\]:.*' "$RAW" |
                grep -Ei 'aptx|IMCL|QHS|br_level|quality level received|ENCLEVEL|state12|SetBitRate|Level selected|Bitrate selected|mode value|Packet size|RSSI|Wi-fi 2\.4GHz' |
                tail -n 250 | cut -b 1-1024
        """.trimIndent()
    }
}
