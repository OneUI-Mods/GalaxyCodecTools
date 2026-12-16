package net.ryuya_dev.galaxycodectools

import android.content.Context
import android.os.Bundle
import android.os.Process

internal const val RESET_EPOCH = "guard_reset_epoch"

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
) {
    fun needsWrite(previous: Snapshot) = previous.updatedAt == 0L || copy(updatedAt = previous.updatedAt) != previous

    fun bundle() = Bundle().apply {
        putString("nativeStatus", DiagnosticText.clean(nativeStatus).take(6144))
        putString("profileDiag", DiagnosticText.clean(profileDiag).take(2048))
        putString("nativeEvents", DiagnosticText.clean(nativeEvents).take(4096))
        putString("supportedCodecTypes", DiagnosticText.clean(supportedCodecTypes))
        putString("prioritiesSummary", DiagnosticText.clean(prioritiesSummary))
        putString("offloadingSummary", DiagnosticText.clean(offloadingSummary))
        putBoolean("hookReady", hookReady)
        putBoolean("snapdragonSupported", snapdragonSupported)
        putInt("pid", pid)
        putLong("updatedAt", updatedAt)
        putString("properties", DiagnosticText.clean(properties))
        putString("hooks", DiagnosticText.clean(hooks))
        putString("missingHooks", DiagnosticText.clean(missingHooks))
        putString("settingsState", DiagnosticText.clean(settingsState))
        putLong("sinkOpusBaseline", sinkOpusBaseline)
        putLong("sinkAacBaseline", sinkAacBaseline)
        sinkMode?.let { putBoolean("sinkMode", it) }
    }

    val status get() = nativeStatus.split(';').associate { it.substringBefore('=') to it.substringAfter('=', "") }

    companion object {
        fun from(data: Bundle): Snapshot {
            fun field(key: String, limit: Int = 4096) = DiagnosticText.clean(data.getString(key).orEmpty()).take(limit)
            return Snapshot(
                field("nativeStatus", 6144), field("supportedCodecTypes"),
                field("prioritiesSummary"), field("offloadingSummary"),
                data.getBoolean("hookReady"), data.getBoolean("snapdragonSupported"),
                data.getInt("pid"), data.getLong("updatedAt"), field("properties"), field("hooks"),
                data.sinkMode(), data.getLong("sinkOpusBaseline", -1L), data.getLong("sinkAacBaseline", -1L),
                field("missingHooks"), field("settingsState").take(64), field("nativeEvents"), field("profileDiag", 2048),
            )
        }
    }
}

// 旧版の報告やプロファイル初期化前の状態は未確認として扱う。
internal fun Bundle.sinkMode(): Boolean? = if (containsKey("sinkMode")) getBoolean("sinkMode") else null

internal fun settingsFrom(data: Bundle) = CodecSettings(
    masterEnabled = data.getBoolean("masterEnabled", true),
    unlockAptxAdaptive = data.getBoolean("unlockAptxAdaptive", false),
    unlockAptxHd = data.getBoolean("unlockAptxHd", true),
    unlockLhdcv5 = data.getBoolean("unlockLhdcv5", true),
    unlockOpus = data.getBoolean("unlockOpus"),
    a2dpSinkMode = data.getBoolean("a2dpSinkMode", false),
    unlockSinkOpus = data.getBoolean(SINK_OPUS_KEY, false),
    unlockSinkAac = data.getBoolean(SINK_AAC_KEY, true),
    offloadAptxHd = data.getBoolean("offloadAptxHd", true),
    offloadAac = data.getBoolean("offloadAac"),
    offloadLdac = data.getBoolean("offloadLdac"),
    preset = PriorityPreset.entries.find { it.name == data.getString("preset") } ?: PriorityPreset.STOCK_ORDER,
    custom = CodecPolicy.defaults.filterKeys { it != 9 }.mapValues { (index, value) ->
        CodecPolicy.clamp(data.getInt("priority_$index", value))
    },
)

internal class ConfigStore(context: Context) {
    // 初回ロック解除前も同じ設定を参照し、診断用の保存先とは分離する。
    private val storage = context.createDeviceProtectedStorageContext()
    private val prefs = storage.getSharedPreferences("codec_settings", Context.MODE_PRIVATE)
    val reports = storage.getSharedPreferences("codec_diagnostics", Context.MODE_PRIVATE)

