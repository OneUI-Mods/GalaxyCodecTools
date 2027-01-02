package net.ryuya_dev.galaxycodectools

import android.content.ContentResolver
import android.content.Context
import android.database.ContentObserver
import android.os.Binder
import android.os.Bundle
import dev.ryuya.xposedkit.CancelHandle
import dev.ryuya.xposedkit.CrashGuardPolicy
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** 失敗回数にかかわらず、成功するまで上限の間隔で再試行する。 */
internal class SyncBackoff(private val firstMs: Long, private val limitMs: Long) {
    private var next = firstMs

    fun delayMs(): Long = next.also { next = minOf(next * 2, limitMs) }
    fun reset() { next = firstMs }
}

/** 起動時と設定変更時の取得を同じキューに載せ、成功後は古い予約を取り消す。 */
internal class SystemSettingsRefresh(
    private val retired: () -> Boolean,
    private val exchange: () -> Boolean,
    private val schedule: (Long, () -> Unit) -> Future<*>?,
    private val onReady: () -> Unit,
) {
    private val backoff = SyncBackoff(30_000L, 300_000L)
    private var retry: Future<*>? = null
    private var ready = false

    fun refresh() {
        retry?.cancel(false)
        retry = null
        if (retired()) return
        if (!exchange()) {
            if (!retired()) retry = schedule(backoff.delayMs()) {
                retry = null
                refresh()
            }
            return
        }
        backoff.reset()
        if (ready || retired()) return
        onReady()
        ready = true
    }
}

/** 設定の取得と音声イベントの報告を同じ実行キューで処理する。 */
internal class SystemAudioSyncQueue(
    private val schedule: (Long, () -> Unit) -> Future<*>?,
    private val refreshSettings: () -> Boolean,
    private val sendReport: () -> Boolean,
) {
    @Volatile var retired = false
        private set
    @Volatile var blocked = false
        private set
    @Volatile private var reportingReady = false
    private val reportRequested = AtomicLong()
    private val reportScheduled = AtomicBoolean(false)
    private val reportBackoff = SyncBackoff(REPORT_DELAY_MS, 60_000L)
    private val refreshQueued = AtomicBoolean()
    private val settingsRefresh = SystemSettingsRefresh(
        retired = { retired },
        exchange = {
            // 起動中の要求は初回取得の成功まで残す。以降は設定取得時にも最新の累計を送る。
            if (reportingReady) reportRequested.set(0L)
            refreshSettings().also { success -> if (success) reportBackoff.reset() }
        },
        schedule = schedule,
        onReady = ::startReporting,
    )

    fun start(blocked: Boolean) {
        this.blocked = blocked
        // AMS が利用可能になるまで、ヒットがあってもプロバイダーには触れない。
        schedule(25_000L, settingsRefresh::refresh)
    }

    // 停止と準備完了が重なっても報告を再開しないよう、この二つの処理だけを直列化する。
    @Synchronized private fun startReporting() {
        if (blocked || retired) return
        reportingReady = true
        if (reportRequested.get() != 0L) enqueueReport(REPORT_DELAY_MS)
    }

    fun scheduleAsyncSync(forceReport: Boolean) {
        if (retired) return
        if (!forceReport) {
            reportRequested.set(1L)
            if (reportingReady && !blocked && !retired) enqueueReport(REPORT_DELAY_MS)
            return
        }
        // 設定変更通知は報告の間隔を待たずに反映する。
        if (refreshQueued.compareAndSet(false, true)) schedule(0L) {
            refreshQueued.set(false)
            settingsRefresh.refresh()
        }
    }

    private fun enqueueReport(delayMs: Long) {
        // 予約済みなら音声スレッドから実行キューのロックを取りに行かない。
        if (!reportScheduled.compareAndSet(false, true)) return
        if (retired || blocked || schedule(delayMs, ::flushReport) == null) reportScheduled.set(false)
    }

    private fun flushReport() {
        reportScheduled.set(false)
        if (retired || blocked) return
        if (reportRequested.getAndSet(0L) == 0L) return
        if (sendReport()) {
            reportBackoff.reset()
            // 送信中に新しい要求が来た場合だけ、次の報告を予約する。
            if (!retired && !blocked && reportRequested.get() != 0L) enqueueReport(REPORT_DELAY_MS)
        } else {
            reportRequested.set(1L)
            if (!retired && !blocked) enqueueReport(reportBackoff.delayMs())
        }
    }

    @Synchronized fun retire() {
        retired = true
        reportingReady = false
        reportScheduled.set(false)
    }

    private companion object {
        const val REPORT_DELAY_MS = 5_000L
    }
}

