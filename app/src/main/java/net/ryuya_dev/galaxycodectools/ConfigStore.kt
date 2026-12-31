package net.ryuya_dev.galaxycodectools

import android.content.Context
import android.os.Bundle
import android.os.Process
import androidx.lifecycle.MutableLiveData

internal const val REPORT_SEQUENCE = "reportSequence"
internal const val MODULE_VERSION_CODE_KEY = "moduleVersionCode"

// 同じ Bluetooth プロセスから並行して届いた報告は生成時の順番で受け付ける。
internal class ReportOrder {
    private var pid = 0
    private var latest = 0L

    fun accept(process: Int, sequence: Long): Boolean {
        if (process == pid && sequence > 0 && sequence <= latest) return false
        if (process != pid || sequence > 0) latest = sequence
        pid = process
        return true
    }
}

internal const val RESET_EPOCH = "guard_reset_epoch"

// 再生診断はネイティブ状態の末尾にまとめ、通常の保存とログ追記から除外する。
private const val NATIVE_STATUS_LIMIT = 12288
private const val LE_AUDIO_STATE_LIMIT = 512
private const val HFP_STATE_LIMIT = 256
internal const val SYSTEM_AUDIO_STATE_LIMIT = 320
internal fun String.persistentStatus() = substringBefore(";rva_offload_rsp=")

private val playbackEvents = setOf("OFFLOAD_REQ", "OFFLOAD_RSP", "A2DP_STARTED", "HAL_START_REQ",
    "AVDT_START_REJ", "AVDT_START_REQ",
    "HAL_UPD_CFG", "HAL_START_SES", "LDAC_HAL_FB", "QTI_START", "QTI_START_RSP", "QTI_STOP_RSP",
    "QTI_MODE_RSP", "AD_LL_FB", "AD_ULL_FB", "STD_LL_OK", "STD_LL_FB")

internal fun String.persistentEvents() = lineSequence().filterNot {
    it.substringAfter("ms ", "").substringBefore(' ') in playbackEvents
}.joinToString("\n")

// アプリから読めない無線情報は Bluetooth 側の報告で補い、適用状態は現在値を優先する。
internal fun Snapshot.deviceProperties() = SnapdragonGuard.deviceProperties(SnapdragonGuard.properties(), properties)

