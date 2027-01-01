package net.ryuya_dev.galaxycodectools

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Message
import android.os.SystemClock
import android.util.Pair as AndroidPair
import dev.ryuya.xposedkit.HotReloadGate
import io.github.libxposed.api.XposedInterface.Chain
import java.lang.ref.WeakReference
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.util.WeakHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong

private const val BROKER = "com.android.server.audio.AudioDeviceBroker"
private const val INVENTORY = "com.android.server.audio.AudioDeviceInventory"
private const val BT_HELPER = "com.android.server.audio.BtHelper"
private const val ATTRIBUTES = "android.media.AudioDeviceAttributes"
private const val DEVICE_INFO = "android.media.AudioDeviceInfo"
private const val ATTRIBUTION = "android.content.AttributionSource"
private const val BINDER = "android.os.IBinder"
private const val SEND_ID = "system.AudioDeviceBroker.sendIILMsg"
private const val CONFIG_ID = "system.AudioDeviceInventory.onBluetoothDeviceConfigChange"
private const val AVAILABLE_ID = "system.AudioDeviceInventory.makeA2dpDeviceAvailable"
private const val BT_CODEC_ID = "system.BtHelper.getCodec"
private const val MUTE_ID = "system.AudioDeviceBroker.messageMutesMusic"
internal const val SCO_CLIENT_ID = "system.AudioDeviceBroker.setCommunicationRouteForClient"
internal const val SCO_STOP_ID = "system.AudioDeviceBroker.onSetCommunicationDeviceForClient"

// 無効化後も経路の変更と停止を追跡し、以前の差し替えを次の通話に持ち越さない。
internal fun SystemAudioSettings.shouldIntercept(id: String) = masterEnabled || id == SCO_STOP_ID || id == SCO_CLIENT_ID

/** クラス探索とフィールドのアクセス許可はフック登録時に完了させる。 */
internal class SystemAudioSymbols(private val loader: ClassLoader) {
    private fun methods(owner: String, name: String, result: Class<*>): List<Method> = runCatching {
        loader.loadClass(owner).declaredMethods.filter {
            it.name == name && !Modifier.isStatic(it.modifiers) && !Modifier.isAbstract(it.modifiers) &&
                !it.isBridge && it.returnType == result
        }
    }.getOrDefault(emptyList())

    // R8 が内部クラス情報を削除しても、バイナリ名には外側のクラスとの区切りが残る。
    private fun isBtDeviceInfo(type: Class<*>): Boolean {
        val name = type.name
        return name.endsWith("\$BtDeviceInfo") || name.endsWith(".BtDeviceInfo") || name == "BtDeviceInfo"
    }

    fun configChanges(): List<Pair<Method, Field>> =
        methods(INVENTORY, "onBluetoothDeviceConfigChange", Integer.TYPE).mapNotNull { method ->
            runCatching {
                val type = method.parameterTypes.firstOrNull() ?: return@mapNotNull null
                if (!isBtDeviceInfo(type)) return@mapNotNull null
                val field = type.getDeclaredField("mProfile")
                if (field.type != Integer.TYPE || Modifier.isStatic(field.modifiers)) return@mapNotNull null
                field.isAccessible = true
                method to field
            }.getOrNull()
        }.sortedBy { (method, _) -> method.parameterTypes.joinToString { it.name } }

    private fun brokerMethod(name: String, result: Class<*>, vararg signature: Class<*>): Method? =
        runCatching {
            methods(BROKER, name, result).singleOrNull { it.parameterTypes.contentEquals(signature) }
        }.getOrNull()

    fun btHelperGetCodec(): Method? = runCatching {
        methods(BT_HELPER, "getCodec", AndroidPair::class.java).singleOrNull {
            it.parameterTypes.contentEquals(arrayOf(BluetoothDevice::class.java, Integer.TYPE))
        }
    }.getOrNull()

    fun btHelperOffloadCodec(): BtHelperOffloadCodec? = runCatching { BtHelperOffloadCodec(loader) }.getOrNull()

    fun a2dpRecovery(btCodecHelper: BtHelperOffloadCodec? = btHelperOffloadCodec()): A2dpRecovery? = runCatching {
        val available = methods(INVENTORY, "makeA2dpDeviceAvailable", Void.TYPE).filter {
            val types = it.parameterTypes
            types.size >= 2 && isBtDeviceInfo(types.first()) && types.last() == Integer.TYPE
        }.sortedWith(compareBy({ it.parameterCount }, { it.parameterTypes.joinToString { type -> type.name } }))
        if (available.isEmpty()) return null
        val scheduled = brokerMethod("hasScheduledA2dpConnection", java.lang.Boolean.TYPE,
            BluetoothDevice::class.java, Integer.TYPE)
        available.forEach { it.isAccessible = true }
        scheduled?.isAccessible = true
        A2dpRecovery(available, scheduled, loader.loadClass(BROKER), loader.loadClass(BT_HELPER), btCodecHelper)
    }.getOrNull()

    fun sendMessage(): Method? {
        val int = Integer.TYPE
        return brokerMethod("sendIILMsg", Void.TYPE, int, int, int, int, Any::class.java, int)
    }

    fun messageMutesMusic(): Method? = brokerMethod("messageMutesMusic", java.lang.Boolean.TYPE, Integer.TYPE)

    fun checkMessagesMuteMusic(): Method? = brokerMethod("checkMessagesMuteMusic", Void.TYPE, Integer.TYPE)

    fun startBluetoothSco(): Method? = runCatching {
        val attribution = loader.loadClass(ATTRIBUTION)
        methods(BT_HELPER, "startBluetoothSco", java.lang.Boolean.TYPE).singleOrNull {
            it.parameterTypes.contentEquals(arrayOf(String::class.java, attribution))
        }
    }.getOrNull()

    fun setCommunicationRouteForClient(): Method? = runCatching {
        val binder = loader.loadClass(BINDER)
        val attribution = runCatching { loader.loadClass(ATTRIBUTION) }.getOrNull()
        val attributes = loader.loadClass(ATTRIBUTES)
        methods(BROKER, "setCommunicationRouteForClient", Void.TYPE).singleOrNull {
            val types = it.parameterTypes
            types.size >= 4 && types[0] == binder && (types[1] == Integer.TYPE || types[1] == attribution) &&
                types[2] == attributes
        }
    }.getOrNull()

    fun onSetCommunicationDeviceForClient(): Method? = runCatching {
        methods(BROKER, "onSetCommunicationDeviceForClient", Void.TYPE).singleOrNull {
            it.parameterTypes.singleOrNull()?.name?.contains("CommunicationDeviceInfo") == true
        }
    }.getOrNull()

    // 停止要求を元のクライアントに対応付けられる場合だけ経路を差し替える。
    fun clientRouteAfterStop(installStop: (Method) -> Boolean): Method? {
        val stop = onSetCommunicationDeviceForClient() ?: return null
        if (!installStop(stop)) return null
        return setCommunicationRouteForClient()
    }

    fun getCommunicationDeviceInt(): Method? = runCatching {
        brokerMethod("getCommunicationDeviceInt", loader.loadClass(DEVICE_INFO))
    }.getOrNull()

    fun defaultCommunicationDevice(): Method? = runCatching {
        brokerMethod("getDefaultCommunicationDevice", loader.loadClass(ATTRIBUTES))
    }.getOrNull()

    fun preferredCommunicationDevice(): Method? = runCatching {
        brokerMethod("preferredCommunicationDevice", loader.loadClass(ATTRIBUTES))
    }.getOrNull()

    fun updateCommunicationRoute(): Method? = brokerMethod("updateCommunicationRoute", Void.TYPE, String::class.java)

    private fun brokerMessageId(name: String, fallback: Int): Int = runCatching {
        val field = loader.loadClass(BROKER).getDeclaredField(name)
        check(Modifier.isStatic(field.modifiers) && field.type == Integer.TYPE)
        field.isAccessible = true
        field.getInt(null)
    }.getOrDefault(fallback)

