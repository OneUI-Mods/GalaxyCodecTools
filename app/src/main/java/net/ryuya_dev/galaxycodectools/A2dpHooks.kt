package net.ryuya_dev.galaxycodectools

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothCodecConfig
import android.bluetooth.BluetoothCodecStatus
import android.bluetooth.BluetoothCodecType
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import io.github.libxposed.api.XposedInterface.Chain
import java.lang.reflect.Method
import java.lang.reflect.Modifier

private typealias Config = BluetoothCodecConfig
private val fields = listOf("Sbc", "Aac", "Aptx", "AptxHd", "Ldac", "Opus", "Lhdcv5", "Ssc")
private const val LHDC_ID = 327307049727L

private const val SINK_ACTION = "com.samsung.bluetooth.btservice.action.ACTION_ENABLE_A2DP_SINK_SERVICE"
private const val SINK_EXTRA = "EXTRA.ENABLE.SERVICE"
private const val SINK_CLEANUP = "codec.A2dpSinkNativeInterface.cleanup"
private val requiredHooks = setOf(
    "codec.A2dpSinkNativeInterface.init",
    "codec.A2dpCodecConfig.assignCodecConfigPriorities",
    "codec.A2dpCodecConfig.assignOffloadCodecConfigPriorities",
    "codec.A2dpServiceHelper.processCodecConfigEvent",
    "codec.A2dpService.isOffloadSupportedCodec",
    "codec.A2dpService.isOffloadSupportedNextCodec",
    "codec.A2dpService.checkHqCodecState",
    "codec.A2dpNativeInterface.init",
    "codec.A2dpNativeInterface.getSupportedCodecTypes",
)

// 停止確認と自動停止抑止のフックは、該当メソッドが存在する機種のみで使う。
internal fun hooksReady(ids: Set<String>) = ids.containsAll(requiredHooks)