    fun read() = Bundle().apply {
        val values = prefs.all
        val s = settingsFrom(bundleOfValues(values))
        putBoolean("masterEnabled", s.masterEnabled)
        putBoolean("unlockAptxHd", s.unlockAptxHd)
        putBoolean("unlockAptxAdaptive", s.unlockAptxAdaptive)
        putBoolean("unlockLhdcv5", s.unlockLhdcv5)
        putBoolean("unlockOpus", s.unlockOpus)
        putBoolean("a2dpSinkMode", s.a2dpSinkMode)
        putBoolean(SINK_OPUS_KEY, s.unlockSinkOpus)
        putBoolean(SINK_AAC_KEY, s.unlockSinkAac)
        putBoolean("offloadAptxHd", s.offloadAptxHd)
        putBoolean("offloadAac", s.offloadAac)
        putBoolean("offloadLdac", s.offloadLdac)
        putString("preset", s.preset.name)
        s.custom.forEach { (index, priority) -> putInt("priority_$index", priority) }
        putLong(RESET_EPOCH, values[RESET_EPOCH] as? Long ?: 0L)
    }

    fun save(s: CodecSettings) {
        prefs.edit().apply {
            putBoolean("masterEnabled", s.masterEnabled)
            putBoolean("unlockAptxHd", s.unlockAptxHd)
            putBoolean("unlockAptxAdaptive", s.unlockAptxAdaptive)
            putBoolean("unlockLhdcv5", s.unlockLhdcv5)
            putBoolean("unlockOpus", s.unlockOpus)
            putBoolean("a2dpSinkMode", s.a2dpSinkMode)
            putBoolean(SINK_OPUS_KEY, s.unlockSinkOpus)
            putBoolean(SINK_AAC_KEY, s.unlockSinkAac)
            putBoolean("offloadAptxHd", s.offloadAptxHd)
            putBoolean("offloadAac", s.offloadAac)
            putBoolean("offloadLdac", s.offloadLdac)
            putString("preset", s.preset.name)
            s.custom.forEach { (index, priority) -> putInt("priority_$index", CodecPolicy.clamp(priority)) }
        }.apply()
    }

    fun reset() = synchronized(reports) {
        prefs.edit().putLong(RESET_EPOCH, prefs.getLong(RESET_EPOCH, 0L) + 1).apply()
        if (reports.getString("settingsState", "") == "crash_guard") {
            reports.edit().remove("settingsState").apply()
        }
    }

    fun snapshot() = Snapshot.from(bundleOfValues(reports.all))

    fun reportSettings(state: String) = synchronized(reports) {
        if (reports.getString("settingsState", "") != state) reports.edit().putString("settingsState", state).apply()
    }

    fun report(report: Snapshot) = synchronized(reports) {
        val previous = snapshot()
        // Bluetooth 側から省略される設定アプリの状態は保存済みの値を維持する。
        val s = report.copy(
            nativeStatus = DiagnosticText.clean(report.nativeStatus).take(6144),
            profileDiag = DiagnosticText.clean(report.profileDiag).take(2048),
            nativeEvents = DiagnosticText.clean(report.nativeEvents).take(4096),
            settingsState = DiagnosticText.clean(report.settingsState).take(64).ifEmpty { previous.settingsState },
        )
        if (!s.needsWrite(previous)) return@synchronized
        reports.edit()
            .putString("profileDiag", s.profileDiag)
            .putString("nativeEvents", s.nativeEvents)
            .putString("nativeStatus", s.nativeStatus)
            .putString("supportedCodecTypes", s.supportedCodecTypes)
            .putString("prioritiesSummary", s.prioritiesSummary)
            .putString("offloadingSummary", s.offloadingSummary)
            .putBoolean("hookReady", s.hookReady)
            .putBoolean("snapdragonSupported", s.snapdragonSupported)
            .putInt("pid", s.pid)
            .putString("properties", s.properties)
            .putString("hooks", s.hooks)
            .putString("missingHooks", s.missingHooks)
            .apply {
                if (s.settingsState.isNotEmpty()) putString("settingsState", s.settingsState)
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
