package net.ryuya_dev.galaxycodectools

import android.bluetooth.BluetoothCodecConfig
import android.bluetooth.BluetoothCodecStatus
import android.bluetooth.BluetoothDevice
import android.os.Handler
import org.luckypray.dexkit.DexKitBridge
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

private const val CONFIG = "A2dpCodecConfig"
private const val ADAPTER = "com.android.bluetooth.btservice.AdapterService"
private const val SERVICE = "A2dpService"
private const val MACHINE = "com.android.bluetooth.a2dp.A2dpStateMachine"
private const val NATIVE_INTERFACE = "com.android.bluetooth.a2dp.A2dpNativeInterface"
private const val EVENT_TYPE = "com.android.bluetooth.a2dp.A2dpStackEvent"

internal enum class A2dpTarget(
    val owner: String, val methodName: String, val result: Class<*>, vararg val args: Class<*>,
) {
    PRIORITIES(CONFIG, "assignCodecConfigPriorities", Array<BluetoothCodecConfig>::class.java),
    OFFLOAD(CONFIG, "assignOffloadCodecConfigPriorities", Array<BluetoothCodecConfig>::class.java),
    EVENT("A2dpServiceHelper", "processCodecConfigEvent", Void.TYPE),
    AUTO_OFF("A2dpSinkServiceHelper", "sendIntentSinkServiceOff", Void.TYPE),
    SUPPORTED(SERVICE, "isOffloadSupportedCodec", java.lang.Boolean.TYPE, Integer.TYPE),
    NEXT(SERVICE, "isOffloadSupportedNextCodec", java.lang.Boolean.TYPE, BluetoothDevice::class.java, Integer.TYPE),
    HQ(SERVICE, "checkHqCodecState", java.lang.Boolean.TYPE, BluetoothDevice::class.java),
    ACTIVE(SERVICE, "getActiveDevice", BluetoothDevice::class.java),
    STATUS(SERVICE, "getCodecStatus", BluetoothCodecStatus::class.java, BluetoothDevice::class.java),
    ENABLED(SERVICE, "getCodecEnabled", Integer.TYPE, BluetoothDevice::class.java, Integer.TYPE);

    val id get() = "codec.$owner.$methodName"
    val className get() = "com.android.bluetooth." + (if (this == AUTO_OFF) "a2dpsink." else "a2dp.") + owner

    fun matches(method: Method): Boolean {
        if (Modifier.isStatic(method.modifiers) || Modifier.isAbstract(method.modifiers) ||
            method.returnType != result) return false
        if (this != EVENT) return method.parameterTypes.contentEquals(args)
        val event = method.parameterTypes.singleOrNull() ?: return false
        return event.declaredFields.any { it.type == BluetoothCodecStatus::class.java && !Modifier.isStatic(it.modifiers) }
    }
}

internal class A2dpBinding(val method: Method, val status: Field? = null, val value: Field? = null)

/** 起動中に直接登録できたフックを維持し、残りだけを一つのブリッジで解決する。 */
internal class A2dpSymbols(private val loader: ClassLoader) {
    // 要求フックは名前と引数が一致した場合に限り、探索やキャッシュには含めない。
    fun codecPreference(): Method? = runCatching {
        loader.loadClass(A2dpTarget.STATUS.className).getDeclaredMethod(
            "setCodecConfigPreference", BluetoothDevice::class.java, BluetoothCodecConfig::class.java,
        ).takeUnless { Modifier.isStatic(it.modifiers) || Modifier.isAbstract(it.modifiers) || it.isBridge }
    }.getOrNull()

    // サービス側が同一コーデックの再設定を省略する場合も、純正の送信インターフェースを使う。
    fun nativeCodecPreference(): Method? {
        for (type in listOf(Array<BluetoothCodecConfig>::class.java, BluetoothCodecConfig::class.java)) {
            for (result in listOf(java.lang.Boolean.TYPE, Void.TYPE)) {
                optionalMethod(NATIVE_INTERFACE, "setCodecConfigPreference", result, BluetoothDevice::class.java, type)
                    ?.let { return it }
            }
        }
        return null
    }

