package net.ryuya_dev.galaxycodectools

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.Bundle
import android.os.Handler
import io.github.libxposed.api.XposedInterface.Chain
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicLong

private const val HFP_PACKAGE = "com.android.bluetooth.hfp."

internal fun headsetHookStatus(installed: Int, hasVirtualCall: Boolean): String = when (installed) {
    0 -> "unmatched"
    (if (hasVirtualCall) 7 else 6) -> "installed"
    else -> "partial"
}

// サービスが通話状態を内部のシステム連携クラスに委ねる機種でも、両方の状態を確認する。
internal fun isRealCallActive(service: Any?): Boolean {
    fun state(name: String) = service.profileCall(name) ?: service.profileField("mSystemInterface").profileCall(name)
    return state("isInCall") != false || state("isRinging") != false
}

internal fun stopVirtualCallIfNeeded(service: Any, stillEnabled: () -> Boolean) {
    // 仮想通話も純正の通話数に含まれる。実通話の開始時は純正側が先に仮想通話を終了する。
    if (service.profileCall("isVirtualCallStarted") != true || !stillEnabled()) return
    service.javaClass.profileMethod("stopScoUsingVirtualVoiceCall").invoke(service)
}

// ヘッドセットから開始した音声認識は、アプリの応答待ちでも停止できる。
internal fun stopVoiceRecognitionIfNeeded(service: Any, stillEnabled: () -> Boolean) {
    val started = service.profileCall("isVoiceRecognitionStarted") ?: service.profileField("mVoiceRecognitionStarted")
    val pending = service.profileField("mVoiceRecognitionTimeoutEvent")
    if (started != true && pending == null) return
    val device = pending.profileField("mVoiceRecognitionDevice") ?: service.profileCall("getActiveDevice")
        ?: service.profileField("mActiveDevice") ?: return
    if (isRealCallActive(service) || !stillEnabled()) return
    val stop = if (started == true) "stopVoiceRecognition" else "stopVoiceRecognitionByHeadset"
    service.javaClass.profileMethod(stop, device.javaClass).invoke(service, device)
}

// Samsung では機器の後に文字列を取る。引数の少ない順に並べ、登録時の識別子を安定させる。
internal fun voiceRecognitionMethods(service: Class<*>?): List<Method> = runCatching {
    service?.declaredMethods.orEmpty().filter {
        it.name == "startVoiceRecognition" && it.returnType == java.lang.Boolean.TYPE &&
            !Modifier.isStatic(it.modifiers) && it.parameterTypes.firstOrNull() == BluetoothDevice::class.java
    }.sortedWith(compareBy<Method> { it.parameterCount }.thenBy { method ->
        method.parameterTypes.joinToString { it.name }
    })
}.getOrDefault(emptyList())

internal fun <D : Any> aptxVoiceTargets(connected: Set<D>, active: D?, enabled: Boolean): Set<D?> {
    val targets = connected + listOfNotNull(active)
    // 切断後もネイティブ側に有効状態が残るため、解除時だけ機器を指定せずに反映する。
    return if (!enabled && targets.isEmpty()) setOf(null) else targets
}

// 内部クラスに解決できない型が含まれていても、取得できた呼び出し元は処理する。
internal fun headsetCallers(
    service: Class<*>?, machine: Class<*>?, loader: ClassLoader? = service?.classLoader,
): List<Executable> = buildList {
    fun executables(owner: Class<*>) = runCatching { InlineDeoptimizer.classExecutables(owner) }
        .getOrDefault(emptyList())
    if (service != null) {
        executables(service).filterTo(this) {
            it is Constructor<*> || it.name == "startVoiceRecognition" || it.name == "startVoiceRecognitionByHeadset" ||
                it.name == "startScoUsingVirtualVoiceCall"
        }
        // ヘッドセットの Binder がサービスを直接呼び出す経路も対象にする。
        runCatching { service.declaredClasses }.getOrNull()?.forEach { nested ->
            executables(nested).filterTo(this) {
                it.name == "startScoUsingVirtualVoiceCall" || it.name == "startVoiceRecognition"
            }
        }
    }
    runCatching { loader?.loadClass("${HFP_PACKAGE}HeadsetServiceBinder") }.getOrNull()?.let { binder ->
        executables(binder).filterTo(this) { it is Method }
    }
    if (machine != null) {
        addAll(executables(machine))
        runCatching { machine.declaredClasses }.getOrNull()?.forEach { addAll(executables(it)) }
    }
}

