package net.ryuya_dev.galaxycodectools

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

internal object DiagnosticReportBuilder {
    private val fileTime = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT)

    fun fileName(time: ZonedDateTime = ZonedDateTime.now()) =
        "galaxy-codec-tools-diag-${fileTime.format(time)}.txt"

    fun settingsFields(settings: CodecSettings) = with(settings) {
        linkedMapOf(
            "masterEnabled" to masterEnabled, "unlockAptxHd" to unlockAptxHd,
            "unlockAptxAdaptive" to unlockAptxAdaptive,
            "unlockLhdcv5" to unlockLhdcv5, "unlockOpus" to unlockOpus,
            "offloadAptxHd" to offloadAptxHd, "offloadAac" to offloadAac, "offloadLdac" to offloadLdac,
            "preset" to preset.name, "custom" to custom.toSortedMap(),
            "a2dpSinkMode" to a2dpSinkMode, "unlockSinkOpus" to unlockSinkOpus,
            "unlockSinkAac" to unlockSinkAac, "sinkEnabled" to sinkEnabled,
        )
    }

    fun build(
        versionName: String, versionCode: Int, device: Map<String, String>,
        settings: CodecSettings, snapshot: Snapshot, logs: List<String>,
        generatedAt: ZonedDateTime = ZonedDateTime.now(), locale: Locale = Locale.getDefault(),
    ): String = DiagnosticText.clean(buildString {
        appendLine("Galaxy Codec Tools $versionName ($versionCode)")
        appendLine("versionName=$versionName")
        appendLine("versionCode=$versionCode")
        appendLine("generatedAt=${DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(generatedAt)}")
        appendLine("locale=${locale.toLanguageTag()}")
        appendLine("\n[Device & OS]")
        device.forEach { (key, value) -> appendLine("$key=$value") }
        appendLine("\n[CodecSettings]")
        settingsFields(settings).forEach { (key, value) -> appendLine("$key=$value") }
        appendLine("\n[Snapshot]")
        with(snapshot) {
            appendLine("updatedAt=$updatedAt")
            appendLine("pid=$pid")
            appendLine("snapdragonSupported=$snapdragonSupported")
            appendLine("hookReady=$hookReady")
            appendLine("settingsState=$settingsState")
            appendLine("hooks=$hooks")
            appendLine("missingHooks=$missingHooks")
            appendLine("supportedCodecTypes=$supportedCodecTypes")
            appendLine("prioritiesSummary=$prioritiesSummary")
            appendLine("offloadingSummary=$offloadingSummary")
            appendLine("sinkMode=$sinkMode")
            appendLine("sinkOpusBaseline=$sinkOpusBaseline")
            appendLine("sinkAacBaseline=$sinkAacBaseline")
            appendLine("properties=$properties")
            appendLine("nativeStatus=$nativeStatus")
            status.filterKeys { it.isNotEmpty() }.forEach { (key, value) -> appendLine("$key=$value") }
            appendLine("scan_bits=1:support 2:create 4:hal 8:sink 16:decoder 32:aac_ctor")
            appendLine("aptx_ad_bits=0:index 1:source 2:peer 3:rtp 4:equals 5:header 6:encoder " +
                "7:adjust 8:bigdata 9:name 10:rate 11:depth 12:channels 13:hal 14:offload " +
                "15:vendor_init 16:codec_equals 17:factory 18:avdt_prs 19:avdt_bld")
            appendLine("gate_bits=1:aptX_HD 2:LHDCv5 4:Opus 8:LC3")
        }
        appendLine("\n[Multipoint & LE Audio]")
        appendLine(DiagnosticText.clean(snapshot.profileDiag).ifBlank { "(unavailable)" })
        appendLine("\n[Native Event Ring]")
        appendLine(snapshot.nativeEvents.ifBlank { "(empty)" })
        appendLine("\n[Diagnostic Log] ${logs.size}")
        logs.forEach { appendLine(DiagnosticText.line(it)) }
    })
}
