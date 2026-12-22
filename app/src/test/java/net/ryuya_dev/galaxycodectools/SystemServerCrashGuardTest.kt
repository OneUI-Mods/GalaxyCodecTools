package net.ryuya_dev.galaxycodectools

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SystemServerCrashGuardTest {
    @get:Rule val folder = TemporaryFolder()
    private val guard = SystemServerCrashGuard
    private val file get() = File(folder.root, "system/guard.properties")

    @Test fun thirdAttemptRunsAndPersistsTheBlockForSubsequentBoots() {
        assertEquals(50_000L, guard.HEALTHY_DELAY_MS)
        for (attempt in 1..3) {
            assertTrue(guard.beginAttempt(file, 34, "os", nowMs = 1_000L * attempt))
            val state = guard.readState(file)
            assertEquals(attempt, state.strikes)
            assertEquals(attempt == 3, state.disabled)
            assertEquals(1_000L * attempt, state.lastAttemptAtMs)
        }
        val blocked = guard.readState(file)
        assertFalse(guard.beginAttempt(file, 34, "os", nowMs = 900_000L))
        assertEquals(blocked, guard.readState(file))
        assertFalse(guard.evaluateBegin(blocked.copy(disabled = false), 34, "os").first)
        assertFalse(guard.evaluateBegin(blocked.copy(strikes = 0), 34, "os").first)
        assertEquals(listOf(file.name), file.parentFile!!.list()!!.toList())
    }

    @Test fun moduleOsAndPositiveResetEpochAreIndependentRecoveryPaths() {
        val blocked = SystemServerCrashGuard.State(34, "os", 3, true, 7L, 10L)
        for (epoch in listOf(0L, -1L, 7L)) {
            assertFalse(guard.evaluateBegin(blocked, 34, "os", epoch, 20L).first)
        }
        for ((version, fingerprint, epoch) in listOf(
            Triple(35, "os", 0L), Triple(34, "new-os", 0L), Triple(34, "os", 8L),
        )) {
            val (allowed, next) = guard.evaluateBegin(blocked, version, fingerprint, epoch, 20L)
            assertTrue(allowed)
            assertEquals(SystemServerCrashGuard.State(version, fingerprint, 1, false, epoch, 20L), next)
        }
    }

    @Test fun windowIncludesTenMinutesAndExcludesExpiredOrReversedClocks() {
        val first = guard.evaluateBegin(SystemServerCrashGuard.State(), 34, "os", nowMs = 100L).second
        val second = guard.evaluateBegin(first, 34, "os", nowMs = 500_000L).second
        val third = guard.evaluateBegin(second, 34, "os", nowMs = 600_100L).second
        assertTrue(third.disabled)
        for (time in listOf(600_101L, 499_999L)) {
            val reset = guard.evaluateBegin(second, 34, "os", nowMs = time).second
            assertEquals(1, reset.strikes)
            assertEquals(time, reset.windowStartAtMs)
        }
    }

    @Test fun healthyBootClearsEvenTheThirdStrikeAndKeepsTheLastKnownEpoch() {
        repeat(3) { assertTrue(guard.beginAttempt(file, 34, "os", 9L, 100L + it)) }
        guard.markHealthy(file, 34, "os")
        assertEquals(SystemServerCrashGuard.State(34, "os", resetEpoch = 9L), guard.readState(file))
        assertTrue(guard.beginAttempt(file, 34, "os", nowMs = 200L))
        assertEquals(1, guard.readState(file).strikes)
        guard.markHealthy(file, 34, "os", 10L)
        assertEquals(guard.evaluateHealthy(34, "os", 10L), guard.readState(file))
    }

    @Test fun deferredResetOnlyClearsTheBlockOnceAndDoesNotStartHooks() {
        repeat(3) { assertTrue(guard.beginAttempt(file, 34, "os", 4L, 100L + it)) }
        assertFalse(guard.syncResetEpoch(file, 34, "os", 0L))
        assertFalse(guard.syncResetEpoch(file, 34, "os", 4L))
        assertTrue(guard.readState(file).disabled)
        assertTrue(guard.syncResetEpoch(file, 34, "os", 5L))
        assertEquals(guard.evaluateHealthy(34, "os", 5L), guard.readState(file))
        assertTrue(guard.beginAttempt(file, 34, "os", nowMs = 500L))
        assertFalse(guard.syncResetEpoch(file, 34, "os", 5L))
        assertEquals(1, guard.readState(file).strikes)
        assertEquals(5L, guard.readState(file).resetEpoch)
    }

    @Test fun corruptStateAndWriteFailuresDoNotEscapeIntoSystemServer() {
        val corrupt = folder.newFile("corrupt.properties")
        corrupt.writeText("fingerprint=\\uZZZZ")
        assertEquals(SystemServerCrashGuard.State(), guard.readState(corrupt))
        val invalid = File(corrupt, "guard.properties")
        assertFalse(guard.writeState(invalid, guard.evaluateHealthy(34, "os")))
        assertTrue(guard.beginAttempt(invalid, 34, "os"))
        guard.markHealthy(invalid, 34, "os")
        assertFalse(guard.syncResetEpoch(invalid, 34, "os", 1L))
        assertFalse(guard.writeState(folder.newFolder("target"), guard.evaluateHealthy(34, "os")))
        assertFalse(folder.root.listFiles()!!.any { it.extension == "tmp" })
    }
}
