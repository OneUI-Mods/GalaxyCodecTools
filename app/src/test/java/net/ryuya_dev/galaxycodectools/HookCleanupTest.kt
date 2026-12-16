package net.ryuya_dev.galaxycodectools

import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Test

class HookCleanupTest {
    @Test fun removesOnlyStaleHandlesOnceAndContinuesAfterFailure() {
        val done = AtomicBoolean()
        val calls = mutableListOf<String>()
        val errors = mutableListOf<Throwable>()
        repeat(2) {
            unhookStale(listOf("first", "active", "last"), setOf("active"), done, { it }, {
                calls.add(it)
                if (it == "first") error("失敗")
            }, { errors.add(it) })
        }
        assertEquals(listOf("first", "last"), calls)
        assertEquals(1, errors.size)
    }
}
