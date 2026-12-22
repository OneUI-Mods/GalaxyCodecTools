package net.ryuya_dev.galaxycodectools

import android.os.Build
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.util.Properties

/** アプリの起動や設定プロバイダーに依存せず、システムの連続起動失敗を検知する。 */
internal object SystemServerCrashGuard {
    const val DEFAULT_PATH = "/data/system/galaxycodectools_system_guard.properties"
    const val MAX_STRIKES = 3
    const val STRIKE_WINDOW_MS = 600_000L
    const val HEALTHY_DELAY_MS = 50_000L

    data class State(
        val moduleVersion: Int = 0,
        val fingerprint: String = "",
        val strikes: Int = 0,
        val disabled: Boolean = false,
        val resetEpoch: Long = 0L,
        val lastAttemptAtMs: Long = 0L,
        val windowStartAtMs: Long = lastAttemptAtMs,
    )

    fun evaluateBegin(
        current: State, moduleVersion: Int, fingerprint: String,
        resetEpoch: Long = 0L, nowMs: Long = System.currentTimeMillis(),
    ): Pair<Boolean, State> {
        val changed = current.moduleVersion != moduleVersion || current.fingerprint != fingerprint ||
            (resetEpoch > 0L && resetEpoch != current.resetEpoch)
        val base = if (changed) evaluateHealthy(moduleVersion, fingerprint, resetEpoch) else current
        if (base.disabled || base.strikes >= MAX_STRIKES) return false to base.copy(disabled = true)

        // 窓の起点は最初の未完了起動に固定し、時計が巻き戻った場合も新しい窓を開始する。
        val inWindow = base.strikes > 0 && nowMs >= base.lastAttemptAtMs &&
            nowMs - base.windowStartAtMs in 0L..STRIKE_WINDOW_MS
        val strikes = if (inWindow) base.strikes + 1 else 1
        return true to base.copy(
            strikes = strikes,
            disabled = strikes >= MAX_STRIKES,
            lastAttemptAtMs = nowMs,
            windowStartAtMs = if (inWindow) base.windowStartAtMs else nowMs,
        )
    }

    fun evaluateHealthy(moduleVersion: Int, fingerprint: String, resetEpoch: Long = 0L) =
        State(moduleVersion = moduleVersion, fingerprint = fingerprint, resetEpoch = resetEpoch)

    @Synchronized
    fun beginAttempt(
        file: File = File(DEFAULT_PATH), moduleVersion: Int = BuildConfig.VERSION_CODE,
        fingerprint: String = Build.FINGERPRINT, resetEpoch: Long = 0L, nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val (allowed, next) = evaluateBegin(readState(file), moduleVersion, fingerprint, resetEpoch, nowMs)
        // 保存権限がない端末でも書き込み失敗だけで起動を阻止しない。
        if (allowed) writeState(file, next)
        return allowed
    }

    @Synchronized
    fun markHealthy(
        file: File = File(DEFAULT_PATH), moduleVersion: Int = BuildConfig.VERSION_CODE,
        fingerprint: String = Build.FINGERPRINT, resetEpoch: Long = 0L,
    ) {
        val epoch = if (resetEpoch > 0L) resetEpoch else readState(file).resetEpoch
        writeState(file, evaluateHealthy(moduleVersion, fingerprint, epoch))
    }

    /** 設定の再取得だけでは未完了回数を消さない。解除要求は一度だけ反映する。 */
    @Synchronized
    fun syncResetEpoch(
        file: File = File(DEFAULT_PATH), moduleVersion: Int = BuildConfig.VERSION_CODE,
        fingerprint: String = Build.FINGERPRINT, resetEpoch: Long,
    ): Boolean {
        if (resetEpoch <= 0L) return false
        val current = readState(file)
        if (current.resetEpoch == resetEpoch) return false
        return writeState(file, evaluateHealthy(moduleVersion, fingerprint, resetEpoch))
    }

    internal fun readState(file: File): State = runCatching {
        if (!file.exists()) return State()
        val props = Properties()
        file.inputStream().use { props.load(it) }
        val lastAttempt = props.getProperty("lastAttemptAtMs")?.toLongOrNull() ?: 0L
        State(
            moduleVersion = props.getProperty("moduleVersion")?.toIntOrNull() ?: 0,
            fingerprint = props.getProperty("fingerprint", ""),
            strikes = props.getProperty("strikes")?.toIntOrNull() ?: 0,
            disabled = props.getProperty("disabled").toBoolean(),
            resetEpoch = props.getProperty("resetEpoch")?.toLongOrNull() ?: 0L,
            lastAttemptAtMs = lastAttempt,
            windowStartAtMs = props.getProperty("windowStartAtMs")?.toLongOrNull() ?: lastAttempt,
        )
    }.onFailure { warn("SYSTEM_GUARD_READ_FAILED", it) }.getOrDefault(State())

    internal fun writeState(file: File, state: State): Boolean = runCatching {
        val parent = file.absoluteFile.parentFile
        parent?.mkdirs()
        val props = Properties().apply {
            setProperty("moduleVersion", state.moduleVersion.toString())
            setProperty("fingerprint", state.fingerprint)
            setProperty("strikes", state.strikes.toString())
            setProperty("disabled", state.disabled.toString())
            setProperty("resetEpoch", state.resetEpoch.toString())
            setProperty("lastAttemptAtMs", state.lastAttemptAtMs.toString())
            setProperty("windowStartAtMs", state.windowStartAtMs.toString())
        }
        val temp = File.createTempFile("galaxycodectools_system_guard.", ".tmp", parent)
        try {
            FileOutputStream(temp).use { output ->
                props.store(output, null)
                output.flush()
                output.fd.sync()
            }
            check(temp.renameTo(file)) { "クラッシュ保護ファイルを置き換えられません" }
        } finally {
            if (temp.exists()) temp.delete()
        }
        true
    }.onFailure { warn("SYSTEM_GUARD_WRITE_FAILED", it) }.getOrDefault(false)

    private fun warn(event: String, error: Throwable) {
        runCatching { Log.w(TAG, event, error) }
    }
}
