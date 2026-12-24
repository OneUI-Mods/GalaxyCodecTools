package net.ryuya_dev.galaxycodectools

import android.annotation.SuppressLint
import android.os.Bundle
import android.os.Handler
import android.os.Message
import android.os.SystemClock
import dev.ryuya.xposedkit.HotReloadGate
import io.github.libxposed.api.XposedInterface.Chain
import java.lang.ref.WeakReference
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong

private const val BROKER = "com.android.server.audio.AudioDeviceBroker"
private const val INVENTORY = "com.android.server.audio.AudioDeviceInventory"
private const val BT_HELPER = "com.android.server.audio.BtHelper"
private const val ATTRIBUTES = "android.media.AudioDeviceAttributes"
private const val SEND_ID = "system.AudioDeviceBroker.sendIILMsg"
private const val CONFIG_ID = "system.AudioDeviceInventory.onBluetoothDeviceConfigChange"
private const val MUTE_ID = "system.AudioDeviceBroker.messageMutesMusic"

/** クラス探索とフィールドのアクセス許可はフック登録時に完了させる。 */
internal class SystemAudioSymbols(private val loader: ClassLoader) {
    private fun methods(owner: String, name: String, result: Class<*>): List<Method> = runCatching {
        loader.loadClass(owner).declaredMethods.filter {
            it.name == name && !Modifier.isStatic(it.modifiers) && !Modifier.isAbstract(it.modifiers) &&
                !it.isBridge && it.returnType == result
        }
    }.getOrDefault(emptyList())

