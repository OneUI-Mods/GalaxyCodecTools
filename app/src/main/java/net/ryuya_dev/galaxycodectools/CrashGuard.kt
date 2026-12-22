package net.ryuya_dev.galaxycodectools

import android.content.Context
import android.util.Log
import dev.ryuya.xposedkit.AppCrashGuard
import dev.ryuya.xposedkit.CrashGuardPolicy
import dev.ryuya.xposedkit.CrashGuardState
import dev.ryuya.xposedkit.CrashGuardStorage
import java.io.File

/** ホストごとの既存ファイルを使い、起動の判定と記録を共通ガードに委ねる。 */
internal object CrashGuard {
    private const val FILE_NAME = "galaxycodectools_crash_guard.properties"
    internal const val MAX_STRIKES = CrashGuardPolicy.DEFAULT_MAX_STRIKES
    internal const val STRIKE_WINDOW_MS = CrashGuardPolicy.DEFAULT_STRIKE_WINDOW_MS

    private val guard = AppCrashGuard(FILE_NAME, TAG, onWarn = ::logGuardWarning)

    // 旧形式に起点がない場合は、共通ガードと同じく最終試行時刻を使う。
    internal data class State @JvmOverloads constructor(
        val moduleVersion: Int = 0,
        val hostSignature: String = "",
        val strikes: Int = 0,
        val disabled: Boolean = false,
        val resetEpoch: Long = 0L,
        val lastAttemptAtMs: Long = 0L,
        val windowStartAtMs: Long = lastAttemptAtMs,
    )

    private fun State.toKit() = CrashGuardState(
        moduleVersion, hostSignature, strikes, disabled, resetEpoch, lastAttemptAtMs, windowStartAtMs,
    )

    private fun CrashGuardState.toState() = State(
        moduleVersion, scopeSignature, strikes, disabled, resetEpoch, lastAttemptAtMs, windowStartAtMs,
    )

    internal fun evaluateBegin(
        current: State,
        moduleVersion: Int,
        hostSignature: String,
        resetEpoch: Long = 0L,
        nowMs: Long = System.currentTimeMillis(),
    ): Pair<Boolean, State> {
        val (allowed, next) = CrashGuardPolicy.evaluateBegin(
            current.toKit(), moduleVersion, hostSignature, resetEpoch, nowMs,
        )
        return allowed to next.toState()
    }

    internal fun evaluateHealthy(
        moduleVersion: Int,
        hostSignature: String,
        resetEpoch: Long = 0L,
    ): State = CrashGuardPolicy.evaluateHealthy(moduleVersion, hostSignature, resetEpoch).toState()

    fun hostSignature(context: Context): String = guard.hostSignature(context)

    fun beginAttempt(
        context: Context,
        moduleVersion: Int = BuildConfig.VERSION_CODE,
        resetEpoch: Long = 0L,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = guard.beginAttempt(context, moduleVersion, resetEpoch, nowMs)

    fun markHealthy(
        context: Context,
        moduleVersion: Int = BuildConfig.VERSION_CODE,
        resetEpoch: Long = 0L,
    ) = guard.markHealthy(context, moduleVersion, resetEpoch)

    internal fun readState(file: File): State =
        CrashGuardStorage.read(file, onWarn = ::logGuardWarning).toState()

    internal fun writeState(file: File, state: State): Boolean =
        CrashGuardStorage.write(file, state.toKit(), comment = TAG, onWarn = ::logGuardWarning)
}

internal fun logGuardWarning(message: String, error: Throwable?) {
    runCatching {
        if (error != null) hookWarning(message, error) else Log.w(TAG, DiagnosticText.clean(message))
    }
}