    fun checkMuteMusic(): Int =
        brokerMessageId("MSG_CHECK_MUTE_MUSIC", FastSwitchPolicy.DEFAULT_MSG_CHECK_MUTE_MUSIC)

    fun configChangeMessage(): Int = brokerMessageId("MSG_L_BLUETOOTH_DEVICE_CONFIG_CHANGE",
        FastSwitchPolicy.DEFAULT_MSG_L_BLUETOOTH_DEVICE_CONFIG_CHANGE)

    fun brokerHandler(): Method? = runCatching {
        loader.loadClass("$BROKER\$BrokerHandler").getDeclaredMethod("handleMessage", Message::class.java)
    }.getOrNull()

    // 外側のインスタンスを指すフィールド名は端末によって異なるため、型で特定する。
    fun outerBrokerField(handler: Method): Field? = runCatching {
        val broker = loader.loadClass(BROKER)
        handler.declaringClass.declaredFields.singleOrNull {
            it.type == broker && !Modifier.isStatic(it.modifiers)
        }?.apply { isAccessible = true }
    }.getOrNull()

    val restoreDevicesMessage = brokerMessageId("MSG_RESTORE_DEVICES", 1)

    // Samsung 独自の切替通知は、定数名から一意に特定できるときだけ端末側の値を使う。
    private fun dualModeMessage(): Int {
        val field = runCatching {
            loader.loadClass(BROKER).declaredFields.singleOrNull {
                it.name.startsWith("MSG_") && "DUAL_MODE" in it.name &&
                    Modifier.isStatic(it.modifiers) && it.type == Integer.TYPE
            }
        }.getOrNull() ?: return 2765
        return brokerMessageId(field.name, 2765)
    }

    // 通常録音中の機器変更も拾えるように、R8 で消えた定数だけ既定値で補う。
    fun micRouteMessages() = setOf(
        restoreDevicesMessage,
        brokerMessageId("MSG_L_SET_WIRED_DEVICE_CONNECTION_STATE", 2),
        brokerMessageId("MSG_L_SET_BT_ACTIVE_DEVICE", 7),
        brokerMessageId("MSG_IL_BTA2DP_TIMEOUT", 10),
        brokerMessageId("MSG_L_SET_MODE_OWNER", 16),
        brokerMessageId("MSG_L_SET_MODE_OWNER_SIGNAL", 17),
        brokerMessageId("MSG_I_BT_SERVICE_DISCONNECTED_PROFILE", 22),
        brokerMessageId("MSG_IIL_BTLEAUDIO_TIMEOUT", 49),
        brokerMessageId("MSG_CONNECTED_DEVICES_CHANGED", 63),
        dualModeMessage(),
    )

    /** システムサーバーでは DEX を開かず、音声処理のクラスとメッセージの配送先に限定する。 */
    fun deoptimizeTargets(): List<Executable> {
        val classes = linkedSetOf<Class<*>>()
        fun addHandler(type: Class<*>) {
            if (runCatching { Handler::class.java.isAssignableFrom(type) }.getOrDefault(false)) {
                classes.add(type)
            }
        }
        runCatching { loader.loadClass(BROKER) }.getOrNull()?.let { broker ->
            classes.add(broker)
            runCatching { broker.declaredClasses }.getOrNull().orEmpty().forEach(::addHandler)
        }
        // 内部クラスの列挙に失敗した場合や、内部クラスの情報が削除された場合にも備える。
        runCatching { loader.loadClass("$BROKER\$BrokerHandler") }.getOrNull()?.let(::addHandler)
        runCatching { loader.loadClass(INVENTORY) }.getOrNull()?.let { classes.add(it) }
        runCatching { loader.loadClass(BT_HELPER) }.getOrNull()?.let { classes.add(it) }
        return classes.flatMap { runCatching { InlineDeoptimizer.classExecutables(it) }.getOrDefault(emptyList()) }
    }
}

private fun Class<*>.instanceField(name: String) = getDeclaredField(name).apply {
    check(!Modifier.isStatic(modifiers))
    isAccessible = true
}

private fun Class<*>.instanceField(name: String, expected: Class<*>) =
    instanceField(name).also { check(it.type == expected) }

/** 必須メンバーを解決できない場合は、既存のミュート制御と独立に再登録だけを無効にする。 */
internal class A2dpRecovery(
    val availableMethods: List<Method>,
    private val hasScheduled: Method?,
    broker: Class<*>,
    helper: Class<*>,
    private val btCodecHelper: BtHelperOffloadCodec? = null,
) {
    private val inventory = availableMethods.first().declaringClass
    private val infoType = availableMethods.map { it.parameterTypes.first() }.distinct().single()
    private val deviceField = infoType.instanceField("mDevice", BluetoothDevice::class.java)
    private val profileField = infoType.instanceField("mProfile", Integer.TYPE)
    private val stateField = infoType.instanceField("mState", Integer.TYPE)
    private val outputField = infoType.instanceField("mAudioSystemDevice", Integer.TYPE)
    private val connectedDevices = inventory.instanceField("mConnectedDevices").also {
        check(Map::class.java.isAssignableFrom(it.type))
    }
    private val devicesLock = inventory.instanceField("mDevicesLock", Any::class.java)
    private val brokerField = inventory.instanceField("mDeviceBroker", broker)
    private val helperField = broker.instanceField("mBtHelper", helper)
    private val offloadField = try {
        helper.instanceField("mIsBtOffloadEnabled", Integer.TYPE)
    } catch (_: NoSuchFieldException) {
        null
    }
    // 設定変更からの呼び出しでは、補える引数が通知元の文字列だけの形式までを使う。
    private val configTarget = availableMethods.firstOrNull {
        it.parameterCount == 2 || (it.parameterCount == 3 && it.parameterTypes[1] == String::class.java)
    }

    fun recover(owner: Any?, args: List<Any?>, failedMethod: Method?): Boolean {
        val method = failedMethod ?: configTarget ?: return false
        val info = args.firstOrNull() ?: return false
        if (!inventory.isInstance(owner) || !infoType.isInstance(info)) return false
        val profile = profileField.getInt(info)
        val output = outputField.getInt(info)
        val state = stateField.getInt(info)
        if (!A2dpRecoveryPolicy.isConnectedOutput(profile, output, state)) return false
        val device = deviceField.get(info) as? BluetoothDevice ?: return false
        val address = device.address ?: return false
        if (!BluetoothAdapter.checkBluetoothAddress(address)) return false
        val key = "0x80:$address"
        val codec = if (failedMethod == null) {
            A2dpRecoveryPolicy.configChangeFormat(args.getOrNull(1) as? Int ?: 0)
        } else args.lastOrNull() as? Int ?: return false
        val trigger = if (failedMethod == null) A2dpRecoveryPolicy.Trigger.CONFIG_CHANGE
            else A2dpRecoveryPolicy.Trigger.AVAILABILITY
        val lock = devicesLock.get(owner) ?: return false
        val devices = connectedDevices.get(owner) as? Map<*, *> ?: return false
        // 登録済みなら問い合わせず、Bluetooth サービスへの照会後にもロック内で登録状態を確認する。
        if (synchronized(lock) { devices[key] != null }) return false
        val broker = brokerField.get(owner) ?: return false
        val helper = helperField.get(broker) ?: return false
        val initialOffloadFormat = runCatching { btCodecHelper?.resolveOffloadFormat(helper, device) }.getOrNull()
        synchronized(lock) {
            val resolved = A2dpRecoveryPolicy.resolveCodec(trigger, profile, output, state,
                connected = devices[key] != null, hasScheduled = hasScheduled?.invoke(broker, device, profile) == true,
                codec = codec, offloadEnabled = offloadField?.getInt(helper) ?: 0,
                initialOffloadFormat = initialOffloadFormat) ?: return false
            when {
                // 初回登録の再試行では、端末固有の中間引数をそのまま引き継ぐ。
                failedMethod != null -> method.invoke(owner, *args.toTypedArray().apply { this[lastIndex] = resolved })
                method.parameterCount == 2 -> method.invoke(owner, info, resolved)
                else -> method.invoke(owner, info, "onBluetoothDeviceConfigChange", resolved)
            }
            return devices[key] != null
        }
    }
}

