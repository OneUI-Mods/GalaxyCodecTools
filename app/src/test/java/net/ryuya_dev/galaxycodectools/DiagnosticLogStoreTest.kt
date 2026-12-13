package net.ryuya_dev.galaxycodectools

import java.time.LocalDateTime
import java.util.concurrent.Executors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiagnosticLogStoreTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun formatAndRedactBeforeTruncation() {
        val time = LocalDateTime.of(2026, 12, 14, 2, 3, 4, 5_000_000)
        val text = DiagnosticText.format(time, "W", "BT", "test\nentry",
            "AA:bb:CC:01:02:eF\t00:11:22:33:44:55\u0000ok")
        assertEquals("2026-12-14 02:03:04.005 | W | BT | test entry | <MAC>\t<MAC> ok", text)
        assertEquals("x".repeat(1019) + "<MAC>", DiagnosticText.line("x".repeat(1019) + "01:23:45:67:89:ab"))
        assertEquals("a b c d", DiagnosticText.line("a\rb\nc\u2028d"))
        assertEquals(1024, DiagnosticText.line("あ".repeat(2000)).length)
        assertEquals((20..419).map { it.toString() }, DiagnosticText.trim(List(420) { it.toString() }))
    }

    @Test fun emptyPersistenceOverflowAndClear() {
        val file = folder.root.resolve("diagnostic_events.log")
        val logs = DiagnosticLogStore(file)
        assertTrue(logs.readLines().isEmpty())
        logs.clear()
        repeat(403) { logs.append("I", "APP", "changed", "$it\n12:34:56:78:90:ab") }
        val restored = DiagnosticLogStore(file)
        assertEquals(400, restored.size())
        assertTrue(restored.readLines().first().endsWith(" | 3 <MAC>"))
        assertTrue(restored.readLines().last().endsWith(" | 402 <MAC>"))
        assertFalse(file.readText().contains("12:34:56:78:90:ab"))
        assertEquals(400, file.readLines().size)
        restored.clear()
        assertEquals(0, logs.size())
    }

    @Test fun concurrentWritersShareTheSameLock() {
        val file = folder.root.resolve("diagnostic_events.log")
        val pool = Executors.newFixedThreadPool(4)
        try {
            val writes = List(48) { number ->
                pool.submit { DiagnosticLogStore(file).append("E", "SETTINGS", "test", number.toString()) }
            }
            writes.forEach { it.get() }
            assertEquals((0..47).toSet(), DiagnosticLogStore(file).readLines()
                .map { it.substringAfterLast(" | ").toInt() }.toSet())
        } finally {
            pool.shutdownNow()
        }
    }
}
