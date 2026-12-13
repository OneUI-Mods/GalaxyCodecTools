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
}