    fun peerSupportedCodec(): Method? = runCatching {
        loader.loadClass(A2dpTarget.STATUS.className).getDeclaredMethod(
            "isPeerSupportedCodec", BluetoothDevice::class.java, Integer.TYPE,
        ).takeIf {
            it.returnType == java.lang.Boolean.TYPE && !Modifier.isStatic(it.modifiers) &&
                !Modifier.isAbstract(it.modifiers) && !it.isBridge
        }
    }.getOrNull()

    private fun optionalMethod(
        owner: String, name: String, result: Class<*>?, vararg args: Class<*>, static: Boolean = false,
    ): Method? = runCatching {
        val host = loader.loadClass(owner)
        host.getDeclaredMethod(name, *args).takeIf {
            it.returnType == (result ?: host) && Modifier.isStatic(it.modifiers) == static &&
                !Modifier.isAbstract(it.modifiers) && !it.isBridge
        }?.apply { isAccessible = true }
    }.getOrNull()

    fun allowLowLatencyAudio() = optionalMethod(ADAPTER, "allowLowLatencyAudio",
        java.lang.Boolean.TYPE, java.lang.Boolean.TYPE, BluetoothDevice::class.java)

    fun setReconfigA2dp(): Method? =
        optionalMethod(A2dpTarget.EVENT.className, "setReconfigA2dp", Void.TYPE, Integer.TYPE)

    fun setReconfigA2dpCallers(): List<Executable> =
        load(A2dpTarget.EVENT.className)?.instanceMethods { it.name == "updateBtDevToAudio" }.orEmpty()

    fun notifyHalSwitchInAdvance() = optionalMethod(A2dpTarget.EVENT.className, "notifyHalSwitchInAdvance",
        Void.TYPE, BluetoothDevice::class.java, java.lang.Boolean.TYPE, BluetoothCodecStatus::class.java)

    fun notifyHalSwitchInAdvanceCallers(): List<Executable> =
        load(A2dpTarget.STATUS.className)?.instanceMethods { it.name == "setActiveDevice" }.orEmpty()

    fun stateMachineCodecConfigEvent() = optionalMethod(MACHINE, "processCodecConfigEvent",
        Void.TYPE, BluetoothCodecStatus::class.java, Integer.TYPE, Integer.TYPE)

    fun stateMachineCodecConfigEventCallers(): List<Executable> {
        val states = runCatching { load(MACHINE)?.declaredClasses }.getOrNull().orEmpty().toMutableSet()
        // 内部クラスの列挙ができない版でも、既知の状態は個別に探す。
        for (name in listOf("Connected", "Connecting", "Disconnecting", "Disconnected"))
            load("$MACHINE\$$name")?.let(states::add)
        return states.flatMap { state -> state.instanceMethods { it.name == "processMessage" } }
    }

    fun nativeSetOffloadMode() =
        optionalMethod(NATIVE_INTERFACE, "setOffloadMode", java.lang.Boolean.TYPE, Integer.TYPE)
            ?: optionalMethod(NATIVE_INTERFACE, "setOffloadMode", Void.TYPE, Integer.TYPE)

    fun updateOptionalCodecsSupport() = optionalMethod(A2dpTarget.STATUS.className,
        "updateOptionalCodecsSupport", Void.TYPE, BluetoothDevice::class.java)

    fun enableOptionalCodecs() = optionalMethod(A2dpTarget.STATUS.className,
        "enableOptionalCodecs", Void.TYPE, BluetoothDevice::class.java)

    fun optionalCodecCallers(): List<Executable> = buildList {
        addAll(load(MACHINE)?.instanceMethods { it.name == "processCodecConfigEvent" }.orEmpty())
        addAll(load("$MACHINE\$Connected")?.instanceMethods { it.name == "enter" && it.parameterCount == 0 }.orEmpty())
        addAll(load(A2dpTarget.STATUS.className)?.instanceMethods {
            it.name == "updateOptionalCodecsSupport" || it.name == "connectionStateChanged"
        }.orEmpty())
        addAll(load("com.android.bluetooth.a2dp.A2dpServiceBinder")
            ?.instanceMethods { it.name == "enableOptionalCodecs" }.orEmpty())
    }

