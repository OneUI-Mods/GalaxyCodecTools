package net.ryuya_dev.galaxycodectools

import android.os.Build
import dev.ryuya.xposedkit.CrashGuardPolicy
import dev.ryuya.xposedkit.CrashGuardState
import dev.ryuya.xposedkit.CrashGuardStorage
import dev.ryuya.xposedkit.SystemServerCrashGuard as KitSystemServerCrashGuard
import java.io.File

/** 設定プロバイダーに依存せず、システム側の既存ファイルで起動失敗を記録する。 */
internal object SystemServerCrashGuard {
    const val DEFAULT_PATH = "/data/system/galaxycodectools_system_guard.properties"
    const val MAX_STRIKES = CrashGuardPolicy.DEFAULT_MAX_STRIKES
    const val STRIKE_WINDOW_MS = CrashGuardPolicy.DEFAULT_STRIKE_WINDOW_MS
    const val HEALTHY_DELAY_MS = CrashGuardPolicy.DEFAULT_SYSTEM_HEALTHY_DELAY_MS

    private val guard = KitSystemServerCrashGuard(DEFAULT_PATH, TAG, onWarn = ::logGuardWarning)

    data class State(
        val moduleVersion: Int = 0,
        val fingerprint: String = "",
        val strikes: Int = 0,
        val disabled: Boolean = false,
        val resetEpoch: Long = 0L,
        val lastAttemptAtMs: Long = 0L,
        val windowStartAtMs: Long = lastAttemptAtMs,
    )

    private fun State.toKit() = CrashGuardState(
        moduleVersion, fingerprint, strikes, disabled, resetEpoch, lastAttemptAtMs, windowStartAtMs,
    )

    private fun CrashGuardState.toState() = State(
        moduleVersion, scopeSignature, strikes, disabled, resetEpoch, lastAttemptAtMs, windowStartAtMs,
    )

    fun evaluateBegin(
        current: State, moduleVersion: Int, fingerprint: String,
        resetEpoch: Long = 0L, nowMs: Long = System.currentTimeMillis(),
    ): Pair<Boolean, State> {
        val (allowed, next) = CrashGuardPolicy.evaluateBegin(
            current.toKit(), moduleVersion, fingerprint, resetEpoch, nowMs,
        )
        return allowed to next.toState()
    }

    fun evaluateHealthy(moduleVersion: Int, fingerprint: String, resetEpoch: Long = 0L): State =
        CrashGuardPolicy.evaluateHealthy(moduleVersion, fingerprint, resetEpoch).toState()

    fun beginAttempt(
        file: File = File(DEFAULT_PATH), moduleVersion: Int = BuildConfig.VERSION_CODE,
        fingerprint: String = Build.FINGERPRINT, resetEpoch: Long = 0L, nowMs: Long = System.currentTimeMillis(),
    ): Boolean = guard.beginAttempt(moduleVersion, fingerprint, resetEpoch, nowMs, file = file)

    fun markHealthy(
        file: File = File(DEFAULT_PATH), moduleVersion: Int = BuildConfig.VERSION_CODE,
        fingerprint: String = Build.FINGERPRINT, resetEpoch: Long = 0L,
    ) = guard.markHealthy(moduleVersion, fingerprint, resetEpoch, file = file)

    fun syncResetEpoch(
        file: File = File(DEFAULT_PATH), moduleVersion: Int = BuildConfig.VERSION_CODE,
        fingerprint: String = Build.FINGERPRINT, resetEpoch: Long,
    ): Boolean = guard.syncResetEpoch(moduleVersion, resetEpoch, fingerprint, file = file)

    internal fun readState(file: File): State =
        CrashGuardStorage.read(file, signatureKey = "fingerprint", onWarn = ::logGuardWarning).toState()

    internal fun writeState(file: File, state: State): Boolean =
        CrashGuardStorage.write(file, state.toKit(), signatureKey = "fingerprint", onWarn = ::logGuardWarning)
}