    fun configChanges(): List<Pair<Method, Field>> =
        methods(INVENTORY, "onBluetoothDeviceConfigChange", Integer.TYPE).mapNotNull { method ->
            runCatching {
                val type = method.parameterTypes.firstOrNull() ?: return@mapNotNull null
                if ("BtDeviceInfo" !in type.name) return@mapNotNull null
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

    fun sendMessage(): Method? {
        val int = Integer.TYPE
        return brokerMethod("sendIILMsg", Void.TYPE, int, int, int, int, Any::class.java, int)
    }

    fun messageMutesMusic(): Method? = brokerMethod("messageMutesMusic", java.lang.Boolean.TYPE, Integer.TYPE)

    fun checkMessagesMuteMusic(): Method? = brokerMethod("checkMessagesMuteMusic", Void.TYPE, Integer.TYPE)

    fun startBluetoothSco(): Method? = runCatching {
        val attribution = loader.loadClass("android.content.AttributionSource")
        methods(BT_HELPER, "startBluetoothSco", java.lang.Boolean.TYPE).singleOrNull {
            it.parameterTypes.contentEquals(arrayOf(String::class.java, attribution))
        }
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

/** 必要なメンバーを登録時に解決し、機種差で使えない経路だけを除外する。 */
internal class CallAudioRoutes(private val loader: ClassLoader) {
    private val broker = loader.loadClass(BROKER)
    private val owner = broker.instanceField("mAudioModeOwner")
    private val mode = owner.type.instanceField("mMode")
    private val uid = owner.type.instanceField("mUid")

    private class Outputs(broker: Class<*>) {
        private val inventory = broker.instanceField("mDeviceInventory")
        private val first = inventory.type.getDeclaredMethod("getFirstConnectedDeviceOfTypes", Set::class.java)
            .apply { isAccessible = true }
        val info = first.returnType
        val type = info.instanceField("mDeviceType")

        fun connected(broker: Any, types: Set<Int>): Any? =
            first.invoke(inventory.get(broker), types)?.takeIf { type.getInt(it) in types }
    }

    private val outputs = runCatching { Outputs(broker) }.getOrNull()

    fun scoBlocker(): (Any, Boolean, Boolean, Any?) -> Boolean {
        val deviceBroker = loader.loadClass(BT_HELPER).instanceField("mDeviceBroker")
        val getUid = loader.loadClass("android.content.AttributionSource").getMethod("getUid").apply {
            check(!Modifier.isStatic(modifiers) && returnType == Integer.TYPE)
            isAccessible = true
        }
        return block@{ helper, keep, disableMic, attribution ->
            if ((!keep && !disableMic) || attribution == null) return@block false
            // 呼び出し元を確認できないときは、電話サービスの SCO 要求を妨げない。
            val callerUid = runCatching { getUid.invoke(attribution) as Int }.getOrNull() ?: return@block false
            if (callerUid < 0) return@block false
            val current = owner.get(deviceBroker.get(helper))
            CallAudioPolicy.shouldBlockBluetoothSco(keep, disableMic, mode.getInt(current), uid.getInt(current), callerUid)
        }
    }

    private fun connectedOutput(): (Any, Set<Int>) -> Any? {
        val devices = requireNotNull(outputs)
        val address = devices.info.instanceField("mDeviceAddress")
        val name = devices.info.instanceField("mDeviceName")
        val output = loader.loadClass(ATTRIBUTES).getDeclaredConstructor(Integer.TYPE, String::class.java,
            String::class.java).apply { isAccessible = true }
        return { broker, types ->
            devices.connected(broker, types)?.let { device ->
                output.newInstance(devices.type.getInt(device), address.get(device), name.get(device))
            }
        }
    }

    fun a2dpDefault(): (Any, Boolean) -> Any? {
        val devices = requireNotNull(outputs)
        val output = connectedOutput()
        return route@{ broker, enabled ->
            if (!enabled) return@route null
            val current = owner.get(broker)
            if (!CallAudioPolicy.shouldUseA2dpDefaultCommunicationDevice(enabled, mode.getInt(current),
                    uid.getInt(current), stockDevicePresent = false,
                    hasWiredOrUsbOutput = devices.connected(broker, CallAudioPolicy.wiredOrUsbOutputs) != null))
                return@route null
            output(broker, CallAudioPolicy.a2dpOutputs) ?: output(broker, CallAudioPolicy.bleOutputs)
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
            val current = owner.get(broker)
            // 純正が機器を選んでいる場合はその種別を優先し、未選択のときだけ要求を調べる。
            val stockType = stock?.let { getType.invoke(it) as Int }
            val scoRequested = stock == null &&
                requested?.invoke(broker, CallAudioPolicy.DEVICE_TYPE_BLUETOOTH_SCO) == true
            if (!CallAudioPolicy.shouldRedirectScoCommunicationDevice(enabled, mode.getInt(current),
                    uid.getInt(current), stockType, scoRequested)) return@route null
            output(broker, CallAudioPolicy.a2dpOutputs) ?: output(broker, CallAudioPolicy.bleOutputs)
        }
    }

    fun builtinMicPolicy(): (Any, Boolean, Boolean) -> BuiltinMicScope {
        val devices = requireNotNull(outputs)
        val preferred = broker.instanceField("mPreferredCommunicationDevice")
        val getType = preferred.type.getMethod("getType").apply { isAccessible = true }
        return route@{ broker, keep, disableMic ->
            if (!keep && !disableMic) return@route BuiltinMicScope.NONE
            val current = owner.get(broker)
            val audioMode = mode.getInt(current)
            if (audioMode == CallAudioPolicy.MODE_IN_CALL ||
                (!disableMic && audioMode != CallAudioPolicy.MODE_IN_COMMUNICATION)) return@route BuiltinMicScope.NONE
            val preferredType = preferred.get(broker)?.let { getType.invoke(it) as Int }
            CallAudioPolicy.builtinMicScope(keep, disableMic, audioMode, uid.getInt(current), preferredType,
                devices.connected(broker, CallAudioPolicy.bluetoothOutputs) != null,
                devices.connected(broker, CallAudioPolicy.wiredOrUsbInputs) != null)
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

/** 委譲先は純正の戻り値を保ち、最外側の成功時だけ待ち時間を調整する。 */
internal class ConfigChangeGuard {
    private val active = ThreadLocal<Boolean>()

    inline fun intercept(proceed: () -> Any?, onSuccess: (Int) -> Int): Any? {
        val outermost = active.get() != true
        if (outermost) active.set(true)
        try {
            val original = runCatching(proceed).getOrDefault(0)
            if (!outermost || original !is Int || original <= 0) return original
            return runCatching { onSuccess(original) }.getOrDefault(original)
        } finally {
            if (outermost) active.remove()
        }
    }
}

internal fun formatSystemAudioState(
    state: String, cfg: Long, unmute: Long, nomute: Long, voipSco: Long = 0L, voipA2dp: Long = 0L, voipMic: Long = 0L,
    btMicOff: Boolean = false, micPresets: String = "-",
): String = "$state;cfg=$cfg;unmute=$unmute;nomute=$nomute;voipSco=$voipSco;voipA2dp=$voipA2dp;voipMic=$voipMic" +
    (if (btMicOff || micPresets != "-") ";btMicOff=$btMicOff;micPresets=$micPresets" else "")

internal class SystemAudioHooks(private val module: HookEntry, val loader: ClassLoader) {
    // マスターと個別設定を同時に切り替えた際に、新旧の組み合わせで有効化しない。
    private data class Settings(
        val masterEnabled: Boolean = true,
        val fastSampleRateSwitch: Boolean = true,
        val keepHighQualityInVoip: Boolean = false,
        val disableBluetoothMic: Boolean = false,
    ) {
        val fastSwitchEnabled get() = masterEnabled && fastSampleRateSwitch
        val voipEnabled get() = masterEnabled && keepHighQualityInVoip
        val micDisabled get() = masterEnabled && disableBluetoothMic
        val routingEnabled get() = voipEnabled || micDisabled
    }

    private val reloadGate = HotReloadGate { hookWarning("system.retire", it) }
    private val retired get() = reloadGate.isRetired
    @Volatile private var settings = Settings()
    @Volatile private var lastBroker = WeakReference<Any>(null)
    private var micPolicy: ((Any, Boolean, Boolean) -> BuiltinMicScope)? = null
    @Volatile private var micPreference: BuiltinMicPreference? = null
    private val configShortenedHits = AtomicLong()
    private val unmuteShortenedHits = AtomicLong()
    private val muteSuppressedHits = AtomicLong()
    private val voipScoBlockedHits = AtomicLong()
    private val voipA2dpRoutedHits = AtomicLong()
    private val voipMicForcedHits = AtomicLong()
    val ids = CopyOnWriteArraySet<String>()
    private val configChangeGuard = ConfigChangeGuard()
    private val pendingUnmuteDeadline = ThreadLocal<Long>()
    private val sync = SystemAudioSync(::reportState) { master, fast, keep, disableMic ->
        settings = Settings(master, fast, keep, disableMic)
        refreshMicPreference()
    }

    init {
        reloadGate.addRetireAction {
            runCatching { micPreference?.update { BuiltinMicScope.NONE } }
            lastBroker.clear()
            runCatching { sync.retire() }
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
            settings.micDisabled, micPreference?.presetSummary ?: "-")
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

    // ホット更新では純正の機器管理オブジェクトだけを渡し、旧世代の録音経路は引き継がない。
    fun currentBroker(): Any? = lastBroker.get()

    fun install(previous: Bundle? = null, previousBroker: Any? = null) {
        reloadGate.track()
        // 再取得までの間も無効化された設定を尊重する。
        settings = Settings(
            previous?.getBoolean("masterEnabled", true) ?: true,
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
        symbols.configChanges().forEachIndexed { index, (method, profile) ->
            val id = if (index == 0) CONFIG_ID else "$CONFIG_ID.overload$index"
            register(id, method) { chain -> interceptConfigChange(chain, profile, hasSendHook) }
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
                    } else runCatching { chain.proceed() as Boolean }.getOrDefault(false)
                }
            }.onFailure { hookWarning("system.voipSco", it) }
        }
        symbols.preferredCommunicationDevice()?.let { method ->
            runCatching {
                val route = routes.scoCommunicationFallback()
                register("system.AudioDeviceBroker.preferredCommunicationDevice", method) { chain ->
                    // SCO 要求中は純正が既定機器を破棄するため、優先機器の段階で出力を選ぶ。
                    val stock = runCatching { chain.proceed() }.getOrElse { return@register null }
                    val enabled = !retired && settings.routingEnabled
                    if (!enabled) return@register stock
                    runCatching {
                        route(requireNotNull(chain.thisObject), enabled, stock)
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
                    val stock = runCatching { chain.proceed() }.getOrElse { return@register null }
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
                val updated = runCatching { chain.proceed() }.isSuccess
                runCatching {
                    rememberBroker(chain.thisObject)
                    updateMicPreference(updated)
                }
                null
            }
        }
        val messages = symbols.micRouteMessages()
        val restoreDevices = symbols.restoreDevicesMessage
        symbols.brokerHandler()?.let { method ->
            val outerBroker = symbols.outerBrokerField(method)
            register("system.AudioDeviceBroker.BrokerHandler.handleMessage", method) { chain ->
                val what = (chain.args.firstOrNull() as? Message)?.what
                if (!retired && outerBroker != null) runCatching { rememberBroker(outerBroker.get(chain.thisObject)) }
                val result = chain.proceed()
                if (!retired && what != null && what in messages) runCatching {
                    updateMicPreference(forceReapply = what == restoreDevices)
                }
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
                handler.post { if (!retired) runCatching { updateMicPreference() } }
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
        }
    }

    private fun register(id: String, method: Method, intercept: (Chain) -> Any?): Boolean = runCatching {
        module.hook(method).setId(id).intercept { chain ->
            reloadGate.invoke(chain) { intercept(chain) }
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
        // 純正判定は一度だけ呼び、判定自体も失敗した場合はミュートを維持する。
        return decision ?: runCatching { chain.proceed() as Boolean }.getOrDefault(true)
    }

    private fun interceptConfigChange(chain: Chain, profileField: Field, hasSendHook: Boolean): Any? {
        // 前の通知が消費されていなくても、次の失敗や別プロファイルに持ち越さない。
        runCatching { pendingUnmuteDeadline.remove() }.getOrDefault(Unit)
        return configChangeGuard.intercept({ chain.proceed() }) { original ->
            if (retired) return@intercept original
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
        return runCatching {
            if (updated == null) chain.proceed() else chain.proceed(updated)
        }.getOrNull()
    }
}
