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
            "masterEnabled" to masterEnabled, "lowLatencyMode" to lowLatencyMode,
            "ultraLowLatencyMode" to ultraLowLatencyMode,
            "fastSampleRateSwitch" to fastSampleRateSwitch,
            "leAudioEnabled" to leAudioEnabled, "leAudioUnlockOpus" to leAudioUnlockOpus,
            "leAudioMode" to leAudioMode.name,
            HFP_LC3_SWB_KEY to hfpLc3Swb, HFP_APTX_VOICE_KEY to hfpAptxVoice,
            KEEP_HIGH_QUALITY_IN_VOIP_KEY to keepHighQualityInVoip,
            DISABLE_BLUETOOTH_MIC_KEY to disableBluetoothMic,
            AURACAST_HIGH_QUALITY_KEY to leAudioAuracastHighQuality,
            LE_AUDIO_CODEC_EXTENSION_KEY to leAudioCodecExtension,
            "unlockAptxHd" to unlockAptxHd,
            "unlockAptxAdaptive" to unlockAptxAdaptive,
            "unlockAptxLl" to unlockAptxLl,
            "unlockLhdcv5Beta" to unlockLhdcv5Beta,
            "unlockLhdcv5" to unlockLhdcv5, "unlockOpus" to unlockOpus,
            LHDC_BITRATE_KEY to lhdcBitrate.name,
            "offloadAptxHd" to offloadAptxHd, "offloadAac" to offloadAac, "offloadLdac" to offloadLdac,
            "sbcXqMode" to sbcXqMode.name,
            "preset" to preset.name, "custom" to custom.toSortedMap(),
            "a2dpSinkMode" to a2dpSinkMode, "unlockSinkOpus" to unlockSinkOpus,
            "unlockSinkAac" to unlockSinkAac, "sinkEnabled" to sinkEnabled,
        )
    }

    fun diagnosisHints(
        settings: CodecSettings, snapshot: Snapshot, device: Map<String, String> = snapshot.reportedProperties,
    ): List<String> = buildList {
        val status = snapshot.status
        val requested = settings.masterEnabled && settings.unlockAptxAdaptive
        val enabled = requested && SnapdragonGuard.hasQualcommBluetooth(device)
        if (requested && !enabled) add("qualcomm_bluetooth_unconfirmed")
        fun hits(key: String) = status[key]?.toLongOrNull() ?: 0L
        if (enabled && status["state"] in setOf("installed", "partial") && status["aptx_ad_ready"] != "1")
            add("native_adaptive_not_ready(fail=${status["ad_fail_step"] ?: "none"})")
        if (enabled && status["aptx_ad_ready"] == "1" && 5 !in CodecEvidence.from(snapshot).supported)
            add("bt_toggle_required")
        if (settings.masterEnabled && settings.unlockLhdcv5Beta &&
            CodecPolicy.measuredLhdcv5Gate(snapshot.nativeStatus) == false) {
            if (!CodecPolicy.lhdcv5SoftwareReady(snapshot.nativeStatus)) add("native_lhdcv5_sw_not_ready")
            else if (11 !in snapshot.a2dpEvidence.supported) add("lhdcv5_sw_bt_toggle_required")
            if (hits("lhdcv5_sw_enc_fail") > 0) add("lhdcv5_sw_encoder_failed")
        }
        if (settings.masterEnabled && settings.unlockAptxLl) {
            if (status["aptx_ll_ready"] != "1")
                add("native_aptx_ll_not_ready(fail=${status["ll_fail_step"] ?: "none"})")
            else if (10 !in CodecEvidence.from(snapshot).supported)
                add("aptx_ll_bt_toggle_required")
        }
        if (device[SnapdragonGuard.BT_SNOOP_LOG_MODE] == "full") add("bt_snoop_log_full")
        val process = device[SnapdragonGuard.COMPANION_PROC]?.trim()?.ifBlank { null }
            ?: status["aptx_ad_hal_proc"]?.trim()
        if (process == "unpatched_in_proc") add("hal_process_unpatched")
        if (status["aptx_ad_ull_fb"] == "1" && status["aptx_ad_ll_fb"] != "1")
            add("adaptive_ull_fallback_to_ll")
        if (status["aptx_ad_ll_fb"] == "1")
            add("adaptive_ll_fallback_to_hq(st=${status["qti_mode_last_status"] ?: "0x0"})")
        if (hits("hal_start_ses_fail") > 0) {
            add(buildString {
                if (status["hal_start_ses_ctype"] == "5") append("ldac_")
                append("hal_start_session_failed(fail=${hits("hal_start_ses_fail")},rc=${status["hal_start_ses_last_rc"] ?: "?"}")
                for (field in listOf("type", "atag", "ctype", "stag")) {
                    val value = status["hal_start_ses_$field"]?.toIntOrNull() ?: continue
                    if (value >= 0) append(",${if (field == "type") "ses" else field}=$value")
                }
                if (!process.isNullOrBlank() && process != "none" && process != "-1") append(",proc=$process")
                append(')')
            })
        }
        if (hits("hal_upd_cfg_fail") > 0)
            add("hal_update_config_failed(fail=${hits("hal_upd_cfg_fail")})")
        if (hits("offload_rsp_fail") > 0)
            add("offload_vsc_rejected(fail=${hits("offload_rsp_fail")},st=${status["offload_rsp_last_status"] ?: "?"}," +
                "sub=${status["offload_rsp_last_subop"] ?: "?"})")
        if (hits("avdt_start_rej_hits") > 0)
            add("avdt_start_rejected(hits=${hits("avdt_start_rej_hits")})")
        if (hits("avdt_start_req_fail") > 0)
            add("avdt_start_req_failed(fail=${hits("avdt_start_req_fail")},rc=${status["avdt_last_start_req_rc"] ?: "?"})")
        if (hits("a2dp_started_fail") > 0)
            add("avdtp_start_failed(fail=${hits("a2dp_started_fail")},st=${status["a2dp_started_last_status"] ?: "?"})")
        if (hits("aptx_ad_hal_hits") > 0 && hits("aptx_ad_offload_hits") == 0L) {
            // 後段の実測を優先し、未登録の入口や旧版の欠落項目を未到達とみなさない。
            fun observed(name: String) = (status["rva_$name"]?.removePrefix("0x")?.toLongOrNull(16) ?: 0L) > 0
            val stage = when {
                !observed("hal_start_req") && !observed("a2dp_started") -> null
                hits("offload_req_hits") > 0 -> "skipped_in_offload_req"
                hits("a2dp_started_hits") > 0 && status["offload_req_hits"] == "0" -> "no_offload_req"
                observed("hal_start_req") && status["hal_start_req_hits"] == "0" && hits("a2dp_started_hits") == 0L ->
                    "no_hal_start_req"
                observed("a2dp_started") && status["a2dp_started_hits"] == "0" -> "no_a2dp_started"
                else -> null
            }
            val detail = stage?.let { ",stage=$it" }.orEmpty()
            add("offload_never_started(hal=${status["aptx_ad_hal_hits"]},rate=${status["aptx_ad_rate"] ?: "0"}$detail)")
        }
        if (hits("aptx_ad_avdt_rej_hits") > 0)
            add("avdt_rejected(hits=${status["aptx_ad_avdt_rej_hits"]},err=${status["aptx_ad_last_rej_err"] ?: "0x0"}," +
                "param=${status["aptx_ad_last_rej_param"] ?: "0x0"},compat=${status["aptx_ad_compat_level"] ?: "0"})")
        if (hits("aptx_ad_prs_hits") > 0 && status["aptx_ad_r22_peer_cap"] == "0") add("peer_no_r22_cap")
        // 現行のプロファイル診断はセミコロン区切りの blockReasons も使用する。
        val profile = snapshot.profileDiag
        val blockers = profile.substringAfter("blockers=", profile.substringAfter("blockReasons=", ""))
            .substringBefore(' ').substringBefore(';')
        if (blockers.isNotBlank() && blockers != "none") add("profile_blockers=$blockers")
        if (enabled) {
            val adPriority = CodecPolicy.priority(settings, 5)
            val aptxPriority = CodecPolicy.priority(settings, 2)
            val ldacPriority = CodecPolicy.priority(settings, 4)
            when {
                adPriority < aptxPriority -> add("adaptive_priority_below_aptx(ad=$adPriority<aptx=$aptxPriority)")
                adPriority < ldacPriority -> add("adaptive_priority_below_ldac(ad=$adPriority<ldac=$ldacPriority)")
            }
        }
    }.ifEmpty { listOf("ok") }.map { DiagnosticText.clean(it) }

    private fun apmFastSwitch(device: Map<String, String>, report: String): String {
        // 再起動前の状態と混ざらないよう、現在値が一つでもあれば同じ取得元で揃える。
        val props = if (SnapdragonGuard.APM_FAST_SWITCH in device || SnapdragonGuard.APM_FAST_SWITCH_STATE in device ||
            SnapdragonGuard.APM_FAST_SWITCH_PROC in device) device else SnapdragonGuard.reportProperties(report)
        val proc = props[SnapdragonGuard.APM_FAST_SWITCH_PROC].orEmpty().ifBlank { "unknown" }
        if (SnapdragonGuard.apmFastSwitchActive(props)) return "active(proc=$proc)"
        val state = props[SnapdragonGuard.APM_FAST_SWITCH_STATE].orEmpty().ifBlank { "unknown" }
        return "state=$state;proc=$proc"
    }

    private fun qhsSupport(device: Map<String, String>, report: String): String {
        // ライブ値を含む場合は、空欄も含めて状態一式を優先する。
        val props = if (SnapdragonGuard.QHS_NVM in device || SnapdragonGuard.QHS_NVM_STATE in device)
            device else SnapdragonGuard.reportProperties(report)
        val state = SnapdragonGuard.qhsNvmState(props)
        return when (state) {
            QhsNvmState.ACTIVE -> {
                val file = SnapdragonGuard.extractBtNvmFileName(props[SnapdragonGuard.QHS_NVM_FILE]) ?: "none"
                "enabled(bt_nvm_overlay;file=$file)"
            }
            QhsNvmState.DISABLED -> if (props[SnapdragonGuard.QHS_NVM_STATE] == "pending_mount")
                "fallback(pending_mount)" else "disabled(opt_in_off;44100hz_is_non_lossless_bredr)"
            else -> "fallback(${state.name.lowercase()})"
        }
    }

    fun build(
        versionName: String, versionCode: Int, device: Map<String, String>,
        settings: CodecSettings, snapshot: Snapshot, logs: List<String>,
        generatedAt: ZonedDateTime = ZonedDateTime.now(), locale: Locale = Locale.getDefault(),
        adspTelemetry: AdspTelemetrySnapshot? = null,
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
            appendLine("qualcommBluetooth=${SnapdragonGuard.hasQualcommBluetooth(device)}")
            appendLine("hookReady=$hookReady")
            appendLine("moduleVersionCode=$moduleVersionCode")
            appendLine("settingsState=$settingsState")
            appendLine("leAudioState=$leAudioState")
            appendLine("hfpState=$hfpState")
            appendLine("systemState=$systemState")
            if (";nomute=" in systemState) {
                appendLine("system_counters=cfg:config_delay_shortened unmute:unmute_delay_shortened " +
                    "nomute:config_change_mute_suppressed")
            }
            if (";voipSco=" in systemState) {
                appendLine("voip_counters=voipSco:sco_blocked voipA2dp:a2dp_routed voipMic:builtin_mic_forced")
            }
            appendLine("apm_fast_switch=${apmFastSwitch(device, properties)}")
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
            appendLine("qhs_lossless_support=${qhsSupport(device, properties)}")
        }
        adspTelemetry?.run {
            appendLine("\n[ADSP Live Telemetry]")
            appendLine("capturedAtMs=$capturedAtMs")
            appendLine("qhsSupport=$qhsSupport")
            appendLine("btLevel=$btLevel")
            appendLine("rfLevelCap=$rfLevelCap")
            appendLine("encoderFamily=$encoderFamily")
            appendLine("encoderLevel=$encoderLevel")
            appendLine("encoderStateName=$encoderStateName")
            appendLine("losslessActive=$losslessActive")
            appendLine("bitrateKbps=$bitrateKbps")
            appendLine("encoderMode=$encoderMode")
            appendLine("packetSizeBytes=$packetSizeBytes")
            appendLine("payloadSizeBytes=$payloadSizeBytes")
            appendLine("rssiDbm=$rssiDbm")
            appendLine("wifi24GhzActive=$wifi24GhzActive")
            appendLine("matchedLineCount=$matchedLineCount")
            sampleLines.takeLast(8).forEach { appendLine("sample=${DiagnosticText.line(it)}") }
        }
        appendLine("\n[Adaptive Diagnosis]")
        diagnosisHints(settings, snapshot, device).forEach { appendLine(it) }
        appendLine("\n[Multipoint & LE Audio]")
        appendLine(DiagnosticText.clean(snapshot.profileDiag).ifBlank { "(unavailable)" })
        appendLine("\n[Native Event Ring]")
        appendLine(snapshot.nativeEvents.ifBlank { "(empty)" })
        appendLine("\n[Diagnostic Log] ${logs.size}")
        logs.forEach { appendLine(DiagnosticText.line(it)) }
    })
}