private fun Class<*>.instanceGetter(name: String, result: Class<*>) = getMethod(name).apply {
    check(!Modifier.isStatic(modifiers) && returnType == result)
    isAccessible = true
}

/** 純正の getCodec が更新した設定を読み、接続ごとにオフロードの可否を確認する。 */
internal class BtHelperOffloadCodec(loader: ClassLoader) {
    private val helper = loader.loadClass(BT_HELPER)
    private val config = helper.instanceField("mA2dpCodecConfig", loader.loadClass("android.bluetooth.BluetoothCodecConfig"))
    private val getCodecType = config.type.instanceGetter("getCodecType", Integer.TYPE)
    private val extendedId = if (Build.VERSION.SDK_INT >= 35) runCatching {
        val extended = config.type.getMethod("getExtendedCodecType").apply { isAccessible = true }
        val id = extended.returnType.instanceGetter("getCodecId", java.lang.Long.TYPE)
        val read: (Any) -> Long? = { current -> extended.invoke(current)?.let { id.invoke(it) as? Long } }
        read
    }.getOrNull() else null
    private val a2dpReader = runCatching { A2dpCodecReader(loader, helper, config.type) }.getOrNull()
    private val getBoolean = loader.loadClass("android.os.SystemProperties")
        .getMethod("getBoolean", String::class.java, java.lang.Boolean.TYPE).apply {
            check(Modifier.isStatic(modifiers) && returnType == java.lang.Boolean.TYPE)
            isAccessible = true
        }

    // 単一のキャッシュには別の接続先の情報が残るため、機器を指定できる版では個別に照会する。
    private class A2dpCodecReader(loader: ClassLoader, helper: Class<*>, configType: Class<*>) {
        private val a2dp = helper.instanceField("mA2dp")
        private val getCodecStatus = a2dp.type.getMethod("getCodecStatus",
            loader.loadClass("android.bluetooth.BluetoothDevice")).apply {
            check(!Modifier.isStatic(modifiers))
            isAccessible = true
        }
        private val getCodecConfig = getCodecStatus.returnType.instanceGetter("getCodecConfig", configType)

        fun read(owner: Any?, device: Any): Any? = runCatching {
            val service = a2dp.get(owner) ?: return null
            val status = getCodecStatus.invoke(service, device) ?: return null
            getCodecConfig.invoke(status)
        }.getOrNull()
    }

    fun resolveOffloadFormat(owner: Any?, device: Any? = null): Int? {
        if (!helper.isInstance(owner)) return null
        val current = if (device != null && a2dpReader != null) a2dpReader.read(owner, device)
            else config.get(owner)
        if (current == null) return null
        val codecType = getCodecType.invoke(current) as Int
        if (codecType != A2dpRecoveryPolicy.CODEC_TYPE_APTX_ADAPTIVE) return null
        val id = runCatching { extendedId?.invoke(current) }.getOrNull()
        if (!A2dpRecoveryPolicy.isAdaptiveCodec(codecType, Build.VERSION.SDK_INT, id)) return null
        return A2dpRecoveryPolicy.resolveInitialA2dpOffloadFormat(
            profile = A2dpRecoveryPolicy.A2DP_PROFILE, stockFormat = 0, codecType = codecType,
            offloadSupported = getBoolean.invoke(null, "ro.bluetooth.a2dp_offload.supported", false) as Boolean,
            offloadDisabled = getBoolean.invoke(null, "persist.bluetooth.a2dp_offload.disabled", false) as Boolean,
        )
    }
}

/** 純正のクライアントと同じトークンで、最後に差し替えた出力だけを記録する。 */
internal class RedirectedScoTracker(
    private val redirectedScoClients: WeakHashMap<Any, Any> = WeakHashMap(),
) {
    // モジュール固有の型を旧クラスローダーに残さず、純正のトークンと出力だけを共有する。
    fun reloadState() = redirectedScoClients

    fun update(token: Any?, target: Any?) {
        if (token == null) return
        synchronized(redirectedScoClients) {
            if (target == null) redirectedScoClients.remove(token) else redirectedScoClients[token] = target
        }
    }

    fun target(token: Any): Any? = synchronized(redirectedScoClients) { redirectedScoClients[token] }

    // 停止の受理と同時に取り出し、純正処理が失敗しても次の経路に持ち越さない。
    fun take(token: Any): Any? = synchronized(redirectedScoClients) { redirectedScoClients.remove(token) }
}

// 経路の差し替えを止めている間も、純正の経路を選び直したクライアントの記録は消す。
internal inline fun updateScoClientRoute(
    settings: SystemAudioSettings, redirectedSco: RedirectedScoTracker, args: List<Any?>,
    rememberBroker: () -> Unit, redirect: () -> Any?,
): Any? {
    if (!settings.routingEnabled) {
        rememberBroker()
        redirectedSco.update(args.firstOrNull(), null)
        return null
    }
    return redirect().also { redirectedSco.update(args.firstOrNull(), it) }
}

/** 必要なメンバーを登録時に解決し、機種差で使えない経路だけを除外する。 */
internal class CallAudioRoutes(private val loader: ClassLoader) {
    private val broker = loader.loadClass(BROKER)
    private val owner = broker.instanceField("mAudioModeOwner")
    private val mode = owner.type.instanceField("mMode")
    private val uid = owner.type.instanceField("mUid")

    private class ModeRequests(broker: Class<*>, loader: ClassLoader) {
        private val service = broker.instanceField("mAudioService")
        private val handlers = service.type.instanceField("mSetModeDeathHandlers")
        private val handler = runCatching {
            loader.loadClass("com.android.server.audio.AudioService\$SetModeDeathHandler")
        }.getOrElse {
            // 内部クラス名が変わった端末では、リストの型情報が残っている場合だけ利用する。
            (handlers.genericType as ParameterizedType).actualTypeArguments.single() as Class<*>
        }
        private val mode = handler.instanceField("mMode").also { check(it.type == Integer.TYPE) }
        private val uid = handler.instanceField("mUid").also { check(it.type == Integer.TYPE) }

        fun hasAppCommunication(broker: Any, callerUid: Int? = null): Boolean = runCatching {
            // mDeviceStateLock の保持中に mSetModeLock を取ると純正のロック順が逆転する。
            // インデックスで走査し、並行更新で読み取れなかった場合は純正の経路に任せる。
            val requests = handlers.get(service.get(broker)) as? List<*> ?: return@runCatching false
            for (index in 0 until requests.size) {
                val request = requests[index] ?: continue
                if (mode.getInt(request) != CallAudioPolicy.MODE_IN_COMMUNICATION) continue
                val requestUid = uid.getInt(request)
                if (CallAudioPolicy.isAppUid(requestUid) && (callerUid == null || requestUid == callerUid))
                    return@runCatching true
            }
            false
        }.getOrDefault(false)
    }

    private class TelecomCalls(broker: Class<*>, loader: ClassLoader) {
        private val context = broker.instanceField("mContext")
        private val getService = context.type.getMethod("getSystemService", Class::class.java).apply {
            check(!Modifier.isStatic(modifiers))
            isAccessible = true
        }
        private val telecom = loader.loadClass("android.telecom.TelecomManager")
        private val managed = telecom.instanceGetter("isInManagedCall", java.lang.Boolean.TYPE)
        private val inCall = telecom.instanceGetter("isInCall", java.lang.Boolean.TYPE)
        private val binder = loader.loadClass("android.os.Binder")
        private val clearIdentity = binder.getMethod("clearCallingIdentity").apply {
            check(Modifier.isStatic(modifiers) && returnType == java.lang.Long.TYPE)
            isAccessible = true
        }
        private val restoreIdentity = binder.getMethod("restoreCallingIdentity", java.lang.Long.TYPE).apply {
            check(Modifier.isStatic(modifiers) && returnType == Void.TYPE)
            isAccessible = true
        }