    fun updateLowLatencyAudioSupportCallers(): List<Executable> = listOfNotNull(optionalMethod(
        A2dpTarget.STATUS.className, "updateLowLatencyAudioSupport", Void.TYPE, BluetoothDevice::class.java))

    fun getAdapterService(service: Any? = null, helper: Any? = null): Any? =
        helper.profileField("mAdapterService") ?: service.profileCall("getAdapterService")
            ?: service.profileField("mAdapterService")
            ?: loader.adapterService()

    fun currentPeerCodec() = optionalMethod(A2dpTarget.STATUS.className, "isCurrentPeerCodec",
        java.lang.Boolean.TYPE, BluetoothDevice::class.java, Integer.TYPE, BluetoothCodecConfig::class.java)
        ?: optionalMethod(A2dpTarget.STATUS.className, "isCurrentPeerCodec",
            java.lang.Boolean.TYPE, BluetoothDevice::class.java, Integer.TYPE)

    fun currentPeerCodecCallers(): List<Executable> = listOfNotNull(codecPreference())

    fun supportCodec() = optionalMethod(A2dpTarget.STATUS.className, "getSupportCodec",
        Integer.TYPE, BluetoothDevice::class.java, Integer.TYPE)

    fun sameCodecSpecificParameters() = optionalMethod("android.bluetooth.BluetoothCodecConfig",
        "sameCodecSpecificParameters", java.lang.Boolean.TYPE, BluetoothCodecConfig::class.java)

    fun similarCodecFeedingParameters() = optionalMethod("android.bluetooth.BluetoothCodecConfig",
        "similarCodecFeedingParameters", java.lang.Boolean.TYPE, BluetoothCodecConfig::class.java)

    fun codecTypeCreateFromType() = optionalMethod("android.bluetooth.BluetoothCodecType",
        "createFromType", null, Integer.TYPE, static = true)

    fun codecTypeCreateFromId() = optionalMethod("android.bluetooth.BluetoothCodecType",
        "createFromId", null, java.lang.Long.TYPE, static = true)

    fun codecTypeCallers(): List<Executable> = listOfNotNull(optionalMethod(
        "android.bluetooth.BluetoothCodecConfig\$Builder", "setCodecType", null, Integer.TYPE))

    fun peerSupportedCodecCallers(): List<Executable> = listOfNotNull(codecPreference())

    fun codecPreferenceCallers(): List<Executable> =
        load("com.android.bluetooth.a2dp.A2dpServiceBinder")
            ?.instanceMethods { it.name == "setCodecConfigPreference" }.orEmpty()

    // init の整数やフラグ引数は世代ごとに位置が変わる。構成配列の出現順だけを使う。
    fun nativeMethods(owner: String, name: String): List<Method> = runCatching {
        val namespace = if (owner == "A2dpSinkNativeInterface") "a2dpsink" else "a2dp"
        loader.loadClass("com.android.bluetooth.$namespace.$owner").declaredMethods.filter { method ->
            method.name == name && !Modifier.isStatic(method.modifiers) &&
                !Modifier.isAbstract(method.modifiers) && !method.isBridge && when (name) {
                    "getSupportedCodecTypes" -> method.parameterCount == 0 &&
                        Collection::class.java.isAssignableFrom(method.returnType)
                    "init" -> owner == "A2dpSinkNativeInterface" || configPositions(method).size == 2
                    "cleanup" -> method.parameterCount == 0
                    else -> false
                }
        }.sortedBy { it.parameterTypes.joinToString { type -> type.name } }
    }.getOrDefault(emptyList())

    private fun load(name: String) = runCatching { loader.loadClass(name) }.getOrNull()

