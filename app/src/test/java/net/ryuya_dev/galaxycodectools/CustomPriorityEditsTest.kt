package net.ryuya_dev.galaxycodectools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomPriorityEditsTest {
    private val queue = mutableListOf<Runnable>()
    private var values = mapOf(1 to 10, 2 to 20)
    private var writes = 0
    private val edits = CustomPriorityEdits(
        current = { values },
        schedule = { task, delay -> assertEquals(500L, delay); queue.add(task) },
        cancel = { queue.remove(it) },
        save = { values = it; writes++ },
    )

    @Test fun consecutiveInputSavesOnlyLastValue() {
        listOf(2, 23, 234).forEach { edits.edit(1, it) }
        assertEquals(0, writes)
        queue.single().run()
        assertEquals(234, values[1])
        assertEquals(1, writes)
    }

    @Test fun flushCommitsImmediatelyAndCancelsTimer() {
        edits.edit(1, 0)
        edits.edit(2, 34)
        edits.flush()
        edits.flush()
        assertTrue(queue.isEmpty())
        assertEquals(mapOf(1 to 1, 2 to 34), values)
        assertEquals(1, writes)
    }

    @Test fun unchangedAndClearedInputsCancelPendingWrites() {
        edits.edit(1, 12)
        edits.edit(1, 10)
        edits.edit(2, 45)
        edits.edit(2, null)
        edits.flush()
        assertTrue(queue.isEmpty())
        assertEquals(0, writes)
    }
}
