package net.ryuya_dev.galaxycodectools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodecPolicyTest {
    @Test fun fastSwitchDefaultsOnAndDoesNotChangeLatencyOrCodecPriorities() {
        val settings = CodecSettings()
        assertTrue(settings.fastSampleRateSwitch)
        assertFalse(settings.lowLatencyEnabled)
        val slow = settings.copy(fastSampleRateSwitch = false)
        assertFalse(slow.fastSampleRateSwitch)
        assertTrue(slow.copy(lowLatencyMode = true).lowLatencyEnabled)
        for (index in CodecPolicy.order) {
            assertEquals(CodecPolicy.priority(settings, index), CodecPolicy.priority(slow, index))
        }
    }

    @Test fun lhdcLatencyPreservesUnrelatedBitsAndLimitsAttempts() {
        val original = 0x12345678AA123456L
        val on = CodecPolicy.lhdcV5LowLatencySpecific2(original, true)
        assertEquals(0x123456785C123457L, on)
        assertFalse(CodecPolicy.hasLhdcV5LlTag(original))
        assertTrue(CodecPolicy.hasLhdcV5LlTag(on))
        val off = CodecPolicy.lhdcV5LowLatencySpecific2(on, false)
        assertEquals(on - 1, off)
        assertTrue(CodecPolicy.hasLhdcV5LlTag(off))
        val attempts = LhdcLatencyAttempts<Int>()
        assertNull(attempts.request(1, on, true))
        assertEquals(on, attempts.request(1, original, true))
        assertNull(attempts.request(1, original, true))
        assertEquals(on, attempts.request(2, original, true))
        assertEquals(off, attempts.request(1, on, false))
        attempts.reset(2)
        assertEquals(on, attempts.request(2, original, true))
        assertNull(attempts.request(1, on, false))
        attempts.reset()
        assertEquals(off, attempts.request(1, on, false))
    }

    private val policy = CodecPolicy
    private val defaults = CodecSettings()
    private val all = defaults.copy(unlockOpus = true, offloadAac = true, offloadLdac = true)
    private val offloads = listOf(0, 2, 8, null, null, null, null, null, null)

    @Test fun sscStaysStockWithoutLhdcv5Gate() {
        assertTrue(policy.hasLhdcv5Gate("state=installed;gates=0xf;inline_gates=0"))
        for (status in listOf("", "inline_gates=0x2", "gates=0x9", "gates=0x?", "gates=0x2;gates=0x9"))
            assertFalse(policy.hasLhdcv5Gate(status))
        for (preset in PriorityPreset.entries) {
            val s = all.copy(preset = preset, custom = mapOf(7 to 1), lhdcv5Supported = false)
            assertEquals(7, s.sscIndex)
            assertFalse(policy.unlock(s, 7))
            for (raw in listOf(-1, 0, 123, 8001)) assertEquals(raw, policy.priority(s, 7, raw))
            assertNull(policy.isOffloadAllowedForCodecIndex(s, 7))
            for (id in listOf(0, policy.SSC_UHQ, policy.CODEC_UNKNOWN, policy.CODEC_AAC)) {
                assertEquals(id, policy.normalizeBigDataCodecId(7, id, lhdcv5Supported = false))
                for (stock in listOf(true, false))
                    assertEquals(stock, policy.isOffloadSupportedCodec(s, id, stock, 7))
            }
        }
        assertEquals(8, all.sscIndex)
        assertTrue(policy.unlock(all, 7))
        assertEquals(false, policy.isOffloadAllowedForCodecIndex(all, 7))
    }

    @Test fun variableSlotsPreserveUnknownAndReservedCodecs() {
        val custom = all.copy(preset = PriorityPreset.CUSTOM, custom = mapOf(3 to 77, 9 to 88, 91 to 99))
        for (size in 7..10) {
            val original = listOf(9, null, 91, 0, null, 8, null, 2, 6, 7).take(size)
            val expected = listOf(9, 1, 91, 0, 3, 8, 4, 2, 6, 7).take(size)
            assertEquals(expected, policy.offloadOrder(all, original))
            assertEquals(expected, policy.offloadOrder(all, expected))
            assertEquals(original, policy.offloadOrder(all.copy(masterEnabled = false), original))
            assertEquals(listOf(42, 2001, 42, 1001, 77, 8001, 5001, 3001, 4501, 5002).take(size),
                policy.priorities(custom, expected.associateWith { 42 }))
        }
        assertEquals(listOf(9, 91, 1), policy.offloadOrder(all, listOf(9, 91, null)))
        assertEquals(123, policy.priority(custom, 5, 123))
    }

    @Test fun sinkDefaultsPreserveStockProfiles() {
        assertFalse(defaults.a2dpSinkMode)
        assertTrue(defaults.unlockSinkAac)
        assertFalse(policy.shouldUnlockSinkAac(defaults))
        assertTrue(policy.shouldUnlockSinkAac(defaults.copy(a2dpSinkMode = true)))
        assertFalse(defaults.unlockSinkOpus)
        assertFalse(policy.shouldUnlockSinkOpus(defaults))
        assertFalse(policy.shouldUnlockSinkOpus(defaults.copy(a2dpSinkMode = true)))
        assertTrue(policy.shouldUnlockSinkOpus(defaults.copy(a2dpSinkMode = true, unlockSinkOpus = true)))
    }

    @Test fun sinkPreservesSourcePrioritiesAndOffload() {
        for (source in listOf(defaults, all, all.copy(preset = PriorityPreset.UNIVERSAL_HQ))) {
            for (opus in listOf(false, true)) {
                val both = source.copy(a2dpSinkMode = true, unlockSinkOpus = opus)
                assertEquals(policy.priorities(source), policy.priorities(both))
                assertEquals(policy.offloadOrder(source, offloads), policy.offloadOrder(both, offloads))
            }
        }
    }

    @Test fun sinkAacIsIndependentOfOpusAndAacOffload() {
        for (master in listOf(false, true)) {
            for (sink in listOf(false, true)) {
                for (aac in listOf(false, true)) {
                    val s = defaults.copy(masterEnabled = master, a2dpSinkMode = sink, unlockSinkAac = aac)
                    val expected = master && sink && aac
                    assertEquals(expected, policy.shouldUnlockSinkAac(s))
                    val withOpus = s.copy(unlockSinkOpus = true, offloadAac = true)
                    assertEquals(expected, policy.shouldUnlockSinkAac(withOpus))
                    assertFalse(policy.shouldUnlockSinkOpus(s))
                    assertEquals(master && sink, policy.shouldUnlockSinkOpus(withOpus))
                }
            }
        }
    }

    @Test fun sinkOpusRequiresAllThreeSwitchesIndependentlyOfSourceOpus() {
        for (master in listOf(false, true)) {
            for (sink in listOf(false, true)) {
                for (opus in listOf(false, true)) {
                    val s = defaults.copy(masterEnabled = master, a2dpSinkMode = sink, unlockSinkOpus = opus)
                    val expected = master && sink && opus
                    assertEquals(expected, policy.shouldUnlockSinkOpus(s))
                    assertEquals(expected, policy.shouldUnlockSinkOpus(s.copy(unlockOpus = true)))
                }
            }
        }
    }

    @Test fun aptxLlIsOptInAndAlwaysUsesSoftware() {
        assertFalse(defaults.unlockAptxLl)
        assertFalse(policy.unlock(defaults, 10))
        assertEquals(-1, policy.priority(defaults, 10))
        assertEquals(123, policy.priority(defaults, 10, 123))
        for (supported in listOf(true, false)) {
            val enabled = all.copy(unlockAptxLl = true, unlockAptxAdaptive = true, lhdcv5Supported = supported)
            assertTrue(policy.unlock(enabled, 10))
            assertEquals(3501, policy.priority(enabled, 10))
            val low = enabled.copy(preset = PriorityPreset.LOW_LATENCY)
            assertEquals(9005, policy.priority(low, 10))
            assertEquals(9004, policy.priority(low, 5))
            val custom = enabled.copy(preset = PriorityPreset.CUSTOM, custom = mapOf(10 to 12345))
            assertEquals(12345, policy.priority(custom, 10))
            assertEquals(false, policy.isOffloadAllowedForCodecIndex(enabled, 10))
            assertFalse(policy.isOffloadSupportedCodec(enabled, policy.CODEC_APTX_ADAPTIVE, true, 10))
            assertEquals(-1, policy.offloadPriority(enabled, 10, 3501))
            assertFalse(10 in policy.offloadOrder(enabled, offloads))
            assertEquals(policy.CODEC_UNKNOWN, policy.normalizeBigDataCodecId(10, 0, supported))
        }
    }

    @Test fun orderIsPartOfSamsungAbi() {
        assertEquals(listOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10), policy.order)
        assertEquals(listOf(1001, 2001, 3001, 4001, 5001, -1, -1, 5002, 8001, 0, -1), policy.priorities(defaults))
        assertEquals(4501, policy.priority(all, 6))
        assertEquals(5012, policy.priority(defaults, 4, 5012))
        assertEquals(5002, policy.priority(defaults, 7, -1))
        assertEquals(-1, policy.priority(defaults.copy(unlockLhdcv5 = false), 7))
        assertEquals(-1, policy.priority(defaults.copy(unlockAptxHd = false), 3))
    }

    @Test fun lowLatencyPresetPreservesUnlockAndLegacyGates() {
        val s = all.copy(unlockAptxAdaptive = true, preset = PriorityPreset.LOW_LATENCY)
        assertFalse(s.lowLatencyMode)
        assertEquals(listOf(8501, 2001, 9001, 4001, 1501, 9004, 4501, 9002, 8001, 0, -1), policy.priorities(s))
        assertEquals(listOf(5, 7, 2, 0, 8, 6, 3, 1, 4), (0..8).sortedByDescending { policy.priority(s, it) })
        val locked = s.copy(unlockAptxAdaptive = false, unlockAptxHd = false, unlockLhdcv5 = false, unlockOpus = false)
        for (index in listOf(3, 5, 6, 7)) assertEquals(-1, policy.priority(locked, index))
        for (index in 7..9) assertEquals(321, policy.priority(s, index, 321, lhdcv5Supported = false))
        assertEquals(policy.priorities(defaults), policy.priorities(defaults.copy(lowLatencyMode = true)))
    }

    @Test fun presetsAndBounds() {
        val hq = all.copy(preset = PriorityPreset.UNIVERSAL_HQ)
        assertEquals(listOf(1001, 2001, 3001, 9001, 9003, -1, 4501, 9002, 8001, 0, -1), policy.priorities(hq))
        val custom = all.copy(preset = PriorityPreset.CUSTOM, custom = mapOf(
            0 to Int.MIN_VALUE, 1 to Int.MAX_VALUE, 6 to 4222, 8 to 0, 9 to 4000,
        ))
        assertEquals(listOf(1, 999999, 3001, 4001, 5001, -1, 4222, 5002, 1, 0, -1), policy.priorities(custom))
        assertEquals(-1, policy.priority(custom.copy(unlockOpus = false), 6))
        assertEquals(1, policy.clamp(1))
        assertEquals(999999, policy.clamp(1000000))
    }

    @Test fun masterSwitchBypassesEveryExtension() {
        for (preset in PriorityPreset.entries) {
            val s = all.copy(masterEnabled = false, preset = preset, custom = mapOf(2 to 42))
            assertEquals(policy.stock.values.toList(), policy.priorities(s))
            assertEquals(offloads, policy.offloadOrder(s, offloads))
            for (index in 0..15) {
                assertFalse(policy.unlock(s, index))
                assertEquals(if (index == 10) false else null, policy.isOffloadAllowedForCodecIndex(s, index))
            }
            for (bit in listOf(0, 2, 8, 16, 32, 64, 128, 256, 16384)) {
                for (original in listOf(true, false)) {
                    assertEquals(original, policy.isOffloadSupportedCodec(s, bit, original))
                    assertEquals(original, policy.isOffloadSupportedNextCodec(s, original, bit, true, false))
                    assertEquals(original, policy.checkHqCodecState(s, original, !original))
                }
            }
        }
    }

    @Test fun opusAndLhdcV5AlwaysUseUnknownBigDataId() {
        for (index in listOf(6, 7)) {
            for (raw in listOf(0, 2, 32, 64, 16384)) {
                assertEquals(16384, policy.normalizeBigDataCodecId(index, raw))
            }
        }
    }

    @Test fun repairOnlyMissingAacAptxHdAndLdacIds() {
        for ((index, expected) in mapOf(1 to 2, 3 to 32, 4 to 64)) {
            assertEquals(expected, policy.normalizeBigDataCodecId(index, 0))
            assertEquals(expected, policy.normalizeBigDataCodecId(index, 16384))
            assertEquals(expected, policy.normalizeBigDataCodecId(index, expected))
            assertEquals(8, policy.normalizeBigDataCodecId(index, 8))
        }
    }

    @Test fun preserveOtherBigDataIds() {
        for (index in listOf(0, 2, 8, 9, -1, 99)) {
            for (raw in listOf(0, 8, 512, 1024, 16384)) {
                assertEquals(raw, policy.normalizeBigDataCodecId(index, raw))
            }
        }
    }

    @Test fun offloadByIndexHonorsSoftwareOnlyAndStockCodecs() {
        for (s in listOf(all, defaults.copy(unlockLhdcv5 = false, offloadAptxHd = false))) {
            for (index in listOf(6, 7, 9)) {
                assertEquals(false, policy.isOffloadAllowedForCodecIndex(s, index))
            }
            for (index in listOf(0, 2, 8, -1, 99)) {
                assertEquals(if (index == 10) false else null, policy.isOffloadAllowedForCodecIndex(s, index))
            }
        }
    }

    @Test fun offloadByIndexFollowsIndividualSettings() {
        for (enabled in listOf(false, true)) {
            assertEquals(enabled, policy.isOffloadAllowedForCodecIndex(defaults.copy(offloadAac = enabled), 1))
            assertEquals(enabled, policy.isOffloadAllowedForCodecIndex(defaults.copy(offloadLdac = enabled), 4))
            val aptxHd = defaults.copy(offloadAptxHd = enabled)
            assertEquals(enabled, policy.isOffloadAllowedForCodecIndex(aptxHd, 3))
            assertEquals(false, policy.isOffloadAllowedForCodecIndex(aptxHd.copy(unlockAptxHd = false), 3))
        }
    }

    @Test fun activeCodecOverridesMisidentifiedSbcUnlessIdIsUnknown() {
        for (index in listOf(6, 7, 9)) {
            assertFalse(policy.isOffloadSupportedCodec(all, 0, true, index))
        }
        assertFalse(policy.isOffloadSupportedCodec(defaults, 0, true, 1))
        assertTrue(policy.isOffloadSupportedCodec(all, 0, false, 3))
        assertFalse(policy.isOffloadSupportedCodec(all, 16384, true, 3))
        assertFalse(policy.isOffloadSupportedCodec(all, 16384, true))
        assertTrue(policy.isOffloadSupportedCodec(all, 0, true, 0))
        assertTrue(policy.isOffloadSupportedCodec(all, 32, false))
        assertTrue(policy.isOffloadSupportedCodec(all.copy(masterEnabled = false), 0, true, 6))
    }

    @Test fun serviceUsesExactBitIds() {
        for (id in 0..256) {
            assertEquals(id in listOf(2, 32, 64), policy.isOffloadSupportedCodec(all, id, false))
            assertEquals(id == 32, policy.isOffloadSupportedCodec(defaults, id, false))
            assertTrue(policy.isOffloadSupportedCodec(defaults, id, true))
        }
        assertFalse(policy.isOffloadSupportedCodec(all.copy(unlockAptxHd = false), 32, false))
        assertFalse(policy.isOffloadSupportedCodec(all.copy(offloadAptxHd = false), 32, false))
    }

    @Test fun nextCodecPreservesUhqAndLdacPrecedence() {
        for (flag in listOf(512, 1024, 1536)) {
            assertFalse(policy.isOffloadSupportedNextCodec(all, false, flag or 66, true, true))
            assertTrue(policy.isOffloadSupportedNextCodec(all, true, flag or 66, true, true))
            assertTrue(policy.isOffloadSupportedNextCodec(all, false, flag or 64, true, false))
        }
        assertTrue(policy.isOffloadSupportedNextCodec(all, false, 64, true, true))
        assertFalse(policy.isOffloadSupportedNextCodec(all, false, 64, false, false))
        assertTrue(policy.isOffloadSupportedNextCodec(all, false, 2, false, false))
        assertFalse(policy.isOffloadSupportedNextCodec(all, false, 10, false, false))
        val aac = defaults.copy(offloadAac = true)
        assertFalse(policy.isOffloadSupportedNextCodec(aac, false, 66, true, false))
        assertTrue(policy.isOffloadSupportedNextCodec(aac, false, 66, false, false))
        assertFalse(policy.isOffloadSupportedNextCodec(defaults, false, 2, true, false))
    }

    @Test fun activeOffloadOverridesStoredLdacState() {
        val s = defaults.copy(unlockAptxAdaptive = true)
        for (index in listOf(5, 3)) {
            assertFalse(policy.checkHqCodecState(s, true, false, index))
            assertTrue(policy.checkHqCodecState(s.copy(masterEnabled = false), true, false, index))
        }
        assertTrue(policy.checkHqCodecState(defaults, true, false, 5))
        assertTrue(policy.checkHqCodecState(s.copy(offloadAptxHd = false), true, false, 3))
        for (index in listOf(1, 4)) assertFalse(policy.checkHqCodecState(all, true, true, index))
    }

    @Test fun nextAdaptiveKeepsOffloadUnlessHigherPriorityCodecBlocksIt() {
        val adaptive = policy.CODEC_APTX_ADAPTIVE
        val ldac = adaptive or policy.CODEC_LDAC
        val uhq = adaptive or policy.SSC_UHQ
        val s = defaults.copy(unlockAptxAdaptive = true)
        val preferred = s.copy(preset = PriorityPreset.UNIVERSAL_HQ)
        assertFalse(policy.isOffloadSupportedNextCodec(defaults, false, adaptive, false, false))
        assertTrue(policy.isOffloadSupportedNextCodec(s, false, adaptive, false, false))
        assertTrue(policy.isOffloadSupportedNextCodec(s, false, ldac, true, false))
        val lower = s.copy(preset = PriorityPreset.CUSTOM, custom = mapOf(5 to 4201))
        assertFalse(policy.isOffloadSupportedNextCodec(lower, false, ldac, true, false))
        assertTrue(policy.isOffloadSupportedNextCodec(lower.copy(offloadLdac = true), false, ldac, true, false))
        assertFalse(policy.isOffloadSupportedNextCodec(s, false, uhq, false, true))
        assertTrue(policy.isOffloadSupportedNextCodec(preferred, false, ldac or uhq, true, true))
        val equal = s.copy(preset = PriorityPreset.CUSTOM, custom = mapOf(5 to 5001))
        assertTrue(policy.isOffloadSupportedNextCodec(equal, false, ldac, true, false))
    }

    @Test fun highQualityState() {
        assertFalse(policy.checkHqCodecState(all, true, false))
        assertTrue(policy.checkHqCodecState(all, true, true))
        assertFalse(policy.checkHqCodecState(all, false, false))
        assertTrue(policy.checkHqCodecState(defaults, true, false))
    }

    @Test fun fixedSizeAndNoDuplicateOffloads() {
        val expected = listOf(0, 2, 8, 1, 3, 4, null, null, null)
        assertEquals(expected, policy.offloadOrder(all, offloads))
        assertEquals(expected, policy.offloadOrder(all, expected))
        assertEquals(listOf(0, 2, 8, 3, null, null, null, null, null), policy.offloadOrder(defaults, offloads))
        assertEquals(offloads, policy.offloadOrder(defaults.copy(unlockAptxHd = false), offloads))
        val full = listOf(0, 2, 8, 9, 10, 11, 12, 13, 14)
        assertEquals(full, policy.offloadOrder(all, full))
        assertEquals(emptyList<Int>(), policy.offloadOrder(all, emptyList()))
        val partial = listOf(0, 1, null, 4, 8, null, null, null, null)
        assertEquals(listOf(0, 1, 3, 4, 8, null, null, null, null), policy.offloadOrder(all, partial))
    }

    @Test fun adaptiveRequiresOptInAndKeepsLegacyLc3WhenDisabled() {
        assertFalse(defaults.unlockAptxAdaptive)
        assertFalse(policy.unlock(defaults, 5))
        assertEquals(-1, policy.priority(defaults, 5))
        assertEquals(false, policy.isOffloadAllowedForCodecIndex(defaults, 5))
        assertFalse(policy.isOffloadSupportedCodec(defaults, 2048, false))
        val enabled = defaults.copy(unlockAptxAdaptive = true)
        assertTrue(policy.unlock(enabled, 5))
        assertEquals(6001, policy.priority(enabled, 5))
        val withOpus = enabled.copy(unlockOpus = true)
        assertEquals(listOf(8001, 6001, 5002, 5001, 4501, 4001),
            listOf(8, 5, 7, 4, 6, 3).map { policy.priority(withOpus, it) })
        assertEquals(9004, policy.priority(enabled.copy(preset = PriorityPreset.UNIVERSAL_HQ), 5))
        assertEquals(777, policy.priority(enabled.copy(preset = PriorityPreset.CUSTOM, custom = mapOf(5 to 777)), 5))
        assertTrue(policy.isOffloadSupportedCodec(enabled, 2048, false))
        assertTrue(policy.isOffloadSupportedCodec(enabled, 0, false, 5))
        assertFalse(policy.unlock(enabled.copy(masterEnabled = false), 5))
        for (raw in listOf(0, 8, 32, 2048, 16384)) assertEquals(2048, policy.normalizeBigDataCodecId(5, raw))
    }

    @Test fun adaptiveExpandsFullOffloadArrayOnlyWhenRequested() {
        val full = listOf(0, 1, 2, 3, 4, 7, 8, 9)
        val enabled = all.copy(unlockAptxAdaptive = true)
        assertEquals(full, policy.offloadOrder(all, full))
        assertEquals(full + 5, policy.offloadOrder(enabled, full))
        assertEquals(full + 5, policy.offloadOrder(enabled, full + 5))
        assertEquals(full + 5, policy.offloadOrder(enabled, full + listOf(null)))
        assertEquals(listOf(0, 1, 3, 4, 5), policy.offloadOrder(enabled, listOf(0, null)))
        assertEquals(full, policy.offloadOrder(enabled.copy(masterEnabled = false), full))
    }

    @Test fun existingOffloadSlotsFollowPrioritiesWithoutReplacingUnknownTypes() {
        val settings = CodecSettings(unlockAptxAdaptive = true, preset = PriorityPreset.CUSTOM,
            custom = mapOf(1 to 1234, 3 to 4567, 4 to 9876, 5 to 4321))
        assertEquals(1234, CodecPolicy.offloadPriority(settings, 1, 2001))
        assertEquals(4567, CodecPolicy.offloadPriority(settings, 3, -1))
        assertEquals(9876, CodecPolicy.offloadPriority(settings, 4, 9876))
        assertEquals(4321, CodecPolicy.offloadPriority(settings, 5, 4321))
        assertEquals(null, CodecPolicy.offloadPriority(settings, 1, 1234))
        assertEquals(null, CodecPolicy.offloadPriority(settings, 23, 0))
        assertEquals(null, CodecPolicy.offloadPriority(settings.copy(unlockAptxAdaptive = false), 5, 123))
        for (type in 7..9) assertEquals(null,
            CodecPolicy.offloadPriority(settings.copy(lhdcv5Supported = false), type, 123))
    }
}