/** システム起動中の設定取得と正常起動の確定を音声処理から分離する。 */
internal class SystemAudioSync(
    private val reportState: () -> String,
    private val applySettings: (Boolean, Boolean, Boolean, Boolean) -> Unit,
    private val scheduler: ScheduledExecutorService,
    private val isBootCompleted: () -> Boolean = CrashGuardPolicy::isSystemBootCompleted,
    private val markHealthy: () -> Unit = { SystemServerCrashGuard.markHealthy() },
) {
    constructor(
        reportState: () -> String,
        applySettings: (Boolean, Boolean, Boolean, Boolean) -> Unit,
    ) : this(reportState, applySettings, Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "CodecSystemSync").apply { isDaemon = true }
    })

    private val queue = SystemAudioSyncQueue(
        schedule = ::schedule,
        refreshSettings = { sync(readSettings = true) },
        sendReport = { sync(readSettings = false) },
    )
    private val retired get() = queue.retired
    private val blocked get() = queue.blocked
    private val healthyHandle = AtomicReference<CancelHandle?>()
    // 応答しない Binder 呼び出しが残っても、待ち行列やスレッドが増え続けないようにする。
    private val providerWorker = ThreadPoolExecutor(
        0, 1, 30L, TimeUnit.SECONDS, ArrayBlockingQueue(1),
        java.util.concurrent.ThreadFactory { task -> Thread(task, "CodecSystemProvider").apply { isDaemon = true } },
    )
    private val observed = AtomicReference<ContentResolver>()
    private val observer by lazy {
        object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean) {
                runCatching { scheduleAsyncSync(forceReport = true) }.getOrDefault(Unit)
            }
        }
    }

    fun start(blocked: Boolean) {
        queue.start(blocked)
        if (blocked || retired) return

        val handle = CrashGuardPolicy.scheduleSystemHealthy(
            executor = scheduler,
            onHealthy = Runnable {
                if (!retired) runCatching { markHealthy() }.onFailure { hookWarning("system_task", it) }
            },
            maxDelayMs = SystemServerCrashGuard.HEALTHY_DELAY_MS,
            isBootCompleted = isBootCompleted,
        )
        healthyHandle.getAndSet(handle)?.cancel()
        // 予約からハンドルの保存までの間に退避した場合も、確認を残さない。
        if (retired) healthyHandle.getAndSet(null)?.cancel()
    }

    private fun schedule(delayMs: Long, action: () -> Unit): Future<*>? = try {
        scheduler.schedule(Runnable {
            if (!retired) runCatching(action).onFailure { hookWarning("system_task", it) }
        }, delayMs, TimeUnit.MILLISECONDS)
    } catch (error: RejectedExecutionException) {
        if (!retired) throw error
        null
    }

    fun scheduleAsyncSync(forceReport: Boolean) = queue.scheduleAsyncSync(forceReport)

    private fun sync(readSettings: Boolean): Boolean = runCatching {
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
                fun read() = it.call("read", null, null)?.takeIf { data -> data.containsKey("masterEnabled") }
                var data = read() ?: return false
                if (retired || Thread.currentThread().isInterrupted) return false
                if (observed.get() == null) {
                    resolver.registerContentObserver(ConfigProvider.REFRESH, false, observer)
                    observed.set(resolver)
                    if (retired) {
                        unregister()
                        return false
                    }
                    // 初回の読み取りと監視開始の間の変更も拾う。
                    data = read() ?: return false
                }
                if (retired || Thread.currentThread().isInterrupted) return false
                val reset = SystemServerCrashGuard.syncResetEpoch(resetEpoch = data.getLong(RESET_EPOCH))
                if (blocked && reset) {
                    // 解除後もこの起動中には音声フックを登録しない。
                    retire()
                    return true
                }
                if (!blocked) applySettings(
                    data.getBoolean("masterEnabled"), data.getBoolean("fastSampleRateSwitch", true),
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
        queue.retire()
        healthyHandle.getAndSet(null)?.cancel()
        runCatching { scheduler.shutdownNow() }.getOrNull()
        runCatching { providerWorker.shutdownNow() }.getOrNull()
        if (observed.get() == null) return
        runCatching { asSystem { unregister() } }.onFailure { hookWarning("system_unregister", it) }
    }
}
