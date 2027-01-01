package net.ryuya_dev.galaxycodectools

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.ParcelUuid
import android.os.SystemClock
import io.github.libxposed.api.XposedInterface.Chain
import java.lang.ref.WeakReference
import java.lang.reflect.Array as ReflectArray
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

private const val CONFIG = "android.bluetooth.BluetoothLeAudioCodecConfig"
private const val PACKAGE = "com.android.bluetooth.le_audio."
private const val NATIVE = "LeAudioNativeInterface"
private const val LE_AUDIO_FALLBACK_MS = 1_500L
private const val GROUP_STREAM_STATUS_IDLE = 0
private const val GROUP_STREAM_STATUS_STREAMING = 1

/** 初期化の引数は OS によって異なる。設定配列を含む最短の候補を宣言メソッドの取得順で選ぶ。 */
internal class LeAudioInit(methods: Array<Method>, arrayType: Class<*>) {
    val method = methods.asSequence().filter {
        it.name == "init" && it.returnType == Void.TYPE && arrayType in it.parameterTypes
    }.minByOrNull { it.parameterCount } ?: throw NoSuchMethodException("$NATIVE.init(${arrayType.name})")
    val configIndex = method.parameterTypes.indexOf(arrayType)

    fun updatedArgs(args: List<Any?>, configs: Any?): Array<Any?> =
        args.toTypedArray().apply { this[configIndex] = configs }
}

// ART が短い初期化処理をインライン展開するため、世代ごとに異なる呼び出し元を対象にする。
internal fun leAudioInitCallers(service: Class<*>): List<Executable> =
    service.declaredConstructors.toList() + service.declaredMethods.filter { it.name == "start" }

internal fun leAudioGameCallers(service: Class<*>): List<Executable> =
    service.declaredMethods.filter { it.name == "processGameImportanceChange" || it.name == "onUidImportance" }

private fun callers(owner: Class<*>?, name: String) =
    runCatching { owner?.declaredMethods?.filter { it.name == name } }.getOrNull().orEmpty()

internal fun leAudioBroadcastCallers(service: Class<*>?, bass: Class<*>?): List<Executable> =
    callers(service, "createBroadcast") + callers(bass, "connect")

// ブロードキャストのメタデータと純正の配列は共有するため、変更があるときだけ引数を複製する。
internal fun broadcastArgs(enabled: Boolean, args: List<Any?>): Array<Any?>? {
    val original = args.getOrNull(4) as? IntArray ?: return null
    val updated = LeAudioPolicy.enforceBroadcastHighQuality(enabled, original)
    return if (updated === original) null else args.toTypedArray().apply { this[4] = updated }
}

// 旧方向は純正側の切断判定に必要なので、新しい方向だけから入力を除く。
internal fun leAudioInputArgs(disableBluetoothMicActive: Boolean, args: List<Any?>): Array<Any?>? {
    val directions = args.getOrNull(3) as? Int ?: return null
    val masked = LeAudioPolicy.maskAudioDirections(disableBluetoothMicActive, directions)
    return if (masked == directions) null else args.toTypedArray().apply { this[3] = masked }
}

private fun leAudioInputField(service: Any) =
    service.javaClass.getDeclaredField("mActiveAudioInDevice").apply { isAccessible = true }

private fun leAudioInputNotifier(loader: ClassLoader, service: Any, deviceType: Class<*>): ((Any?, Any?) -> Unit)? {
    val manager = service.profileField("mAudioManager") ?: return null
    val infoType = loader.loadClass("android.media.BluetoothProfileConnectionInfo")
    val bool = java.lang.Boolean.TYPE
    val info = infoType.profileMethod("createLeAudioInfo", bool, bool).invoke(null, false, false) ?: return null
    val notify = manager.javaClass.profileMethod("handleBluetoothActiveDeviceChanged", deviceType, deviceType, infoType)
    return { next, previous -> notify.invoke(manager, next, previous, info) }
}

// 同一グループ内の更新では、純正処理が入力を消しても解除を通知せずに false を返すことがある。
internal fun updateLeAudioInput(
    loader: ClassLoader, service: Any?, disableBluetoothMicActive: Boolean, args: List<Any?>,
    proceed: (Array<Any?>?) -> Any?,
): Any? {
    val updated = leAudioInputArgs(disableBluetoothMicActive, args) ?: return proceed(null)
    if (service == null) return proceed(updated)
    val input = runCatching { leAudioInputField(service) }.getOrNull() ?: return proceed(updated)
    val previous = runCatching { input.get(service) }.getOrNull() ?: return proceed(updated)
    val result = proceed(updated)
    if (result == false) runCatching {
        if (input.get(service) == null) leAudioInputNotifier(loader, service, input.type)?.invoke(null, previous)
    }.onFailure { hookWarning("leaudio.input", it) }
    return result
}

// 呼び出し元はメインスレッド。専用ハンドラがない版だけサービスをロックして直接更新する。
internal fun dispatchLeAudioInput(
    service: Any, post: ((Runnable) -> Boolean)? = (service.profileField("mHandler") as? Handler)?.let { it::post },
    update: () -> Unit,
) {
    if (post == null) synchronized(service, update)
    else check(post(Runnable { update() })) { "LE Audio のハンドラが入力更新を受け付けませんでした" }
}

// 入力が登録済みの場合は次のグループ更新を待たずに解除する。通知中に切り替わった機器は消さない。
internal fun unregisterLeAudioInput(loader: ClassLoader, service: Any, stillDisabled: () -> Boolean) {
    val input = leAudioInputField(service)
    val previous = input.get(service) ?: return
    val notify = leAudioInputNotifier(loader, service, input.type) ?: return
    if (!stillDisabled() || input.get(service) !== previous) return
    input.set(service, null)
    if (runCatching { notify(null, previous) }.isFailure && input.get(service) == null) {
        input.set(service, previous)
    }
}

// 両方のグループ番号が分かるときは、機器の切り替え途中でないことも確かめる。
private fun supportsLeAudioInput(service: Any, deviceType: Class<*>, outDevice: Any): Boolean {
    val activeGroup = service.profileCall("getActiveGroupId") as? Int
    val lookup = runCatching { service.javaClass.profileMethod("getGroupId", deviceType) }.getOrNull()
    val groupId = if (lookup == null) activeGroup else lookup.invoke(service, outDevice) as? Int
    if (groupId == null || groupId < 0 || (activeGroup != null && activeGroup != groupId)) return false
    val group = service.javaClass.profileMethod("getGroupDescriptor", Integer.TYPE).invoke(service, groupId)
    val descriptor = if (group is Optional<*>) group.orElse(null) else group
    val direction = (descriptor.profileField("mDirection") as? Number)?.toInt() ?: return false
    return direction >= 0 && direction and LeAudioPolicy.DIRECTION_IN != 0
}

// 出力中のグループで入力方向を確認できた場合だけ、再接続を待たずにマイクを戻す。
internal fun registerLeAudioInput(loader: ClassLoader, service: Any, stillEnabled: () -> Boolean) {
    runCatching {
        val input = leAudioInputField(service)
        if (!stillEnabled() || input.get(service) != null) return
        val outDevice = service.profileField("mActiveAudioOutDevice") ?: return
        if (!supportsLeAudioInput(service, input.type, outDevice)) return

        val notify = leAudioInputNotifier(loader, service, input.type) ?: return
        if (!stillEnabled() || input.get(service) != null ||
            service.profileField("mActiveAudioOutDevice") !== outDevice) return
        input.set(service, outDevice)
        // 通知に失敗しても、純正側が新しく設定した入力は取り消さない。
        if (runCatching { notify(outDevice, null) }.isFailure && input.get(service) === outDevice) {
            input.set(service, null)
        }
    }.getOrDefault(Unit)
}

internal val CodecSettings.assistantActive get() = leAudioActive || auracastHighQualityActive

internal fun leAudioPolicyCallers(phonePolicy: Class<*>?, service: Class<*>?): List<Executable> =
    callers(phonePolicy, "processInitProfilePriorities") + callers(service, "deviceConnected")

private fun Any?.uuidStrings(): List<String> = when (this) {
    is Array<*> -> mapNotNull { it?.toString() }
    is Iterable<*> -> mapNotNull { it?.toString() }
    else -> emptyList()
}

// 同じ機器への再要求でも、前の要求でキューに入った通知やタイマーを区別する。
internal class PendingLeAudioProbe(
    private val address: String, startedAt: Long, private val onTimeout: (PendingLeAudioProbe) -> Unit,
) : Runnable {
    private val deadline = startedAt + LE_AUDIO_PROBE_TIMEOUT_MS

    fun expired(now: Long) = now >= deadline

    fun targets(device: BluetoothDevice) = address.equals(device.address, ignoreCase = true)

    fun accepts(deviceAddress: String, uuidStrings: Iterable<String>, now: Long) =
        address == deviceAddress && !expired(now) && LeAudioPolicy.hasLeAudioUuid(uuidStrings)

    fun acceptsBass(deviceAddress: String, uuidStrings: Iterable<String>, now: Long) =
        address == deviceAddress && !expired(now) && LeAudioPolicy.hasBassUuid(uuidStrings)

    override fun run() = onTimeout(this)
}

// 開始時は両方のミュート状態を確認できた場合だけ介入する。
internal fun canMuteLeAudioGroup(isGroupMuted: Boolean?, isSystemMusicMuted: Boolean?) =
    isGroupMuted == false && isSystemMusicMuted == false

// 自分で送ったミュートが VCP に反映されても、システム側で明示的にミュートされた場合だけ解除を控える。
internal fun shouldUnmuteLeAudioGroup(hasVolumeControlService: Boolean, isSystemMusicMuted: Boolean?) =
    hasVolumeControlService && isSystemMusicMuted != true