internal data class Snapshot(
    val nativeStatus: String = "",
    val supportedCodecTypes: String = "",
    val prioritiesSummary: String = "",
    val offloadingSummary: String = "",
    val hookReady: Boolean = false,
    val snapdragonSupported: Boolean = false,
    val pid: Int = Process.myPid(),
    val updatedAt: Long = System.currentTimeMillis(),
    val properties: String = "",
    val hooks: String = "",
    val sinkMode: Boolean? = null,
    val sinkOpusBaseline: Long = -1L,
    val sinkAacBaseline: Long = -1L,
    val missingHooks: String = "",
    val settingsState: String = "",
    val nativeEvents: String = "",
    val profileDiag: String = "",
    val systemState: String = "",
    val leAudioState: String = "",
    val hfpState: String = "",
    val moduleVersionCode: Int = 0,
) {
    fun needsWrite(previous: Snapshot) = previous.updatedAt == 0L || copy(updatedAt = previous.updatedAt) != previous

    fun forStorage(previous: Snapshot): Snapshot {
        val events = nativeEvents.persistentEvents()
        // 再生イベントで古い行がリングから押し出されただけなら書き込まない。
        val unchanged = pid == previous.pid && events != nativeEvents &&
            (events.isEmpty() || previous.nativeEvents.endsWith(events))
        return copy(nativeStatus = nativeStatus.persistentStatus(),
            systemState = DiagnosticText.clean(systemState).take(SYSTEM_AUDIO_STATE_LIMIT).ifEmpty { previous.systemState },
            leAudioState = DiagnosticText.clean(leAudioState).take(LE_AUDIO_STATE_LIMIT),
            hfpState = DiagnosticText.clean(hfpState).take(HFP_STATE_LIMIT),
            nativeEvents = if (unchanged) previous.nativeEvents else events)
    }

    fun bundle() = Bundle().apply {
        putString("nativeStatus", DiagnosticText.clean(nativeStatus).take(NATIVE_STATUS_LIMIT))
        putString("profileDiag", DiagnosticText.clean(profileDiag).take(2048))
        putString("nativeEvents", DiagnosticText.clean(nativeEvents).take(4096))
        putString("supportedCodecTypes", DiagnosticText.clean(supportedCodecTypes))
        putString("prioritiesSummary", DiagnosticText.clean(prioritiesSummary))
        putString("offloadingSummary", DiagnosticText.clean(offloadingSummary))
        putBoolean("hookReady", hookReady)
        putInt(MODULE_VERSION_CODE_KEY, moduleVersionCode)
        putBoolean("snapdragonSupported", snapdragonSupported)
        putInt("pid", pid)
        putLong("updatedAt", updatedAt)
        putString("properties", DiagnosticText.clean(properties))
        putString("hooks", DiagnosticText.clean(hooks))
        putString("missingHooks", DiagnosticText.clean(missingHooks))
        putString("settingsState", DiagnosticText.clean(settingsState))
        putString("systemState", DiagnosticText.clean(systemState).take(SYSTEM_AUDIO_STATE_LIMIT))
        putString("leAudioState", DiagnosticText.clean(leAudioState).take(LE_AUDIO_STATE_LIMIT))
        putString(HFP_STATE_KEY, DiagnosticText.clean(hfpState).take(HFP_STATE_LIMIT))
        putLong("sinkOpusBaseline", sinkOpusBaseline)
        putLong("sinkAacBaseline", sinkAacBaseline)
        sinkMode?.let { putBoolean("sinkMode", it) }
    }

    // 対応一覧の各カードで同じ報告を繰り返し解析しない。
    val status by lazy { nativeStatus.split(';').associate { it.substringBefore('=') to it.substringAfter('=', "") } }
    val reportedProperties by lazy { SnapdragonGuard.reportProperties(properties) }
    val a2dpEvidence by lazy { CodecEvidence.from(this) }

    companion object {
        fun from(data: Bundle): Snapshot {
            fun field(key: String, limit: Int = 4096) = DiagnosticText.clean(data.getString(key).orEmpty()).take(limit)
            return Snapshot(
                field("nativeStatus", NATIVE_STATUS_LIMIT), field("supportedCodecTypes"),
                field("prioritiesSummary"), field("offloadingSummary"),
                data.getBoolean("hookReady"), data.getBoolean("snapdragonSupported"),
                data.getInt("pid"), data.getLong("updatedAt"), field("properties"), field("hooks"),
                data.sinkMode(), data.getLong("sinkOpusBaseline", -1L), data.getLong("sinkAacBaseline", -1L),
                field("missingHooks"), field("settingsState").take(64), field("nativeEvents"), field("profileDiag", 2048),
                field("systemState", SYSTEM_AUDIO_STATE_LIMIT), field("leAudioState", LE_AUDIO_STATE_LIMIT),
                field(HFP_STATE_KEY, HFP_STATE_LIMIT),
                moduleVersionCode = data.getInt(MODULE_VERSION_CODE_KEY, 0),
            )
        }
    }
}

// 旧版の報告やプロファイル初期化前の状態は未確認として扱う。
internal fun Bundle.sinkMode(): Boolean? = if (containsKey("sinkMode")) getBoolean("sinkMode") else null

internal fun settingsFrom(data: Bundle) = readCodecSettings(
    data::getBoolean, data.getString("preset"), data::getInt, data.getString("leAudioMode"), data.getString("sbcXqMode"),
    data.getString(LHDC_BITRATE_KEY),
)

internal fun readCodecSettings(
    getBoolean: (String, Boolean) -> Boolean, presetName: String?, getInt: (String, Int) -> Int,
    leAudioModeName: String? = null, sbcXqModeName: String? = null, lhdcBitrateName: String? = null,
) = CodecSettings(
    ultraLowLatencyMode = getBoolean("ultraLowLatencyMode", false),
    lowLatencyMode = getBoolean("lowLatencyMode", false),
    masterEnabled = getBoolean("masterEnabled", true),
    fastSampleRateSwitch = getBoolean("fastSampleRateSwitch", true),
    leAudioEnabled = getBoolean("leAudioEnabled", false),
    leAudioUnlockOpus = getBoolean("leAudioUnlockOpus", false),
    leAudioMode = LeAudioMode.entries.find { it.name == leAudioModeName } ?: LeAudioMode.AUTO,
    hfpLc3Swb = getBoolean(HFP_LC3_SWB_KEY, false),
    hfpAptxVoice = getBoolean(HFP_APTX_VOICE_KEY, false),
    keepHighQualityInVoip = getBoolean(KEEP_HIGH_QUALITY_IN_VOIP_KEY, false),
    disableBluetoothMic = getBoolean(DISABLE_BLUETOOTH_MIC_KEY, false),
    leAudioAuracastHighQuality = getBoolean(AURACAST_HIGH_QUALITY_KEY, false),
    leAudioCodecExtension = getBoolean(LE_AUDIO_CODEC_EXTENSION_KEY, false),
    unlockAptxLl = getBoolean("unlockAptxLl", false),
    unlockAptxAdaptive = getBoolean("unlockAptxAdaptive", false),
    unlockAptxHd = getBoolean("unlockAptxHd", true),
    unlockLhdcv5 = getBoolean("unlockLhdcv5", true),
    unlockLhdcv5Beta = getBoolean("unlockLhdcv5Beta", false),
    lhdcBitrate = LhdcBitrate.entries.find { it.name == lhdcBitrateName } ?: LhdcBitrate.AUTO,
    unlockOpus = getBoolean("unlockOpus", false),
    a2dpSinkMode = getBoolean("a2dpSinkMode", false),
    unlockSinkOpus = getBoolean(SINK_OPUS_KEY, false),
    unlockSinkAac = getBoolean(SINK_AAC_KEY, true),
    offloadAptxHd = getBoolean("offloadAptxHd", true),
    offloadAac = getBoolean("offloadAac", false),
    offloadLdac = getBoolean("offloadLdac", false),
    sbcXqMode = SbcXqMode.entries.find { it.name == sbcXqModeName } ?: SbcXqMode.OFF,
    preset = PriorityPreset.entries.find { it.name == presetName } ?: PriorityPreset.STOCK_ORDER,
    custom = CodecPolicy.defaults.filterKeys { it != 9 }.mapValues { (index, value) ->
        CodecPolicy.clamp(getInt("priority_$index", value))
    },
)

