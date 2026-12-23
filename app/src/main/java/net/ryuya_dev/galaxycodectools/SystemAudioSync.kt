package net.ryuya_dev.galaxycodectools

import android.content.ContentResolver
import android.content.Context
import android.database.ContentObserver
import android.os.Binder
import android.os.Bundle
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** システム起動中の設定取得と正常起動の確定を音声処理から分離する。 */
internal class SystemAudioSync(
    private val reportState: () -> String,
    private val applySettings: (Boolean, Boolean, Boolean, Boolean) -> Unit,
) {
    @Volatile private var retired = false
    private var blocked = false
    private val reportRequested = AtomicLong()
    private val refreshQueued = AtomicBoolean()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "CodecSystemSync").apply { isDaemon = true }
    }
    // 応答しない Binder 呼び出しが残っても、待ち行列やスレッドが増え続けないようにする。
    private val providerWorker = ThreadPoolExecutor(
        0, 1, 30L, TimeUnit.SECONDS, ArrayBlockingQueue(1),
        java.util.concurrent.ThreadFactory { task -> Thread(task, "CodecSystemProvider").apply { isDaemon = true } },
    )
    private val observed = AtomicReference<ContentResolver>()
    private val observer = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean) {
            runCatching { scheduleAsyncSync(forceReport = true) }
        }
    }

    fun start(blocked: Boolean) {
        this.blocked = blocked
        // AMS が利用可能になるまで、ヒットがあってもプロバイダーには触れない。
        schedule(25_000L) { initialSync(retry = true) }
        if (!blocked) schedule(SystemServerCrashGuard.HEALTHY_DELAY_MS) {
            SystemServerCrashGuard.markHealthy()
        }
    }

    private fun schedule(delayMs: Long, action: () -> Unit) {
        scheduler.schedule({
            if (!retired) runCatching(action).onFailure { hookWarning("system_task", it) }
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun initialSync(retry: Boolean) {
        if (!sync(readSettings = true)) {
            if (retry && !retired) schedule(30_000L) { initialSync(retry = false) }
            return
        }
        if (blocked || retired) return
        // 送信と構成変更をまとめて報告する。変化がない間は IPC を発生させない。
        scheduler.scheduleWithFixedDelay({
            if (!retired && reportRequested.getAndSet(0L) != 0L) sync(readSettings = false)
        }, 5L, 5L, TimeUnit.SECONDS)
    }

    fun scheduleAsyncSync(forceReport: Boolean) {
        if (retired) return
        if (!forceReport) {
            // 音声スレッドでは実行キューのロックも取得せず、要求だけを残す。
            reportRequested.set(1L)
            return
        }
        // 設定変更通知は報告の間隔を待たずに反映する。
        if (refreshQueued.compareAndSet(false, true)) schedule(0L) {
            refreshQueued.set(false)
            sync(readSettings = true)
        }
    }

    private fun sync(readSettings: Boolean): Boolean = runCatching {
        // 設定取得時にも最新の累計を送るため、直前までの報告要求をまとめて消費する。
        if (readSettings) reportRequested.set(0L)
        val task = providerWorker.submit<Boolean> { asSystem { exchange(readSettings) } }
        try {
            task.get(1_500L, TimeUnit.MILLISECONDS)
        } finally {
            if (task.cancel(true)) providerWorker.purge()
        }
    }.onFailure { if (!retired) hookWarning("system_sync", it) }.getOrDefault(false)

    private fun systemResolver(): ContentResolver {
        val type = Class.forName("android.app.ActivityThread")
        val thread = type.getDeclaredMethod("currentActivityThread").invoke(null)
        val context = type.getDeclaredMethod("getSystemContext").invoke(thread) as Context
        return context.contentResolver
    }

    private fun exchange(readSettings: Boolean): Boolean {
        if (retired) return false
        val resolver = observed.get() ?: systemResolver()
        val client = resolver.acquireUnstableContentProviderClient(ConfigProvider.URI) ?: return false
        client.use {
            if (retired || Thread.currentThread().isInterrupted) return false
            if (readSettings) {
                // 初回の接続成功時に監視を開始し、読み取り中の設定変更も取りこぼさない。
                if (observed.get() == null) runCatching {
                    resolver.registerContentObserver(ConfigProvider.REFRESH, false, observer)
                    observed.set(resolver)
                    if (retired) unregister()
                }.onFailure { error -> hookWarning("system_observer", error) }
                if (retired || Thread.currentThread().isInterrupted) return false
                val data = it.call("read", null, null) ?: return false
                if (retired || Thread.currentThread().isInterrupted) return false
                val reset = SystemServerCrashGuard.syncResetEpoch(resetEpoch = data.getLong(RESET_EPOCH))
                if (blocked && reset) {
                    // 解除後もこの起動中には音声フックを登録しない。
                    retire()
                    return true
                }
                if (!blocked) applySettings(
                    data.getBoolean("masterEnabled", true), data.getBoolean("fastSampleRateSwitch", true),
                    data.getBoolean(KEEP_HIGH_QUALITY_IN_VOIP_KEY, false),
                    data.getBoolean(DISABLE_BLUETOOTH_MIC_KEY, false))
            }
            if (retired || Thread.currentThread().isInterrupted) return false
            val state = if (blocked) "crash_guard" else reportState()
            val result = it.call("report_system", null, Bundle().apply { putString("state", state) })
            return result != null && observed.get() != null
        }
    }

    private inline fun <T> asSystem(action: () -> T): T {
        val identity = Binder.clearCallingIdentity()
        try {
            return action()
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun unregister() {
        observed.getAndSet(null)?.unregisterContentObserver(observer)
    }

    fun retire() {
        retired = true
        runCatching { scheduler.shutdownNow() }
        runCatching { providerWorker.shutdownNow() }
        runCatching { asSystem { unregister() } }.onFailure { hookWarning("system_unregister", it) }
    }
}