/** 切替前から再生再開直後まで、同じグループへの連続した要求を一度のミュートにまとめる。 */
internal class LeAudioSwitchMuteController(
    private val postDelayed: (Runnable, Long) -> Boolean,
    private val removeCallbacks: (Runnable) -> Unit,
    private val isStreaming: (Int) -> Boolean,
    private val canMute: (Int) -> Boolean,
    private val shouldUnmute: (Int) -> Boolean,
    private val sendMute: (Int) -> Boolean,
    private val sendUnmute: (Int, String) -> Unit,
) {
    companion object {
        const val PRE_SWITCH_MUTE_DELAY_MS = 70L
        const val POST_STREAM_UNMUTE_DELAY_MS = 70L
        const val NO_RECONFIG_UNMUTE_TIMEOUT_MS = 600L
        const val MAX_MUTE_DURATION_MS = 1_800L
    }

    private enum class Phase { WAITING_PRE_DELAY, WAITING_RECONFIG, WAITING_POST_DELAY }

    // 取り消し時点で既に取り出された古いタイマーは、同じグループの次の切替にも作用させない。
    private inner class Timer {
        private var pending: Runnable? = null

        fun cancel() {
            val timer = pending ?: return
            pending = null
            removeCallbacks(timer)
        }

        fun schedule(delay: Long, action: () -> Unit): Boolean {
            cancel()
            val timer = object : Runnable {
                override fun run() {
                    synchronized(this@LeAudioSwitchMuteController) {
                        if (pending !== this) return
                        pending = null
                        action()
                    }
                }
            }
            pending = timer
            if (postDelayed(timer, delay)) return true
            pending = null
            return false
        }
    }

    private val preDelay = Timer()
    private val postDelay = Timer()
    private val noReconfig = Timer()
    private val maxTimeout = Timer()
    private var mutedGroupId: Int? = null
    private var phase: Phase? = null
    private var sawIdleOrReconfig = false
    private var pendingExecute: (() -> Unit)? = null

    @Synchronized fun isWaitingForSwitch(groupId: Int) =
        mutedGroupId == groupId && phase == Phase.WAITING_PRE_DELAY

    @Synchronized fun beginSwitch(groupId: Int, execute: () -> Unit) {
        if (mutedGroupId != null && mutedGroupId != groupId) release("group_changed")
        if (mutedGroupId == groupId) {
            if (phase == Phase.WAITING_PRE_DELAY) {
                pendingExecute = execute
                return
            }
            postDelay.cancel()
            noReconfig.cancel()
            executeSwitch(execute)
            if (mutedGroupId == groupId && !scheduleMaximum()) release("schedule_failed")
            return
        }
        if (!isStreaming(groupId) || !canMute(groupId) || !sendMute(groupId)) {
            execute()
            return
        }
        mutedGroupId = groupId
        phase = Phase.WAITING_PRE_DELAY
        sawIdleOrReconfig = false
        pendingExecute = execute
        if (!scheduleMaximum() || !preDelay.schedule(PRE_SWITCH_MUTE_DELAY_MS, ::executePending)) {
            release("schedule_failed")
            execute()
        }
    }

    private fun scheduleMaximum() = maxTimeout.schedule(MAX_MUTE_DURATION_MS) { release("max_timeout") }

    private fun executePending() {
        val execute = pendingExecute ?: return
        pendingExecute = null
        executeSwitch(execute)
    }

    private fun executeSwitch(execute: () -> Unit) {
        phase = Phase.WAITING_RECONFIG
        sawIdleOrReconfig = false
        execute()
        // 送信中に同期的に再構成が始まった場合や、送信不要で解除された場合は予約しない。
        if (phase == Phase.WAITING_RECONFIG && !sawIdleOrReconfig &&
            !noReconfig.schedule(NO_RECONFIG_UNMUTE_TIMEOUT_MS) { release("no_reconfig") }) {
            release("schedule_failed")
        }
    }

    @Synchronized fun onCodecConfigChanged(groupId: Int) {
        if (mutedGroupId != groupId || phase != Phase.WAITING_RECONFIG) return
        sawIdleOrReconfig = true
        noReconfig.cancel()
    }

    @Synchronized fun onGroupStreamStatus(groupId: Int, streaming: Boolean) {
        if (mutedGroupId != groupId || phase != Phase.WAITING_RECONFIG) return
        if (!streaming) {
            onCodecConfigChanged(groupId)
        } else if (sawIdleOrReconfig) {
            phase = Phase.WAITING_POST_DELAY
            if (!postDelay.schedule(POST_STREAM_UNMUTE_DELAY_MS) { release("stream_resumed") }) {
                release("stream_resumed")
            }
        }
    }

    @Synchronized fun release(reason: String) {
        val groupId = mutedGroupId ?: return
        preDelay.cancel()
        postDelay.cancel()
        noReconfig.cancel()
        maxTimeout.cancel()
        pendingExecute = null
        mutedGroupId = null
        phase = null
        sawIdleOrReconfig = false
        if (shouldUnmute(groupId)) sendUnmute(groupId, reason)
    }
}

// 同じ接続と設定で試す候補を最初の要求時に固定し、以後は現在の構成より上の候補だけを残す。
internal class LeAudioPreferenceQueue(
    candidates: List<LeAudioCodecSpec>,
    private val postDelayed: (Runnable, Long) -> Boolean,
    private val removeCallbacks: (Runnable) -> Unit,
) {
    private val ordered = candidates.toList()
    private var position = 0
    private var target: LeAudioCodecSpec? = null
    private var pending: Runnable? = null
    private var finished = false
    // 再生開始までタイマーの予約を保留し、予約に失敗した場合の処理だけを引き継ぐ。
    private var deferredExhausted: (() -> Unit)? = null
    @get:Synchronized val waitingForStream get() = deferredExhausted != null
    private val canAdvance get() = !finished && !waitingForStream && pending == null

    @Synchronized fun cancel() {
        finished = true
        deferredExhausted = null
        pending?.let(removeCallbacks)
        pending = null
    }

    @Synchronized fun confirm(current: LeAudioCodecSpec?) {
        if (target?.matchesCurrent(current) == true) cancel()
    }

    fun onStreamingStarted(current: LeAudioCodecSpec?, retry: () -> Unit) {
        val exhausted = synchronized(this) {
            if (finished) return
            confirm(current)
            deferredExhausted ?: return
        }
        startTimer(exhausted, retry)
    }

    private fun nextIndex(candidates: List<LeAudioCodecSpec>) = (position until ordered.size).firstOrNull { index ->
        candidates.any { ordered[index].matchesCurrent(it) }
    }

    // ミュート前の確認では、候補の消費も反映待ちの解除も行わない。
    @Synchronized fun hasNext(candidates: List<LeAudioCodecSpec>) = canAdvance && nextIndex(candidates) != null

    @Synchronized fun finishIfExhausted(candidates: List<LeAudioCodecSpec>): Boolean {
        if (!canAdvance || nextIndex(candidates) != null) return false
        cancel()
        return target != null
    }

    // 反映待ちの間に選択可能な構成が再通知されても、待ち時間を変えずに次の候補を保留する。
    fun advance(
        candidates: List<LeAudioCodecSpec>, streaming: Boolean, send: (LeAudioCodecSpec) -> Unit,
        exhausted: () -> Unit, retry: () -> Unit,
    ) {
        val next = synchronized(this) {
            if (!canAdvance) return
            val index = nextIndex(candidates)
            if (index == null) {
                if (!finishIfExhausted(candidates)) return
                null
            } else {
                position = index + 1
                target = ordered[index]
                if (!streaming) deferredExhausted = exhausted
                target
            }
        }
        if (next == null) {
            exhausted()
            return
        }
        send(next)
        if (streaming) startTimer(exhausted, retry)
    }

    private fun startTimer(exhausted: () -> Unit, retry: () -> Unit) {
        val scheduled = synchronized(this) {
            if (finished || pending != null) return
            deferredExhausted = null
            val timer = object : Runnable {
                override fun run() {
                    synchronized(this@LeAudioPreferenceQueue) {
                        if (pending !== this) return
                        pending = null
                    }
                    retry()
                }
            }
            pending = timer
            postDelayed(timer, LE_AUDIO_FALLBACK_MS)
        }
        if (!scheduled) {
            cancel()
            exhausted()
        }
    }
}

// 接続が切れてもサービスの保存設定は残る。消去済みのグループには同じ要求を繰り返さない。
internal class LeAudioPreferenceState {
    private val requested = mutableSetOf<Int>()
    private val cleared = mutableSetOf<Int>()
    private var clearPending = false

    @Synchronized fun modeChanged(wasEnabled: Boolean, enabled: Boolean) {
        if (enabled) {
            clearPending = false
            cleared.clear()
        } else if (wasEnabled) {
            clearPending = true
        }
    }

    @Synchronized fun sent(groupId: Int) {
        requested.add(groupId)
        cleared.remove(groupId)
    }

    @Synchronized fun needsClear(groupId: Int): Boolean {
        if (groupId in cleared) clearPending = false
        return clearPending || groupId in requested
    }

    @Synchronized fun cleared(groupId: Int) {
        requested.remove(groupId)
        cleared.add(groupId)
        clearPending = false
    }

    @Synchronized fun reloadState() = arrayOf(requested.toIntArray(), cleared.toIntArray(), clearPending)

    @Synchronized fun restore(previous: Array<*>) {
        (previous.getOrNull(0) as? IntArray)?.let { requested.addAll(it.toList()) }
        (previous.getOrNull(1) as? IntArray)?.let { cleared.addAll(it.toList()) }
        if (previous.getOrNull(2) == true) clearPending = true
    }
}

internal fun suppressLeAudioGameDisable(
    gameMode: Boolean, manualGameMode: Boolean?, manualGroupId: Int?, selectedGroupId: Int?,
    manualOutputFrameDuration: Int? = null,
): Boolean {
    if (manualGroupId != null && selectedGroupId != null && manualGroupId != selectedGroupId) return gameMode
    if (manualGameMode == false ||
        (manualOutputFrameDuration != null && manualOutputFrameDuration != LeAudioPolicy.FRAME_7500)) return false
    return gameMode || manualGameMode == true
}

internal fun leAudioGameMethod(owner: Class<*>): Method? = try {
    owner.getDeclaredMethod("setInGame", java.lang.Boolean.TYPE)
} catch (_: NoSuchMethodException) {
    // ゲームモード制御がない機種では登録対象から外す。
    null
}

internal fun leAudioHookStatus(installed: Int, hasSetInGame: Boolean): String = when (installed) {
    0 -> "unmatched"
    (if (hasSetInGame) 5 else 4) -> "installed"
    else -> "partial"
}