// 純正実装と同じ番号指定のビルダーを使用し、拡張型だけは元のオブジェクトを引き継ぐ。
@Suppress("DEPRECATION")
internal class A2dpHooks(
    private val module: HookEntry,
    val context: Context,
    val loader: ClassLoader,
    val bridge: NativeBridge,
    val digest: String,
    val epoch: Long,
    previous: Bundle?,
) {
    private val cache = DexFeatureCache(context, DexFeatureCache.BLUETOOTH)
    @Volatile private var bindings = emptyMap<A2dpTarget, A2dpBinding>()
    private val disabled = CodecSettings(masterEnabled = false)
    @Volatile private var settings = disabled
    @Volatile private var retired = false
    @Volatile private var properties = SnapdragonGuard.properties()
    @Volatile private var supported = previous?.getString("supportedCodecTypes").orEmpty()
    @Volatile private var priorities = previous?.getString("prioritiesSummary").orEmpty()
    @Volatile private var offloading = previous?.getString("offloadingSummary").orEmpty()
    @Volatile private var sinkMode = previous?.sinkMode()
    @Volatile private var sinkOpusBaseline = previous?.getLong("sinkOpusBaseline", -1L) ?: -1L
    @Volatile private var sinkAacBaseline = previous?.getLong("sinkAacBaseline", -1L) ?: -1L
    val ids = java.util.concurrent.CopyOnWriteArraySet<String>()
    val hookReady get() = hooksReady(ids)

    private val handler = Handler(Looper.getMainLooper())
    private var receiverRegistered = false
    private var requestedSinkCodecs: SinkCodecs? = null
    private var restartAt = 0L
    private val restartSink = Runnable { syncSink() }
    private val reportSink = Runnable { publish() }
    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) = syncSink()
    }
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            syncSink(state == BluetoothAdapter.STATE_ON)
        }
    }

    @Synchronized fun retire() {
        retired = true
        cache.retire()
        handler.removeCallbacksAndMessages(null)
        if (receiverRegistered) runCatching { context.unregisterReceiver(receiver) }
            .onFailure { Log.w(TAG, "unregisterReceiver", it) }
        runCatching { context.contentResolver.unregisterContentObserver(observer) }
            .onFailure { Log.w(TAG, "unregister", it) }
    }

    // 実行元は BLUETOOTH_CONNECT を持つ Bluetooth プロセス。
    @SuppressLint("MissingPermission")
    private fun adapterOn() =
        context.getSystemService(BluetoothManager::class.java)?.adapter?.state == BluetoothAdapter.STATE_ON

    private fun requestSink(enable: Boolean) {
        val intent = Intent(SINK_ACTION).setPackage("com.android.bluetooth").putExtra(SINK_EXTRA, enable)
        context.sendBroadcast(intent, Manifest.permission.BLUETOOTH_CONNECT)
        if (!enable && SINK_CLEANUP !in ids) sinkMode = null
    }

    @Synchronized private fun syncSink(adapterState: Boolean? = null) {
        if (retired) return
        handler.removeCallbacks(restartSink)
        runCatching {
            val on = adapterState ?: adapterOn()
            val next = readSettings()
            val action = InstantProfilePolicy.decide(next, on, requestedSinkCodecs,
                sinkMode == true, restartAt > SystemClock.uptimeMillis())
            if (!on || !next.sinkEnabled) restartAt = 0L
            if (!on) {
                requestedSinkCodecs = null
                sinkMode = false
            }
            // 送信前に必ずネイティブ設定を同期する。停止後も最新の設定を読み直す。
            val configured = refresh(next)
            when (action) {
                SinkAction.ENABLE -> if (configured) {
                    requestSink(true)
                    requestedSinkCodecs = next.sinkCodecs
                    restartAt = 0L
                }
                SinkAction.DISABLE, SinkAction.RESTART -> {
                    requestSink(false)
                    requestedSinkCodecs = null
                    if (action == SinkAction.RESTART) {
                        restartAt = SystemClock.uptimeMillis() + 1500L
                        handler.postAtTime(restartSink, restartAt)
                    }
                    refresh()
                }
                // 途中で設定が変わっても、停止からの待ち時間を短縮・延長しない。
                SinkAction.WAIT -> handler.postAtTime(restartSink, restartAt)
                SinkAction.NONE -> if (requestedSinkCodecs != null) requestedSinkCodecs = next.sinkCodecs
            }
        }.onFailure { Log.w(TAG, "InstantProfile", it) }
        publish()
    }

    private fun readSettings() = runCatching {
        properties = SnapdragonGuard.properties()
        if (SnapdragonGuard.supported(properties)) context.exchange("read")?.let(::settingsFrom) else null
    }.getOrNull() ?: disabled

    @Synchronized private fun refresh(initial: CodecSettings? = null): Boolean {
        if (retired) return false
        val next = initial ?: readSettings()
        runCatching { bridge.configure(next) }.onFailure {
            settings = disabled
            Log.w(TAG, "configure", it)
            return false
        }
        val status = bridge.status()
        // 認識できなかったネイティブ経路に Java 側から新しい設定を渡さない。
        settings = if (!status.contains("is_supported=1")) disabled else next.copy(
            unlockOpus = next.unlockOpus && status.contains("create_codec=1"),
            offloadAptxHd = next.offloadAptxHd && status.contains("update_hal=1"),
        )
        return true
    }

    fun snapshot() = Snapshot(
        nativeStatus = bridge.status(), supportedCodecTypes = supported,
        prioritiesSummary = priorities, offloadingSummary = offloading,
        hookReady = hookReady, snapdragonSupported = SnapdragonGuard.supported(properties),
        properties = properties.summary(), hooks = ids.joinToString(","), sinkMode = sinkMode,
        sinkOpusBaseline = sinkOpusBaseline, sinkAacBaseline = sinkAacBaseline,
    )

    fun publish() {
        if (!retired) context.exchange("report", snapshot().bundle())
    }

    private fun registerNative(
        owner: String, name: String, resultType: Class<*>, vararg args: Class<*>,
        namespace: String = "a2dp", sync: Boolean = false, before: ((Chain) -> Unit)? = null,
        after: (Chain, Any?) -> Any?,
    ) {
        val id = "codec.$owner.$name"
        runCatching {
            val method = loader.loadClass("com.android.bluetooth.$namespace.$owner").getDeclaredMethod(name, *args)
            check(method.returnType == resultType && !Modifier.isStatic(method.modifiers))
            register(id, method, sync, before, after)
        }.onFailure {
            if (it !is NoSuchMethodException || id != SINK_CLEANUP) Log.w(TAG, name, it)
        }
    }

    private fun register(
        id: String, method: Method, sync: Boolean = false, before: ((Chain) -> Unit)? = null,
        after: (Chain, Any?) -> Any? = { _, result -> result },
    ) {
        runCatching {
            module.hook(method).setId(id).intercept { chain ->
                if (sync && !retired) runCatching { refresh() }.onFailure { Log.w(TAG, "refresh", it) }
                if (before != null && !retired) runCatching { before(chain) }.onFailure { Log.w(TAG, id, it) }
                // 純正処理は一度だけ実行する。追加処理が失敗したら元の戻り値を維持する。
                val original = chain.proceed()
                if (retired) original else runCatching { after(chain, original) }
                    .onFailure { Log.w(TAG, id, it) }.getOrDefault(original)
            }
            ids.add(id)
        }.onFailure { Log.w(TAG, id, it) }
    }

    private fun registerSinkAutoOff(method: Method) {
        val id = A2dpTarget.AUTO_OFF.id
        runCatching {
            module.hook(method).setId(id).intercept { chain ->
                // 切断・再設定に伴う自動停止だけを抑止し、明示的な停止要求はそのまま届ける。
                if (InstantProfilePolicy.suppressAutoOff(settings, retired)) null else chain.proceed()
            }
            ids.add(id)
        }.onFailure {
            if (it !is ClassNotFoundException && it !is NoSuchMethodException) Log.w(TAG, id, it)
        }
    }

    @Synchronized private fun recordSink(running: Boolean) {
        if (retired) return
        sinkMode = running
        handler.removeCallbacks(reportSink)
        publish()
        // ネイティブの initSink は bt_main_thread で非同期に完了する。
        if (running) handler.postDelayed(reportSink, 400L)
    }

    @Synchronized fun install(initial: CodecSettings?, onReady: () -> Unit) {
        if (retired) return
        runCatching { refresh(initial) }.onFailure { Log.w(TAG, "refresh", it) }
        val array = Array<Config>::class.java
        val int = Integer.TYPE
        val resolver = A2dpSymbols(loader)
        val direct = A2dpTarget.entries.mapNotNull { target ->
            resolver.lookup(target)?.let { target to it }
        }.toMap()
        attach(direct)
        registerNative("A2dpSinkNativeInterface", "init", Void.TYPE, int, namespace = "a2dpsink",
            sync = true, before = {
                // 過去の初期化で蓄積したヒット数を今回の受信実績に含めない。
                val status = bridge.status()
                sinkOpusBaseline = sinkOpusHits(status)
                sinkAacBaseline = sinkAacHits(status)
            }) { _, result ->
            recordSink(true)
            result
        }
        registerNative("A2dpSinkNativeInterface", "cleanup", Void.TYPE, namespace = "a2dpsink") { _, result ->
            recordSink(false)
            result
        }
        registerNative("A2dpNativeInterface", "init", Void.TYPE, int, array, array, sync = true) { chain, result ->
            priorities = summarize(chain.args[1])
            offloading = summarize(chain.args[2])
            supported = ""
            val host = chain.thisObject!!
            runCatching { host.javaClass.getMethod("getSupportedCodecTypes").invoke(host) }
                .onSuccess { supported = types(it) }
            publish()
            result
        }
        registerNative("A2dpNativeInterface", "getSupportedCodecTypes", List::class.java, sync = true) { _, result ->
            supported = types(result)
            publish()
            result
        }
        runCatching { context.contentResolver.registerContentObserver(ConfigProvider.REFRESH, false, observer) }
            .onFailure { Log.w(TAG, "observer", it) }
        runCatching {
            val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            receiverRegistered = true
        }.onFailure { Log.w(TAG, "registerReceiver", it) }
        syncSink()
        if (hookReady) onReady()
        val missing = A2dpTarget.entries.toSet() - direct.keys
        if (missing.isEmpty()) return
        cache.resolve(
            restore = { resolver.restore(missing, it) },
            scan = { resolver.scan(missing, it) },
        ) { resolved ->
            synchronized(this) {
                if (retired) return@synchronized
                val ready = hookReady
                attach(resolved)
                publish()
                if (!ready && hookReady) onReady()
            }
        }
    }

    private fun attach(resolved: Map<A2dpTarget, A2dpBinding>) {
        bindings = bindings + resolved
        fun hook(target: A2dpTarget, sync: Boolean = false, after: (Chain, Any?) -> Any?) {
            val method = resolved[target]?.method ?: return
            register(target.id, method, sync, after = after)
        }
        resolved[A2dpTarget.AUTO_OFF]?.let { registerSinkAutoOff(it.method) }
        resolved[A2dpTarget.EVENT]?.let { registerCodecConfigEvent(it) }
        hook(A2dpTarget.PRIORITIES, sync = true) { chain, result ->
            val s = settings
            if (!s.masterEnabled) result else priorities(chain.thisObject!!, configs(result), s)
        }
        hook(A2dpTarget.OFFLOAD) { chain, result ->
            val s = settings
            if (!s.masterEnabled) result else offloading(chain.thisObject!!, configs(result), s)
        }
        hook(A2dpTarget.SUPPORTED) { chain, result ->
            val s = settings
            if (!s.masterEnabled) return@hook result
            val codecId = chain.args[0] as Int
            val activeIndex = if (codecId == CodecPolicy.CODEC_UNKNOWN) null
                else activeCodecIndex(chain.thisObject!!)
            CodecPolicy.isOffloadSupportedCodec(s, codecId, result as Boolean, activeIndex)
        }
        hook(A2dpTarget.NEXT) { chain, result ->
            val s = settings
            if (result == true || !s.masterEnabled || !(s.offloadAac || s.offloadLdac)) return@hook result
            val peer = chain.args[1] as Int
            val uhq = peer and CodecPolicy.SSC_UHQ != 0 && enabled(chain, 8)
            val ldac = peer and CodecPolicy.CODEC_LDAC != 0 && enabled(chain, 4)
            CodecPolicy.isOffloadSupportedNextCodec(s, false, peer, ldac, uhq)
        }
        hook(A2dpTarget.HQ) { chain, result ->
            val s = settings
            if (!s.masterEnabled || !s.offloadLdac) result
            else CodecPolicy.checkHqCodecState(s, result as Boolean, enabled(chain, 8))
        }
    }

    private fun registerCodecConfigEvent(binding: A2dpBinding) {
        val status = requireNotNull(binding.status)
        val value = requireNotNull(binding.value)
        // 純正処理が mCurCodecId に保存する前にイベントの ID を補正する。
        register(A2dpTarget.EVENT.id, binding.method, before = { chain ->
            if (!settings.masterEnabled) return@register
            val event = chain.args[0]
            val config = (status.get(event) as? BluetoothCodecStatus)?.codecConfig ?: return@register
            val raw = value.getInt(event)
            val normalized = CodecPolicy.normalizeBigDataCodecId(index(config), raw)
            if (raw != normalized) value.setInt(event, normalized)
        })
    }

    private fun activeCodecIndex(service: Any): Int? = runCatching {
        val device = bindings[A2dpTarget.ACTIVE]?.method?.invoke(service) as? BluetoothDevice
            ?: return@runCatching null
        val status = bindings[A2dpTarget.STATUS]?.method?.invoke(service, device) as? BluetoothCodecStatus
        status?.codecConfig?.let(::index)
    }.getOrNull()

    private fun enabled(chain: Chain, index: Int): Boolean {
        val method = requireNotNull(bindings[A2dpTarget.ENABLED]).method
        return method.invoke(chain.thisObject, chain.args[0], index) == 1
    }

    @Suppress("UNCHECKED_CAST")
    private fun configs(value: Any?): Array<Config?> {
        require(value is Array<*> && value.size == CodecPolicy.order.size && value.javaClass == Array<Config>::class.java)
        return value as Array<Config?>
    }

    private fun index(config: Config) =
        if (config.extendedCodecType?.codecId == LHDC_ID) 7 else config.codecType

    private fun build(index: Int, priority: Int, source: Config? = null): Config {
        val builder = BluetoothCodecConfig.Builder().setCodecPriority(priority)
        if (index == 7) {
            val type = requireNotNull(source?.extendedCodecType)
            require(type.codecId == LHDC_ID && type.codecName.equals("LHDCV5", true))
            builder.setExtendedCodecType(type)
        } else builder.setCodecType(index)
        if (source != null) {
            builder.setSampleRate(source.sampleRate).setBitsPerSample(source.bitsPerSample)
                .setChannelMode(source.channelMode).setCodecSpecific1(source.codecSpecific1)
                .setCodecSpecific2(source.codecSpecific2).setCodecSpecific3(source.codecSpecific3)
                .setCodecSpecific4(source.codecSpecific4)
        }
        if (index == 4) {
            // LDAC の既定値は 96 kHz (8)、32 bit (4)、STEREO (2)。
            builder.setSampleRate(BluetoothCodecConfig.SAMPLE_RATE_96000)
                .setBitsPerSample(BluetoothCodecConfig.BITS_PER_SAMPLE_32)
                .setChannelMode(BluetoothCodecConfig.CHANNEL_MODE_STEREO)
        }
        return builder.build().also { check(index(it) == index && it.codecPriority == priority) }
    }

    private fun field(host: Any, slot: Int) = runCatching {
        host.javaClass.getDeclaredField("mA2dpSourceCodecPriority${fields[slot]}")
            .takeIf { it.type == Integer.TYPE && !Modifier.isStatic(it.modifiers) }?.apply { isAccessible = true }
    }.getOrNull()

    private fun priorities(host: Any, original: Array<Config?>, s: CodecSettings): Array<Config?> {
        val result = original.copyOf()
        // 末尾は純正の SSC UHQ オブジェクトをそのまま保持する。
        require(original.last() != null)
        for (slot in fields.indices) {
            val type = CodecPolicy.order[slot]
            val source = requireNotNull(original[slot])
            require(index(source) == type)
            val priority = CodecPolicy.priority(s, type, source.codecPriority)
            if (source.codecPriority != priority || type == 4) result[slot] = build(type, priority, source)
        }
        // 全要素の構築が成功してから後続のオフロード設定用の値を同期する。
        for (slot in fields.indices) {
            runCatching { field(host, slot)?.setInt(host, result[slot]!!.codecPriority) }
                .onFailure { Log.w(TAG, fields[slot], it) }
        }
        return result
    }

    private fun offloading(host: Any, original: Array<Config?>, s: CodecSettings): Array<Config?> {
        val order = CodecPolicy.offloadOrder(s, original.map { it?.let(::index) })
        return original.copyOf().also { result ->
            for ((slot, type) in order.withIndex()) {
                if (type == null || original[slot] != null) continue
                val position = CodecPolicy.order.indexOf(type)
                val priority = field(host, position)?.getInt(host) ?: CodecPolicy.stock.getValue(type)
                result[slot] = build(type, CodecPolicy.priority(s, type, priority))
            }
        }
    }

    private fun summarize(value: Any?) = (value as? Array<*>)?.joinToString(",") {
        if (it is Config) "${index(it)}=${it.codecPriority}" else "-"
    }.orEmpty()

    private fun types(value: Any?) = (value as? List<*>)?.filterIsInstance<BluetoothCodecType>()
        ?.joinToString(",") { type ->
            val index = when (type.codecId) {
                BluetoothCodecType.CODEC_ID_SBC -> 0
                BluetoothCodecType.CODEC_ID_AAC -> 1
                BluetoothCodecType.CODEC_ID_APTX -> 2
                BluetoothCodecType.CODEC_ID_APTX_HD -> 3
                BluetoothCodecType.CODEC_ID_LDAC, BluetoothCodecType.CODEC_ID_SONY_LDAC -> 4
                BluetoothCodecType.CODEC_ID_OPUS -> 6
                LHDC_ID -> 7
                else -> when (type.codecName.uppercase().replace(" ", "")) {
                    "SSC", "SAMSUNGSCALABLE", "SAMSUNGSEAMLESS", "SAMSUNGSCALABLECODEC",
                    "SAMSUNGSEAMLESSCODEC", "SCALABLE" -> 8
                    "SSCUHQ", "SSC_UHQ" -> 9
                    else -> -1
                }
            }
            "$index=${type.codecName.replace(',', ' ')}"
        }.orEmpty()
}