// 保存先とプロセス間の受け渡しで同じキーと値を使う。
internal fun CodecSettings.writeSettings(
    putBoolean: (String, Boolean) -> Unit, putString: (String, String) -> Unit, putInt: (String, Int) -> Unit,
) {
    putBoolean("ultraLowLatencyMode", ultraLowLatencyMode)
    putBoolean("lowLatencyMode", lowLatencyMode)
    putBoolean("masterEnabled", masterEnabled)
    putBoolean("fastSampleRateSwitch", fastSampleRateSwitch)
    putBoolean("leAudioEnabled", leAudioEnabled)
    putBoolean("leAudioUnlockOpus", leAudioUnlockOpus)
    putString("leAudioMode", leAudioMode.name)
    putBoolean(HFP_LC3_SWB_KEY, hfpLc3Swb)
    putBoolean(HFP_APTX_VOICE_KEY, hfpAptxVoice)
    putBoolean(KEEP_HIGH_QUALITY_IN_VOIP_KEY, keepHighQualityInVoip)
    putBoolean(DISABLE_BLUETOOTH_MIC_KEY, disableBluetoothMic)
    putBoolean(AURACAST_HIGH_QUALITY_KEY, leAudioAuracastHighQuality)
    putBoolean(LE_AUDIO_CODEC_EXTENSION_KEY, leAudioCodecExtension)
    putBoolean("unlockAptxHd", unlockAptxHd)
    putBoolean("unlockAptxLl", unlockAptxLl)
    putBoolean("unlockAptxAdaptive", unlockAptxAdaptive)
    putBoolean("unlockLhdcv5", unlockLhdcv5)
    putBoolean("unlockLhdcv5Beta", unlockLhdcv5Beta)
    putString(LHDC_BITRATE_KEY, lhdcBitrate.name)
    putBoolean("unlockOpus", unlockOpus)
    putBoolean("a2dpSinkMode", a2dpSinkMode)
    putBoolean(SINK_OPUS_KEY, unlockSinkOpus)
    putBoolean(SINK_AAC_KEY, unlockSinkAac)
    putBoolean("offloadAptxHd", offloadAptxHd)
    putBoolean("offloadAac", offloadAac)
    putBoolean("offloadLdac", offloadLdac)
    putString("sbcXqMode", sbcXqMode.name)
    putString("preset", preset.name)
    custom.forEach { (index, priority) -> putInt("priority_$index", CodecPolicy.clamp(priority)) }
}

internal class ConfigStore(context: Context) {
    // 初回ロック解除前も同じ設定を参照し、診断用の保存先とは分離する。
    private val storage = context.createDeviceProtectedStorageContext()
    private val prefs = storage.getSharedPreferences("codec_settings", Context.MODE_PRIVATE)
    val reports = storage.getSharedPreferences("codec_diagnostics", Context.MODE_PRIVATE)

    // 設定アプリ用の追記が他の呼び出し元に混ざらないよう、基本設定は複製して返す。
    fun read() = synchronized(prefs) {
        val data = cachedSettings ?: Bundle().apply {
            val values = prefs.all
            settingsFrom(bundleOfValues(values)).writeSettings(::putBoolean, ::putString, ::putInt)
            putLong(RESET_EPOCH, values[RESET_EPOCH] as? Long ?: 0L)
        }.also { cachedSettings = it }
        Bundle(data)
    }