        fun isVoipCall(broker: Any, requests: ModeRequests?): Boolean = runCatching {
            val token = clearIdentity.invoke(null) as Long
            try {
                val manager = getService.invoke(context.get(broker), telecom) ?: return@runCatching false
                // キャリア通話がないと確認できるまで、アプリの要求が残っていても介入しない。
                if (managed.invoke(manager) != false) return@runCatching false
                (inCall.invoke(manager) as Boolean) || requests?.hasAppCommunication(broker) == true
            } finally {
                restoreIdentity.invoke(null, token)
            }
        }.getOrDefault(false)
    }

    private val modeRequests = runCatching { ModeRequests(broker, loader) }.getOrNull()
    private val telecomCalls = runCatching { TelecomCalls(broker, loader) }.getOrNull()

    private fun pendingAppCommunication(broker: Any, callerUid: Int): Boolean =
        CallAudioPolicy.isAppUid(callerUid) && modeRequests?.hasAppCommunication(broker, callerUid) == true

    private fun telecomVoipCall(broker: Any): Boolean = telecomCalls?.isVoipCall(broker, modeRequests) == true

    private inline fun <T> withAudioMode(broker: Any, decide: (Int, Int, Boolean) -> T): T {
        val current = owner.get(broker)
        val audioMode = mode.getInt(current)
        val ownerUid = uid.getInt(current)
        val telecomVoip = audioMode == CallAudioPolicy.MODE_IN_COMMUNICATION &&
            ownerUid == CallAudioPolicy.UID_SYSTEM && telecomVoipCall(broker)
        return decide(audioMode, ownerUid, telecomVoip)
    }

    private class Outputs(broker: Class<*>) {
        private val inventory = broker.instanceField("mDeviceInventory")
        private val first = inventory.type.getDeclaredMethod("getFirstConnectedDeviceOfTypes", Set::class.java)
            .apply { isAccessible = true }
        val info = first.returnType
        val type = info.instanceField("mDeviceType")

        private val connectedDevices = runCatching { inventory.type.instanceField("mConnectedDevices") }.getOrNull()
        private val devicesLock = runCatching { inventory.type.instanceField("mDevicesLock") }.getOrNull()

        // 別の機器の A2DP 出力より、要求された機器の BLE 出力を優先する。
        fun matching(broker: Any, address: Field, requested: String): Any? = runCatching {
            val owner = inventory.get(broker) ?: return null
            val devices = connectedDevices?.get(owner) as? Map<*, *> ?: return null
            synchronized(devicesLock?.get(owner) ?: devices) {
                fun match(types: Set<Int>) = devices.values.firstOrNull {
                    info.isInstance(it) && type.getInt(it) in types &&
                        requested.equals(address.get(it) as? String, ignoreCase = true)
                }
                match(CallAudioPolicy.a2dpOutputs) ?: match(CallAudioPolicy.bleOutputs)
            }
        }.getOrNull()

        fun connected(broker: Any, types: Set<Int>): Any? =
            first.invoke(inventory.get(broker), types)?.takeIf { type.getInt(it) in types }
    }

    private val outputs = runCatching { Outputs(broker) }.getOrNull()

    fun scoBlocker(): (Any, Boolean, Boolean, Any?) -> Boolean {
        val deviceBroker = loader.loadClass(BT_HELPER).instanceField("mDeviceBroker")
        val getUid = loader.loadClass(ATTRIBUTION).instanceGetter("getUid", Integer.TYPE)
        return block@{ helper, keep, disableMic, attribution ->
            if ((!keep && !disableMic) || attribution == null) return@block false
            // 呼び出し元を確認できないときは、電話サービスの SCO 要求を妨げない。
            val callerUid = runCatching { getUid.invoke(attribution) as Int }.getOrNull() ?: return@block false
            if (callerUid < 0) return@block false
            val broker = deviceBroker.get(helper) ?: return@block false
            withAudioMode(broker) { audioMode, ownerUid, telecomVoip ->
                CallAudioPolicy.shouldBlockBluetoothSco(keep, disableMic, audioMode, ownerUid, callerUid,
                    pendingAppCommunication = audioMode == CallAudioPolicy.MODE_NORMAL &&
                        pendingAppCommunication(broker, callerUid),
                    telecomVoipCall = telecomVoip)
            }
        }
    }

    private fun connectedOutput(): (Any, String?) -> Any? {
        val devices = requireNotNull(outputs)
        val address = devices.info.instanceField("mDeviceAddress")
        val name = devices.info.instanceField("mDeviceName")
        val output = loader.loadClass(ATTRIBUTES).getDeclaredConstructor(Integer.TYPE, String::class.java,
            String::class.java).apply { isAccessible = true }
        return { broker, requested ->
            val match = requested?.takeIf { it.isNotBlank() }?.let { devices.matching(broker, address, it) }
            val selected = match ?: devices.connected(broker, CallAudioPolicy.a2dpOutputs)
                ?: devices.connected(broker, CallAudioPolicy.bleOutputs)
            selected?.let { device ->
                output.newInstance(devices.type.getInt(device), address.get(device), name.get(device))
            }
        }
    }

    fun a2dpDefault(): (Any, Boolean) -> Any? {
        val devices = requireNotNull(outputs)
        val output = connectedOutput()
        return route@{ broker, enabled ->
            if (!enabled) return@route null
            val useDefault = withAudioMode(broker) { audioMode, ownerUid, telecomVoip ->
                CallAudioPolicy.shouldUseA2dpDefaultCommunicationDevice(enabled, audioMode, ownerUid,
                    stockDevicePresent = false,
                    hasWiredOrUsbOutput = devices.connected(broker, CallAudioPolicy.wiredOrUsbOutputs) != null,
                    telecomVoipCall = telecomVoip)
            }
            if (!useDefault) return@route null
            output(broker, null)
        }
    }

    fun scoCommunicationFallback(): (Any, Boolean, Any?) -> Any? {
        val output = connectedOutput()
        val getType = loader.loadClass(ATTRIBUTES).getMethod("getType").apply { isAccessible = true }
        val requested = runCatching {
            broker.getDeclaredMethod("isDeviceRequestedForCommunication", Integer.TYPE).apply {
                check(!Modifier.isStatic(modifiers) && returnType == java.lang.Boolean.TYPE)
                isAccessible = true
            }
        }.getOrNull()
        return route@{ broker, enabled, stock ->
            if (!enabled) return@route null
            // 純正が機器を選んでいる場合はその種別を優先し、未選択のときだけ要求を調べる。
            val stockType = stock?.let { getType.invoke(it) as Int }
            val scoRequested = stock == null &&
                requested?.invoke(broker, CallAudioPolicy.DEVICE_TYPE_BLUETOOTH_SCO) == true
            val redirect = withAudioMode(broker) { audioMode, ownerUid, telecomVoip ->
                CallAudioPolicy.shouldRedirectScoCommunicationDevice(enabled, audioMode, ownerUid, stockType,
                    scoRequested, telecomVoipCall = telecomVoip)
            }
            if (!redirect) return@route null
            output(broker, null)
        }
    }

