package net.ryuya_dev.galaxycodectools

import java.util.concurrent.Delayed
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemAudioSyncTest {
    private val tasks = mutableListOf<Pair<Long, FutureTask<Unit>>>()
    private var acceptTasks = true
    private var settingsAvailable = true
    private var settingsReads = 0
    private var reportSucceeds = true
    private var reports = 0
    private var onReport: () -> Unit = {}

    private val queue = SystemAudioSyncQueue(
        schedule = { delay, action ->
            if (!acceptTasks) null
            else FutureTask<Unit> { action() }.also { tasks.add(delay to it) }
        },
        refreshSettings = {
            settingsReads++
            settingsAvailable
        },
        sendReport = {
            reports++
            onReport()
            reportSucceeds
        },
    )

    // 実時間を待たず、同じ遅延の予約が重複していないことも確認する。
    private fun runTask(delayMs: Long) {
        val entry = tasks.single { it.first == delayMs }
        tasks.remove(entry)
        entry.second.run()
        entry.second.get()
    }

    private fun start(blocked: Boolean = false) {
        queue.start(blocked)
        runTask(25_000L)
    }

    @Test fun idleAfterInitialSettingsReadSchedulesNoReports() {
        start()
        assertEquals(1, settingsReads)
        assertTrue(tasks.isEmpty())
        assertEquals(0, reports)
    }

    @Test fun burstSchedulesOneReportAndSuccessWaitsForAnotherEvent() {
        start()
        repeat(100) { queue.scheduleAsyncSync(forceReport = false) }
        assertEquals(1, tasks.size)
        assertEquals(0, reports)
        runTask(5_000L)
        assertEquals(1, reports)
        assertTrue(tasks.isEmpty())

        queue.scheduleAsyncSync(forceReport = false)
        runTask(5_000L)
        assertEquals(2, reports)
        assertTrue(tasks.isEmpty())
    }

    @Test fun eventsDuringSendScheduleExactlyOneFollowUp() {
        start()
        onReport = { repeat(3) { queue.scheduleAsyncSync(forceReport = false) } }
        queue.scheduleAsyncSync(forceReport = false)
        runTask(5_000L)
        assertEquals(1, tasks.size)
        onReport = {}
        runTask(5_000L)
        assertEquals(2, reports)
        assertTrue(tasks.isEmpty())
    }

    @Test fun failedReportsBackOffToOneMinuteAndSuccessResetsTheDelay() {
        start()
        reportSucceeds = false
        queue.scheduleAsyncSync(forceReport = false)
        runTask(5_000L)
        for (delay in listOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L, 60_000L)) {
            assertEquals(delay, tasks.single().first)
            runTask(delay)
        }
        reportSucceeds = true
        // 再試行待ちのイベントも既存の予約にまとめる。
        queue.scheduleAsyncSync(forceReport = false)
        assertEquals(60_000L, tasks.single().first)
        runTask(60_000L)
        assertEquals(8, reports)
        assertTrue(tasks.isEmpty())

        reportSucceeds = false
        queue.scheduleAsyncSync(forceReport = false)
        runTask(5_000L)
        assertEquals(5_000L, tasks.single().first)
    }

    @Test fun pendingEventsSurviveStartupRetriesAndScheduleOnceWhenReady() {
        settingsAvailable = false
        queue.start(blocked = false)
        repeat(3) { queue.scheduleAsyncSync(forceReport = false) }
        assertEquals(25_000L, tasks.single().first)
        runTask(25_000L)
        assertEquals(30_000L, tasks.single().first)
        settingsAvailable = true
        runTask(30_000L)
        assertEquals(5_000L, tasks.single().first)
        runTask(5_000L)
        assertEquals(1, reports)
        assertTrue(tasks.isEmpty())
    }

    @Test fun settingsChangesRefreshImmediatelyAndConsumePendingReport() {
        start()
        queue.scheduleAsyncSync(forceReport = false)
        repeat(3) { queue.scheduleAsyncSync(forceReport = true) }
        runTask(0L)
        assertEquals(2, settingsReads)
        runTask(5_000L)
        assertEquals(0, reports)
        assertTrue(tasks.isEmpty())
    }

    @Test fun successfulSettingsReportAlsoResetsRetryDelay() {
        start()
        reportSucceeds = false
        queue.scheduleAsyncSync(forceReport = false)
        runTask(5_000L)
        runTask(5_000L)
        queue.scheduleAsyncSync(forceReport = true)
        runTask(0L)
        runTask(10_000L)
        assertEquals(2, reports)
        assertTrue(tasks.isEmpty())

        queue.scheduleAsyncSync(forceReport = false)
        runTask(5_000L)
        assertEquals(5_000L, tasks.single().first)
    }

    @Test fun rejectedScheduleAllowsTheNextEventToTryAgain() {
        start()
        acceptTasks = false
        queue.scheduleAsyncSync(forceReport = false)
        assertTrue(tasks.isEmpty())
        acceptTasks = true
        queue.scheduleAsyncSync(forceReport = false)
        runTask(5_000L)
        assertEquals(1, reports)
        assertTrue(tasks.isEmpty())
    }

    @Test fun blockedStartupNeverEnablesReports() {
        queue.scheduleAsyncSync(forceReport = false)
        start(blocked = true)
        queue.scheduleAsyncSync(forceReport = false)
        assertEquals(1, settingsReads)
        assertTrue(tasks.isEmpty())
    }

    @Test fun retirementIgnoresOutstandingTasksAndNewEvents() {
        start()
        queue.scheduleAsyncSync(forceReport = false)
        queue.retire()
        runTask(5_000L)
        queue.scheduleAsyncSync(forceReport = false)
        queue.scheduleAsyncSync(forceReport = true)
        assertEquals(0, reports)
        assertTrue(tasks.isEmpty())
    }

    private class ScheduledTask(val delayMs: Long, command: Runnable) :
        FutureTask<Unit>(command, Unit), ScheduledFuture<Unit> {
        override fun getDelay(unit: TimeUnit): Long = unit.convert(delayMs, TimeUnit.MILLISECONDS)
        override fun compareTo(other: Delayed): Int = delayMs.compareTo(other.getDelay(TimeUnit.MILLISECONDS))
    }

    // 実行と取り消しを個別に検証するため、予約はスレッドプールの外で保持する。
    private class ManualScheduler : ScheduledThreadPoolExecutor(1) {
        val pending = mutableListOf<ScheduledTask>()
        var onScheduled: (Long) -> Unit = {}

        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> =
            ScheduledTask(unit.toMillis(delay), command).also {
                pending.add(it)
                onScheduled(it.delayMs)
            }

        fun runTask(delayMs: Long) {
            val task = pending.single { it.delayMs == delayMs }
            pending.remove(task)
            task.run()
            task.get()
        }
    }

    private fun createSync(
        scheduler: ManualScheduler,
        isBootCompleted: () -> Boolean = { true },
        markHealthy: () -> Unit,
    ) = SystemAudioSync(
        reportState = { "" },
        applySettings = { _, _, _, _ -> },
        scheduler = scheduler,
        isBootCompleted = isBootCompleted,
        markHealthy = markHealthy,
    )

    @Test fun completedBootMarksHealthyOnceBeforeDeadline() {
        val scheduler = ManualScheduler()
        var bootCompleted = false
        var healthyCalls = 0
        val sync = createSync(scheduler, { bootCompleted }) { healthyCalls++ }
        try {
            sync.start(blocked = false)
            scheduler.runTask(15_000L)
            assertEquals(0, healthyCalls)
            bootCompleted = true
            scheduler.runTask(5_000L)
            assertEquals(1, healthyCalls)
            // 設定の初回取得だけが残り、再確認も上限時刻の予約もない。
            assertEquals(25_000L, scheduler.pending.single().delayMs)
        } finally {
            sync.retire()
        }
    }

    @Test fun blockedStartupSchedulesOnlySettingsRefresh() {
        val scheduler = ManualScheduler()
        var healthyCalls = 0
        val sync = createSync(scheduler) { healthyCalls++ }
        try {
            sync.start(blocked = true)
            assertEquals(25_000L, scheduler.pending.single().delayMs)
            assertEquals(0, healthyCalls)
        } finally {
            sync.retire()
        }
    }

    @Test fun retirementCancelsPendingBootPoll() {
        val scheduler = ManualScheduler()
        var healthyCalls = 0
        val sync = createSync(scheduler, { false }) { healthyCalls++ }
        try {
            sync.start(blocked = false)
            scheduler.runTask(15_000L)
            val poll = scheduler.pending.single { it.delayMs == 5_000L }
            sync.retire()
            assertTrue(poll.isCancelled)
            poll.run()
            assertEquals(0, healthyCalls)
        } finally {
            sync.retire()
        }
    }

    @Test fun retirementDuringReplacementCancelsBothBootChecks() {
        val scheduler = ManualScheduler()
        var healthyCalls = 0
        val sync = createSync(scheduler) { healthyCalls++ }
        try {
            sync.start(blocked = false)
            // 新しい予約のハンドルが呼び出し元に戻る直前に退避する。
            scheduler.onScheduled = { if (it == 15_000L) sync.retire() }
            sync.start(blocked = false)
            val checks = scheduler.pending.filter { it.delayMs == 15_000L }
            assertEquals(2, checks.size)
            assertTrue(checks.all { it.isCancelled })
            assertEquals(0, healthyCalls)
        } finally {
            sync.retire()
        }
    }
}
