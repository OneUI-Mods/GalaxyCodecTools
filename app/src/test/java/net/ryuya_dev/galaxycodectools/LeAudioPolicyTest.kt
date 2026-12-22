package net.ryuya_dev.galaxycodectools

import net.ryuya_dev.galaxycodectools.LeAudioMode.AUTO
import net.ryuya_dev.galaxycodectools.LeAudioMode.HIGH_QUALITY
import net.ryuya_dev.galaxycodectools.LeAudioMode.LOW_LATENCY
import net.ryuya_dev.galaxycodectools.LeAudioPolicy.BITS_PER_SAMPLE_16
import net.ryuya_dev.galaxycodectools.LeAudioPolicy.BITS_PER_SAMPLE_24
import net.ryuya_dev.galaxycodectools.LeAudioPolicy.CODEC_LC3
import net.ryuya_dev.galaxycodectools.LeAudioPolicy.CODEC_OPUS
import net.ryuya_dev.galaxycodectools.LeAudioPolicy.CODEC_OPUS_HI_RES
import net.ryuya_dev.galaxycodectools.LeAudioPolicy.CODEC_VENDOR_SPECIFIC
import net.ryuya_dev.galaxycodectools.LeAudioPolicy.FRAME_10000
import net.ryuya_dev.galaxycodectools.LeAudioPolicy.FRAME_20000
import net.ryuya_dev.galaxycodectools.LeAudioPolicy.FRAME_7500
import net.ryuya_dev.galaxycodectools.LeAudioPolicy.SAMPLE_RATE_48000
import net.ryuya_dev.galaxycodectools.LeAudioPolicy.SAMPLE_RATE_96000
import net.ryuya_dev.galaxycodectools.LeAudioPolicy.selectPreferredOutput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LeAudioPolicyTest {
    private val lc3 = LeAudioCodecSpec(CODEC_LC3, 1001, SAMPLE_RATE_48000, BITS_PER_SAMPLE_16,
        LeAudioPolicy.CHANNEL_COUNT_2, FRAME_10000, 120)
    private val opus = LeAudioCodecSpec(CODEC_OPUS, 2001, SAMPLE_RATE_48000, BITS_PER_SAMPLE_16,
        frameDuration = FRAME_10000)
    private val hiRes = LeAudioCodecSpec(CODEC_OPUS_HI_RES, 3001, SAMPLE_RATE_96000, BITS_PER_SAMPLE_24,
        frameDuration = FRAME_10000)
    private val vendor = lc3.copy(codecType = CODEC_VENDOR_SPECIFIC, sampleRate = SAMPLE_RATE_96000)

    @Test fun offloadKeepsOriginalEntriesAndAppendsOnlyMissingOpusTypes() {
        val original = listOf(lc3, vendor, lc3.copy(octetsPerFrame = 80))
        fun augment(list: List<LeAudioCodecSpec>, enabled: Boolean = true, unlock: Boolean = true) =
            LeAudioPolicy.augmentOffloadCodecList(list, enabled, unlock)
        assertSame(original, augment(original, enabled = false))
        assertSame(original, augment(original, unlock = false))
        val full = augment(original)
        assertEquals(original + opus + hiRes, full)
        assertSame(full, augment(full))
        val existing = opus.copy(priority = -1, octetsPerFrame = 30)
        assertEquals(original + existing + hiRes, augment(original + existing))
        assertEquals(listOf(hiRes, opus), augment(listOf(hiRes)))
        assertEquals(listOf(opus, hiRes), augment(emptyList()))
    }

    @Test fun autoEmptyAndFilteredCandidatesDoNotRequestAChange() {
        assertNull(selectPreferredOutput(listOf(hiRes), lc3, AUTO, true))
        for (mode in listOf(HIGH_QUALITY, LOW_LATENCY)) {
            assertNull(selectPreferredOutput(emptyList(), null, mode, true))
            assertNull(selectPreferredOutput(listOf(opus, hiRes), null, mode, false))
            assertNull(selectPreferredOutput(listOf(LeAudioCodecSpec(LeAudioPolicy.CODEC_INVALID)), null, mode, true))
        }
    }

    private fun assertPreferred(mode: LeAudioMode, winner: LeAudioCodecSpec, other: LeAudioCodecSpec, unlock: Boolean = true) {
        val expected = winner.copy(priority = 1_000_000,
            octetsPerFrame = winner.octetsPerFrame.takeIf { it > 0 } ?: winner.maxOctetsPerFrame)
        assertEquals(expected, selectPreferredOutput(listOf(other, winner), null, mode, unlock))
        assertEquals(expected, selectPreferredOutput(listOf(winner, other), null, mode, unlock))
    }

    @Test fun qualityRanksTypeThenRateDepthOctetsAndTenMillisecondFrames() {
        assertPreferred(HIGH_QUALITY, hiRes, opus)
        assertPreferred(HIGH_QUALITY, opus, vendor)
        assertPreferred(HIGH_QUALITY, vendor, lc3)
        assertPreferred(HIGH_QUALITY, vendor, hiRes, unlock = false)
        assertPreferred(HIGH_QUALITY, lc3, opus, unlock = false)
        assertPreferred(HIGH_QUALITY, lc3.copy(sampleRate = SAMPLE_RATE_96000), lc3.copy(bitsPerSample = BITS_PER_SAMPLE_24))
        assertPreferred(HIGH_QUALITY, lc3.copy(bitsPerSample = BITS_PER_SAMPLE_24), lc3.copy(octetsPerFrame = 200))
        val range = lc3.copy(frameDuration = FRAME_7500, octetsPerFrame = 0, minOctetsPerFrame = 80, maxOctetsPerFrame = 155)
        assertPreferred(HIGH_QUALITY, range, lc3)
        assertPreferred(HIGH_QUALITY, range.copy(octetsPerFrame = 100), lc3)
        assertPreferred(HIGH_QUALITY, lc3, lc3.copy(frameDuration = FRAME_7500))
    }

    @Test fun latencyPrioritizesShortFramesThen48kThenMoreOctets() {
        val short = hiRes.copy(frameDuration = FRAME_7500)
        assertPreferred(LOW_LATENCY, short, lc3)
        assertPreferred(LOW_LATENCY, lc3, short, unlock = false)
        assertPreferred(LOW_LATENCY, hiRes, lc3.copy(frameDuration = FRAME_20000))
        assertPreferred(LOW_LATENCY, lc3, vendor.copy(octetsPerFrame = 180))
        assertPreferred(LOW_LATENCY, opus.copy(maxOctetsPerFrame = 130), lc3)
        assertPreferred(LOW_LATENCY, lc3, opus.copy(octetsPerFrame = 99))
    }

    @Test fun combinedCapabilitiesResolveToASingleRateDepthAndDuration() {
        val combined = lc3.copy(sampleRate = SAMPLE_RATE_48000 or SAMPLE_RATE_96000,
            bitsPerSample = BITS_PER_SAMPLE_16 or BITS_PER_SAMPLE_24,
            frameDuration = FRAME_7500 or FRAME_10000 or FRAME_20000)
        val expected = lc3.copy(priority = 1_000_000, bitsPerSample = BITS_PER_SAMPLE_24)
        assertEquals(expected.copy(sampleRate = SAMPLE_RATE_96000),
            selectPreferredOutput(listOf(combined), null, HIGH_QUALITY, false))
        assertEquals(expected.copy(frameDuration = FRAME_7500),
            selectPreferredOutput(listOf(combined), null, LOW_LATENCY, false))
        assertNull(selectPreferredOutput(listOf(combined), expected.copy(frameDuration = FRAME_7500), LOW_LATENCY, false))
    }

    @Test fun equivalentOutputDoesNotTriggerReconfiguration() {
        val candidate = lc3.copy(priority = -1, channelCount = 1, octetsPerFrame = 0, maxOctetsPerFrame = 120)
        for (mode in listOf(HIGH_QUALITY, LOW_LATENCY)) {
            assertNull(selectPreferredOutput(listOf(candidate), lc3, mode, false))
            for (other in listOf(opus, lc3.copy(sampleRate = SAMPLE_RATE_96000), lc3.copy(bitsPerSample = BITS_PER_SAMPLE_24),
                lc3.copy(frameDuration = FRAME_7500), lc3.copy(octetsPerFrame = 119))) {
                val target = selectPreferredOutput(listOf(candidate), other, mode, false)
                assertEquals(120, target?.octetsPerFrame)
                assertEquals(1_000_000, target?.priority)
            }
        }
    }

    @Test fun inputAlwaysMatchesOutputEvenWhenOnlyAnotherMicrophoneCodecIsAvailable() {
        val low = opus.copy(priority = 9000, sampleRate = LeAudioPolicy.SAMPLE_RATE_16000)
        val high = opus.copy(priority = 3000)
        assertEquals(high, LeAudioPolicy.selectMatchingInput(listOf(hiRes, opus, low, high), low, opus))
        assertEquals(low, LeAudioPolicy.selectMatchingInput(listOf(lc3), low, opus))
        assertEquals(LeAudioCodecSpec(CODEC_OPUS), LeAudioPolicy.selectMatchingInput(listOf(lc3), hiRes, opus))
        for (target in listOf(lc3, opus, hiRes, vendor)) {
            assertEquals(target.codecType, LeAudioPolicy.selectMatchingInput(emptyList(), null, target).codecType)
        }
    }

    @Test fun bitrateIsPerChannelAndRequiresActualOctetsAndKnownDuration() {
        assertEquals(96, LeAudioPolicy.estimateBitrateKbps(lc3))
        assertEquals(128, LeAudioPolicy.estimateBitrateKbps(lc3.copy(frameDuration = FRAME_7500)))
        assertEquals(48, LeAudioPolicy.estimateBitrateKbps(lc3.copy(frameDuration = FRAME_20000)))
        assertNull(LeAudioPolicy.estimateBitrateKbps(lc3.copy(frameDuration = 0)))
        assertNull(LeAudioPolicy.estimateBitrateKbps(opus.copy(maxOctetsPerFrame = 120)))
        assertNull(LeAudioPolicy.estimateBitrateKbps(lc3.copy(octetsPerFrame = -1)))
    }

    @Test fun attemptsAreIndependentAndResetByGroupOrGlobally() {
        val attempts = LeAudioPreferenceAttempts()
        assertTrue(attempts.request(1, lc3))
        assertFalse(attempts.request(1, lc3.copy()))
        assertTrue(attempts.request(2, lc3))
        assertTrue(attempts.request(1, opus))
        attempts.reset(2)
        assertFalse(attempts.request(1, opus))
        assertTrue(attempts.request(2, lc3))
        attempts.reset()
        assertTrue(attempts.request(1, opus))
    }

    @Test fun summarySeparatesCurrentOutputFromSelectableAndUnknownStates() {
        assertEquals("LC3/48k/16b/10ms/120B(96kbps)", LeAudioPolicy.formatCodecShort(lc3))
        assertEquals("Opus Hi-Res/96k/24b/10ms", LeAudioPolicy.formatCodecShort(hiRes))
        val summary = LeAudioPolicy.formatStateSummary("installed", 1, lc3, listOf(opus, hiRes), HIGH_QUALITY, false, true)
        assertTrue(summary.startsWith("installed;group=1;out=LC3/48k/16b/10ms/120B(96kbps);sel=Opus/48k"))
        assertTrue("Opus Hi-Res/96k/24b/10ms;mode=HIGH_QUALITY;ingame=false;active=true" in summary)
        val empty = LeAudioPolicy.formatStateSummary("partial", null, null, emptyList(), AUTO, null, false)
        assertEquals("partial;group=-;out=-;sel=-;mode=AUTO;ingame=?;active=false;in=-", empty)
        val initialized = LeAudioPolicy.formatStateSummary("installed", 1, lc3, listOf(lc3), AUTO, true, true,
            offloadTypes = listOf(CODEC_LC3, CODEC_LC3, CODEC_OPUS, CODEC_OPUS_HI_RES))
        assertTrue("sel=LC3/48k/16b/10ms/120B(96kbps);mode=AUTO" in initialized)
        assertTrue(initialized.endsWith(";offload=LC3,Opus,Opus Hi-Res"))
    }
}