    fun scoClientRouteRedirector(): (Any, Boolean, Any?, Any?) -> Any? {
        val output = connectedOutput()
        val getUid = runCatching { loader.loadClass(ATTRIBUTION).instanceGetter("getUid", Integer.TYPE) }.getOrNull()
        val getType = loader.loadClass(ATTRIBUTES).instanceGetter("getType", Integer.TYPE)
        val getAddress = runCatching { loader.loadClass(ATTRIBUTES).instanceGetter("getAddress", String::class.java) }
            .getOrNull()
        return route@{ broker, enabled, caller, requested ->
            if (!enabled || requested == null) return@route null
            val callerUid = when (caller) {
                is Int -> caller
                null -> return@route null
                else -> runCatching { getUid?.invoke(caller) as? Int }.getOrNull() ?: return@route null
            }
            if (callerUid < 0) return@route null
            val requestedType = getType.invoke(requested) as Int
            if (requestedType != CallAudioPolicy.DEVICE_TYPE_BLUETOOTH_SCO) return@route null
            val redirect = withAudioMode(broker) { audioMode, ownerUid, telecomVoip ->
                CallAudioPolicy.shouldRedirectScoClientRoute(enabled, audioMode, ownerUid, callerUid, requestedType,
                    pendingAppCommunication = audioMode == CallAudioPolicy.MODE_NORMAL &&
                        pendingAppCommunication(broker, callerUid),
                    telecomVoipCall = telecomVoip)
            }
            if (!redirect) return@route null
            val address = runCatching { getAddress?.invoke(requested) as? String }.getOrNull()
            output(broker, address)
        }
    }

    // 通常クラスではフィールドの列挙順は保証されない。同じ型が複数あれば名前か既知の引数順で特定する。
    private fun legacyDeviceInfoFields(infoType: Class<*>, attributes: Class<*>): List<Field>? {
        val fields = infoType.declaredFields.filterNot { Modifier.isStatic(it.modifiers) }
        val known = listOf("mCb", "mUid", "mDevice", "mOn", "mScoAudioMode", "mEventSource", "mIsPrivileged")
            .mapNotNull { name -> fields.find { it.name == name } }
        return infoType.declaredConstructors.mapNotNull { constructor ->
            val types = constructor.parameterTypes
            if (constructor.isSynthetic || types.size != fields.size || types.count { it == attributes } != 1)
                return@mapNotNull null
            val ordered = known.takeIf { it.map { field -> field.type } == types.toList() }
            val resolved = constructor.parameters.mapIndexed { index, parameter ->
                val candidates = fields.filter { it.type == parameter.type }
                val name = parameter.name
                val memberName = "m" + name.replaceFirstChar { it.uppercaseChar() }
                candidates.singleOrNull() ?: candidates.singleOrNull {
                    parameter.isNamePresent && (it.name == name || it.name == memberName)
                } ?: ordered?.get(index) ?: return@mapNotNull null
            }
            resolved.takeIf { it.distinct().size == fields.size }
        }.singleOrNull()?.onEach { it.isAccessible = true }
    }

    fun communicationDeviceInfoCloner(infoType: Class<*>): ((Any, Any) -> Any?)? = runCatching {
        val attributes = loader.loadClass(ATTRIBUTES)
        // Android 17 のレコードは構成要素の順で正規コンストラクタに渡し、元のフィールドには書き込まない。
        val fields = if (infoType.isRecord) {
            requireNotNull(infoType.recordComponents).map { component ->
                infoType.instanceField(component.name).also { check(it.type == component.type) }
            }
        } else legacyDeviceInfoFields(infoType, attributes) ?: return@runCatching null
        val deviceIndex = fields.indices.singleOrNull { fields[it].type == attributes } ?: return@runCatching null
        val constructor = infoType.getDeclaredConstructor(*fields.map { it.type }.toTypedArray())
            .apply { isAccessible = true }
        val clone: (Any, Any) -> Any? = { info, target ->
            runCatching {
                val args = Array<Any?>(fields.size) { if (it == deviceIndex) target else fields[it].get(info) }
                constructor.newInstance(*args)
            }.onFailure { hookWarning("system.voipClone", it) }.getOrNull()
        }
        clone
    }.onFailure { hookWarning("system.voipClone", it) }.getOrNull()

    fun scoStopRequest(infoType: Class<*>, tracker: RedirectedScoTracker): ((Any) -> Any?)? {
        val clone = communicationDeviceInfoCloner(infoType) ?: return null
        val token = infoType.instanceField("mCb")
        val on = infoType.instanceField("mOn")
        val device = infoType.instanceField("mDevice")
        check(token.type == loader.loadClass(BINDER) && on.type == java.lang.Boolean.TYPE &&
            device.type == loader.loadClass(ATTRIBUTES))
        val getType = device.type.instanceGetter("getType", Integer.TYPE)
        return stop@{ info ->
            if (on.getBoolean(info)) return@stop null
            val callback = token.get(info) ?: return@stop null
            val requested = device.get(info) ?: return@stop null
            if (getType.invoke(requested) != CallAudioPolicy.DEVICE_TYPE_BLUETOOTH_SCO) return@stop null
            // @Fexture69 さんの指摘に感謝。停止対象が一致したときだけ一度限りで消費する。
            val target = tracker.take(callback) ?: return@stop null
            clone(info, target)
        }
    }

    fun activeA2dpCommunicationDevice(): (Any, Boolean, Any?) -> Any? {
        val info = loader.loadClass(DEVICE_INFO)
        val active = broker.instanceField("mActiveCommunicationDevice").also { check(it.type == info) }
        val getType = info.instanceGetter("getType", Integer.TYPE)
        val getAddress = info.instanceGetter("getAddress", String::class.java)
        val available = broker.getDeclaredMethod("getAvailableCommunicationDevices").apply {
            check(Modifier.isStatic(modifiers) && List::class.java.isAssignableFrom(returnType))
            isAccessible = true
        }
        return route@{ broker, enabled, stock ->
            if (!enabled) return@route null
            val device = active.get(broker) ?: return@route null
            val exposeBluetooth = withAudioMode(broker) { audioMode, ownerUid, telecomVoip ->
                CallAudioPolicy.shouldExposeBluetoothForActiveA2dpCommunication(enabled, audioMode, ownerUid,
                    getType.invoke(device) as Int, stock?.let { getType.invoke(it) as Int }, telecomVoipCall = telecomVoip)
            }
            if (!exposeBluetooth) return@route null
            val address = getAddress.invoke(device) as? String
            val devices = available.invoke(null) as? List<*> ?: return@route null
            fun preferred(type: Int): Any? {
                var first: Any? = null
                for (candidate in devices) {
                    if (!info.isInstance(candidate) || getType.invoke(candidate) != type) continue
                    if (!address.isNullOrEmpty() && getAddress.invoke(candidate) == address) return candidate
                    if (first == null) first = candidate
                }
                return first
            }
            preferred(CallAudioPolicy.DEVICE_TYPE_BLUETOOTH_SCO) ?: preferred(CallAudioPolicy.DEVICE_TYPE_BLE_HEADSET)
        }
    }

    fun builtinMicPolicy(): (Any, Boolean, Boolean) -> BuiltinMicScope {
        val devices = requireNotNull(outputs)
        val preferred = broker.instanceField("mPreferredCommunicationDevice")
        val getType = preferred.type.getMethod("getType").apply { isAccessible = true }
        return route@{ broker, keep, disableMic ->
            if (!keep && !disableMic) return@route BuiltinMicScope.NONE
            withAudioMode(broker) { audioMode, ownerUid, telecomVoip ->
                if (audioMode == CallAudioPolicy.MODE_IN_CALL ||
                    (!disableMic && audioMode != CallAudioPolicy.MODE_IN_COMMUNICATION)) return@route BuiltinMicScope.NONE
                val preferredType = preferred.get(broker)?.let { getType.invoke(it) as Int }
                CallAudioPolicy.builtinMicScope(keep, disableMic, audioMode, ownerUid, preferredType,
                    devices.connected(broker, CallAudioPolicy.bluetoothOutputs) != null,
                    devices.connected(broker, CallAudioPolicy.wiredOrUsbInputs) != null, telecomVoipCall = telecomVoip)
            }
        }
    }
}

