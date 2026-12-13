package net.ryuya_dev.galaxycodectools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SettingsCodecListPolicyTest {
    private val standard = listOf(
        0L to "SBC", 2L to "AAC", 16797695L to "aptX", 604035071L to "aptX HD",
        2852204031L to "LDAC", 327307049727L to "LHDC v5", 16834815L to "Opus", 99L to "SSC",
    )
    private val allIds = standard.map { it.first }.toSet()

    private fun plan(
        local: List<Pair<Long, String>> = standard.reversed(),
        selectable: Set<Long> = allIds,
        active: Pair<Long, String>? = 2L to "AAC",
        hd: Boolean = true,
        connected: Boolean = true,
        suffix: String = "（非対応）",
    ) = SettingsCodecListPolicy.buildPlan(local, selectable, active, hd, connected, suffix)

    @Test fun standardOrder() {
        val plan = plan()
        assertEquals(standard.map { it.second }, plan.entries)
        assertEquals(standard.map { it.first.toString() }, plan.entryValues)
        assertEquals(List(8) { true }, plan.enabled)
    }

    @Test fun m08OnlySupportsSbcAacAndOpus() {
        val plan = plan(selectable = setOf(0L, 2L, 16834815L), active = 2L to "AAC (LC)")
        assertEquals(listOf(true, true, false, false, false, false, true, false), plan.enabled)
        assertEquals(listOf(
            "SBC", "AAC", "aptX （非対応）", "aptX HD （非対応）", "LDAC （非対応）",
            "LHDC v5 （非対応）", "Opus", "SSC （非対応）",
        ), plan.entries)
        assertEquals("2", plan.activeValue)
        assertEquals("AAC (LC)", plan.summary)
    }

    @Test fun hdAudioOffStillRequiresReceiverSupportForSbc() {
        val plan = plan(hd = false, active = 0L to "SBC", suffix = "(Unsupported)")
        assertEquals(List(8) { it == 0 }, plan.enabled)
        assertEquals("AAC (Unsupported)", plan.entries[1])
        assertEquals(List(8) { false }, plan(hd = false, selectable = setOf(2L)).enabled)
    }

    @Test fun disconnectedIgnoresStaleSelectionAndCapabilities() {
        val plan = plan(connected = false)
        assertEquals(standard.map { it.second }, plan.entries)
        assertEquals(List(8) { false }, plan.enabled)
        assertNull(plan.activeValue)
        assertNull(plan.summary)
    }

    @Test fun duplicateIdsKeepFirstName() {
        val plan = plan(local = standard + standard + (2L to "別名"))
        assertEquals(standard.map { it.second }, plan.entries)
        assertEquals(8, plan.entryValues.distinct().size)
        assertEquals(8, plan.enabled.size)
    }

    @Test fun signedLdacAndSamsungNamesPrecedeUnknownIds() {
        for (name in listOf("Samsung Scalable Codec", "Samsung Seamless Codec", "SSC UHQ")) {
            val local = listOf(31L to "Z", 99L to name, 16834815L to "Opus", -1442763265L to "LDAC", 3L to "A")
            val plan = plan(local = local, suffix = "")
            assertEquals(listOf("LDAC", "Opus", name, "A", "Z"), plan.entries)
            assertEquals(listOf("-1442763265", "16834815", "99", "3", "31"), plan.entryValues)
            assertNull(plan.activeValue)
            assertNull(plan.summary)
        }
    }
}
