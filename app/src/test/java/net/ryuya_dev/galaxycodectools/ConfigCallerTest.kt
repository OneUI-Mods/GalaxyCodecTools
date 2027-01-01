package net.ryuya_dev.galaxycodectools

import android.os.Process
import java.util.concurrent.Executors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigCallerTest {
    @Test fun rapidActionsRemainInOrderAcrossRefreshAndSingleDelivery() {
        val queue = AudioCommandQueue { 1L }
        val first = AudioControlCommand.SetActiveDevice(1L, "headphones")
        val second = AudioControlCommand.SetLeAudioGameMode(3L, true)
        val refresh = AudioControlCommand.Refresh(4L)
        listOf(first, AudioControlCommand.Refresh(2L), second, refresh).forEach {
            assertEquals(it.seq, queue.enqueue(it) {}.getOrThrow())
        }
        val delivered = generateSequence { queue.take() }.toList()
        assertEquals(listOf(first, second, refresh), delivered)
        assertNull(queue.take())
    }

    @Test fun fullQueueOnlyDiscardsRefreshAndRejectsOverflowExplicitly() {
        val queue = AudioCommandQueue { 0L }
        queue.enqueue(AudioControlCommand.Refresh(1L)) {}.getOrThrow()
        val actions = (2L..9L).map { AudioControlCommand.SetActiveDevice(it, "device-$it") }
        actions.forEach { queue.enqueue(it) {}.getOrThrow() }
        assertTrue(queue.enqueue(AudioControlCommand.Refresh(10L)) {}.isSuccess)
        var notified = false
        assertFalse(queue.enqueue(AudioControlCommand.SetLeAudioGameMode(11L, true)) { notified = true }.isSuccess)
        assertFalse(notified)
        assertEquals(actions, generateSequence { queue.take() }.toList())
    }

    @Test fun concurrentCallersNeverTakeTheSameOperationTwice() {
        val queue = AudioCommandQueue { 10L }
        val pool = Executors.newFixedThreadPool(4)
        try {
            val commands = (1L..8L).map { AudioControlCommand.SetActiveDevice(it, "device-$it") }
            val added = commands.map { command -> pool.submit<Boolean> { queue.enqueue(command) {}.isSuccess } }
            assertTrue(added.all { it.get() })
            val taken = List(12) { pool.submit<AudioControlCommand?> { queue.take() } }.mapNotNull { it.get() }
            assertEquals(commands, taken.sortedBy { it.seq })
            assertNull(queue.take())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun expirationAndNotificationFailureDoNotHideOtherActions() {
        var now = 0L
        val queue = AudioCommandQueue { now }
        val expired = AudioControlCommand.SetActiveDevice(1L, "first")
        queue.enqueue(expired) {}.getOrThrow()
        now = 100L
        val second = AudioControlCommand.SetActiveDevice(2L, "second")
        val last = AudioControlCommand.SetLeAudioDeviceEnabled(4L, false)
        queue.enqueue(second) {}.getOrThrow()
        val failure = queue.enqueue(AudioControlCommand.Refresh(3L)) {
            queue.enqueue(last) {}.getOrThrow()
            error("通知に失敗")
        }
        assertTrue(failure.isFailure)
        now = 10_000L
        assertEquals(second, queue.take())
        assertEquals(last, queue.take())
        assertNull(queue.take())
        repeat(8) { queue.enqueue(expired) {}.getOrThrow() }
        now += 10_000L
        queue.enqueue(last) {}.getOrThrow()
        assertEquals(last, queue.take())
        assertNull(queue.take())
    }

    @Test fun bluetoothReportsRequireBothThePackageAndUid() {
        val app = 12345
        val bt = Process.BLUETOOTH_UID
        val system = Process.SYSTEM_UID
        fun check(uid: Int, caller: String?, read: Boolean, report: Boolean) {
            fun allowed(method: String) = canAccessConfiguration(method, uid, app, caller)
            assertEquals(read, allowed("read"))
            assertEquals(report, allowed("report"))
            assertEquals(false, allowed("unknown"))
        }
        check(app, null, true, true)
        check(bt, "com.android.bluetooth", true, true)
        check(bt, null, false, false)
        check(bt, "com.android.settings", false, false)
        check(system, null, true, false)
        check(system, "android", true, false)
        check(system, "com.android.settings", true, false)
        check(system, "com.android.bluetooth", false, false)
        check(system, "other", false, false)
        check(54321, "com.android.bluetooth", false, false)
        check(54321, "android", false, false)
    }
}