/** この世代で設定に成功した録音経路だけを解除する。 */
// この Xposed フックは system_server 内で実行されるため、非公開 API の制限対象外。
@SuppressLint("BlockedPrivateApi")
internal class BuiltinMicPreference(loader: ClassLoader) {
    private val system = loader.loadClass("android.media.AudioSystem")
    private val set = system.getDeclaredMethod("setDevicesRoleForCapturePreset", Integer.TYPE, Integer.TYPE,
        List::class.java).apply { isAccessible = true }
    private val clear = system.getDeclaredMethod("clearDevicesRoleForCapturePreset", Integer.TYPE, Integer.TYPE)
        .apply { isAccessible = true }
    private val attributes = loader.loadClass(ATTRIBUTES)
    private val input = attributes.getDeclaredConstructor(Integer.TYPE, Integer.TYPE, String::class.java)
        .apply { isAccessible = true }
    private val role = attributes.getField("ROLE_INPUT").apply { isAccessible = true }.getInt(null)
    private val applied = mutableSetOf<Int>()
    @Volatile var presetSummary = "-"
        private set

    init {
        // 解除手段と成否の判定方法を確認できない端末では録音経路を変更しない。
        for (method in listOf(set, clear)) {
            check(Modifier.isStatic(method.modifiers) && method.returnType == Integer.TYPE)
        }
    }

    // 設定変更・世代交代と経路更新が競合しても、解除後に古い判定で再設定しない。
    @Synchronized fun update(forceReapply: Boolean = false, scope: () -> BuiltinMicScope): Boolean {
        // audioserver の復帰後は、再起動前の設定成功を現在の経路の根拠にしない。
        if (forceReapply) applied.clear()
        val desired = when (runCatching(scope).getOrDefault(BuiltinMicScope.NONE)) {
            BuiltinMicScope.NONE -> emptyList()
            BuiltinMicScope.VOIP_ONLY -> CallAudioPolicy.VOIP_CAPTURE_PRESETS
            BuiltinMicScope.ALL_RECORDING -> CallAudioPolicy.ALL_CAPTURE_PRESETS
        }
        if (!forceReapply && applied.size == desired.size && applied.containsAll(desired)) return false
        var added = false
        val preferred = CallAudioPolicy.DEVICE_ROLE_PREFERRED
        // 個別に成否を記録し、一部のプリセットが使えなくても残りの設定・解除を続ける。
        for (preset in CallAudioPolicy.ALL_CAPTURE_PRESETS) {
            val force = preset in desired
            if (force == (preset in applied)) continue
            runCatching {
                val status = if (force) {
                    val mic = input.newInstance(role, CallAudioPolicy.DEVICE_TYPE_BUILTIN_MIC, "")
                    set.invoke(null, preset, preferred, listOf(mic))
                } else clear.invoke(null, preset, preferred)
                check(status == 0) { "録音経路 $preset の変更に失敗しました ($status)" }
                if (force) {
                    applied.add(preset)
                    added = true
                } else applied.remove(preset)
            }.onFailure { hookWarning("system.builtinMic", it) }
        }
        presetSummary = applied.sorted().joinToString(",").ifEmpty { "-" }
        return added
    }
}

/** 委譲先は純正の戻り値を保ち、最外側の正常終了時だけ再登録や待ち時間の調整を行う。 */
internal class ConfigChangeGuard {
    private val active = ThreadLocal<Boolean>()

    inline fun intercept(proceed: () -> Any?, onSuccess: (Int) -> Int): Any? {
        val outermost = active.get() != true
        if (outermost) active.set(true)
        try {
            // 例外時に返す代替値の 0 では再登録しない。
            val original = runCatching(proceed).getOrElse { return 0 }
            if (!outermost || original !is Int || original < 0) return original
            return runCatching { onSuccess(original) }.getOrDefault(original)
        } finally {
            if (outermost) active.remove()
        }
    }
}

/** オーバーロード間の委譲と再登録による再入を、二つの回復経路でまとめて防ぐ。 */
internal class A2dpRecoveryGuard {
    private val active = ThreadLocal<Boolean>()

    inline fun <T> intercept(proceed: () -> T, recover: () -> Unit): T {
        if (active.get() == true) return proceed()
        active.set(true)
        try {
            val result = proceed()
            runCatching(recover).getOrDefault(Unit)
            return result
        } finally {
            active.remove()
        }
    }
}

// 経路の更新に失敗したときもマイクの指定を解除し、純正の例外をそのまま返す。
internal inline fun <T> interceptRouteUpdate(proceed: () -> T, update: (Boolean) -> Unit): T {
    var routeReady = false
    try {
        val result = proceed()
        routeReady = true
        return result
    } finally {
        runCatching { update(routeReady) }.getOrDefault(Unit)
    }
}

internal fun formatSystemAudioState(
    state: String, cfg: Long, unmute: Long, nomute: Long, voipSco: Long = 0L, voipA2dp: Long = 0L, voipMic: Long = 0L,
    btMicOff: Boolean = false, micPresets: String = "-", a2dpRecover: Long = 0L, btCodecOffloadHits: Long = 0L,
): String = "$state;cfg=$cfg;unmute=$unmute;nomute=$nomute;voipSco=$voipSco;voipA2dp=$voipA2dp;voipMic=$voipMic" +
    (if (btMicOff || micPresets != "-") ";btMicOff=$btMicOff;micPresets=$micPresets" else "") +
    (if (a2dpRecover > 0) ";a2dpRecover=$a2dpRecover" else "") +
    (if (btCodecOffloadHits > 0) ";btCodecOffload=$btCodecOffloadHits" else "")