    private fun Class<*>.instanceMethods(matches: (Method) -> Boolean): List<Method> =
        runCatching { declaredMethods }.getOrNull().orEmpty().filter { method ->
            runCatching {
                !Modifier.isStatic(method.modifiers) && !Modifier.isAbstract(method.modifiers) &&
                    !method.isBridge && matches(method)
            }.getOrDefault(false)
        }

    // ART が短いラッパーをインライン展開するため、世代ごとの呼び出し元を解決する。
    fun inlineCallers(owner: String, name: String): List<Executable> {
        val service = when (owner) {
            "A2dpNativeInterface" -> "com.android.bluetooth.a2dp.A2dpService"
            "A2dpSinkNativeInterface" -> "com.android.bluetooth.a2dpsink.A2dpSinkService"
            else -> return emptyList()
        }
        val host = load(service) ?: return emptyList()
        val callers = linkedSetOf<Executable>()
        // 一方のシグネチャに解決できない型があっても、もう一方の探索は続ける。
        if (name == "init") {
            runCatching { host.declaredConstructors }.getOrNull()?.let { callers.addAll(it) }
        }
        callers += host.instanceMethods { method ->
            when (name) {
                "init" -> method.name == "start"
                "getSupportedCodecTypes" -> owner == "A2dpNativeInterface" &&
                    method.name == name && method.parameterCount == 0
                "cleanup" -> owner == "A2dpSinkNativeInterface" &&
                    (method.name == "cleanup" || method.name == "stop")
                else -> false
            }
        }
        return callers.toList()
    }

    fun inlineCallers(target: A2dpTarget, host: Class<*>? = null): List<Executable> {
        return when (target) {
            // 判定メソッドを宣言するサービスとは別のクラスから呼ばれる。
            A2dpTarget.SUPPORTED, A2dpTarget.NEXT, A2dpTarget.HQ ->
                setReconfigA2dpCallers()
            A2dpTarget.EVENT, A2dpTarget.AUTO_OFF -> {
                val helper = host ?: load(target.className)
                val callers = linkedSetOf<Executable>()
                if (target == A2dpTarget.AUTO_OFF && helper != null) {
                    callers += helper.instanceMethods { it.name == "changedConnectionState" }
                }
                // 内部クラスの列挙や個々の型の解決に失敗しても、既知の名前から直接探索する。
                val handlers = linkedSetOf<Class<*>>()
                runCatching { helper?.declaredClasses }.getOrNull().orEmpty().filterTo(handlers) { type ->
                    runCatching {
                        Handler::class.java.isAssignableFrom(type) || type.simpleName == "IntentBroadcastHandler"
                    }.getOrDefault(false)
                }
                load("${target.className}\$IntentBroadcastHandler")?.let { handlers.add(it) }
                for (handler in handlers) {
                    callers += handler.instanceMethods { it.name == "handleMessage" && it.parameterCount == 1 }
                }
                callers.toList()
            }
            A2dpTarget.PRIORITIES, A2dpTarget.OFFLOAD -> {
                val config = host ?: load(target.className) ?: return emptyList()
                val constructors = runCatching { config.declaredConstructors.toList() }.getOrNull().orEmpty()
                if (target == A2dpTarget.OFFLOAD) return constructors
                val names = setOf("enableOptionalCodecs", "disableOptionalCodecs", "setEnableLdacMode",
                    "setEnableScalableUhqMode")
                constructors + config.instanceMethods { it.name in names }
            }
            else -> emptyList()
        }
    }

    fun configPositions(method: Method): List<Int> = method.parameterTypes.withIndex()
        .filter { it.value == Array<BluetoothCodecConfig>::class.java }.map { it.index }

