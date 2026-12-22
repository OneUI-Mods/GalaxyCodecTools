package net.ryuya_dev.galaxycodectools

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.luckypray.dexkit.DexKitBridge
import java.io.File
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** ホストの一世代につき機能ごとに一度だけ探索し、名前や記述子を永続化する。 */
internal class DexFeatureCache(
    private val context: Context,
    private val feature: String,
    private val onError: () -> Unit = {},
) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var retired = false
    private var worker: Thread? = null
    private val cleanup = AtomicReference<(() -> Unit)?>(null)

    // 探索結果の反映と世代交代が重なっても一度だけ旧ハンドルを解放する。
    private fun finish() {
        cleanup.getAndSet(null)?.invoke()
    }

    private fun postResult(action: () -> Unit) {
        val posted = main.post {
            try {
                if (!retired) action()
            } finally {
                finish()
            }
        }
        if (!posted) finish()
    }

    @Synchronized fun retire() {
        retired = true
        worker?.interrupt()
        main.removeCallbacksAndMessages(null)
        finish()
    }

    private fun hostKey(): String {
        val pkg = context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
        val info = context.applicationInfo
        val paths = listOf(requireNotNull(info.sourceDir)) + info.splitSourceDirs.orEmpty()
        val specs = paths.distinct().map { path ->
            val file = File(path)
            "$path:${file.length()}:${file.lastModified()}"
        }
        return buildKey(feature, SCHEMA_VERSION, BuildConfig.VERSION_CODE, Build.VERSION.SDK_INT,
            Build.FINGERPRINT, pkg.longVersionCode, pkg.lastUpdateTime, specs)
    }

    // 永続キャッシュの問い合わせもメインスレッドから外す。空の結果は探索済みの非対応版を表す。
    @Synchronized fun <T : Any> resolve(
        restore: (Map<String, String>) -> T?,
        standard: () -> T? = { null },
        scan: (DexKitBridge) -> Map<String, String>,
        onFinished: (matched: Boolean) -> Unit = {},
        onCleanup: () -> Unit = {},
        install: (T) -> Unit,
    ) {
        if (retired || worker != null) return onCleanup()
        cleanup.set(onCleanup)
        worker = thread(name = "CodecDex-$feature") {
            runCatching {
                val key = runCatching { hostKey() }.onFailure { context.hookError("key $feature", it) }.getOrNull()
                val request = Bundle().apply { putString(KEY, key) }
                val cached = if (key == null) null else context.exchange(METHOD_READ, request)
                    ?.getString(DATA)?.let(::decode)
                if (retired) return@thread
                val restored = cached?.bindings?.takeIf { it.isNotEmpty() }?.let {
                    runCatching { restore(it) }.getOrNull()
                }
                if (restored != null) {
                    context.diagnostic("DexKit", "$feature cache_hit")
                    Log.d(TAG, "DEXKIT_CACHE_HIT feature=$feature")
                    return@thread deliver(restored, install, onFinished)
                }
                val direct = standard()
                if (direct != null) {
                    context.diagnostic("symbols", "$feature standard")
                    return@thread deliver(direct, install, onFinished)
                }
                // 呼び出し元の探索は 0 件でも署名を持つ。署名のない空マップは再探索する。
                val isDeopt = feature == BLUETOOTH_DEOPT || feature == SETTINGS_DEOPT
                if (!isDeopt) context.diagnostic("symbols", "$feature standard_unmatched", "W")
                if (!isDeopt && cached != null && cached.bindings.isEmpty()) {
                    context.diagnostic("DexKit", "$feature cached_unmatched", "W")
                    Log.d(TAG, "DEXKIT_UNMATCHED feature=$feature cached=true")
                    return@thread deliver(null, install, onFinished)
                }
                if (retired) return@thread

                Log.i(TAG, "DEXKIT_SCAN feature=$feature")
                loadNative()
                if (retired) return@thread
                val apkPath = requireNotNull(context.applicationInfo.sourceDir)
                val names = DexKitBridge.create(apkPath).use { bridge ->
                    bridge.setThreadNum(2)
                    if (retired) return@thread
                    scan(bridge)
                }
                if (retired) return@thread
                val result = if (names.isEmpty()) null else requireNotNull(restore(names))
                if (key != null && !retired) {
                    request.putString(DATA, encode(Entry(names, System.currentTimeMillis())))
                    if (context.exchange(METHOD_WRITE, request) == null) Log.w(TAG, "cache write $feature")
                }
                if (result == null) {
                    context.diagnostic("DexKit", "$feature no_compatible_symbols", "W")
                    Log.i(TAG, "DEXKIT_UNMATCHED feature=$feature")
                } else {
                    context.diagnostic("DexKit", "$feature bindings=${names.size}")
                }
                deliver(result, install, onFinished)
            }.onFailure {
                if (!retired) {
                    context.diagnostic("DexKit", "$feature failed=${it.diagnosticSummary()}", "E")
                    hookWarning("DEXKIT_FAILED feature=$feature", it)
                    postResult(onError)
                }
            }
        }
    }

    @Synchronized private fun <T : Any> deliver(
        result: T?, install: (T) -> Unit, onFinished: (Boolean) -> Unit,
    ) {
        if (!retired) postResult {
            runCatching {
                if (result != null) install(result)
                if (!retired) onFinished(result != null)
            }.onFailure {
                context.diagnostic("install", "$feature failed=${it.diagnosticSummary()}", "E")
                hookWarning("install $feature", it)
                if (!retired) onError()
            }
        }
    }

    internal data class Entry(val bindings: Map<String, String>, val updatedAt: Long)

    companion object {
        const val METHOD_READ = "dexkit_cache_read"
        const val METHOD_WRITE = "dexkit_cache_write"
        const val KEY = "key"
        const val DATA = "data"
        const val SETTINGS = "settings_dialog"
        const val BLUETOOTH = "bluetooth_a2dp"
        const val BLUETOOTH_DEOPT = "bluetooth_deopt"
        const val SETTINGS_DEOPT = "settings_deopt"
        private const val SCHEMA_VERSION = 1
        private const val MAX_ENTRIES = 32
        @Volatile private var moduleInfo: ApplicationInfo? = null
        private var loaded = false

        fun configureModule(info: ApplicationInfo) {
            moduleInfo = info
        }

        @Synchronized private fun loadNative() {
            if (loaded) return
            val info = requireNotNull(moduleInfo)
            val extracted = File(info.nativeLibraryDir, "libdexkit.so")
            System.load(if (extracted.isFile) extracted.absolutePath else "${info.sourceDir}!/lib/arm64-v8a/libdexkit.so")
            loaded = true
        }

        fun buildKey(
            feature: String, schemaVersion: Int, moduleVersion: Int, sdkInt: Int, fingerprint: String,
            hostVersionCode: Long, hostLastUpdateTime: Long, apkSpecs: List<String>,
        ): String = "$feature|$schemaVersion|$moduleVersion|$sdkInt|$fingerprint|$hostVersionCode|" +
            "$hostLastUpdateTime|${apkSpecs.sorted().joinToString(",")}"

        // 区切り文字を含むシンボルも往復できるよう、各要素を個別に符号化する。
        fun encode(entry: Entry): String = buildString {
            val encoder = Base64.getEncoder().withoutPadding()
            append(entry.updatedAt).append('|').append(entry.bindings.size)
            for ((key, value) in entry.bindings) {
                append('|').append(encoder.encodeToString(key.toByteArray()))
                append('|').append(encoder.encodeToString(value.toByteArray()))
            }
        }

        fun decode(raw: String): Entry? = runCatching {
            val parts = raw.split('|')
            val time = parts[0].toLong()
            val count = parts[1].toInt()
            require(time >= 0 && count in 0..128 && parts.size == count * 2 + 2)
            fun part(index: Int) = Base64.getDecoder().decode(parts[index]).decodeToString(throwOnInvalidSequence = true)
            val names = mutableMapOf<String, String>()
            repeat(count) {
                val key = part(2 + 2 * it)
                val value = part(3 + 2 * it)
                require(key.isNotEmpty() && value.isNotEmpty() && names.put(key, value) == null)
            }
            Entry(names, time)
        }.getOrNull()

        fun selectEvictionKeys(existing: Map<String, Long>, incoming: String): List<String> {
            val prefix = incoming.substringBefore('|') + "|"
            val (stale, others) = existing.keys.filter { it != incoming }.partition { it.startsWith(prefix) }
            val overflow = (others.size + 1 - MAX_ENTRIES).coerceAtLeast(0)
            return stale + others.sortedWith(compareBy<String> { existing[it] }.thenBy { it }).take(overflow)
        }
    }
}
