package net.ryuya_dev.galaxycodectools

import android.content.Context
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal object DiagnosticText {
    private val mac = Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")
    private val controls = Regex("[\\p{Cc}&&[^\\n\\t]]|[\\u2028\\u2029]")
    private val timestamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)
    const val LIMIT = 800

    fun clean(value: String): String = controls.replace(mac.replace(value, "<MAC>"), " ")

    fun line(value: String): String {
        val text = clean(value).replace('\n', ' ').take(1024)
        return if (text.lastOrNull()?.isHighSurrogate() == true) text.dropLast(1) else text
    }

    fun format(time: LocalDateTime, level: String, source: String, event: String, detail: String) =
        line("${timestamp.format(time)} | $level | $source | ${event.replace('|', ' ')} | $detail")

    fun trim(lines: List<String>) = lines.asReversed().asSequence()
        .map(::line).filter { it.isNotBlank() }.take(LIMIT).toList().asReversed()
}

internal data class LogPreview(val total: Int, val lines: List<String>)

// 表示用には直近の行だけを残し、世代交代時に旧ファイルの行を除く。
private class RecentLog {
    private val lines = ArrayDeque<String>(60)
    private var previous = 0
    private var active = 0

    fun rotate() {
        while (lines.size > active) lines.removeFirst()
        previous = active
        active = 0
    }

    fun add(raw: String) {
        val line = DiagnosticText.line(raw)
        if (line.isBlank()) return
        if (lines.size == 60) lines.removeFirst()
        lines.addLast(line)
        active++
    }

    fun preview(summary: String?): LogPreview {
        val total = previous + active + if (summary == null) 0 else 1
        val recent = if (summary == null) lines.toList() else lines.takeLast(59) + summary
        return LogPreview(minOf(total, DiagnosticText.LIMIT), recent)
    }
}