    fun save(s: CodecSettings) = synchronized(prefs) {
        val editor = prefs.edit()
        s.writeSettings(editor::putBoolean, editor::putString, editor::putInt)
        editor.apply()
        cachedSettings = null
    }

    fun reset() = synchronized(reports) {
        synchronized(prefs) {
            prefs.edit().putLong(RESET_EPOCH, prefs.getLong(RESET_EPOCH, 0L) + 1).apply()
            cachedSettings = null
        }
        if (reports.getString("settingsState", "") == "crash_guard") {
            reports.edit().remove("settingsState").apply()
        }
        if (reports.getString("systemState", "") == "crash_guard") {
            reports.edit().remove("systemState").apply()
        }
    }

    // プロバイダーと画面は同一プロセス。直近の再生診断はメモリからだけ画面と手動出力に渡す。
    companion object {
        private var cachedSettings: Bundle? = null
        private val reportOrder = ReportOrder()
        private var liveReport: Snapshot? = null
        val playbackUpdates = MutableLiveData<Unit>()
    }

    private fun storedSnapshot() = Snapshot.from(bundleOfValues(reports.all))

    fun snapshot() = synchronized(reports) {
        val stored = storedSnapshot()
        val live = liveReport?.takeIf { it.pid == stored.pid } ?: return@synchronized stored
        stored.copy(nativeStatus = live.nativeStatus, nativeEvents = live.nativeEvents, updatedAt = live.updatedAt)
    }

    fun reportSettings(state: String) = synchronized(reports) {
        if (reports.getString("settingsState", "") != state) reports.edit().putString("settingsState", state).apply()
    }

    fun reportSystem(state: String) = synchronized(reports) {
        if (reports.getString("systemState", "") != state) reports.edit().putString("systemState", state).apply()
    }

    fun report(report: Snapshot, sequence: Long = 0L) = synchronized(reports) {
        if (!reportOrder.accept(report.pid, sequence)) return@synchronized
        val previous = storedSnapshot()
        // Bluetooth 側から省略される設定アプリの状態は保存済みの値を維持する。
        val current = report.copy(
            nativeStatus = DiagnosticText.clean(report.nativeStatus).take(NATIVE_STATUS_LIMIT),
            profileDiag = DiagnosticText.clean(report.profileDiag).take(2048),
            leAudioState = DiagnosticText.clean(report.leAudioState).take(LE_AUDIO_STATE_LIMIT),
            hfpState = DiagnosticText.clean(report.hfpState).take(HFP_STATE_LIMIT),
            nativeEvents = DiagnosticText.clean(report.nativeEvents).take(4096),
            settingsState = DiagnosticText.clean(report.settingsState).take(64).ifEmpty { previous.settingsState },
        )
        val last = liveReport ?: previous
        liveReport = current
        val s = current.forStorage(previous)
        if (!s.needsWrite(previous)) {
            // 保存を伴わない手動更新でも、応答が届いた時点で診断画面を更新する。
            if (current.nativeStatus != last.nativeStatus || current.nativeEvents != last.nativeEvents)
                playbackUpdates.postValue(Unit)
            return@synchronized
        }
        reports.edit()
            .putString("profileDiag", s.profileDiag)
            .putString("leAudioState", s.leAudioState)
            .putString(HFP_STATE_KEY, s.hfpState)
            .putString("nativeEvents", s.nativeEvents)
            .putString("nativeStatus", s.nativeStatus)
            .putString("supportedCodecTypes", s.supportedCodecTypes)
            .putString("prioritiesSummary", s.prioritiesSummary)
            .putString("offloadingSummary", s.offloadingSummary)
            .putBoolean("hookReady", s.hookReady)
            .putInt(MODULE_VERSION_CODE_KEY, s.moduleVersionCode)
            .putBoolean("snapdragonSupported", s.snapdragonSupported)
            .putInt("pid", s.pid)
            .putString("properties", s.properties)
            .putString("hooks", s.hooks)
            .putString("missingHooks", s.missingHooks)
            .apply {
                if (s.settingsState.isNotEmpty()) putString("settingsState", s.settingsState)
                if (s.systemState.isNotEmpty()) putString("systemState", s.systemState)
                if (s.sinkMode == null) remove("sinkMode") else putBoolean("sinkMode", s.sinkMode)
            }
            .putLong("sinkOpusBaseline", s.sinkOpusBaseline)
            .putLong("sinkAacBaseline", s.sinkAacBaseline)
            .putLong("updatedAt", s.updatedAt)
            .apply()
    }

    private fun bundleOfValues(values: Map<String, *>) = Bundle().apply {
        values.forEach { (key, value) ->
            when (value) {
                is Boolean -> putBoolean(key, value)
                is Int -> putInt(key, value)
                is Long -> putLong(key, value)
                is String -> putString(key, value)
            }
        }
    }
}