// 診断ログの 1 行上限を超える場合も、個々の構成を途中で分断しない。
internal fun leAudioSelectableLines(
    id: Int, outputs: List<LeAudioCodecSpec>, inputs: List<LeAudioCodecSpec>,
): List<String> = buildList {
    val out = mutableListOf<String>()
    val input = mutableListOf<String>()
    var length = 0
    fun flush() {
        add("group=$id out=[${out.joinToString(", ")}] in=[${input.joinToString(", ")}]")
        out.clear()
        input.clear()
        length = 0
    }
    fun collect(values: List<LeAudioCodecSpec>, destination: MutableList<String>) {
        for (value in values) {
            val detail = LeAudioPolicy.formatCodecDetailed(value)
            if (length + detail.length > 900) flush()
            destination.add(detail)
            length += detail.length + 2
        }
    }
    collect(outputs, out)
    collect(inputs, input)
    flush()
}

// 機種側が両方の識別子を公開する場合だけ名前を補う。識別できない場合は従来の表示を保つ。
internal class LeAudioVendorIds(private val type: Class<*>) {
    private fun optional(name: String) = runCatching { type.profileMethod(name) }.getOrNull()
    val vendorCompany = optional("getVendorCompanyId")
    val company = optional("getCompanyId")
    val codec = optional("getVendorCodecId")
}

internal fun leAudioVendorLabel(value: Any, ids: LeAudioVendorIds = LeAudioVendorIds(value.javaClass)): String? {
    fun read(method: Method?) = runCatching { method?.invoke(value) as? Int }.getOrNull()
    val company = read(ids.vendorCompany) ?: read(ids.company) ?: return null
    return LeAudioPolicy.vendorCodecLabel(company, read(ids.codec) ?: return null)
}

// 対象のクラスローダーごとに一組だけ保持し、読み取り専用の経路ではビルダーを解決しない。
internal class LeAudioConfigs(loader: ClassLoader) {
    val type: Class<*> = loader.loadClass(CONFIG)
    val arrayType: Class<*> = ReflectArray.newInstance(type, 0).javaClass
    private val fields = listOf("CodecPriority", "SampleRate", "BitsPerSample", "ChannelCount", "FrameDuration",
        "OctetsPerFrame", "MinOctetsPerFrame", "MaxOctetsPerFrame")
    // 欠けているメソッドも記録し、非対応の機種で毎回探索しない。
    private val codecType by lazy { runCatching { type.profileMethod("getCodecType") } }
    private val getters by lazy { fields.associateWith { runCatching { type.profileMethod("get$it") } } }
    private val vendorIds by lazy { LeAudioVendorIds(type) }
    private val builder by lazy { loader.loadClass("$CONFIG\$Builder") }
    private val constructor by lazy { builder.getConstructor() }
    private val setters by lazy {
        (fields + "CodecType").associateWith { runCatching { builder.profileMethod("set$it", Integer.TYPE) } }
    }
    private val buildMethod by lazy { builder.getMethod("build") }
    private val preferences = ConcurrentHashMap<Class<*>, Result<Method>>()

    fun preferenceMethod(owner: Class<*>) = preferences.computeIfAbsent(owner) {
        runCatching { it.profileMethod("setCodecConfigPreference", Integer.TYPE, type, type) }
    }

    fun types(values: Array<*>) = values.mapNotNull { value -> value?.let { codecType.getOrThrow().invoke(it) as Int } }

    fun read(value: Any?): LeAudioCodecSpec? {
        if (value == null) return null
        fun get(name: String) = getters.getValue(name).getOrThrow().invoke(value) as Int
        val codec = codecType.getOrThrow().invoke(value) as Int
        return LeAudioCodecSpec(
            codec, get("CodecPriority"), get("SampleRate"), get("BitsPerSample"),
            get("ChannelCount"), get("FrameDuration"), get("OctetsPerFrame"),
            get("MinOctetsPerFrame"), get("MaxOctetsPerFrame"),
            if (codec == LeAudioPolicy.CODEC_VENDOR_SPECIFIC) leAudioVendorLabel(value, vendorIds) else null,
        )
    }

    fun list(values: Any?) = (values as? Array<*>)?.mapNotNull(::read).orEmpty()

    fun build(spec: LeAudioCodecSpec): Any {
        val instance = constructor.newInstance()
        fun set(name: String, value: Int) {
            setters.getValue(name).getOrThrow().invoke(instance, value)
        }
        set("CodecType", spec.codecType)
        set("CodecPriority", spec.priority)
        set("SampleRate", spec.sampleRate)
        set("BitsPerSample", spec.bitsPerSample)
        set("ChannelCount", spec.channelCount)
        set("FrameDuration", spec.frameDuration)
        set("OctetsPerFrame", spec.octetsPerFrame)
        set("MinOctetsPerFrame", spec.minOctetsPerFrame)
        set("MaxOctetsPerFrame", spec.maxOctetsPerFrame)
        return requireNotNull(buildMethod.invoke(instance))
    }

    fun augment(original: Any?): Any? {
        if (original !is Array<*>) return original
        val specs = types(original).map { LeAudioCodecSpec(it) }
        val extra = LeAudioPolicy.augmentOffloadCodecList(specs, enabled = true, unlockOpus = true).drop(specs.size)
        if (extra.isEmpty()) return original
        // 純正の LC3、ベンダー固有情報、空き枠を含めて全要素をそのまま引き継ぐ。
        val result = ReflectArray.newInstance(type, original.size + extra.size)
        System.arraycopy(original, 0, result, 0, original.size)
        extra.forEachIndexed { index, spec -> ReflectArray.set(result, original.size + index, build(spec)) }
        return result
    }
}

internal data class LeAudioLiveSnapshot(
    val serviceAvailable: Boolean = false,
    val device: BluetoothDevice? = null,
    val supported: Boolean = false,
    val enabled: Boolean = false,
    val gameModeAvailable: Boolean = false,
    val inGame: Boolean = false,
    val connected: Boolean = false,
    val active: Boolean = false,
    val groupId: Int = -1,
    val currentOutput: LeAudioCodecSpec? = null,
    val currentInput: LeAudioCodecSpec? = null,
    val selectableOutputs: List<LeAudioCodecSpec> = emptyList(),
    val memberDevices: List<BluetoothDevice> = emptyList(),
) {
    // 左右の代表が入れ替わっても、接続メンバーが同じなら画面の選択を保つ。
    val key: String
        get() = memberDevices.minOfOrNull { it.audioKey(groupId) } ?: device?.audioKey(groupId).orEmpty()

    fun deviceForKey(key: String): BluetoothDevice? {
        fun matches(item: BluetoothDevice) = item.audioKey(groupId) == key ||
            (item.address.isNullOrBlank() && item.audioKey() == key)
        return device?.takeIf(::matches) ?: memberDevices.firstOrNull(::matches)
    }
}