// 同じプロセスのプロバイダーと画面が別インスタンスでも書き込みを直列化する。
internal class DiagnosticLogStore(
    private val file: File,
    private val maxActiveBytes: Long = 128L * 1024L,
    private val maxActiveLines: Int = 400,
    private val dedupWindowMs: Long = 5_000L,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context) : this(
        File(context.createDeviceProtectedStorageContext().filesDir, "diagnostic_events.log")
    )

    private val previous = File(file.parentFile, "${file.nameWithoutExtension}.prev.log")
    private val legacyTemp = File(file.parentFile, "${file.name}.tmp")
    private val state = synchronized(states) { states.getOrPut(file.absolutePath) { State() } }

    init {
        require(maxActiveBytes > 0 && maxActiveLines > 0 && dedupWindowMs >= 0)
    }

    private data class Event(val level: String, val source: String, val event: String, val detail: String) {
        fun format() = DiagnosticText.format(LocalDateTime.now(), level, source, event, detail)
    }

    private class State {
        var recent: RecentLog? = null
        var bytes = -1L
        var lines = 0
        var last: Event? = null
        var lastWrittenAt = 0L
        var suppressedCount = 0L

        fun summary(): String {
            val suffix = " (suppressed=$suppressedCount)"
            val base = last!!.format().take((1024 - suffix.length).coerceAtLeast(0))
            val trimmed = if (base.lastOrNull()?.isHighSurrogate() == true) base.dropLast(1) else base
            return trimmed + suffix
        }
    }

    // 改行を含めて上限に収め、UTF-8 の途中で切らない。
    private fun encode(line: String): ByteArray {
        val bytes = "$line\n".toByteArray()
        if (bytes.size <= maxActiveBytes) return bytes
        var end = maxActiveBytes.toInt() - 1
        while (end > 0 && bytes[end].toInt() and 0xc0 == 0x80) end--
        bytes[end] = 10
        return bytes.copyOf(end + 1)
    }

    private fun initialize() {
        if (state.bytes >= 0) return
        // 旧版では行数だけを制限していた。大きすぎる既存ファイルは移行時のみ縮小する。
        if (file.length() > maxActiveBytes) {
            val tail = ArrayDeque<ByteArray>()
            var size = 0L
            file.forEachLine {
                val line = DiagnosticText.line(it)
                if (line.isBlank()) return@forEachLine
                val bytes = encode(line)
                tail.addLast(bytes)
                size += bytes.size
                while (size > maxActiveBytes || tail.size > maxActiveLines) size -= tail.removeFirst().size
            }
            try {
                legacyTemp.outputStream().buffered().use { out -> tail.forEach { out.write(it) } }
                move(legacyTemp, file)
                state.recent = null
            } finally {
                legacyTemp.delete()
            }
        }
        state.lines = if (file.exists()) file.useLines { it.count() } else 0
        state.bytes = file.length()
    }

    private fun move(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun write(line: String) {
        initialize()
        val bytes = encode(line)
        if (state.lines >= maxActiveLines || state.bytes + bytes.size > maxActiveBytes) {
            if (file.exists()) {
                move(file, previous)
                state.recent?.rotate()
            }
            state.lines = 0
            state.bytes = 0
        }
        val before = state.bytes
        // 追記に失敗した場合は、次回だけ実ファイルから再集計する。
        state.bytes = -1
        try {
            file.appendBytes(bytes)
            state.recent?.add(String(bytes, 0, bytes.size - 1, Charsets.UTF_8))
        } catch (error: Throwable) {
            state.recent = null
            throw error
        }
        state.bytes = before + bytes.size
        state.lines++
    }

    fun append(level: String, source: String, event: String, detail: String): Boolean = synchronized(state) {
        require(level in ALLOWED_LEVELS && source in ALLOWED_SOURCES)
        val next = Event(level, source, DiagnosticText.line(event), DiagnosticText.line(detail))
        val now = clockMs()
        if (next == state.last && now - state.lastWrittenAt in 0 until dedupWindowMs) {
            state.suppressedCount++
            return@synchronized false
        }
        if (state.suppressedCount > 0) {
            write(state.summary())
            state.suppressedCount = 0
        }
        write(next.format())
        state.last = next
        state.lastWrittenAt = now
        true
    }

    fun preview(): LogPreview = synchronized(state) {
        val recent = state.recent ?: RecentLog().also {
            if (previous.exists()) previous.forEachLine(action = it::add)
            it.rotate()
            if (file.exists()) file.forEachLine(action = it::add)
            state.recent = it
        }
        recent.preview(if (state.suppressedCount > 0) state.summary() else null)
    }

    fun readLines(): List<String> = synchronized(state) {
        val lines = ArrayDeque<String>(DiagnosticText.LIMIT)
        fun add(raw: String) {
            val line = DiagnosticText.line(raw)
            if (line.isBlank()) return
            if (lines.size == DiagnosticText.LIMIT) lines.removeFirst()
            lines.addLast(line)
        }
        if (previous.exists()) previous.forEachLine(action = ::add)
        if (file.exists()) file.forEachLine(action = ::add)
        if (state.suppressedCount > 0) add(state.summary())
        lines.toList()
    }

    fun clear() = synchronized(state) {
        state.recent = null
        state.bytes = -1
        state.lines = 0
        state.last = null
        state.lastWrittenAt = 0
        state.suppressedCount = 0
        for (path in listOf(file, previous, legacyTemp)) Files.deleteIfExists(path.toPath())
    }

    fun size() = preview().total

    private companion object {
        val ALLOWED_LEVELS = setOf("I", "W", "E")
        val ALLOWED_SOURCES = setOf("APP", "BT", "SETTINGS", "SYSTEM")
        val states = mutableMapOf<String, State>()
    }
}

// メインスレッドで通知をまとめる。読み取り中に届いた変更は完了後に一度だけ反映する。
internal class LogPreviewRefresh(
    private val schedule: (Runnable) -> Unit,
    private val cancelScheduled: (Runnable) -> Unit,
    private val execute: (Runnable) -> Unit,
    private val cancelQueued: (Runnable) -> Unit,
    private val dispatch: (Runnable) -> Unit,
    private val read: () -> LogPreview,
    private val display: (Result<LogPreview>) -> Unit,
) {
    private var scheduled = false
    private var dirty = false
    @Volatile private var current: Runnable? = null

    private inner class Read : Runnable {
        override fun run() {
            if (current !== this) return
            val result = runCatching(read)
            dispatch {
                if (current !== this) return@dispatch
                current = null
                display(result)
                if (dirty) request()
            }
        }
    }

    private val start = Runnable {
        scheduled = false
        dirty = false
        val work = Read()
        current = work
        execute(work)
    }

    fun request() {
        if (current != null) dirty = true
        else if (!scheduled) {
            scheduled = true
            schedule(start)
        }
    }

    fun cancel() {
        if (scheduled) cancelScheduled(start)
        scheduled = false
        dirty = false
        val work = current
        current = null
        if (work != null) cancelQueued(work)
    }
}

internal val diagnosticWorker by lazy {
    // ホットリロード後に古いクラスローダーをスレッドが保持し続けないようにする。
    ThreadPoolExecutor(0, 1, 30L, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>(),
        java.util.concurrent.ThreadFactory { task -> Thread(task, "CodecDiagnostics").apply { isDaemon = true } })
}
