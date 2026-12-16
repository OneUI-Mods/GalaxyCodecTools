package net.ryuya_dev.galaxycodectools

internal class CustomPriorityEdits(
    private val current: () -> Map<Int, Int>,
    private val schedule: (Runnable, Long) -> Unit,
    private val cancel: (Runnable) -> Unit,
    private val save: (Map<Int, Int>) -> Unit,
) {
    private val pending = mutableMapOf<Int, Int>()
    private val timer = Runnable { flush() }

    fun edit(index: Int, value: Int?) {
        cancel(timer)
        val priority = value?.let(CodecPolicy::clamp)
        if (priority == null || priority == current()[index]) pending.remove(index)
        else pending[index] = priority
        if (pending.isNotEmpty()) schedule(timer, 500L)
    }

    fun flush() {
        if (pending.isEmpty()) return
        cancel(timer)
        val previous = current()
        val next = previous + pending
        pending.clear()
        if (next != previous) save(next)
    }
}