internal class LeAudioHooks(
    private val context: Context,
    private val loader: ClassLoader,
    private val enqueue: (Runnable) -> Unit,
    private val postDelayed: (Runnable, Long) -> Boolean,
    private val removeCallbacks: (Runnable) -> Unit,
    private val liveChanged: () -> Unit,
    private val publish: (groupId: Int?) -> Unit,
) {
    constructor(
        context: Context, loader: ClassLoader, handler: Handler, liveChanged: () -> Unit, publish: (Int?) -> Unit,
    ) : this(context, loader, handler::post, handler::postDelayed, handler::removeCallbacks, liveChanged, publish)

    companion object {
        const val ACTIVE_CHANGED = "android.bluetooth.action.LE_AUDIO_ACTIVE_DEVICE_CHANGED"
        const val CONNECTION_CHANGED = "android.bluetooth.action.LE_AUDIO_CONNECTION_STATE_CHANGED"
    }

    internal data class Group(
        val id: Int,
        val input: Any? = null,
        val output: Any? = null,
        val inputs: Array<*>? = null,
        val outputs: Array<*>? = null,
        val currentInput: LeAudioCodecSpec? = null,
        val currentOutput: LeAudioCodecSpec? = null,
        val selectableInputs: List<LeAudioCodecSpec> = emptyList(),
        val selectableOutputs: List<LeAudioCodecSpec> = emptyList(),
    ) {
        fun withCurrent(configs: LeAudioConfigs, input: Any?, output: Any?) = copy(
            input = input, output = output, currentInput = configs.read(input), currentOutput = configs.read(output),
        )

        fun withSelectable(configs: LeAudioConfigs, inputs: Array<*>?, outputs: Array<*>?) = copy(
            inputs = inputs, outputs = outputs,
            selectableInputs = configs.list(inputs), selectableOutputs = configs.list(outputs),
        )

        fun preferredOutputs(settings: CodecSettings) = LeAudioPolicy.selectPreferredOutputs(
            selectableOutputs, currentOutput, settings.leAudioMode, settings.leAudioUnlockOpus)
    }

    private val configs by lazy { LeAudioConfigs(loader) }
    private val ownGameCall = ThreadLocal<Boolean>()
    @Volatile private var settings = CodecSettings(masterEnabled = false)
    // ユニキャストの再試行は settings の同一性を使うため、拡張だけの変更では差し替えない。
    @Volatile private var extensions = settings
    private val preferenceState = LeAudioPreferenceState()
    @Volatile private var fallback: LeAudioPreferenceQueue? = null
    @Volatile private var lastSwitchSettings: CodecSettings? = null
    @Volatile private var retired = false
    @Volatile private var status = "unmatched"
    @Volatile private var summary = ""
    // ハンドラーで更新し、ライブ表示用の作業スレッドでも参照する。
    private val groups = ConcurrentHashMap<Int, Group>()
    @Volatile private var selected: Group? = null
    @Volatile private var manualOutput: LeAudioCodecSpec? = null
    @Volatile private var manualGameMode: Boolean? = null
    @Volatile private var manualGroupId: Int? = null
    @Volatile private var native = WeakReference<Any>(null)
    private val streamingGroups: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    private val switchMute = LeAudioSwitchMuteController(
        postDelayed = postDelayed,
        removeCallbacks = removeCallbacks,
        isStreaming = { isGroupStreaming(native.get().profileField("mService") ?: leAudioService(), it) },
        canMute = ::canMuteGroup,
        shouldUnmute = { shouldUnmuteLeAudioGroup(volumeControlService() != null, systemMusicMuted()) },
        sendMute = { sendVcpMute(it, mute = true, reason = "switch") },
        sendUnmute = { groupId, reason -> sendVcpMute(groupId, mute = false, reason = reason) },
    )
    @Volatile private var inGame: Boolean? = null
    @Volatile private var gameRequested = false
    @Volatile private var offloadTypes: List<Int>? = null
    @Volatile private var gameMethod: Method? = null
    @Volatile private var policyHooksInstalled = false
    @Volatile private var pendingProbe: PendingLeAudioProbe? = null
    private var probeState: String? = null

    private val CodecSettings.gameMode get() = leAudioActive && leAudioMode == LeAudioMode.LOW_LATENCY
    private val CodecSettings.usePreference get() = leAudioActive && leAudioMode != LeAudioMode.AUTO

    private fun hasManualOverride(groupId: Int) = manualOutput != null && manualGroupId == groupId

    private fun clearManualOverride() {
        manualOutput = null
        manualGameMode = null
        manualGroupId = null
    }

    fun stateSummary() = summary.ifEmpty { status }

    private fun liveService() = leAudioService() ?: native.get().profileField("mService")

    // LE と Classic の UUID が別々のキャッシュにある場合も、取得できた側の情報を残す。
    @SuppressLint("MissingPermission")
    private fun deviceUuids(device: BluetoothDevice, adapter: Any? = loader.adapterService()): List<String> =
        adapter.profileCall("getRemoteUuids", device).uuidStrings() +
            runCatching { device.uuids.uuidStrings() }.getOrDefault(emptyList())

    private fun supportsLeAudio(device: BluetoothDevice, service: Any?) =
        LeAudioPolicy.hasLeAudioUuid(deviceUuids(device, A2dpSymbols(loader).getAdapterService(service)))

    private fun serviceSnapshot(service: Any?) = LeAudioLiveSnapshot(
        serviceAvailable = service != null,
        gameModeAvailable = gameMethod != null,
        inGame = inGame == true,
    )

    fun liveSnapshots(): List<LeAudioLiveSnapshot> = liveSnapshots(liveService())

    private fun liveSnapshots(service: Any?): List<LeAudioLiveSnapshot> {
        if (service == null) return emptyList()
        val active = service.profileDevices("getActiveDevices")
        val activeKeys = active.mapTo(mutableSetOf()) { it.audioKey() }
        // アクティブな側を先頭にし、グループ未確定の機器はアドレスごとに分ける。
        val devices = (active + service.profileDevices("getConnectedDevices")).distinctBy { it.audioKey() }
        val membersByGroup = devices.groupBy { device ->
            val id = service.profileCall("getGroupId", device) as? Int ?: -1
            id to if (id >= 0) "" else device.audioKey()
        }
        val common = serviceSnapshot(service)
        return membersByGroup.map { (key, members) ->
            val groupId = key.first
            val group = selected?.takeIf { it.id == groupId } ?: groups[groupId]
            common.copy(
                device = members.first(), memberDevices = members,
                supported = true, enabled = true, connected = true,
                active = members.first().audioKey() in activeKeys,
                groupId = groupId,
                // 未使用の方向に返る CODEC_INVALID は診断用に残し、ライブ表示からだけ除く。
                currentOutput = group?.currentOutput?.takeIf { it.codecType != LeAudioPolicy.CODEC_INVALID },
                currentInput = group?.currentInput?.takeIf { it.codecType != LeAudioPolicy.CODEC_INVALID },
                selectableOutputs = group?.selectableOutputs.orEmpty(),
            )
        }
    }

    fun snapshotForDevice(device: BluetoothDevice) = snapshotForDevice(device, liveSnapshots())

    fun snapshotForDevice(device: BluetoothDevice, snapshots: List<LeAudioLiveSnapshot>): LeAudioLiveSnapshot {
        val key = device.audioKey()
        snapshots.firstOrNull { it.deviceForKey(key) != null }?.let { return it }
        // 別の機器の接続やポリシーを引き継がず、指定された機器の情報だけを参照する。
        val service = liveService()
        return serviceSnapshot(service).copy(
            device = device,
            supported = supportsLeAudio(device, service),
            enabled = service.profileCall("getConnectionPolicy", device) == LeAudioPolicy.CONNECTION_POLICY_ALLOWED,
        )
    }

    fun liveSnapshot(fallbackDevice: BluetoothDevice?): LeAudioLiveSnapshot {
        if (fallbackDevice != null) return snapshotForDevice(fallbackDevice)
        val service = liveService()
        return liveSnapshots(service).firstOrNull() ?: serviceSnapshot(service)
    }

    fun setDeviceLeAudioEnabled(
        enable: Boolean, fallbackDevice: BluetoothDevice?, onDone: (Boolean, String) -> Unit,
    ) = setDeviceLeAudioEnabled(enable, fallbackDevice, explicitTarget = false, onDone = onDone)

    fun setDeviceLeAudioEnabled(
        enable: Boolean, fallbackDevice: BluetoothDevice?, explicitTarget: Boolean, onDone: (Boolean, String) -> Unit,
    ) = post("live.toggle") {
        val reason = runCatching {
            setDeviceLeAudioEnabled(liveService(), enable, fallbackDevice, explicitTarget)
        }.getOrDefault("failed")
        onDone(reason.isEmpty(), reason)
    }

    internal fun setDeviceLeAudioEnabled(service: Any?, enable: Boolean, fallbackDevice: BluetoothDevice?): String =
        setDeviceLeAudioEnabled(service, enable, fallbackDevice, explicitTarget = false)

    internal fun setDeviceLeAudioEnabled(
        service: Any?, enable: Boolean, fallbackDevice: BluetoothDevice?, explicitTarget: Boolean,
    ): String {
        if (explicitTarget && fallbackDevice == null) return "no_device"
        val snapshots = liveSnapshots(service)
        val connected = if (explicitTarget) {
            val key = requireNotNull(fallbackDevice).audioKey()
            snapshots.firstOrNull { it.deviceForKey(key) != null }
        } else snapshots.firstOrNull()
        val device = connected?.device ?: fallbackDevice ?: return "no_device"
        if (service == null || connected == null && !supportsLeAudio(device, service)) return "unsupported"
        // 片耳の切断で一覧が変わる前に、操作する左右の機器を確定する。
        val targets = connected?.memberDevices ?: listOf(device)
        // 遅れて届く UUID 通知による再有効化を防ぎ、他機器の探索は維持する。
        cancelPendingProbe(if (explicitTarget) targets else null)
        val accepted = if (enable) {
            var requested = false
            for (target in targets) {
                val policy = service.profileCall("getConnectionPolicy", target)
                if (requestConnection(service, target, policy == LeAudioPolicy.CONNECTION_POLICY_ALLOWED)) requested = true
            }
            requested
        } else {
            var allForbidden = true
            // 未接続の機器はポリシー変更だけで成否を判定する。
            var allDisconnected = connected != null
            for (target in targets) {
                val changed = service.profileCall("setConnectionPolicy", target, LeAudioPolicy.CONNECTION_POLICY_FORBIDDEN)
                if (changed != true) allForbidden = false
                if (connected != null && service.profileCall("disconnect", target) != true) allDisconnected = false
            }
            restoreClassicAudio(service, targets)
            allForbidden || allDisconnected
        }
        return when {
            accepted -> ""
            enable && !settings.leAudioActive -> "disabled"
            else -> "failed"
        }
    }

    fun activateDevice(device: BluetoothDevice, onDone: (Boolean, String) -> Unit) = post("live.activate") {
        val service = liveService()
        val reason = when {
            service == null -> "unsupported"
            service.profileCall("setActiveDevice", device) == true -> ""
            else -> "failed"
        }
        onDone(reason.isEmpty(), reason)
    }

    fun requestManualGameMode(enable: Boolean, onDone: (Boolean, String) -> Unit) = post("live.game") {
        val reason = runCatching {
            if (gameMethod == null) return@runCatching "unsupported"
            val service = liveService()
            val instance = service.profileField("mNativeInterface") ?: native.get() ?: return@runCatching "unsupported"
            remember(instance)
            val current = settings
            setGame(instance, enable)
            manualGameMode = enable
            selected?.let { manualGroupId = it.id }
            if (retired || current !== settings) clearManualOverride()
            context.diagnostic("leaudio.game", "manual=$enable")
            ""
        }.getOrDefault("failed")
        onDone(reason.isEmpty(), reason)
    }

    fun requestManualOutput(spec: LeAudioCodecSpec?, onDone: (Boolean, String) -> Unit) =
        requestManualOutput(spec, groupId = -1, onDone = onDone)

    fun requestManualOutput(
        spec: LeAudioCodecSpec?, groupId: Int = -1, onDone: (Boolean, String) -> Unit,
    ) = post("live.output") {
        val reason = runCatching {
            val group = selected ?: return@runCatching "no_device"
            val service = liveService() ?: return@runCatching "unsupported"
            // タップ後に出力先が変わっていたら、新しいグループへ要求を転送しない。
            if (groupId >= 0 && groupId != group.id) return@runCatching "no_device"
            if (activeGroup(service, group.id) != group.id) return@runCatching "no_device"
            val instance = service.profileField("mNativeInterface") ?: native.get() ?: return@runCatching "unsupported"
            if (spec != null && spec !in LeAudioPolicy.manualOutputs(group.selectableOutputs, group.currentOutput)) {
                return@runCatching "not_selectable"
            }
            val current = settings
            cancelFallback()
            switchMute.release("manual")
            val previousGroupId = manualGroupId
            val previousOutput = manualOutput
            val previousGameMode = manualGameMode
            var accepted = false
            try {
                if (spec == null) {
                    clearManualOverride()
                    accepted = clearCodecPreference(instance, service, group, current)
                    // 動作モードが自動でも、手動で有効にしたゲームモードはここで戻す。
                    if (accepted && !retired && settings === current &&
                        (current.usePreference || previousGameMode != null)) {
                        reconcile(instance, group.id, request = true)
                    }
                } else {
                    manualGroupId = group.id
                    manualOutput = spec
                    // 低遅延モードのままでは、手動指定した 10 ms が 7.5 ms に戻される。
                    if (spec.frameDuration != LeAudioPolicy.FRAME_7500 && (gameRequested || inGame == true)) {
                        setGame(instance, false)
                        manualGameMode = false
                    }
                    val input = LeAudioPolicy.selectMatchingInput(group.selectableInputs, group.currentInput, spec)
                    accepted = setCodecPreference(instance, service, group.id, input, spec, current)
                    if (accepted) {
                        preferenceState.sent(group.id)
                        context.diagnostic("leaudio.manual", "group=${group.id} " +
                            "in=${LeAudioPolicy.formatCodecDetailed(input)} out=${LeAudioPolicy.formatCodecDetailed(spec)}")
                    }
                }
            } finally {
                if (retired || current !== settings) clearManualOverride()
                else if (!accepted) {
                    manualGroupId = previousGroupId
                    manualOutput = previousOutput
                    manualGameMode = previousGameMode
                }
            }
            if (accepted) "" else "failed"
        }.getOrDefault("failed")
        onDone(reason.isEmpty(), reason)
    }

    // 旧モジュールの型を持ち越さず、接続中の純正オブジェクトと要求の所有権だけを渡す。
    fun reloadState(): Array<Any?> {
        val group = selected
        return arrayOf(native.get(), inGame, gameRequested, group?.id, group?.input, group?.output,
            group?.inputs, group?.outputs, offloadTypes?.toIntArray(), preferenceState.reloadState(), settings.usePreference)
    }

    fun retire() {
        retired = true
        // ホット更新ではこの直後にハンドラーの予約がすべて破棄される。
        clearManualOverride()
        clearActiveGroup("retired")
        cancelPendingProbe()
        native.clear()
    }

    private fun guarded(event: String, action: () -> Unit) {
        runCatching(action).onFailure { context.hookError("leaudio.$event", it) }
    }

    // 純正コールバックの処理が終わってから、グループ更新・要求・診断通知を直列化する。
    private fun post(event: String, action: () -> Unit) {
        if (retired) return
        guarded(event) {
            enqueue task@{
                if (retired) return@task
                guarded(event, action)
                guarded("report", ::report)
            }
        }
    }

    private fun report() {
        // 診断の要約は候補数を制限しているため、差分がなくてもライブ表示は更新する。
        if (!retired) liveChanged()
        val group = selected
        val current = settings
        val extra = extensions
        val next = LeAudioPolicy.formatStateSummary(
            status, group?.id, group?.currentOutput, group?.selectableOutputs.orEmpty(), current.leAudioMode, inGame,
            current.leAudioActive, group?.currentInput, offloadTypes,
            policyBypass = current.leAudioActive && policyHooksInstalled, probeState = probeState,
            auracast = extra.auracastHighQualityActive, codecExt = extra.leAudioCodecExtensionActive,
            btMicOff = extra.disableBluetoothMicActive,
        )
        if (next != summary && !retired) {
            summary = next
            publish(group?.id)
        }
    }

    @Synchronized fun apply(newSettings: CodecSettings) {
        val old = settings
        val oldExtensions = extensions
        extensions = newSettings
        if (oldExtensions.disableBluetoothMicActive != newSettings.disableBluetoothMicActive) {
            post("input") {
                if (newSettings.disableBluetoothMicActive != extensions.disableBluetoothMicActive) return@post
                val service = leAudioService() ?: native.get().profileField("mService") ?: return@post
                dispatchLeAudioInput(service) {
                    if (retired || newSettings.disableBluetoothMicActive != extensions.disableBluetoothMicActive)
                        return@dispatchLeAudioInput
                    guarded("input") {
                        if (newSettings.disableBluetoothMicActive) {
                            unregisterLeAudioInput(loader, service) { !retired && extensions.disableBluetoothMicActive }
                        } else {
                            registerLeAudioInput(loader, service) { !retired && !extensions.disableBluetoothMicActive }
                        }
                    }
                }
            }
        }
        if (old.leAudioActive == newSettings.leAudioActive &&
            old.leAudioMode == newSettings.leAudioMode && old.leAudioUnlockOpus == newSettings.leAudioUnlockOpus) {
            if (oldExtensions.auracastHighQualityActive != newSettings.auracastHighQualityActive ||
                oldExtensions.leAudioCodecExtensionActive != newSettings.leAudioCodecExtensionActive) {
                post("extensions", ::cancelDisabledProbe)
            }
            return
        }
        clearManualOverride()
        cancelFallback()
        preferenceState.modeChanged(old.usePreference, newSettings.usePreference)
        lastSwitchSettings = null
        settings = newSettings
        post("apply") {
            if (settings !== newSettings) return@post
            cancelDisabledProbe()
            val instance = native.get() ?: if (old.usePreference && !newSettings.usePreference) {
                leAudioService().profileField("mNativeInterface")
            } else null
            if (instance == null) {
                switchMute.release("idle")
                return@post
            }
            remember(instance)
            reconcile(instance, fromApply = true)
        }
    }

    fun bluetoothOff() = post("off") {
        cancelPendingProbe()
        probeState = null
        reset("bluetooth_off")
    }

    // CIS 再構成中も一時的に非アクティブになるため、手動指定は接続の終了まで保持する。
    private fun clearActiveGroup(reason: String) {
        switchMute.release(reason)
        streamingGroups.clear()
        cancelFallback()
        selected = null
    }

    private fun reset(reason: String = "reset") {
        clearManualOverride()
        clearActiveGroup(reason)
        groups.clear()
        native.clear()
        inGame = null
        gameRequested = false
        offloadTypes = null
    }

    fun activeDeviceChanged(connected: Boolean) = post("active") {
        if (!connected) {
            clearActiveGroup("disconnected")
        } else {
            val instance = native.get() ?: leAudioService().profileField("mNativeInterface") ?: return@post
            remember(instance)
            reconcile(instance)
        }
    }

    fun connectionChanged() = post("connection") {
        val service = liveService() ?: return@post
        val devices = service.profileCall("getConnectedDevices") as? Collection<*> ?: return@post
        if (devices.isEmpty()) {
            clearManualOverride()
            clearActiveGroup("disconnected")
            return@post
        }
        val id = manualGroupId ?: return@post
        if (devices.none { it is BluetoothDevice && service.profileCall("getGroupId", it) == id }) {
            clearManualOverride()
        }
    }

    @Synchronized private fun cancelFallback() {
        fallback?.cancel()
        fallback = null
    }

    private fun remember(instance: Any) {
        if (native.get() === instance) return
        reset()
        native = WeakReference(instance)
    }

    private fun updateGroup(id: Int, selectable: Boolean, input: Any?, output: Any?) {
        val previous = groups[id]
        if (selectable) {
            val group = (previous ?: Group(id)).withSelectable(configs, input as? Array<*>, output as? Array<*>)
            groups[id] = group
            if (previous == null || group.selectableOutputs != previous.selectableOutputs ||
                group.selectableInputs != previous.selectableInputs) {
                leAudioSelectableLines(id, group.selectableOutputs, group.selectableInputs).forEach {
                    context.diagnostic("leaudio.sel", it)
                }
            }
        } else {
            val group = (previous ?: Group(id)).withCurrent(configs, input, output)
            groups[id] = group
            if (previous == null || group.currentOutput != previous.currentOutput ||
                group.currentInput != previous.currentInput) {
                context.diagnostic("leaudio.cur", "group=$id out=${LeAudioPolicy.formatCodecDetailed(group.currentOutput)} " +
                    "in=${LeAudioPolicy.formatCodecDetailed(group.currentInput)}")
            }
        }
    }

    private fun activeGroup(service: Any?, fallback: Int?): Int? {
        // 複数グループの通知が交錯しても、サービスが非アクティブとした相手には要求しない。
        val id = service.profileCall("getActiveGroupId") as? Int
        if (id != null) return id.takeIf { it >= 0 }
        val devices = service.profileCall("getActiveDevices") as? Collection<*> ?: return fallback
        val device = devices.firstNotNullOfOrNull { it as? BluetoothDevice } ?: return null
        val groupId = service.profileCall("getGroupId", device) as? Int ?: return fallback
        return groupId.takeIf { it >= 0 }
    }

    // 送信前とミュート待機後に同じ条件で判定する。候補の確定通知だけでは次の要求を送らない。
    private inner class SwitchPlan(private val group: Group, private val current: CodecSettings, request: Boolean) {
        private val manual = hasManualOverride(group.id)
        val needsGame = !manual && manualGameMode == null && needsGameSync(current.gameMode)
        val needsClear = !manual && !current.usePreference && preferenceState.needsClear(group.id)
        private val queue = fallback
        private val requestPreference = !manual && current.usePreference && request

        init {
            if (current.usePreference) queue?.confirm(group.currentOutput)
        }

        val candidates = if (requestPreference) group.preferredOutputs(current) else emptyList()
        val needsPref = requestPreference && (queue?.hasNext(candidates) ?: candidates.isNotEmpty())
        val needed get() = needsGame || needsClear || needsPref

        // 最後の候補の反映待ちが終わったときだけ、従来どおり保存済みの要求を消去する。
        fun finishFallback(instance: Any, service: Any?) {
            if (requestPreference && queue?.finishIfExhausted(candidates) == true) {
                clearExhaustedPreference(instance, service, group, current)
            }
        }
    }

    private fun reconcile(
        instance: Any, observed: Int? = selected?.id, request: Boolean = true, retry: LeAudioPreferenceQueue? = null,
        fromApply: Boolean = false,
    ) {
        val service = instance.profileField("mService") ?: leAudioService()
        val id = activeGroup(service, observed)
        val group = id?.let { groups[it] ?: Group(it) }
        if (id != null && manualGroupId != null && id != manualGroupId) clearManualOverride()
        if (selected?.id != id) {
            switchMute.release("group_changed")
            // 新しいグループの再生通知が先に届いている場合は残す。
            if (id == null) streamingGroups.clear() else streamingGroups.retainAll(setOf(id))
            cancelFallback()
        }
        selected = group
        // タイマーの満了直前にサービス側の接続先や設定が変わった場合は、新しい接続先に要求を転送しない。
        if (retired || (retry != null && retry !== fallback)) return
        val current = settings
        if (group == null) {
            // 再構成中にコーデック通知が届いても、手動指定したゲームモードを変更しない。
            if (fromApply) switchMute.release("idle")
            if (manualOutput == null && manualGameMode == null) {
                guarded("setInGame") { syncGame(instance, current.gameMode) }
            }
            return
        }
        // 非アクティブ中の手動操作は、最初に確定したグループに紐付ける。
        if (manualGameMode != null && manualGroupId == null) manualGroupId = group.id
        val plan = SwitchPlan(group, current, request)
        if (current !== settings || retired) return
        // 再生状態の通知がない機種でも、現在構成の通知時に CIS 接続を確認できれば反映待ちを始める。
        val queue = fallback
        if (current.usePreference && queue?.waitingForStream == true && isGroupStreaming(service, group.id)) {
            queue.onStreamingStarted(group.currentOutput) { retryPreference(instance, group.id, current, queue) }
        }
        if (!plan.needed) {
            // 遅延実行が設定通知を追い越して最新設定を送信済みなら、再生再開まで待つ。
            if (fromApply && lastSwitchSettings !== current) switchMute.release("idle")
            plan.finishFallback(instance, service)
            return
        }
        // 現在構成の通知だけで、送信待ちの候補要求を上書きしない。
        if (!request && switchMute.isWaitingForSwitch(group.id)) return
        switchMute.beginSwitch(group.id) {
            guarded("switch") {
                val latest = selected
                if (retired || latest == null || latest.id != group.id || native.get() !== instance ||
                    activeGroup(service, group.id) != group.id) {
                    switchMute.release("group_changed")
                    return@guarded
                }
                val updated = settings
                val next = SwitchPlan(latest, updated, request || updated !== current)
                if (!next.needed) {
                    switchMute.release("noop")
                    next.finishFallback(instance, service)
                    return@guarded
                }
                lastSwitchSettings = updated
                if (next.needsGame) guarded("setInGame") { syncGame(instance, updated.gameMode) }
                if (retired || updated !== settings) return@guarded
                if (next.needsClear) clearCodecPreference(instance, service, latest, updated)
                if (next.needsPref) {
                    advancePreference(instance, service, latest, updated, next.candidates)
                } else {
                    next.finishFallback(instance, service)
                }
            }
            guarded("report", ::report)
        }
    }

    fun groupStreamStatusChanged(instance: Any, groupId: Int, streaming: Boolean) = post("stream") {
        remember(instance)
        if (streaming) streamingGroups.add(groupId) else streamingGroups.remove(groupId)
        switchMute.onGroupStreamStatus(groupId, streaming)
        if (streaming) onStreamingStarted(instance, groupId)
    }

    private fun onStreamingStarted(instance: Any, groupId: Int) {
        val group = selected ?: return
        val current = settings
        if (hasManualOverride(groupId) || group.id != groupId || !current.usePreference) return
        val queue = fallback
        if (queue != null) {
            queue.onStreamingStarted(group.currentOutput) { retryPreference(instance, groupId, current, queue) }
        } else if (group.preferredOutputs(current).isNotEmpty()) {
            reconcile(instance, groupId, request = true)
        }
    }

    private fun retryPreference(instance: Any, groupId: Int, current: CodecSettings, queue: LeAudioPreferenceQueue) {
        if (retired || fallback !== queue || settings !== current) return
        guarded("fallback") { reconcile(instance, groupId, retry = queue) }
        guarded("report", ::report)
    }

    private fun advancePreference(
        instance: Any, service: Any?, group: Group, current: CodecSettings, candidates: List<LeAudioCodecSpec>,
    ) {
        val queue = synchronized(this) {
            if (retired || current !== settings) return
            fallback ?: LeAudioPreferenceQueue(candidates, postDelayed, removeCallbacks)
                .also { fallback = it }
        }
        queue.advance(candidates, streaming = isGroupStreaming(service, group.id), send = { output ->
            val input = LeAudioPolicy.selectMatchingInput(group.selectableInputs, group.currentInput, output)
            guarded("preference") {
                if (setCodecPreference(instance, service, group.id, input, output, current)) {
                    preferenceState.sent(group.id)
                    context.diagnostic("leaudio.pref", "group=${group.id} mode=${current.leAudioMode} " +
                        "in=${LeAudioPolicy.formatCodecDetailed(input)} out=${LeAudioPolicy.formatCodecDetailed(output)}")
                }
            }
        }, exhausted = {
            clearExhaustedPreference(instance, service, group, current)
        }, retry = {
            retryPreference(instance, group.id, current, queue)
        })
    }

    private fun clearExhaustedPreference(instance: Any, service: Any?, group: Group, current: CodecSettings) {
        if (clearCodecPreference(instance, service, group, current)) {
            context.diagnostic("leaudio.pref", "fallback_cleared group=${group.id} mode=${current.leAudioMode}")
        }
    }

    private fun clearCodecPreference(instance: Any, service: Any?, group: Group, current: CodecSettings): Boolean {
        // サービスが入出力の型を照合するので、両方に同じ消去用の設定を渡す。
        val clear = LeAudioPolicy.clearPreferenceSpec(group.currentOutput)
        if (!setCodecPreference(instance, service, group.id, clear, clear, current)) return false
        preferenceState.cleared(group.id)
        context.diagnostic("leaudio.pref", "group=${group.id} clear codecType=${clear.codecType}")
        return true
    }

    private fun setCodecPreference(
        instance: Any, service: Any?, id: Int, input: LeAudioCodecSpec, output: LeAudioCodecSpec, current: CodecSettings,
    ): Boolean {
        val setter = service?.let { configs.preferenceMethod(it.javaClass).getOrNull() }
        // サービスの呼び出し自体が失敗した場合は、その検証を迂回して再送しない。
        val method = setter ?: configs.preferenceMethod(instance.javaClass).getOrThrow()
        val inputConfig = configs.build(input)
        val outputConfig = configs.build(output)
        if (retired || settings !== current) return false
        return method.invoke(if (setter != null) service else instance, id, inputConfig, outputConfig) != false
    }

    internal fun interceptGameChange(instance: Any?, enable: Boolean, proceed: () -> Any?): Any? {
        if (retired || ownGameCall.get() == true) return proceed()
        val suppress = !enable && suppressLeAudioGameDisable(
            settings.gameMode, manualGameMode, manualGroupId, selected?.id, manualOutput?.frameDuration)
        val result = if (suppress) null else proceed()
        if (instance != null) post("game") {
            remember(instance)
            // 外部からの解除を抑止した時点で、以後の解除はモジュールが引き受ける。
            inGame = enable || suppress
            gameRequested = suppress
            if (needsGameSync(settings.gameMode)) reconcile(instance, request = false)
        }
        return result
    }

    private fun needsGameSync(enable: Boolean) =
        !retired && gameMethod != null && (if (enable) inGame != true else gameRequested)

    private fun syncGame(instance: Any, enable: Boolean) {
        // 無効化時の一度の復元を除き、外部が設定したゲームモードには触れない。
        if (enable != settings.gameMode || !needsGameSync(enable)) return
        if (!enable) gameRequested = false
        setGame(instance, enable)
    }

    private fun setGame(instance: Any, enable: Boolean) {
        val method = gameMethod ?: return
        ownGameCall.set(true)
        try {
            method.invoke(instance, enable)
            gameRequested = enable
            inGame = enable
        } finally {
            ownGameCall.remove()
        }
    }

    private fun offload(original: Any?): Any? {
        val current = settings
        if (retired || !current.leAudioActive || !current.leAudioUnlockOpus) return original
        return runCatching { configs.augment(original) }
            .onFailure { context.hookError("leaudio.offload", it) }.getOrDefault(original)
    }

    private fun probeTimedOut(probe: PendingLeAudioProbe) {
        if (retired || pendingProbe !== probe) return
        pendingProbe = null
        probeState = "no_le_uuid"
        guarded("report", ::report)
    }

    private fun cancelDisabledProbe() {
        if (!extensions.assistantActive && pendingProbe != null) {
            cancelPendingProbe()
            probeState = "disabled"
        }
    }

    @Synchronized private fun cancelPendingProbe(targets: List<BluetoothDevice>? = null) {
        val probe = pendingProbe ?: return
        if (targets != null && targets.none(probe::targets)) return
        pendingProbe = null
        removeCallbacks(probe)
    }

    @Synchronized private fun awaitDiscovery(address: String): Boolean {
        if (retired || !extensions.assistantActive) return false
        val probe = PendingLeAudioProbe(address, SystemClock.elapsedRealtime(), ::probeTimedOut)
        pendingProbe = probe
        if (postDelayed(probe, LE_AUDIO_PROBE_TIMEOUT_MS)) return true
        pendingProbe = null
        probeState = "request_failed"
        return false
    }

    private fun leAudioService(adapter: Any? = null) =
        loader.profileService("le_audio.LeAudioService", "getLeAudioService", "getLeAudioService", adapter)

    private fun isGroupStreaming(service: Any?, groupId: Int) =
        groupId in streamingGroups || (selected?.id == groupId && service.profileCall("isCisConnected") == true)

    private fun volumeControlService() =
        loader.profileService("vc.VolumeControlService", "getVolumeControlService", "getVolumeControlService")

    private fun systemMusicMuted(): Boolean? = runCatching {
        context.getSystemService(AudioManager::class.java)?.isStreamMute(AudioManager.STREAM_MUSIC)
    }.getOrNull()

    private fun canMuteGroup(groupId: Int): Boolean {
        val vc = volumeControlService() ?: return false
        if (retired || (vc.profileCall("getConnectedDevices") as? Collection<*>)?.isNotEmpty() != true ||
            vc.profileField("mNativeInterface") == null) return false
        val groupMuted = runCatching {
            vc.javaClass.profileMethod("getGroupMute", Integer.TYPE).invoke(vc, groupId) as? Boolean
        }.getOrNull()
        return canMuteLeAudioGroup(groupMuted, systemMusicMuted())
    }

    // 音量表示を操作せず、VCP でイヤホンに直接送る。
    private fun sendVcpMute(groupId: Int, mute: Boolean, reason: String): Boolean {
        val vcNative = volumeControlService().profileField("mNativeInterface") ?: return false
        return runCatching {
            // 解除用のメソッドがない実装ではミュートを開始しない。
            if (mute) vcNative.javaClass.profileMethod("unmuteGroup", Integer.TYPE)
            val method = vcNative.javaClass.profileMethod(if (mute) "muteGroup" else "unmuteGroup", Integer.TYPE)
            if (method.invoke(vcNative, groupId) == false) return false
            context.diagnostic("leaudio.mute", "group=$groupId action=${if (mute) "mute" else "unmute"} reason=$reason")
            true
        }.onFailure { context.hookError("leaudio.mute", it) }.getOrDefault(false)
    }

    // 探索中に別の LE Audio 機器が接続された場合にも、接続先を切り替えない。
    private fun probeService(adapter: Any? = null): Any? {
        if (!settings.leAudioActive) {
            probeState = "disabled"
            return null
        }
        val service = leAudioService(adapter)
        if (service == null) {
            probeState = "no_service"
            return null
        }
        if (selected != null || (service.profileCall("getConnectedDevices") as? Collection<*>)?.isNotEmpty() == true) {
            probeState = "already_connected"
            return null
        }
        return service
    }

    private fun a2dpService(adapter: Any?) =
        loader.profileService("a2dp.A2dpService", "getA2dpService", "getA2dpService", adapter)

    private fun headsetService(adapter: Any?) =
        loader.profileService("hfp.HeadsetService", "getHeadsetService", "getHeadsetService", adapter)

    private fun probeDevice(adapter: Any?): BluetoothDevice? {
        val a2dp = a2dpService(adapter)
        return a2dp.profileCall("getActiveDevice") as? BluetoothDevice
            ?: headsetService(adapter).profileCall("getActiveDevice") as? BluetoothDevice
            ?: (a2dp.profileCall("getConnectedDevices") as? Collection<*>)?.firstOrNull() as? BluetoothDevice
    }

    private fun requestConnection(service: Any, device: BluetoothDevice, allowed: Boolean): Boolean =
        if (allowed) service.profileCall("connect", device) == true
        else service.profileCall("setConnectionPolicy", device, LeAudioPolicy.CONNECTION_POLICY_ALLOWED) == true

    // One UI が LE Audio 接続時に禁止した Classic を、グループ全体の切断要求後に機器ごとの UUID に従って戻す。
    private fun restoreClassicAudio(leAudio: Any, targets: List<BluetoothDevice>) {
        val adapter = A2dpSymbols(loader).getAdapterService(leAudio)
        val a2dp by lazy(LazyThreadSafetyMode.NONE) { a2dpService(adapter) }
        val headset by lazy(LazyThreadSafetyMode.NONE) { headsetService(adapter) }
        for (target in targets) {
            val uuids = deviceUuids(target, adapter)
            if (LeAudioPolicy.hasA2dpSinkUuid(uuids)) {
                restoreClassicProfile("a2dp", a2dp, target) { retryA2dpAfterLeDisconnect(leAudio, it, target) }
            }
            if (LeAudioPolicy.hasHfpUuid(uuids)) restoreClassicProfile("hfp", headset, target)
        }
    }

    private fun restoreClassicProfile(
        profile: String, service: Any?, target: BluetoothDevice, scheduleRetry: ((Any) -> Unit)? = null,
    ) {
        val policy = service.profileCall("getConnectionPolicy", target) as? Int
        val allowed = policy == LeAudioPolicy.CONNECTION_POLICY_ALLOWED
        val state = service.profileCall("getConnectionState", target) as? Int
        val active = state == BluetoothProfile.STATE_CONNECTED || state == BluetoothProfile.STATE_CONNECTING
        val accepted = when {
            service == null -> false
            allowed && active -> true
            else -> requestConnection(service, target, allowed)
        }
        context.diagnostic("leaudio.classic_restore", "profile=$profile policy=$policy state=$state accepted=$accepted")
        if (service != null && !active) scheduleRetry?.invoke(service)
    }

    // 切断処理と競合した場合だけ一度再試行する。待機中に変更されたポリシーを優先する。
    private fun retryA2dpAfterLeDisconnect(leAudio: Any, a2dp: Any, target: BluetoothDevice) {
        val retry = Runnable {
            if (retired || leAudio.profileCall("getConnectionPolicy", target) != LeAudioPolicy.CONNECTION_POLICY_FORBIDDEN ||
                a2dp.profileCall("getConnectionPolicy", target) != LeAudioPolicy.CONNECTION_POLICY_ALLOWED ||
                a2dp.profileCall("getConnectionState", target) != BluetoothProfile.STATE_DISCONNECTED) return@Runnable
            val accepted = requestConnection(a2dp, target, allowed = true)
            context.diagnostic("leaudio.classic_restore", "profile=a2dp retry=true accepted=$accepted")
        }
        if (!postDelayed(retry, 400L)) context.diagnostic("leaudio.classic_restore", "profile=a2dp retry_scheduled=false")
    }

    private fun enableLeAudioConnection(service: Any, device: BluetoothDevice, discovered: Boolean = false) {
        val policy = service.profileCall("getConnectionPolicy", device) as? Int
        if (retired || !settings.leAudioActive) return
        // 関連プロファイルの切り替えと接続は純正サービスに任せる。
        val allowed = policy == LeAudioPolicy.CONNECTION_POLICY_ALLOWED
        val accepted = requestConnection(service, device, allowed)
        probeState = when {
            !accepted -> "request_failed"
            discovered -> "discovered_enabled"
            allowed -> "connect"
            else -> "enabled"
        }
        context.diagnostic("leaudio.probe", "policy=$policy state=$probeState accepted=$accepted")
    }

    // 保存済みのポリシーに触れるのは明示的な再接続要求で BASS を確認した機器だけ。
    private fun allowBass(adapter: Any?, device: BluetoothDevice) {
        val bass = loader.profileService("bass_client.BassClientService",
            "getBassClientService", "getBassClientService", adapter)
        val policy = bass.profileCall("getConnectionPolicy", device) as? Int
        if (retired || !extensions.assistantActive) return
        val allowed = policy == LeAudioPolicy.CONNECTION_POLICY_ALLOWED ||
            bass.profileCall("setConnectionPolicy", device, LeAudioPolicy.CONNECTION_POLICY_ALLOWED) == true
        probeState = if (allowed) "bass_allowed" else "bass_unavailable"
        context.diagnostic("leaudio.bass", "policy=$policy state=$probeState")
    }

    private fun onUuidsDiscovered(device: BluetoothDevice, values: Any?) {
        val probe = pendingProbe ?: return
        val uuids = values.uuidStrings()
        val now = SystemClock.elapsedRealtime()
        val unicast = probe.accepts(device.address, uuids, now)
        val bass = probe.acceptsBass(device.address, uuids, now)
        if (!unicast && !bass) return
        post("probe.discovered") {
            if (pendingProbe !== probe || probe.expired(SystemClock.elapsedRealtime())) return@post
            val adapter = loader.adapterService()
            if (bass) allowBass(adapter, device)
            if (!settings.leAudioActive) {
                if (bass) cancelPendingProbe()
                return@post
            }
            // BASS 単独の通知ではユニキャストを開始せず、ASCS の通知を引き続き待つ。
            if (!unicast) return@post
            cancelPendingProbe()
            val service = probeService(adapter) ?: return@post
            enableLeAudioConnection(service, device, discovered = true)
        }
    }

    private fun refreshGattCache(adapter: Any?, device: BluetoothDevice): Boolean = runCatching {
        val gatt = loader.profileService("gatt.GattService", "getGattService", "getGattService", adapter)
        val client = requireNotNull(gatt.profileField("mNativeInterface") ?: gatt.profileCall("getNativeInterface"))
        client.javaClass.profileMethod("gattClientRefresh", Integer.TYPE, BluetoothDevice::class.java)
            .invoke(client, 0, device) != false
    }.onFailure { context.hookError("leaudio.probe.refresh", it) }.getOrDefault(false)

    private fun fetchLeUuids(adapter: Any?, device: BluetoothDevice): Boolean {
        // 自動選択では Classic 接続中に SDP だけが走るため、どちらの経路でも LE を指定する。
        val remote = adapter.profileCall("getRemoteDevices")
        return remote.profileCall("fetchUuids", device, BluetoothDevice.TRANSPORT_LE) ?: runCatching {
            BluetoothDevice::class.java.profileMethod("fetchUuidsWithSdp", Integer.TYPE)
                .invoke(device, BluetoothDevice.TRANSPORT_LE) != false
        }.onFailure { context.hookError("leaudio.probe.fetch", it) }.getOrDefault(false)
    }

    // 実行元は BLUETOOTH_CONNECT を持つ Bluetooth プロセス。
    @SuppressLint("MissingPermission")
    fun probeAndConnect() = post("probe") {
        cancelPendingProbe()
        if (!extensions.assistantActive) {
            probeState = "disabled"
            return@post
        }
        val adapter = loader.adapterService()
        val device = probeDevice(adapter)
        if (device == null) {
            probeState = "no_device"
            return@post
        }
        val uuids = (adapter.profileCall("getRemoteUuids", device) ?: runCatching { device.uuids }.getOrNull())
            .uuidStrings()
        if (LeAudioPolicy.hasBassUuid(uuids)) {
            allowBass(adapter, device)
            if (!settings.leAudioActive) return@post
        }
        if (settings.leAudioActive) {
            val service = probeService(adapter) ?: return@post
            if (LeAudioPolicy.hasLeAudioUuid(uuids)) {
                enableLeAudioConnection(service, device)
                return@post
            }
        }
        val address = device.address
        if (!awaitDiscovery(address)) return@post
        val refreshed = refreshGattCache(adapter, device)
        if (retired || !extensions.assistantActive) return@post
        val fetched = fetchLeUuids(adapter, device)
        probeState = "discovering"
        context.diagnostic("leaudio.probe", "refresh=$refreshed fetch=$fetched uuids=${uuids.size}")
    }

    // 機種ごとに有無が異なるため、コーデック制御の登録数には含めない。
    private fun installPolicyHooks(
        service: Class<*>?,
        register: (String, Method, (Chain) -> Any?) -> Boolean,
        deoptimize: (String, List<Executable>) -> Unit,
    ) {
        fun load(name: String) = runCatching { loader.loadClass("com.android.bluetooth.$name") }.getOrNull()
        fun optionalHook(
            owner: Class<*>?, name: String, result: Class<*>?, vararg params: Class<*>, intercept: (Chain) -> Any?,
        ): Boolean {
            val method = runCatching { owner?.getDeclaredMethod(name, *params) }.getOrNull() ?: return false
            return runCatching {
                (result == null || method.returnType == result) &&
                    register("leaudio.${method.declaringClass.simpleName}.$name", method, intercept)
            }.onFailure { context.hookError("leaudio.$name", it) }.getOrDefault(false)
        }

        val deviceType = BluetoothDevice::class.java
        val boxedInt = Int::class.javaObjectType
        val inputHooked = optionalHook(service, "updateActiveInDevice", null,
            deviceType, boxedInt, boxedInt, boxedInt) { chain ->
            updateLeAudioInput(loader, chain.thisObject, !retired && extensions.disableBluetoothMicActive,
                chain.args) { args ->
                if (args == null) chain.proceed() else chain.proceed(args)
            }
        }
        if (inputHooked) guarded("deopt.input") {
            val targets = callers(service, "updateActiveDevices")
            if (targets.isNotEmpty()) deoptimize("deopt.leaudio.input", targets)
        }
        val uuidArray = Array<ParcelUuid>::class.java
        val phonePolicy = load("btservice.PhonePolicy")
        val adapterHooked = optionalHook(load("btservice.AdapterService"), "isLeAudioAllowed",
            java.lang.Boolean.TYPE, deviceType) { chain ->
            if (!retired && settings.leAudioActive && chain.args[0] != null) true else chain.proceed()
        }
        val ssHooked = optionalHook(load("Utils"), "isLeAudioAllowedBySsPolicy",
            java.lang.Boolean.TYPE, deviceType, uuidArray) { chain ->
            val stock = chain.proceed() == true
            if (stock || retired || !settings.leAudioActive) return@optionalHook stock
            val device = chain.args[0] as? BluetoothDevice
            val uuids = chain.args[1].uuidStrings()
            val currentPolicy = device?.let { leAudioService().profileCall("getConnectionPolicy", it) as? Int }
            LeAudioPolicy.shouldAllowBySsPolicy(settings.leAudioActive, stock, uuids, currentPolicy)
        }
        policyHooksInstalled = adapterHooked && ssHooked
        // UUID 通知は純正の戻り値をそのまま返すため、戻り値の型を限定しない。
        optionalHook(phonePolicy, "onUuidsDiscovered", null, deviceType, uuidArray) { chain ->
            val result = chain.proceed()
            if (!retired && extensions.assistantActive && pendingProbe != null) guarded("probe.uuids") {
                val device = chain.args[0] as? BluetoothDevice ?: return@guarded
                onUuidsDiscovered(device, chain.args[1])
            }
            result
        }
        if (adapterHooked || ssHooked) {
            val callers = leAudioPolicyCallers(phonePolicy, service.takeIf { adapterHooked })
            if (callers.isNotEmpty()) deoptimize("deopt.leaudio.policy", callers)
        }

        fun highQuality() = !retired && extensions.auracastHighQualityActive
        val capable = optionalHook(service, "isCapableToReceiveHighQualityBroadcastAudio",
            Optional::class.java, deviceType) { chain ->
            if (highQuality()) Optional.of(true) else chain.proceed()
        }
        val quality = optionalHook(service, "getBroadcastAudioQualityOnSinkCapabilities",
            Integer.TYPE, deviceType) { chain ->
            if (highQuality()) 3 else chain.proceed()
        }
        val perSink = optionalHook(service, "getBroadcastAudioQualityPerSinkCapabilities",
            IntArray::class.java, List::class.java) { chain ->
            val original = chain.proceed()
            if (highQuality() && original is IntArray) LeAudioPolicy.enforceBroadcastHighQuality(true, original)
            else original
        }
        val create = optionalHook(load("le_audio.LeAudioBroadcasterNativeInterface"), "createBroadcast", null,
            java.lang.Boolean.TYPE, String::class.java, ByteArray::class.java, ByteArray::class.java,
            IntArray::class.java, Array<ByteArray>::class.java) { chain ->
            val args = broadcastArgs(highQuality(), chain.args)
            if (args == null) chain.proceed() else chain.proceed(args)
        }
        val assistant = optionalHook(load("Utils"), "isSupportAssistantBySmep", java.lang.Boolean.TYPE, deviceType) { chain ->
            if (!retired && extensions.assistantActive) true else chain.proceed()
        }
        val broadcastCallers = leAudioBroadcastCallers(
            service.takeIf { capable || quality || perSink || create },
            if (assistant) load("bass_client.BassClientService") else null,
        )
        if (broadcastCallers.isNotEmpty()) deoptimize("deopt.leaudio.broadcast", broadcastCallers)
    }

    fun install(
        previous: Array<*>?,
        register: (String, Method, (Chain) -> Any?) -> Boolean,
        deoptimize: (String, List<Executable>) -> Unit = { _, _ -> },
    ) {
        var installed = 0
        fun hook(
            owner: String, name: String, resolve: () -> Method?, required: Boolean = true,
            intercept: (Chain) -> Any?,
        ): Boolean {
            var registered = false
            guarded("$owner.$name") {
                val method = resolve() ?: return@guarded
                if (owner == NATIVE) check(method.returnType == Void.TYPE)
                registered = register("leaudio.$owner.$name", method, intercept)
                if (registered) {
                    if (required) installed++
                    if (name == "setInGame") gameMethod = method
                }
            }
            return registered
        }
        fun method(owner: String, name: String, vararg params: Class<*>) =
            loader.loadClass(PACKAGE + owner).getDeclaredMethod(name, *params)
        fun callback(name: String, selectable: Boolean) {
            hook(NATIVE, name, {
                val type = if (selectable) configs.arrayType else configs.type
                method(NATIVE, name, Integer.TYPE, type, type)
            }) { chain ->
                val result = chain.proceed()
                guarded(name) {
                    val instance = chain.thisObject ?: return@guarded
                    val id = chain.args[0] as Int
                    val input = chain.args[1]
                    val output = chain.args[2]
                    post(name) {
                        remember(instance)
                        if (id < 0) {
                            clearActiveGroup("invalid_group")
                        } else {
                            if (!selectable) switchMute.onCodecConfigChanged(id)
                            updateGroup(id, selectable, input, output)
                            reconcile(instance, id, request = selectable)
                        }
                    }
                }
                result
            }
        }
        val offloadHooked = hook("LeAudioCodecConfig", "getCodecConfigOffloading", {
            method("LeAudioCodecConfig", "getCodecConfigOffloading").also { check(it.returnType == configs.arrayType) }
        }) { chain -> offload(chain.proceed()) }
        val init by lazy { LeAudioInit(loader.loadClass(PACKAGE + NATIVE).declaredMethods, configs.arrayType) }
        val initHooked = hook(NATIVE, "init", { init.method }) { chain ->
            val args = chain.args
            val original = args[init.configIndex]
            val next = offload(original)
            // 初期化の最中に純正側が通知した新しいグループは消さない。
            post("reset") { reset() }
            val result = if (next === original) chain.proceed() else chain.proceed(init.updatedArgs(args, next))
            chain.thisObject?.let { instance ->
                post("init") {
                    remember(instance)
                    guarded("offload") { offloadTypes = (next as? Array<*>)?.let { configs.types(it) } }
                    reconcile(instance)
                }
            }
            result
        }
        val serviceClass = runCatching { loader.loadClass(PACKAGE + "LeAudioService") }.getOrNull()
        if (serviceClass != null && (offloadHooked || initHooked)) {
            guarded("deopt.init") {
                deoptimize("deopt.LeAudioService.init", leAudioInitCallers(serviceClass))
            }
        }
        callback("onAudioGroupCurrentCodecConf", selectable = false)
        callback("onAudioGroupSelectableCodecConf", selectable = true)
        // 通知がない機種ではサービスの CIS 接続状態で再生開始を判定する。
        hook(NATIVE, "onGroupStreamStatus", {
            runCatching { method(NATIVE, "onGroupStreamStatus", Integer.TYPE, Integer.TYPE) }.getOrNull()
        }, required = false) { chain ->
            val result = chain.proceed()
            guarded("stream") {
                val instance = chain.thisObject ?: return@guarded
                val groupId = chain.args[0] as Int
                if (groupId < 0) return@guarded
                val streaming = when (chain.args[1]) {
                    GROUP_STREAM_STATUS_IDLE -> false
                    GROUP_STREAM_STATUS_STREAMING -> true
                    else -> return@guarded
                }
                groupStreamStatusChanged(instance, groupId, streaming)
            }
            result
        }
        // メソッドが存在して登録に失敗した場合は、部分稼働として報告する。
        var hasSetInGame = true
        val gameHooked = hook(NATIVE, "setInGame", {
            val method = leAudioGameMethod(loader.loadClass(PACKAGE + NATIVE))
            hasSetInGame = method != null
            method?.apply { isAccessible = true }
        }) { chain ->
            interceptGameChange(chain.thisObject, chain.args[0] == true) { chain.proceed() }
        }
        if (serviceClass != null && gameHooked) {
            guarded("deopt.setInGame") {
                deoptimize("deopt.LeAudioService.setInGame", leAudioGameCallers(serviceClass))
            }
        }
        status = leAudioHookStatus(installed, hasSetInGame)
        guarded("policy") { installPolicyHooks(serviceClass, register, deoptimize) }
        post("install") {
            val instance = previous?.getOrNull(0)
            val id = previous?.getOrNull(3) as? Int
            (previous?.getOrNull(9) as? Array<*>)?.let {
                preferenceState.restore(it)
                preferenceState.modeChanged(previous.getOrNull(10) == true, settings.usePreference)
            }
            if (instance == null) {
                // 起動済みのサービスに後から接続した場合は、現在のインスタンスを取得する。
                val current = leAudioService().profileField("mNativeInterface") ?: return@post
                remember(current)
                reconcile(current, id)
                return@post
            }
            remember(instance)
            inGame = previous.getOrNull(1) as? Boolean
            gameRequested = previous.getOrNull(2) == true
            if (id != null && previous.size >= 8) {
                groups[id] = Group(id).withCurrent(configs, previous[4], previous[5])
                    .withSelectable(configs, previous[6] as? Array<*>, previous[7] as? Array<*>)
            }
            offloadTypes = (previous.getOrNull(8) as? IntArray)?.toList()
            reconcile(instance, id)
        }
    }
}