internal class SystemAudioHooks(
    private val module: HookEntry, val loader: ClassLoader, private val redirectedSco: RedirectedScoTracker,
) {
    private val reloadGate = HotReloadGate { hookWarning("system.retire", it) }
    private val retired get() = reloadGate.isRetired
    @Volatile private var settings = SystemAudioSettings()
    @Volatile private var lastBroker = WeakReference<Any>(null)
    private var micPolicy: ((Any, Boolean, Boolean) -> BuiltinMicScope)? = null
    @Volatile private var micPreference: BuiltinMicPreference? = null
    private val configShortenedHits = AtomicLong()
    private val unmuteShortenedHits = AtomicLong()
    private val muteSuppressedHits = AtomicLong()
    private val a2dpRecoverHits = AtomicLong()
    private val btCodecOffloadHits = AtomicLong()
    private val voipScoBlockedHits = AtomicLong()
    private val voipA2dpRoutedHits = AtomicLong()
    private val voipMicForcedHits = AtomicLong()
    val ids = CopyOnWriteArraySet<String>()
    private val configChangeGuard = ConfigChangeGuard()
    private val a2dpRecoveryGuard = A2dpRecoveryGuard()
    private val pendingUnmuteDeadline = ThreadLocal<Long>()
    private val sync = SystemAudioSync(::reportState) { master, fast, keep, disableMic ->
        settings = SystemAudioSettings(master, fast, keep, disableMic)
        refreshMicPreference()
    }

    init {
        reloadGate.addRetireAction {
            runCatching<Unit> { micPreference?.update { BuiltinMicScope.NONE } }.getOrDefault(Unit)
            lastBroker.clear()
            runCatching { sync.retire() }.getOrDefault(Unit)
        }
    }

    private fun reportState(): String {
        // ミュート判定をフックできない端末でも、従来の短縮処理の稼働状態を維持する。
        val state = when {
            CONFIG_ID !in ids && ids.none { it.startsWith("$CONFIG_ID.overload") } -> "unmatched"
            SEND_ID in ids -> "installed"
            else -> "partial"
        }
        return formatSystemAudioState(state, configShortenedHits.get(), unmuteShortenedHits.get(),
            muteSuppressedHits.get(), voipScoBlockedHits.get(), voipA2dpRoutedHits.get(), voipMicForcedHits.get(),
            settings.micDisabled, micPreference?.presetSummary ?: "-", a2dpRecoverHits.get(), btCodecOffloadHits.get())
    }

    fun reloadState() = Bundle().apply {
        putInt("version", BuildConfig.VERSION_CODE)
        putBoolean("installed", ids.isNotEmpty())
        val current = settings
        putBoolean("masterEnabled", current.masterEnabled)
        putBoolean("fastSampleRateSwitch", current.fastSampleRateSwitch)
        putBoolean(KEEP_HIGH_QUALITY_IN_VOIP_KEY, current.keepHighQualityInVoip)
        putBoolean(DISABLE_BLUETOOTH_MIC_KEY, current.disableBluetoothMic)
    }

    // 録音経路は作り直し、出力の停止に必要な情報だけを引き継ぐ。
    fun currentBroker(): Any? = lastBroker.get()
    fun redirectedScoState() = redirectedSco.reloadState()

    fun install(previous: Bundle? = null, previousBroker: Any? = null) {
        reloadGate.track()
        // 再取得までの間も無効化された設定を尊重する。
        settings = SystemAudioSettings(
            previous?.getBoolean("masterEnabled") == true,
            previous?.getBoolean("fastSampleRateSwitch", true) ?: true,
            previous?.getBoolean(KEEP_HIGH_QUALITY_IN_VOIP_KEY, false) ?: false,
            previous?.getBoolean(DISABLE_BLUETOOTH_MIC_KEY, false) ?: false,
        )
        val symbols = SystemAudioSymbols(loader)
        val expectedMsg = symbols.checkMuteMusic()
        val sendMessage = symbols.sendMessage()
        val hasSendHook = sendMessage?.let { method ->
            register(SEND_ID, method) { chain -> interceptSend(chain, expectedMsg) }
        } == true
        val btCodecHelper = symbols.btHelperOffloadCodec()
        symbols.btHelperGetCodec()?.let { method ->
            if (btCodecHelper == null) return@let
            register(BT_CODEC_ID, method) { chain ->
                // 再起動後や LE Audio 解除直後はオフロード通知が遅れるため、SBC への代替前に形式を補う。
                val stock = chain.proceed()
                if (retired || !settings.masterEnabled ||
                    (chain.args.getOrNull(1) as? Int) != A2dpRecoveryPolicy.A2DP_PROFILE ||
                    stock !is AndroidPair<*, *> || (stock.first as? Int) != 0) return@register stock
                val resolved = runCatching {
                    btCodecHelper.resolveOffloadFormat(chain.thisObject, chain.args.getOrNull(0))
                }.onFailure { hookWarning(BT_CODEC_ID, it) }.getOrNull() ?: return@register stock
                btCodecOffloadHits.incrementAndGet()
                runCatching { sync.scheduleAsyncSync(forceReport = false) }.onFailure { hookWarning(BT_CODEC_ID, it) }
                AndroidPair(resolved, true)
            }
        }
        val recovery = symbols.a2dpRecovery(btCodecHelper)
        recovery?.availableMethods?.forEachIndexed { index, method ->
            val id = if (index == 0) AVAILABLE_ID else "$AVAILABLE_ID.overload$index"
            register(id, method) { chain ->
                a2dpRecoveryGuard.intercept({ chain.proceed() }) { recoverA2dp(recovery, chain, method) }
            }
        }
        symbols.configChanges().forEachIndexed { index, (method, profile) ->
            val id = if (index == 0) CONFIG_ID else "$CONFIG_ID.overload$index"
            register(id, method) { chain -> interceptConfigChange(chain, profile, hasSendHook, recovery) }
        }
        symbols.messageMutesMusic()?.let { method ->
            val expectedConfigChangeMsg = symbols.configChangeMessage()
            register(MUTE_ID, method) { chain -> interceptMessageMutesMusic(chain, expectedConfigChangeMsg) }
        }
        runCatching { installCallAudio(symbols) }.onFailure { hookWarning("system.callAudio", it) }
        if (previousBroker != null) {
            rememberBroker(previousBroker)
            refreshMicPreference()
        }
        // 送信ラッパーとその呼び出し元がまとめてインライン化された場合にもフックを通す。
        symbols.deoptimizeTargets().forEach {
            runCatching { module.deoptimize(it) }
                .onFailure { error -> hookWarning("system.deoptimize.${it.name}", error) }
        }
        sync.start(blocked = false)
    }

    fun reportBlocked() = sync.start(blocked = true)

    fun tryRetire(save: () -> Unit): Boolean = reloadGate.tryRetire(save)

    private fun installCallAudio(symbols: SystemAudioSymbols) {
        val routes = CallAudioRoutes(loader)
        symbols.startBluetoothSco()?.let { method ->
            runCatching {
                val block = routes.scoBlocker()
                register("system.BtHelper.startBluetoothSco", method) { chain ->
                    val blocked = runCatching {
                        val current = settings
                        !retired && block(requireNotNull(chain.thisObject), current.voipEnabled, current.micDisabled,
                            chain.args.getOrNull(1))
                    }.getOrDefault(false)
                    if (blocked) {
                        recordVoipHit(voipScoBlockedHits)
                        false
                    } else chain.proceed()
                }
            }.onFailure { hookWarning("system.voipSco", it) }
        }
        val clientRoute = symbols.clientRouteAfterStop { method ->
            runCatching {
                val stop = routes.scoStopRequest(method.parameterTypes.single(), redirectedSco) ?: return@runCatching false
                register(SCO_STOP_ID, method) { chain ->
                    if (retired) return@register chain.proceed()
                    val cloned = runCatching { chain.args.firstOrNull()?.let(stop) }
                        .onFailure { hookWarning("system.voipStop", it) }.getOrNull()
                    if (cloned == null) chain.proceed() else chain.proceed(arrayOf(cloned))
                }
            }.onFailure { hookWarning("system.voipStop", it) }.getOrDefault(false)
        }
        clientRoute?.let { method ->
            runCatching {
                val redirect = routes.scoClientRouteRedirector()
                register(SCO_CLIENT_ID, method) { chain ->
                    val args = chain.args
                    if (retired) return@register chain.proceed()
                    // SCO の開始失敗で直前のスピーカー経路に戻される前に、クライアントの要求を差し替える。
                    val target = updateScoClientRoute(settings, redirectedSco, args, { rememberBroker(chain.thisObject) }) {
                        runCatching {
                            redirect(requireNotNull(chain.thisObject), true, args[1], args[2])
                        }.onFailure { hookWarning("system.voipClient", it) }.getOrNull()
                    } ?: return@register chain.proceed()
                    recordVoipHit(voipA2dpRoutedHits)
                    chain.proceed(args.toTypedArray().apply { this[2] = target })
                }
            }.onFailure { hookWarning("system.voipClient", it) }
        }
        symbols.getCommunicationDeviceInt()?.let { method ->
            runCatching {
                val activeA2dp = routes.activeA2dpCommunicationDevice()
                register("system.AudioDeviceBroker.getCommunicationDeviceInt", method) { chain ->
                    val stock = chain.proceed()
                    if (retired || !settings.routingEnabled) return@register stock
                    // A2DP は有効な通信機器に含まれないため、実際の出力に対応する Bluetooth 機器を通知する。
                    runCatching { activeA2dp(requireNotNull(chain.thisObject), true, stock) }
                        .onFailure { hookWarning("system.voipActive", it) }.getOrNull() ?: stock
                }
            }.onFailure { hookWarning("system.voipActive", it) }
        }
        symbols.preferredCommunicationDevice()?.let { method ->
            runCatching {
                val route = routes.scoCommunicationFallback()
                register("system.AudioDeviceBroker.preferredCommunicationDevice", method) { chain ->
                    // SCO 要求中は純正が既定機器を破棄するため、優先機器の段階で出力を選ぶ。
                    val stock = chain.proceed()
                    runCatching {
                        if (retired || !settings.routingEnabled) return@runCatching stock
                        route(requireNotNull(chain.thisObject), true, stock)
                            ?.also { recordVoipHit(voipA2dpRoutedHits) }
                    }.getOrNull() ?: stock
                }
            }.onFailure { hookWarning("system.voipPreferred", it) }
        }
        symbols.defaultCommunicationDevice()?.let { method ->
            runCatching {
                val route = routes.a2dpDefault()
                register("system.AudioDeviceBroker.getDefaultCommunicationDevice", method) { chain ->
                    // 純正処理の例外を既定機器なしと取り違えない。
                    val stock = chain.proceed()
                    if (stock != null) return@register stock
                    runCatching {
                        route(requireNotNull(chain.thisObject), !retired && settings.routingEnabled)
                            ?.also { recordVoipHit(voipA2dpRoutedHits) }
                    }.getOrNull()
                }
            }.onFailure { hookWarning("system.voipA2dp", it) }
        }
        micPolicy = routes.builtinMicPolicy()
        micPreference = BuiltinMicPreference(loader)
        symbols.updateCommunicationRoute()?.let { method ->
            register("system.AudioDeviceBroker.updateCommunicationRoute", method) { chain ->
                interceptRouteUpdate({ chain.proceed() }) { routeReady ->
                    rememberBroker(chain.thisObject)
                    updateMicPreference(routeReady)
                }
            }
        }
        val messages = symbols.micRouteMessages()
        val restoreDevices = symbols.restoreDevicesMessage
        symbols.brokerHandler()?.let { method ->
            val outerBroker = symbols.outerBrokerField(method)
            register("system.AudioDeviceBroker.BrokerHandler.handleMessage", method) { chain ->
                val what = (chain.args.firstOrNull() as? Message)?.what
                if (!retired && outerBroker != null) {
                    runCatching { rememberBroker(outerBroker.get(chain.thisObject)) }.getOrDefault(Unit)
                }
                val result = chain.proceed()
                if (!retired && what != null && what in messages) runCatching {
                    updateMicPreference(forceReapply = what == restoreDevices)
                }.getOrDefault(Unit)
                result
            }
        }
    }

    private fun rememberBroker(broker: Any?) {
        if (!retired && broker != null && lastBroker.get() !== broker) lastBroker = WeakReference(broker)
    }

    private fun refreshMicPreference() {
        val broker = lastBroker.get()
        // 変更通知のスレッドで機器一覧のロックを取らず、経路変更と同じ順序で再判定する。
        if (!retired && settings.routingEnabled && broker != null) {
            val queued = runCatching {
                val handler = broker.javaClass.instanceField("mBrokerHandler").get(broker) as Handler
                handler.post { if (!retired) runCatching { updateMicPreference() }.getOrDefault(Unit) }
            }.getOrDefault(false)
            if (queued) return
        }
        updateMicPreference()
    }

    private fun updateMicPreference(routeReady: Boolean = true, forceReapply: Boolean = false) {
        val mic = micPreference ?: return
        val previous = mic.presetSummary
        val added = mic.update(forceReapply = forceReapply) {
            val current = settings
            val broker = lastBroker.get()
            if (retired || !routeReady || !current.routingEnabled || broker == null) BuiltinMicScope.NONE
            else micPolicy?.invoke(broker, current.voipEnabled, current.micDisabled) ?: BuiltinMicScope.NONE
        }
        if (added) recordVoipHit(voipMicForcedHits)
        else if (previous != mic.presetSummary) sync.scheduleAsyncSync(forceReport = false)
    }

    private fun recordVoipHit(counter: AtomicLong) {
        runCatching {
            counter.incrementAndGet()
            sync.scheduleAsyncSync(forceReport = false)
        }.getOrDefault(Unit)
    }

    private fun register(id: String, method: Method, intercept: (Chain) -> Any?): Boolean = runCatching {
        val brokerMethod = method.declaringClass.name == BROKER
        module.hook(method).setId(id).intercept { chain ->
            reloadGate.invoke(chain) {
                if (settings.shouldIntercept(id)) intercept(chain) else {
                    // 未同期時も後から録音経路を更新できるよう、純正の管理オブジェクトだけを覚える。
                    if (brokerMethod) rememberBroker(chain.thisObject)
                    chain.proceed()
                }
            }
        }
        ids.add(id)
    }.onFailure { hookWarning(id, it) }.isSuccess

    private fun interceptMessageMutesMusic(chain: Chain, expectedConfigChangeMsg: Int): Boolean {
        // 設定変更だけを判定から外し、同時に待機中の切断や機器切替は純正の判定に任せる。
        val decision = runCatching {
            if (retired) return@runCatching null
            val msg = chain.args.firstOrNull() as? Int ?: return@runCatching null
            val enabled = settings.fastSwitchEnabled
            if (!FastSwitchPolicy.suppressConfigChangeMute(enabled, msg, expectedConfigChangeMsg)) return@runCatching null
            muteSuppressedHits.incrementAndGet()
            sync.scheduleAsyncSync(forceReport = false)
            false
        }.getOrNull()
        return decision ?: (chain.proceed() as Boolean)
    }

    private fun recoverA2dp(recovery: A2dpRecovery, chain: Chain, failedMethod: Method?) {
        if (retired || !settings.masterEnabled) return
        if (recovery.recover(chain.thisObject, chain.args, failedMethod)) {
            a2dpRecoverHits.incrementAndGet()
            sync.scheduleAsyncSync(forceReport = false)
        }
    }

    private fun interceptConfigChange(
        chain: Chain, profileField: Field, hasSendHook: Boolean, recovery: A2dpRecovery?,
    ): Any? {
        // 前の通知が消費されていなくても、次の失敗や別プロファイルに持ち越さない。
        runCatching { pendingUnmuteDeadline.remove() }.getOrDefault(Unit)
        return configChangeGuard.intercept({ chain.proceed() }) { original ->
            if (retired) return@intercept original
            if (original == 0) {
                if (recovery != null) a2dpRecoveryGuard.intercept({ original }) {
                    recoverA2dp(recovery, chain, failedMethod = null)
                }
                return@intercept original
            }
            val info = chain.args.firstOrNull() ?: return@intercept original
            val profile = profileField.getInt(info)
            val enabled = settings.fastSwitchEnabled
            val (nextDelay, arm) = FastSwitchPolicy.shortenConfigChangeReturn(enabled, profile, original, hasSendHook)
            if (arm) {
                pendingUnmuteDeadline.set(SystemClock.uptimeMillis() + FastSwitchPolicy.PENDING_UNMUTE_WINDOW_MS)
            }
            if (nextDelay != original) {
                configShortenedHits.incrementAndGet()
                sync.scheduleAsyncSync(forceReport = false)
            }
            nextDelay
        }
    }

    private fun interceptSend(chain: Chain, expectedMsg: Int): Any? {
        val updated = runCatching {
            rememberBroker(chain.thisObject)
            val deadline = pendingUnmuteDeadline.get()
            if (retired || deadline == null) return@runCatching null
            val args = chain.args
            val delay = args[5] as Int
            val (nextDelay, clear) = FastSwitchPolicy.shortenUnmuteSendDelay(
                settings.fastSwitchEnabled, true, SystemClock.uptimeMillis(), deadline,
                args[0] as Int, expectedMsg, args[2] as Int, args[3] as Int, args[4], delay)
            if (clear) pendingUnmuteDeadline.remove()
            if (nextDelay == delay) return@runCatching null
            val copy = args.toTypedArray().apply { this[5] = nextDelay }
            unmuteShortenedHits.incrementAndGet()
            sync.scheduleAsyncSync(forceReport = false)
            copy
        }.getOrNull()
        // 例外時にも同一メッセージを二重に配送しない。
        return if (updated == null) chain.proceed() else chain.proceed(updated)
    }
}
