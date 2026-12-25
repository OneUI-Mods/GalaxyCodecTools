package net.ryuya_dev.galaxycodectools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InstantProfilePolicyTest {
    private val on = CodecSettings(a2dpSinkMode = true)
    private val off = on.copy(a2dpSinkMode = false)
    private val sbc = on.copy(unlockSinkOpus = false, unlockSinkAac = false)
    private val variants = listOf(on, sbc, sbc.copy(unlockSinkOpus = true), on.copy(unlockSinkOpus = true))

    @Test fun defaultReceiverAddsOnlyAac() {
        assertEquals(SinkCodecs(opus = false, aac = true), on.sinkCodecs)
        assertEquals(4, variants.map { it.sinkCodecs }.distinct().size)
    }

    private fun decide(
        settings: CodecSettings, requested: SinkCodecs? = null, running: Boolean = false,
        adapterOn: Boolean = true, pending: Boolean = false,
    ) = InstantProfilePolicy.decide(settings, adapterOn, requested, running, pending)

    @Test fun enableOnlyWhenAdapterAndBothSwitchesAreOn() {
        for (master in listOf(false, true)) {
            for (sink in listOf(false, true)) {
                for (adapter in listOf(false, true)) {
                    val settings = on.copy(masterEnabled = master, a2dpSinkMode = sink)
                    val expected = if (master && sink && adapter) SinkAction.ENABLE else SinkAction.NONE
                    assertEquals(expected, decide(settings, adapterOn = adapter))
                }
            }
        }
        assertEquals(SinkAction.ENABLE, decide(sbc))
        assertEquals(SinkAction.ENABLE, decide(on, running = true))
    }

    @Test fun duplicateNotificationsAndSourceChangesNeverRestartSink() {
        for (running in listOf(false, true)) {
            assertEquals(SinkAction.NONE, decide(on, on.sinkCodecs, running))
            assertEquals(SinkAction.NONE, decide(sbc, sbc.sinkCodecs, running))
            assertEquals(SinkAction.NONE, decide(on.copy(unlockOpus = true, offloadLdac = true), on.sinkCodecs, running))
            assertEquals(SinkAction.NONE, decide(off, running = running))
        }
    }

    @Test fun disablingEitherSwitchStopsOnlyRequestedSinkEvenBeforeInit() {
        for (settings in listOf(off, on.copy(masterEnabled = false))) {
            assertEquals(SinkAction.DISABLE, decide(settings, on.sinkCodecs, running = true))
            assertEquals(SinkAction.DISABLE, decide(settings, sbc.sinkCodecs))
            assertEquals(SinkAction.NONE, decide(settings, running = true))
            assertEquals(SinkAction.NONE, decide(settings, on.sinkCodecs, running = true, adapterOn = false))
        }
    }

    @Test fun eitherCodecChangeRestartsOnlyRunningSink() {
        for (previous in variants) {
            for (next in variants) {
                val requested = previous.sinkCodecs
                val action = if (previous == next) SinkAction.NONE else SinkAction.RESTART
                assertEquals(action, decide(next, requested, running = true))
                assertEquals(SinkAction.NONE, decide(next, requested))
                assertEquals(SinkAction.NONE, decide(next, requested, running = true, adapterOn = false))
            }
        }
    }

    @Test fun suppressAutoOffOnlyForActiveSinkMode() {
        for (settings in variants) {
            assertTrue(InstantProfilePolicy.suppressAutoOff(settings, retired = false))
            assertFalse(InstantProfilePolicy.suppressAutoOff(settings, retired = true))
        }
        assertFalse(InstantProfilePolicy.suppressAutoOff(off, retired = false))
        assertFalse(InstantProfilePolicy.suppressAutoOff(on.copy(masterEnabled = false), retired = false))
    }

    @Test fun restartWaitsForDeadlineAndHonorsLatestSettings() {
        for (settings in variants) {
            assertEquals(SinkAction.WAIT, decide(settings, pending = true, running = true))
            assertEquals(SinkAction.WAIT, decide(settings, pending = true))
            assertEquals(SinkAction.ENABLE, decide(settings))
            assertEquals(SinkAction.NONE, decide(settings, pending = true, adapterOn = false))
        }
        assertEquals(SinkAction.NONE, decide(off, pending = true))
        assertEquals(SinkAction.NONE, decide(on.copy(masterEnabled = false), pending = true))
    }

    @Test fun requireOnlyCoreSourceHooks() {
        val required = setOf(
            "codec.A2dpCodecConfig.assignCodecConfigPriorities",
            "codec.A2dpCodecConfig.assignOffloadCodecConfigPriorities",
            "codec.A2dpNativeInterface.init",
        )
        val optional = setOf(
            "codec.A2dpServiceHelper.processCodecConfigEvent",
            "codec.A2dpService.isOffloadSupportedCodec", "codec.A2dpService.isOffloadSupportedNextCodec",
            "codec.A2dpService.checkHqCodecState",
            "codec.A2dpNativeInterface.getSupportedCodecTypes", "codec.A2dpSinkNativeInterface.init",
        )
        val all = required + optional + "codec.A2dpSinkNativeInterface.cleanup" +
            "codec.A2dpSinkServiceHelper.sendIntentSinkServiceOff"
        assertTrue(hooksReady(required))
        assertTrue(hooksReady(all))
        assertTrue(hooksReady(required - "codec.A2dpNativeInterface.init" + "codec.A2dpNativeInterface.init.overload1"))
        for (id in required) assertFalse(id, hooksReady(all - id))
    }

    @Test fun temporaryFailureDoesNotStopOrForgetRequestedSink() {
        val active = SinkSession(on.sinkCodecs)
        fun action(read: SettingsRead) = active.decide(read, true, true, 10)
        repeat(3) { assertEquals(SinkAction.RETRY, action(SettingsRead.Unavailable)) }
        assertEquals(SinkAction.NONE, action(SettingsRead.Available(on)))
        assertEquals(SinkAction.RESTART, action(SettingsRead.Available(sbc)))
        assertEquals(SinkAction.DISABLE, action(SettingsRead.Available(off)))
        assertEquals(SinkAction.DISABLE, action(SettingsRead.Unsupported))
        assertEquals(SinkAction.DISABLE, action(SettingsRead.Available(on.copy(masterEnabled = false))))
        assertEquals(SinkAction.NONE, SinkSession().decide(SettingsRead.Unsupported, true, true, 10))
    }

    @Test fun reloadPreservesOwnershipCodecFlagsAndAbsoluteDeadline() {
        fun restore(session: SinkSession): SinkSession {
            val values = mutableMapOf<String, Any>()
            session.save(values::set, values::set)
            return SinkSession.restore({ values[it] as? Boolean ?: false }, { values[it] as? Long ?: 0L })
        }
        assertEquals(SinkSession(), restore(SinkSession()))
        for (settings in variants) {
            val active = SinkSession(settings.sinkCodecs)
            val restored = restore(active)
            assertEquals(active, restored)
            assertEquals(SinkAction.NONE, restored.decide(SettingsRead.Available(settings), true, true, 200))
            assertEquals(SinkAction.DISABLE, restored.decide(SettingsRead.Available(off), true, true, 200))
        }
        val waiting = restore(SinkSession(restartAt = 1500L))
        assertEquals(1500L, waiting.retryAt(1400L, 1_000L))
        assertEquals(1600L, waiting.retryAt(1500L, 100L))
        assertEquals(1200L, waiting.retryAt(200L, 1_000L))
        assertEquals(SinkAction.RETRY, waiting.decide(SettingsRead.Unavailable, true, false, 1400))
        assertEquals(SinkAction.WAIT, waiting.decide(SettingsRead.Available(on), true, false, 1499))
        assertEquals(SinkAction.ENABLE, waiting.decide(SettingsRead.Available(sbc), true, false, 1500))
        assertEquals(SinkAction.NONE, waiting.decide(SettingsRead.Available(off), true, false, 1600))
    }

    @Test fun nativeConfigurationSkipsDuplicatesAndRetriesFailedCalls() {
        val native = NativeConfiguration()
        val calls = mutableListOf<CodecSettings>()
        repeat(4) { native.apply(on.copy()) { calls.add(it) } }
        assertTrue(runCatching { native.apply(off) { error("設定失敗") } }.isFailure)
        native.apply(off) { calls.add(it) }
        native.apply(off) { calls.add(it) }
        native.apply(on) { calls.add(it) }
        assertEquals(listOf(on, off, on), calls)
    }
}
