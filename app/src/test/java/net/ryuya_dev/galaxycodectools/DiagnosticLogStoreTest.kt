package net.ryuya_dev.galaxycodectools

import java.time.LocalDateTime
import java.util.concurrent.Executors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiagnosticLogStoreTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun appendsAndReadsAllProviderSources() {
        val logs = DiagnosticLogStore(folder.newFile("events.log"))
        for (source in listOf("APP", "BT", "SETTINGS", "SYSTEM")) {
            assertTrue(logs.append("I", source, "start", ""))
            assertTrue(" | $source | " in logs.readLines().last())
        }
    }

    @Test fun rejectsInvalidSourceAndLevelWithoutWriting() {
        val logs = DiagnosticLogStore(folder.newFile("events.log"))
        assertThrows(IllegalArgumentException::class.java) { logs.append("I", "UNKNOWN", "start", "") }
        assertThrows(IllegalArgumentException::class.java) { logs.append("D", "SYSTEM", "start", "") }
        assertTrue(logs.readLines().isEmpty())
    }

    @Test fun formatAndRedactBeforeTruncation() {
        val time = LocalDateTime.of(2026, 12, 14, 2, 3, 4, 5_000_000)
        val text = DiagnosticText.format(time, "W", "BT", "test\nentry",
            "AA:bb:CC:01:02:eF\t00:11:22:33:44:55\u0000ok")
        assertEquals("2026-12-14 02:03:04.005 | W | BT | test entry | <MAC>\t<MAC> ok", text)
        assertEquals("x".repeat(1019) + "<MAC>", DiagnosticText.line("x".repeat(1019) + "01:23:45:67:89:ab"))
        assertEquals("a b c d", DiagnosticText.line("a\rb\nc\u2028d"))
        assertEquals(1024, DiagnosticText.line("あ".repeat(2000)).length)
        assertEquals((20..819).map { it.toString() }, DiagnosticText.trim(List(820) { it.toString() }))
    }

    @Test fun blankAndControlOnlyLinesDoNotUseHistorySlotsOrTriggerWrites() {
        val garbage = listOf("", " ".repeat(1100), "\t\u0000\u001B\u2028\u2029")
        val entries = List(DiagnosticText.LIMIT) { " $it " }
        assertEquals(entries, DiagnosticText.trim(entries + garbage))

        val previous = folder.newFile("events.prev.log")
        val file = folder.newFile("events.log")
        val blanks = garbage.joinToString("\n", postfix = "\n")
        previous.writeText("${blanks}old\n")
        file.writeText("${blanks}new\n$blanks")
        val logs = DiagnosticLogStore(file)
        assertEquals(listOf("old", "new"), logs.readLines())
        assertEquals("${blanks}old\n", previous.readText())
        assertEquals("${blanks}new\n$blanks", file.readText())
    }

    @Test fun oversizedHistoryKeepsOnlyTheNewestCleanLinesAcrossBothFiles() {
        val previous = folder.newFile("events.prev.log")
        previous.bufferedWriter().use { writer ->
            repeat(12_000) { writer.write("old-$it\n") }
        }
        val file = folder.newFile("events.log")
        file.writeText("new\n\u0000\n01:23:45:67:89:AB\n")
        val logs = DiagnosticLogStore(file) { 100L }
        assertTrue(logs.append("I", "APP", "test", "last"))
        assertFalse(logs.append("I", "APP", "test", "last"))
        val lines = logs.readLines()
        assertEquals(DiagnosticText.LIMIT, lines.size)
        assertEquals("old-11204", lines.first())
        assertEquals(listOf("old-11999", "new", "<MAC>"), lines.takeLast(5).take(3))
        assertTrue("last" in lines[lines.lastIndex - 1])
        assertTrue(lines.last().endsWith("(suppressed=1)"))
    }

    @Test fun emptyPersistenceOverflowAndClear() {
        val file = folder.root.resolve("diagnostic_events.log")
        val logs = DiagnosticLogStore(file)
        assertTrue(logs.readLines().isEmpty())
        logs.clear()
        repeat(403) { logs.append("I", "APP", "changed", "$it\n12:34:56:78:90:ab") }
        val restored = DiagnosticLogStore(file)
        assertEquals(403, restored.size())
        assertTrue(restored.readLines().first().endsWith(" | 0 <MAC>"))
        assertTrue(restored.readLines().last().endsWith(" | 402 <MAC>"))
        assertFalse(file.readText().contains("12:34:56:78:90:ab"))
        assertEquals(3, file.readLines().size)
        assertEquals(400, folder.root.resolve("diagnostic_events.prev.log").readLines().size)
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

    @Test fun generationsMoveOnlyAtBoundaries() {
        val file = folder.root.resolve("diagnostic_events.log")
        val prev = folder.root.resolve("diagnostic_events.prev.log")
        val store = DiagnosticLogStore(file)
        fun key() = java.nio.file.Files.readAttributes(file.toPath(),
            java.nio.file.attribute.BasicFileAttributes::class.java).fileKey()
        val keys = mutableSetOf<Any>()
        repeat(800) {
            store.append("I", "APP", "index", "$it")
            keys.add(key())
        }
        assertEquals(2, keys.size)
        assertEquals(400, file.readLines().size)
        assertEquals(400, prev.readLines().size)
        assertEquals((0..799).toList(), store.readLines().map { it.substringAfterLast(" | ").toInt() })
        store.append("I", "APP", "index", "800")
        assertEquals(401, store.size())
        assertTrue(store.readLines().first().endsWith(" | 400"))
        val temp = folder.root.resolve("diagnostic_events.log.tmp")
        temp.writeText("unused")
        store.clear()
        assertTrue(listOf(file, prev, temp).none { it.exists() })
    }

    @Test fun byteCapsApplyBeforeAppendEvenForLongUtf8() {
        for (limit in listOf(128L * 1024, 101L)) {
            val file = folder.root.resolve("events$limit.log")
            val prev = folder.root.resolve("events$limit.prev.log")
            val store = DiagnosticLogStore(file, maxActiveBytes = limit)
            repeat(120) {
                store.append("W", "BT", "failure", "$it " + "あ".repeat(1024))
                assertTrue(file.length() <= limit && prev.length() <= limit)
                assertTrue(file.length() + prev.length() <= 2 * limit)
            }
            assertTrue(prev.exists())
            assertFalse(store.readLines().any { '\uFFFD' in it })
        }
    }

    @Test fun suppressedEventsAreVisibleWithoutWritingUntilNextEntry() {
        val file = folder.root.resolve("events.log")
        var time = 100L
        val logs = DiagnosticLogStore(file, clockMs = { time })
        fun append(detail: String = "same") = logs.append("W", "BT", "failure", detail)
        assertTrue(append())
        time += 4999
        repeat(10) { assertFalse(append()) }
        assertTrue(logs.readLines().last().endsWith("same (suppressed=10)"))
        assertEquals(1, file.readLines().size)
        time++
        assertTrue(append())
        assertTrue(file.readLines()[1].endsWith("same (suppressed=10)"))
        assertFalse(append())
        assertTrue(append("next"))
        assertTrue(file.readLines()[3].endsWith("same (suppressed=1)"))
        assertEquals(5, logs.size())
        logs.clear()
        assertTrue(append("next"))
        assertEquals(1, logs.size())
    }

    @Test fun oversizedLegacyLogIsTrimmedOnceAndKeepsItsNewestEntries() {
        val file = folder.newFile("legacy.log")
        val previous = folder.root.resolve("legacy.prev.log")
        file.writeText((1..400).joinToString("\n", postfix = "\n") { "$it AA:BB:CC:DD:EE:FF " + "x".repeat(100) })
        file.appendText(" ".repeat(1100) + "\n\t\u0000\n")
        val store = DiagnosticLogStore(file, maxActiveBytes = 256)
        store.append("I", "APP", "changed", "new")
        assertTrue(file.length() <= 256 && previous.length() <= 256)
        assertTrue(store.readLines().any { it.startsWith("400 <MAC>") })
        assertTrue(store.readLines().last().endsWith(" | new"))
        assertFalse(folder.root.resolve("legacy.log.tmp").exists())
    }

    @Test fun smallGenerationsAndInitialContentsAreCounted() {
        val file = folder.newFile("events.log")
        file.writeText("original\n")
        val store = DiagnosticLogStore(file, maxActiveLines = 2)
        repeat(4) { store.append("I", "APP", "index", "$it") }
        assertEquals(listOf("1", "2", "3"), store.readLines().map { it.substringAfterLast(" | ") })
    }

    @Test fun previewTracksSharedWritesRotationsSuppressionAndClear() {
        val file = folder.newFile("preview.log")
        file.writeText("初期状態\n")
        val reader = DiagnosticLogStore(file, maxActiveLines = 35)
        val writer = DiagnosticLogStore(file, maxActiveLines = 35)
        fun verify() {
            val full = reader.readLines()
            assertEquals(LogPreview(full.size, full.takeLast(60)), reader.preview())
        }
        verify()
        repeat(150) {
            writer.append("I", "BT", "update", it.toString())
            verify()
        }
        assertFalse(writer.append("I", "BT", "update", "149"))
        assertTrue(reader.preview().lines.last().endsWith("(suppressed=1)"))
        writer.append("I", "BT", "update", "150")
        verify()
        writer.clear()
        assertEquals(LogPreview(0, emptyList()), reader.preview())
    }

    @Test fun refreshCoalescesBurstsAndCancelsQueuedOrStaleResults() {
        val timers = ArrayDeque<Runnable>()
        val work = ArrayDeque<Runnable>()
        val results = ArrayDeque<Runnable>()
        var displays = 0
        val refresh = LogPreviewRefresh(timers::addLast, timers::remove, work::addLast, work::remove,
            results::addLast, { LogPreview(0, emptyList()) }, { displays++ })
        repeat(100) { refresh.request() }
        assertEquals(1, timers.size)
        timers.removeFirst().run()
        repeat(100) { refresh.request() }
        assertEquals(1, work.size)
        work.removeFirst().run()
        results.removeFirst().run()
        assertEquals(1, displays)
        assertEquals(1, timers.size)
        refresh.cancel()
        assertTrue(timers.isEmpty())
        refresh.request()
        timers.removeFirst().run()
        refresh.cancel()
        assertTrue(work.isEmpty())
        refresh.request()
        timers.removeFirst().run()
        work.removeFirst().run()
        refresh.cancel()
        refresh.request()
        results.removeFirst().run()
        assertEquals(1, displays)
        assertEquals(1, timers.size)
    }
}