internal class HeadsetHooks(
    private val context: Context,
    private val loader: ClassLoader,
    private val handler: Handler,
    previous: Bundle?,
    private val publish: () -> Unit,
) {
    private val ownCall = ThreadLocal<Boolean>()
    @Volatile private var settings = CodecSettings(masterEnabled = false)
    @Volatile private var retired = false
    @Volatile private var status = "unmatched"
    @Volatile private var activeSwb = previous?.getString("activeSwb")
    @Volatile private var lc3SupportedCount = previous?.getInt("lc3SupportedCount") ?: 0
    @Volatile private var appliedLc3 = previous?.getBoolean("appliedLc3") == true
    private val lc3Overrides = Lc3Overrides<BluetoothDevice>(buildMap {
        val devices = previous?.getParcelableArrayList("lc3Devices", BluetoothDevice::class.java)
        val originals = previous?.getIntArray("lc3Originals")
        if (devices != null && originals != null && originals.size == devices.size) {
            devices.forEachIndexed { index, device -> put(device, originals[index]) }
        }
    })
    @Volatile private var lc3Pending = previous?.getBoolean("lc3Pending") == true
    @Volatile private var hasSettings = false
    @Volatile private var appliedAptx = previous?.getBoolean("appliedAptx") == true
    private val voipScoBlocked = AtomicLong(previous?.getLong("voipScoBlocked") ?: 0L)
    private val voiceBlocked = AtomicLong(previous?.getLong("voiceBlocked") ?: 0L)
    private var installed = false

    fun stateSummary(): String {
        val current = settings
        return HeadsetPolicy.formatStateSummary(status, current.hfpLc3SwbActive, current.hfpAptxVoiceActive,
            activeSwb, lc3SupportedCount, current.keepHighQualityInVoipActive, voipScoBlocked.get(),
            current.disableBluetoothMicActive, voiceBlocked.get())
    }

    @Synchronized fun reloadState() = Bundle().apply {
        val changes = lc3Overrides.snapshot()
        putParcelableArrayList("lc3Devices", ArrayList(changes.keys))
        putIntArray("lc3Originals", changes.values.toIntArray())
        putBoolean("lc3Pending", lc3Pending)
        putString("activeSwb", activeSwb)
        putInt("lc3SupportedCount", lc3SupportedCount)
        putBoolean("appliedLc3", appliedLc3)
        putBoolean("appliedAptx", appliedAptx)
        putLong("voipScoBlocked", voipScoBlocked.get())
        putLong("voiceBlocked", voiceBlocked.get())
    }

    fun retire() {
        retired = true
    }

    private fun guarded(event: String, action: () -> Unit) {
        runCatching(action).onFailure { context.hookError("hfp.$event", it) }
    }

    // フック内で純正サービスのロックを取り直さず、接続状況の読み取りと反映を直列化する。
    private fun post(event: String, action: () -> Unit = {}) {
        if (retired) return
        guarded(event) {
            handler.post {
                if (!retired) {
                    guarded(event, action)
                    if (!retired) guarded("report", publish)
                }
            }
        }
    }

    fun apply(newSettings: CodecSettings) {
        val old = settings
        val first = !hasSettings
        settings = newSettings
        hasSettings = true
        val micDisabled = !old.disableBluetoothMicActive && newSettings.disableBluetoothMicActive
        if (micDisabled || (!old.keepHighQualityInVoipActive && newSettings.keepHighQualityInVoipActive)) {
            post("stopSco") {
                val service = loader.profileService("hfp.HeadsetService", "getHeadsetService", "getHeadsetService")
                    ?: return@post
                guarded("stopVirtualCall") {
                    stopVirtualCallIfNeeded(service) {
                        val current = settings
                        !retired && (current.keepHighQualityInVoipActive || current.disableBluetoothMicActive)
                    }
                }
                if (micDisabled) stopVoiceRecognitionIfNeeded(service) { !retired && settings.disableBluetoothMicActive }
            }
        }
        if (installed && (first || lc3Pending || old.hfpLc3SwbActive != newSettings.hfpLc3SwbActive ||
                old.hfpAptxVoiceActive != newSettings.hfpAptxVoiceActive)) {
            val aptxTurnedOff = old.hfpAptxVoiceActive && !newSettings.hfpAptxVoiceActive
            post("apply") { sync(reapply = false, aptxTurnedOff = aptxTurnedOff) }
        }
    }

    fun devicesChanged(connected: Boolean) = post("devices") { sync(reapply = connected) }

    fun bluetoothOff() = post("off") {
        activeSwb = null
        lc3SupportedCount = 0
    }

    private fun lc3Value(service: Any, device: BluetoothDevice, method: String): Any? = runCatching {
        service.javaClass.profileMethod(method, BluetoothDevice::class.java, Integer.TYPE)
            .invoke(service, device, HeadsetPolicy.SCO_CODEC_LC3_SWB)
    }.onFailure { context.hookError("hfp.$method", it) }.getOrNull()

    private fun setLc3(service: Any, device: BluetoothDevice, enable: Boolean): Boolean {
        if (retired) return false
        val setter = runCatching {
            service.javaClass.profileMethod("setScoCodecEnabled", BluetoothDevice::class.java,
                java.lang.Boolean.TYPE, Integer.TYPE)
        }.getOrNull()
        if (setter != null) {
            return setter.invoke(service, device, enable, HeadsetPolicy.SCO_CODEC_LC3_SWB) != false
        }
        val machine = service.profileCall("getStateMachine", device)
            ?: (service.profileField("mStateMachines") as? Map<*, *>)?.get(device) ?: return false
        return machine.javaClass.profileMethod("setSwbCodecEnabled", java.lang.Boolean.TYPE).invoke(machine, enable) != false
    }

    @Synchronized private fun sync(reapply: Boolean, aptxTurnedOff: Boolean = false) {
        if (retired || !hasSettings) return
        val service = loader.profileService("hfp.HeadsetService", "getHeadsetService", "getHeadsetService")
        if (service == null) {
            activeSwb = null
            lc3SupportedCount = 0
            return
        }
        val devices = service.profileCall("getConnectedDevices") as? Collection<*>
        val connected = devices.orEmpty().filterIsInstance<BluetoothDevice>().toSet()
        var resolved = devices != null
        val supported = connected.filter {
            val available = lc3Value(service, it, "isCodecSupported") as? Boolean
            if (available == null) resolved = false
            available == true
        }
        lc3SupportedCount = supported.size
        if (connected.isEmpty()) activeSwb = null
        val current = settings
        val lc3 = current.hfpLc3SwbActive
        val aptx = current.hfpAptxVoiceActive
        // 初回に両設定がオフなら純正値を維持する。ホット更新前の有効化も解除対象に含める。
        val updateLc3 = lc3Pending || lc3 != appliedLc3 || (reapply && lc3) || (!lc3 && lc3Overrides.hasChanges())
        val updateAptx = aptx != appliedAptx || (reapply && aptx) || (aptxTurnedOff && !aptx)
        if (retired || (!updateLc3 && !updateAptx)) return
        ownCall.set(true)
        try {
            if (updateAptx) {
                guarded("aptxField") {
                    service.javaClass.getDeclaredField("mIsAptXSwbEnabled").apply { isAccessible = true }
                        .set(service, aptx)
                }
                val active = service.profileCall("getActiveDevice") as? BluetoothDevice
                for (device in aptxVoiceTargets(connected, active, aptx)) {
                    if (retired) return
                    guarded("aptx") {
                        service.javaClass.profileMethod("enableSwbCodec", Integer.TYPE, java.lang.Boolean.TYPE,
                            BluetoothDevice::class.java).invoke(service, HeadsetPolicy.SWB_CODEC_APTX, aptx, device)
                    }
                }
                appliedAptx = aptx
            }
            if (updateLc3) {
                // ownCall の間は取得・設定フックを通過させ、補正前の純正値を読み取る。
                val complete = lc3Overrides.sync(lc3, supported,
                    read = { lc3Value(service, it, "getScoCodecEnabled") as? Int },
                    write = { device, enabled ->
                        runCatching { setLc3(service, device, enabled) }
                            .onFailure { context.hookError("hfp.lc3", it) }.getOrDefault(false)
                    })
                lc3Pending = !complete || (lc3 && !resolved)
                if (!lc3Pending) appliedLc3 = lc3
            }
        } finally {
            ownCall.remove()
        }
    }

    fun install(
        register: (String, Method, (Chain) -> Any?) -> Boolean,
        deoptimize: (String, List<Executable>) -> Unit,
    ) {
        fun load(name: String) = runCatching { loader.loadClass(HFP_PACKAGE + name) }.getOrNull()
        val service = load("HeadsetService")
        val machine = load("HeadsetStateMachine")
        val device = BluetoothDevice::class.java
        val bool = java.lang.Boolean.TYPE
        val int = Integer.TYPE
        var count = 0
        var hasVirtualCall = false
        fun optional(
            owner: Class<*>?, name: String, result: Class<*>?, vararg params: Class<*>, intercept: (Chain) -> Any?,
        ) {
            val method = runCatching { owner?.getDeclaredMethod(name, *params) }.getOrNull() ?: return
            guarded(name) {
                if (name == "startScoUsingVirtualVoiceCall") hasVirtualCall = true
                if (result != null && method.returnType != result) return@guarded
                if (register("hfp.${method.declaringClass.simpleName}.$name", method, intercept)) count++
            }
        }
        fun Chain.enableAt(index: Int): Any? = proceed(args.toTypedArray().apply { this[index] = true })
        fun bypass() = retired || ownCall.get() == true

        optional(service, "startScoUsingVirtualVoiceCall", bool) { chain ->
            val current = settings
            if (retired || (!current.keepHighQualityInVoipActive && !current.disableBluetoothMicActive))
                return@optional chain.proceed()
            val realCall = isRealCallActive(chain.thisObject)
            val latest = settings
            if (!retired && HeadsetPolicy.shouldBlockVirtualVoiceCall(latest.keepHighQualityInVoipActive,
                    latest.disableBluetoothMicActive, realCall)) {
                voipScoBlocked.incrementAndGet()
                post("voipScoBlocked")
                false
            } else chain.proceed()
        }
        optional(service, "getScoCodecEnabled", int, device, int) { chain ->
            val original = chain.proceed()
            val codec = chain.args.getOrNull(1) as? Int
            if (bypass() || original !is Int || codec == null) original
            else HeadsetPolicy.overrideScoCodecEnabled(settings.hfpLc3SwbActive, codec, original)
        }
        optional(service, "setScoCodecEnabled", null, device, bool, int) { chain ->
            val codec = chain.args.getOrNull(2) as? Int
            val enable = chain.args.getOrNull(1) as? Boolean
            val target = chain.args.firstOrNull() as? BluetoothDevice
            if (bypass() || target == null || codec == null || enable == null ||
                !HeadsetPolicy.shouldBlockScoCodecDisable(settings.hfpLc3SwbActive, codec, enable))
                return@optional chain.proceed()
            if (lc3Overrides.owns(target)) chain.enableAt(1)
            else chain.proceed().also { devicesChanged(connected = true) }
        }
        optional(service, "isAptXSwbEnabled", bool) { chain ->
            if (!retired && settings.hfpAptxVoiceActive) true else chain.proceed()
        }
        optional(service, "enableSwbCodec", null, int, bool, device) { chain ->
            val codec = chain.args.getOrNull(0) as? Int
            val enable = chain.args.getOrNull(1) as? Boolean
            if (!bypass() && codec != null && enable != null &&
                HeadsetPolicy.overrideAptxSwbEnable(settings.hfpAptxVoiceActive, codec, enable) != enable) chain.enableAt(1)
            else chain.proceed()
        }
        optional(machine, "setSwbCodecEnabled", null, bool) { chain ->
            if (bypass() || !settings.hfpLc3SwbActive || chain.args.firstOrNull() != false)
                return@optional chain.proceed()
            val target = chain.thisObject.profileField("mDevice") as? BluetoothDevice
            if (target != null && lc3Overrides.owns(target)) chain.enableAt(0) else chain.proceed()
        }
        optional(machine, "processSWBEvent", null, int, int) { chain ->
            val result = chain.proceed()
            if (!retired) guarded("event") {
                val codec = chain.args[0] as? Int ?: return@guarded
                val config = chain.args[1] as? Int ?: return@guarded
                val observed = HeadsetPolicy.swbEvent(codec, config) ?: return@guarded
                post("event") { activeSwb = observed }
            }
            result
        }
        // 音声認識の入口は機種によって存在しないため、既存フックの稼働判定には含めない。
        status = headsetHookStatus(count, hasVirtualCall)
        val interceptRecognition: (Chain) -> Any? = { chain ->
            if (!retired && HeadsetPolicy.shouldBlockVoiceRecognition(settings.disableBluetoothMicActive)) {
                voiceBlocked.incrementAndGet()
                post("voiceBlocked")
                false
            } else chain.proceed()
        }
        voiceRecognitionMethods(service).forEachIndexed { index, method ->
            val suffix = if (index == 0) "" else ".overload$index"
            guarded(method.name) {
                val id = "hfp.${method.declaringClass.simpleName}.${method.name}$suffix"
                if (register(id, method, interceptRecognition)) count++
            }
        }
        optional(service, "startVoiceRecognitionByHeadset", bool, device, intercept = interceptRecognition)
        if (count > 0) guarded("deopt") { deoptimize("deopt.hfp", headsetCallers(service, machine, loader)) }
        installed = true
        post("install") { sync(reapply = true) }
    }
}
