package net.ryuya_dev.galaxycodectools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LeAudioSwitchMuteControllerTest {
    // 予約を取り消した後の遅着も再現できるよう、実時間を使わずに時刻と実行順を管理する。
    private class Session {
        private var now = 0L
        val timers = mutableMapOf<Runnable, Long>()
        val events = mutableListOf<String>()
        val checks = mutableListOf<String>()
        var streaming = true
        var canMute = true
        var muteAccepted = true
        var shouldUnmute = true
        var rejectDelay: Long? = null
        var onUnmuteCheck: (() -> Unit)? = null

        val controller = LeAudioSwitchMuteController(
            postDelayed = { timer, delay ->
                if (delay != rejectDelay) timers[timer] = now + delay
                delay != rejectDelay
            },
            removeCallbacks = { timers.remove(it) },
            isStreaming = {
                checks.add("stream $it")
                streaming
            },
            canMute = {
                checks.add("canMute $it")
                canMute
            },
            shouldUnmute = {
                checks.add("shouldUnmute $it")
                onUnmuteCheck?.invoke()
                shouldUnmute
            },
            sendMute = {
                events.add("mute $it")
                muteAccepted
            },
            sendUnmute = { id, reason -> events.add("unmute $id $reason") },
        )

        fun begin(id: Int = 1, mode: String = "switch") {
            controller.beginSwitch(id) { events.add("$mode $id") }
        }

        fun advance(ms: Long) {
            val end = now + ms
            while (true) {
                val next = timers.minByOrNull { it.value } ?: break
                if (next.value > end) break
                now = next.value
                timers.remove(next.key)
                next.key.run()
            }
            now = end
        }

        fun assertDone(vararg expected: String) {
            assertEquals(expected.toList(), events)
            assertTrue(timers.isEmpty())
            controller.release("duplicate")
            assertEquals(expected.toList(), events)
        }
    }

    @Test fun nonStreamingSkipsVcpEntirely() = with(Session()) {
        streaming = false
        begin()
        assertDone("switch 1")
        assertEquals(listOf("stream 1"), checks)
    }

    @Test fun unavailableVcpOrExistingUserMuteSkipsBothNativeCalls() = with(Session()) {
        canMute = false
        begin()
        assertDone("switch 1")
        assertEquals(listOf("stream 1", "canMute 1"), checks)
    }

    @Test fun rejectedMuteDoesNotDelayOrOwnTheSwitch() = with(Session()) {
        muteAccepted = false
        begin()
        assertDone("mute 1", "switch 1")
        assertEquals(listOf("stream 1", "canMute 1"), checks)
        muteAccepted = true
        begin()
        assertTrue(controller.isWaitingForSwitch(1))
        controller.release("off")
        assertDone("mute 1", "switch 1", "mute 1", "unmute 1 off")
    }

    @Test fun idleThenStreamingWaitsForBothSidesOfTheSwitch() = with(Session()) {
        begin()
        assertEquals(listOf(70L, 1_800L), timers.values.sorted())
        advance(69)
        assertEquals(listOf("mute 1"), events)
        advance(1)
        assertEquals(listOf("mute 1", "switch 1"), events)
        assertFalse(controller.isWaitingForSwitch(1))
        val early = timers.entries.single { it.value == 670L }.key
        controller.onGroupStreamStatus(1, false)
        controller.onGroupStreamStatus(1, false)
        assertEquals(listOf(1_800L), timers.values.toList())
        advance(900)
        early.run()
        controller.onGroupStreamStatus(2, true)
        assertEquals(1, timers.size)
        controller.onGroupStreamStatus(1, true)
        advance(69)
        controller.onCodecConfigChanged(1)
        controller.onGroupStreamStatus(1, false)
        controller.onGroupStreamStatus(1, true)
        assertEquals(listOf("mute 1", "switch 1"), events)
        advance(1)
        assertDone("mute 1", "switch 1", "unmute 1 stream_resumed")
    }

    @Test fun codecChangeAloneAlsoEnablesReleaseAfterStreaming() = with(Session()) {
        begin()
        advance(70)
        controller.onCodecConfigChanged(1)
        advance(950)
        assertEquals(listOf(1_800L), timers.values.toList())
        controller.onGroupStreamStatus(1, true)
        advance(70)
        assertDone("mute 1", "switch 1", "unmute 1 stream_resumed")
    }

    @Test fun staleEventsAndStreamingWithoutReconfigurationKeepTheEarlyTimeout() = with(Session()) {
        controller.onGroupStreamStatus(1, false)
        controller.onCodecConfigChanged(1)
        begin()
        controller.onGroupStreamStatus(1, false)
        controller.onCodecConfigChanged(1)
        controller.onGroupStreamStatus(1, true)
        advance(70)
        controller.onGroupStreamStatus(2, false)
        controller.onCodecConfigChanged(2)
        controller.onGroupStreamStatus(1, true)
        advance(599)
        assertEquals(listOf("mute 1", "switch 1"), events)
        advance(1)
        controller.onGroupStreamStatus(1, true)
        controller.onCodecConfigChanged(1)
        assertDone("mute 1", "switch 1", "unmute 1 no_reconfig")
    }

    @Test fun missingResumeAndLateResumeBothRespectTheMaximumFromMute() {
        for (lateResume in listOf(false, true)) with(Session()) {
            begin()
            advance(70)
            controller.onGroupStreamStatus(1, false)
            advance(1_729)
            if (lateResume) controller.onGroupStreamStatus(1, true)
            assertEquals(listOf("mute 1", "switch 1"), events)
            advance(1)
            assertDone("mute 1", "switch 1", "unmute 1 max_timeout")
        }
    }

    @Test fun rapidChangesDuringPreDelayKeepOnlyTheLatestAndTheOriginalDeadline() = with(Session()) {
        begin(mode = "quality")
        val initial = timers.toMap()
        advance(30)
        begin(mode = "latency")
        advance(39)
        begin(mode = "auto")
        assertTrue(controller.isWaitingForSwitch(1))
        assertFalse(controller.isWaitingForSwitch(2))
        assertEquals(initial, timers)
        advance(1)
        assertEquals(listOf("mute 1", "auto 1"), events)
        assertEquals(listOf("stream 1", "canMute 1"), checks)
        advance(600)
        assertDone("mute 1", "auto 1", "unmute 1 no_reconfig")
    }

    @Test fun repeatBeforeReconfigurationReplacesBothTimeoutsWithoutMutingAgain() = with(Session()) {
        begin()
        advance(500)
        val stale = timers.keys.toList()
        streaming = false
        canMute = false
        begin(mode = "auto")
        assertEquals(listOf("mute 1", "switch 1", "auto 1"), events)
        assertEquals(listOf(1_100L, 2_300L), timers.values.sorted())
        stale.forEach { it.run() }
        advance(599)
        assertEquals(3, events.size)
        advance(1)
        assertDone("mute 1", "switch 1", "auto 1", "unmute 1 no_reconfig")
        assertEquals(listOf("stream 1", "canMute 1", "shouldUnmute 1"), checks)
    }

    @Test fun repeatAfterIdleRequiresNewReconfigurationAndRestartsMaximum() = with(Session()) {
        begin()
        advance(70)
        controller.onGroupStreamStatus(1, false)
        advance(930)
        begin(mode = "quality")
        controller.onGroupStreamStatus(1, true)
        advance(100)
        assertEquals(listOf(1_600L, 2_800L), timers.values.sorted())
        controller.onCodecConfigChanged(1)
        advance(1_699)
        assertEquals(listOf("mute 1", "switch 1", "quality 1"), events)
        advance(1)
        assertDone("mute 1", "switch 1", "quality 1", "unmute 1 max_timeout")
    }

    @Test fun repeatDuringPostDelayCancelsOldResumeAndWaitsForNewEvidence() = with(Session()) {
        begin()
        advance(70)
        controller.onCodecConfigChanged(1)
        controller.onGroupStreamStatus(1, true)
        val stale = timers.keys.toList()
        advance(69)
        begin(mode = "latency")
        assertEquals(listOf("mute 1", "switch 1", "latency 1"), events)
        assertEquals(listOf(739L, 1_939L), timers.values.sorted())
        controller.onGroupStreamStatus(1, true)
        stale.forEach { it.run() }
        advance(100)
        controller.onGroupStreamStatus(1, false)
        controller.onGroupStreamStatus(1, true)
        advance(70)
        assertDone("mute 1", "switch 1", "latency 1", "unmute 1 stream_resumed")
    }

    @Test fun changingGroupsReleasesTheFirstBeforeCheckingOrMutingTheNext() = with(Session()) {
        begin()
        advance(20)
        begin(2)
        assertEquals(listOf("mute 1", "unmute 1 group_changed", "mute 2"), events)
        assertEquals(listOf("stream 1", "canMute 1", "shouldUnmute 1", "stream 2", "canMute 2"), checks)
        advance(70)
        controller.onCodecConfigChanged(1)
        controller.onGroupStreamStatus(1, true)
        advance(600)
        assertDone("mute 1", "unmute 1 group_changed", "mute 2", "switch 2", "unmute 2 no_reconfig")
    }

    @Test fun changingToAnIdleGroupDuringPostDelayCancelsTheOldResume() = with(Session()) {
        begin()
        advance(70)
        controller.onCodecConfigChanged(1)
        controller.onGroupStreamStatus(1, true)
        val stale = timers.keys.toList()
        streaming = false
        begin(2)
        stale.forEach { it.run() }
        assertDone("mute 1", "switch 1", "unmute 1 group_changed", "switch 2")
    }

    @Test fun cancelledCallbacksCannotAffectALaterSwitchOnTheSameGroup() = with(Session()) {
        begin(mode = "old")
        val stale = timers.keys.toList()
        controller.release("disconnected")
        assertDone("mute 1", "unmute 1 disconnected")
        begin(mode = "new")
        stale.forEach { it.run() }
        assertEquals(listOf("mute 1", "unmute 1 disconnected", "mute 1"), events)
        advance(70)
        controller.release("retired")
        assertDone("mute 1", "unmute 1 disconnected", "mute 1", "new 1", "unmute 1 retired")
    }

    @Test fun userMuteDuringTheSwitchIsPreservedAndAllTimersAreForgotten() = with(Session()) {
        begin()
        advance(70)
        controller.onGroupStreamStatus(1, false)
        controller.onGroupStreamStatus(1, true)
        shouldUnmute = false
        advance(70)
        assertDone("mute 1", "switch 1")
        assertEquals(listOf("stream 1", "canMute 1", "shouldUnmute 1"), checks)
        shouldUnmute = true
        begin()
        controller.release("idle")
        assertDone("mute 1", "switch 1", "mute 1", "unmute 1 idle")
    }

    @Test fun releaseResetsStateBeforeCheckingUserMute() = with(Session()) {
        begin()
        onUnmuteCheck = {
            assertTrue(timers.isEmpty())
            assertFalse(controller.isWaitingForSwitch(1))
            controller.release("duplicate")
        }
        controller.release("idle")
        assertDone("mute 1", "unmute 1 idle")
    }

    @Test fun synchronousReconfigurationDuringExecuteDoesNotArmEarlyTimeout() = with(Session()) {
        controller.beginSwitch(1) {
            events.add("switch 1")
            controller.onCodecConfigChanged(1)
        }
        advance(70)
        assertEquals(listOf(1_800L), timers.values.toList())
        controller.onGroupStreamStatus(1, true)
        advance(70)
        assertDone("mute 1", "switch 1", "unmute 1 stream_resumed")
    }

    @Test fun synchronousNoopDuringExecuteDoesNotLeaveAnyTimers() = with(Session()) {
        controller.beginSwitch(1) { controller.release("noop") }
        advance(70)
        assertDone("mute 1", "unmute 1 noop")
    }

    @Test fun synchronousNoopOnRepeatDoesNotRestartTheMaximum() = with(Session()) {
        begin()
        advance(70)
        controller.beginSwitch(1) { controller.release("noop") }
        assertDone("mute 1", "switch 1", "unmute 1 noop")
    }

    @Test fun maximumCancelsThePendingCommandIfPreDelayNeverRuns() = with(Session()) {
        begin()
        val stale = timers.entries.single { it.value == 70L }.key
        timers.remove(stale)
        advance(1_800)
        stale.run()
        assertDone("mute 1", "unmute 1 max_timeout")
    }

    @Test fun rejectedInitialTimerReleasesBeforeExecutingExactlyOnce() {
        for (delay in listOf(1_800L, 70L)) with(Session()) {
            rejectDelay = delay
            begin()
            assertDone("mute 1", "unmute 1 schedule_failed", "switch 1")
            advance(2_000)
            assertEquals(3, events.size)
        }
    }

    @Test fun rejectedEarlyTimeoutReleasesAfterExecution() = with(Session()) {
        rejectDelay = 600L
        begin()
        advance(70)
        assertDone("mute 1", "switch 1", "unmute 1 schedule_failed")
    }

    @Test fun rejectedMaximumOnRepeatStillExecutesTheNewSwitchOnce() = with(Session()) {
        begin()
        advance(70)
        rejectDelay = 1_800L
        begin(mode = "auto")
        assertDone("mute 1", "switch 1", "auto 1", "unmute 1 schedule_failed")
    }

    @Test fun rejectedPostDelayReleasesImmediatelyWithResumeReason() = with(Session()) {
        begin()
        advance(70)
        rejectDelay = 70L
        controller.onGroupStreamStatus(1, false)
        controller.onGroupStreamStatus(1, true)
        assertDone("mute 1", "switch 1", "unmute 1 stream_resumed")
    }
}
