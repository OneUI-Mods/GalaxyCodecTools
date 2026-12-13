package net.ryuya_dev.galaxycodectools

import android.content.Context
import java.io.File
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
    const val LIMIT = 400

    fun clean(value: String): String = controls.replace(mac.replace(value, "<MAC>"), " ")

    fun line(value: String): String {
        val text = clean(value).replace('\n', ' ').take(1024)
        return if (text.lastOrNull()?.isHighSurrogate() == true) text.dropLast(1) else text
    }

    fun format(time: LocalDateTime, level: String, source: String, event: String, detail: String) =
        line("${timestamp.format(time)} | $level | $source | ${event.replace('|', ' ')} | $detail")

    fun trim(lines: List<String>) = lines.takeLast(LIMIT).map(::line)
}

// 同じプロセスのプロバイダーと画面が別インスタンスでも書き込みを直列化する。
internal class DiagnosticLogStore(private val file: File) {
    constructor(context: Context) : this(
        File(context.createDeviceProtectedStorageContext().filesDir, "diagnostic_events.log")
    )

    fun append(level: String, source: String, event: String, detail: String) = synchronized(lock) {
        require(level in setOf("I", "W", "E") && source in setOf("APP", "BT", "SETTINGS"))
        val entry = DiagnosticText.format(LocalDateTime.now(), level, source, event, detail)
        val lines = if (file.exists()) file.readLines() else emptyList()
        if (lines.size < DiagnosticText.LIMIT) {
            file.appendText("$entry\n", Charsets.UTF_8)
        } else {
            // 上限を超えた場合は同じディレクトリ内で原子的に差し替える。
            val temp = File(file.parentFile, "${file.name}.tmp")
            try {
                temp.bufferedWriter().use { writer ->
                    DiagnosticText.trim(lines + entry).forEach { writer.appendLine(it) }
                }
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING)
            } finally {
                temp.delete()
            }
        }
        Unit
    }

    fun readLines(): List<String> = synchronized(lock) {
        if (file.exists()) DiagnosticText.trim(file.readLines()) else emptyList()
    }

    fun clear() = synchronized(lock) {
        Files.deleteIfExists(file.toPath())
        Files.deleteIfExists(File(file.parentFile, "${file.name}.tmp").toPath())
        Unit
    }

    fun size() = readLines().size

    private companion object {
        val lock = Any()
    }
}

internal val diagnosticWorker by lazy {
    // ホットリロード後に古いクラスローダーをスレッドが保持し続けないようにする。
    ThreadPoolExecutor(0, 1, 30L, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>(),
        java.util.concurrent.ThreadFactory { task -> Thread(task, "CodecDiagnostics").apply { isDaemon = true } })
}