    private fun bind(
        target: A2dpTarget, method: Method, names: Map<String, String>, dex: DexKitBridge? = null,
    ): A2dpBinding {
        require(target.matches(method))
        method.isAccessible = true
        if (target != A2dpTarget.EVENT) return A2dpBinding(method)
        val event = method.parameterTypes.single()
        fun field(name: String, type: Class<*>): Field {
            val fields = event.declaredFields.filter { it.type == type && !Modifier.isStatic(it.modifiers) }
            val selected = fields.firstOrNull { it.name == (names[name] ?: name) } ?: run {
                val reads = requireNotNull(dex).getMethodData(method)?.usingFields.orEmpty()
                fields.singleOrNull() ?: fields.single { candidate ->
                    reads.any { it.field.declaredClassName == event.name && it.field.name == candidate.name }
                }
            }
            return selected.apply { isAccessible = true }
        }
        return A2dpBinding(method, field("codecStatus", BluetoothCodecStatus::class.java), field("valueInt", Integer.TYPE))
    }

    fun lookup(target: A2dpTarget, names: Map<String, String> = emptyMap()): A2dpBinding? = runCatching {
        val host = loader.loadClass(names[target.id + ".owner"] ?: target.className)
        val name = names[target.id] ?: target.methodName
        val method = if (target == A2dpTarget.EVENT) {
            host.getDeclaredMethod(name, loader.loadClass(names[EVENT_TYPE] ?: EVENT_TYPE))
        } else {
            try {
                host.getDeclaredMethod(name, *target.args)
            } catch (_: NoSuchMethodException) {
                host.getMethod(name, *target.args)
            }
        }
        bind(target, method, names)
    }.getOrNull()

    fun restore(missing: Set<A2dpTarget>, names: Map<String, String>): Map<A2dpTarget, A2dpBinding>? {
        val resolved = mutableMapOf<A2dpTarget, A2dpBinding>()
        for (target in missing) {
            if (target.id !in names) continue
            resolved[target] = lookup(target, names) ?: return null
        }
        return resolved.takeIf { it.isNotEmpty() }
    }

    fun scan(missing: Set<A2dpTarget>, dex: DexKitBridge): Map<String, String> {
        val names = mutableMapOf<String, String>()
        val owners = mutableMapOf<String, Class<*>>()
        val used = mutableSetOf<Method>()
        for (target in A2dpTarget.entries - missing) {
            lookup(target)?.let { used += it.method }
        }
        for (target in missing) {
            if (Thread.currentThread().isInterrupted) break
            val host = owners[target.owner] ?: runCatching { loader.loadClass(target.className) }.getOrNull()
            val candidates = host?.declaredMethods.orEmpty().filter { it !in used && target.matches(it) }
            val named = candidates.singleOrNull { it.name == target.methodName }
            val method = named ?: anchored(target, host, dex, used) ?: when (target) {
                // 優先度の二つのメソッドは同型なので、片方の同定までは推測しない。
                A2dpTarget.PRIORITIES, A2dpTarget.OFFLOAD ->
                    candidates.singleOrNull()?.takeIf { used.any { method -> method.declaringClass == host } }
                A2dpTarget.AUTO_OFF -> null
                else -> candidates.singleOrNull()
            } ?: continue
            val binding = runCatching { bind(target, method, emptyMap(), dex) }.getOrNull() ?: continue
            used += method
            owners[target.owner] = method.declaringClass
            names[target.id] = method.name
            names[target.id + ".owner"] = method.declaringClass.name
            if (target == A2dpTarget.EVENT) {
                names[EVENT_TYPE] = method.parameterTypes.single().name
                names["codecStatus"] = requireNotNull(binding.status).name
                names["valueInt"] = requireNotNull(binding.value).name
            }
        }
        return names
    }

    private fun anchored(
        target: A2dpTarget, host: Class<*>?, dex: DexKitBridge, used: Set<Method>,
    ): Method? {
        val anchor = if (target == A2dpTarget.AUTO_OFF) "ACTION_ENABLE_A2DP_SINK_SERVICE" else target.methodName
        val hits = dex.findMethod {
            matcher {
                usingStrings(anchor)
                paramCount = if (target == A2dpTarget.EVENT) 1 else target.args.size
                host?.let { declaredClass = it.name }
            }
        }
        return hits.mapNotNull { hit ->
            runCatching { hit.getMethodInstance(loader) }.getOrNull()
        }.filter { it !in used && target.matches(it) }.singleOrNull()
    }
}
