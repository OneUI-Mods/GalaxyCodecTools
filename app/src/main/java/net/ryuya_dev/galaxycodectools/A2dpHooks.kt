package net.ryuya_dev.galaxycodectools

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothCodecConfig
import android.bluetooth.BluetoothCodecStatus
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telephony.TelephonyManager
import dev.ryuya.xposedkit.HotReloadGate
import io.github.libxposed.api.XposedInterface.Chain
import java.lang.ref.WeakReference
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Optional
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

private typealias Config = BluetoothCodecConfig

/** 旧版の同期呼び出し中だけ要求を共有し、入れ子の呼び出しでは外側の要求を復元する。 */
internal class PeerCodecRequest<T : Any> {
    private class Request<T>(val service: Any?, val device: Any?, val config: T?)
    private val current = ThreadLocal<Request<T>>()

    fun get(service: Any?, device: Any?): T? = current.get()?.takeIf {
        it.service === service && it.device == device
    }?.config

    fun <R> during(service: Any?, device: Any?, config: T?, proceed: () -> R): R {
        val previous = current.get()
        current.set(Request(service, device, config))
        return try {
            proceed()
        } finally {
            if (previous == null) current.remove() else current.set(previous)
        }
    }
}

private val fields = mapOf(
    0 to "Sbc", 1 to "Aac", 2 to "Aptx", 3 to "AptxHd", 4 to "Ldac",
    6 to "Opus", 7 to "Lhdcv5", 8 to "Ssc",
)

private const val A2DP_ACTIVE_CHANGED = "android.bluetooth.a2dp.profile.action.ACTIVE_DEVICE_CHANGED"
private const val SINK_ACTION = "com.samsung.bluetooth.btservice.action.ACTION_ENABLE_A2DP_SINK_SERVICE"
private const val SINK_EXTRA = "EXTRA.ENABLE.SERVICE"
private const val SINK_CLEANUP = "codec.A2dpSinkNativeInterface.cleanup"
private val requiredHooks = setOf(
    "codec.A2dpNativeInterface.init",
    "codec.A2dpCodecConfig.assignCodecConfigPriorities",
    "codec.A2dpCodecConfig.assignOffloadCodecConfigPriorities",
)

private val expectedHooks = requiredHooks + setOf(
    "codec.A2dpSinkNativeInterface.init", SINK_CLEANUP,
    "codec.A2dpSinkServiceHelper.sendIntentSinkServiceOff",
    "codec.A2dpServiceHelper.processCodecConfigEvent",
    "codec.A2dpService.isOffloadSupportedCodec",
    "codec.A2dpService.isOffloadSupportedNextCodec",
    "codec.A2dpService.checkHqCodecState",
    "codec.A2dpNativeInterface.getSupportedCodecTypes",
)

// オーバーロードごとの登録 ID を論理名に戻して判定する。
private fun hookNames(ids: Set<String>) = ids.mapTo(mutableSetOf()) { it.substringBefore(".overload") }
internal fun hooksReady(ids: Set<String>) = hookNames(ids).containsAll(requiredHooks)

// STATE_TURNING_ON の通知より先に LeAudioService が初期化されることがある。
internal fun shouldResetLeAudioForAdapterState(state: Int): Boolean =
    state == BluetoothAdapter.STATE_OFF || state == BluetoothAdapter.STATE_TURNING_OFF

internal data class CodecDiagnostic(
    val index: Int, val name: String, val extendedCodecId: Long?,
    val sampleRate: Int, val bitsPerSample: Int, val channelMode: Int, val priority: Int,
) {
    private fun format() = "sampleRate=$sampleRate bitsPerSample=$bitsPerSample channelMode=$channelMode priority=$priority"
    fun preference(vararg specific: Long) = buildString {
        append("index=$index extendedCodecId=${extendedCodecId ?: "-"} ${format()}")
        specific.forEachIndexed { slot, value -> if (value != 0L) append(" cs${slot + 1}=$value") }
    }
    fun current() = "index=$index name=$name ${format()}"
    fun selectable() = "$index:$name:$sampleRate:$channelMode"
}

internal fun effectiveSbcXqMode(
    requested: SbcXqMode, status: String, @Suppress("UNUSED_PARAMETER") sbcXqOffloadCompanion: Boolean = false,
): SbcXqMode {
    if (requested == SbcXqMode.OFF) return requested
    val fields = ";$status;"
    return if (";sbc_xq_ready=1;" in fields && ";sbc_xq_sw_ready=1;" in fields) requested else SbcXqMode.OFF
}

internal fun nativeStateSignature(status: String): String = buildString {
    append(status.substringBefore(';'))
    for (key in listOf(";aptx_ad_ready=", ";ad_fail_step=", ";aptx_ll_ready=", ";ll_fail_step=",
            ";sbc_xq_ready=", ";sbc_xq_hal_ready=", ";sbc_xq_sw_ready=", ";sbc_xq_offload_gate_ready=")) {
        append(key).append(status.substringAfter(key, "").substringBefore(';'))
    }
}

// 診断ログの行頭と連番の分を残し、送受信データをキーの途中で分けない。
internal fun nativeStatusParts(status: String): List<String> = buildList {
    var start = 0
    while (status.length - start > 900) {
        val boundary = status.lastIndexOf(';', start + 899) + 1
        val end = if (boundary > start) boundary else start + 900
        add(status.substring(start, end))
        start = end
    }
    if (start < status.length) add(status.substring(start))
}

internal fun nativeInitLines(status: String): List<String> {
    val persistent = status.persistentStatus()
    val parts = nativeStatusParts(persistent)
    if (parts.size <= 1) return listOf(persistent)
    return parts.mapIndexed { index, part -> "part=${index + 1}/${parts.size} $part" }
}

internal class CodecSummaries(supported: String, priorities: String, offloading: String) {
    @Volatile var supported = supported
        private set
    @Volatile var priorities = priorities
        private set
    @Volatile var offloading = offloading
        private set
    private var initialized = offloading.isNotEmpty()

    // 実測値の反映と空欄の補完を直列化し、他のスレッドで取得した実測値を守る。
    @Synchronized fun recordSupported(types: String) {
        if (types.isNotBlank()) supported = types
    }

    // 探索完了前に保存した一覧を名前で補正する。優先度とオフロードの番号は変更しない。
    @Synchronized fun reconcileSupportedIndexes(hasLhdcv5: Boolean) {
        supported = supported.split(',').joinToString(",") { entry ->
            val index = entry.substringBefore('=').toIntOrNull() ?: return@joinToString entry
            val name = entry.substringAfter('=', "")
            val type = SettingsCodecListPolicy.codecIndex(-1, name, !hasLhdcv5)
            val corrected = when {
                (index == 7 || index == 11) && (type == 7 || type == 11) -> type
                index in 7..9 && type in 8..9 -> if (hasLhdcv5) type else type - 1
                else -> index
            }
            if (corrected == index) entry else "$corrected=$name"
        }
    }

    // 初期化時の引数は確定値なので、空配列でも前回のオフロード対象などを残さない。
    @Synchronized fun recordInit(priorities: String, offloading: String, fallback: () -> String) {
        initialized = true
        this.priorities = priorities
        this.offloading = offloading
        if (supported.isEmpty()) supported = fallback()
    }

    @Synchronized fun recordPriorities(summary: String, fallback: () -> String): Boolean {
        if (summary.isEmpty()) return false
        val types = supported.ifEmpty(fallback)
        if (priorities == summary && supported == types) return false
        priorities = summary
        supported = types
        return true
    }

    @Synchronized fun recordOffloading(summary: String): Boolean {
        // 再計算した候補で、ネイティブへ渡した初期化時の値を上書きしない。
        if (initialized || summary.isEmpty() || offloading == summary) return false
        offloading = summary
        return true
    }
}

internal class CodecStatusChanges {
    private var previous: String? = null
    private var counters = emptyMap<String, Long>()
    private var peerR22: String? = null
    private var sequence = 0L
    private var loggedFields = emptySet<String>()

    // スナップショットには全項目を残し、永続ログには初回以降の変更項目だけを追記する。
    @Synchronized fun nativeChanges(status: String): String {
        val fields = status.persistentStatus().split(';').toSet()
        val delta = fields.filter { it.startsWith("state=") || it !in loggedFields }
        loggedFields = fields
        return delta.joinToString(";").ifEmpty { "unchanged" }
    }

    @Synchronized fun recentEvents(events: String): List<String> {
        val lines = events.persistentEvents().lineSequence().mapNotNull { line ->
            line.substringBefore(' ').toLongOrNull()?.let { it to line }
        }.toList()
        val latest = lines.lastOrNull()?.first ?: return emptyList()
        val after = if (latest < sequence) 0L else sequence
        sequence = latest
        return lines.filter { it.first > after }.takeLast(4).map { it.second }
    }

    @Synchronized fun changed(
        current: CodecDiagnostic?, selectable: List<CodecDiagnostic>, raw: Int, normalized: Int,
        nativeStatus: String = "",
    ): String? {
        val summary = "raw=$raw normalized=$normalized current=[${current?.current() ?: "-"}] " +
            "selectable=[${selectable.joinToString(",") { it.selectable() }}]"
        val next = nativeStatus.persistentStatus().split(';').mapNotNull {
            val key = it.substringBefore('=')
            if (key.endsWith("_fail") || key == "avdt_rej_hits" || key == "aptx_ad_avdt_rej_hits" ||
                key == "sink_aac_input_timeout" || key == "null_orig_hits") {
                it.substringAfter('=').toLongOrNull()?.let { count -> key to count }
            } else null
        }.toMap()
        val increased = next.any { (key, value) -> value > (counters[key] ?: 0L) }
        counters = next
        val peerCap = nativeStatus.substringAfter("aptx_ad_r22_peer_cap=", "").substringBefore(';')
        val changed = previous != summary || peerR22 != peerCap
        peerR22 = peerCap
        previous = summary
        return summary.takeIf { changed || increased }
    }
}

// Samsung 独自の入口は世代ごとに異なるため、項目ごとに失敗を閉じ込める。
private fun Any.findProfileField(name: String) =
    generateSequence<Class<*>>(javaClass) { it.superclass }
        .takeWhile { it != Any::class.java }
        .firstNotNullOfOrNull { type -> runCatching { type.getDeclaredField(name) }.getOrNull() }
        ?.apply { isAccessible = true }

internal fun Any?.profileField(name: String): Any? = runCatching {
    this?.findProfileField(name)?.get(this)
}.getOrNull()

// 通話や他の経路変更による一時停止を、この処理の終了時に解除しない。
internal fun canSuspendA2dp(mode: Int, parameters: String?): Boolean =
    mode == AudioManager.MODE_NORMAL && parameters != null && parameters.split(';').none { entry ->
        val value = entry.substringAfter('=').trim()
        ('=' !in entry || entry.substringBefore('=').trim().equals("A2dpSuspended", ignoreCase = true)) &&
            (value.equals("true", ignoreCase = true) || value == "1")
    }

// 初回のソフトウェア経路と、そこからの復帰だけを同期する。純正が制限した経路は維持する。
internal fun resolveAdvanceNativeOffloadSync(
    settings: CodecSettings, type: Int, requested: Boolean, previousOffload: Boolean?, lastSyncedNativeMode: Int,
): Int? {
    if (!settings.masterEnabled) return null
    val effective = CodecPolicy.resolveOffloadAdvanceMode(settings, type, requested)
    val target = when {
        !effective && CodecPolicy.isOffloadAllowedForCodecIndex(settings, type) == false -> 0
        effective && (previousOffload == false || lastSyncedNativeMode == 0) -> 1
        else -> return null
    }
    return target.takeUnless { previousOffload == (it == 1) && lastSyncedNativeMode == it }
}

internal fun syncNativeOffloadMode(helper: Any?, fallback: Any?, method: Method?, mode: Int): Boolean? {
    method ?: return null
    val receiver = helper.profileField("mA2dpNativeInterface") ?: fallback ?: return null
    return method.invoke(receiver, mode) != false
}

internal fun syncNativeSoftwareMode(helper: Any?, fallback: Any?, method: Method?): Boolean? =
    syncNativeOffloadMode(helper, fallback, method, 0)

// UHQ の保存キーは旧世代の 8 が残っている場合もある。
internal fun uhqCodecDbKeys(settings: CodecSettings): List<Int> = listOf(settings.sscIndex + 1, 8).distinct()

private fun canCorrectCodecId(s: CodecSettings, type: Int, service: Any?): Boolean =
    (type != 5 || s.unlockAptxAdaptive) && (type != 10 || s.unlockAptxLl) &&
        (type != 11 || CodecPolicy.unlock(s, 11)) && service.profileCall("isDualPlayEnabled") != true

internal fun Any?.correctCodecState(s: CodecSettings, type: Int, stateMachine: Boolean, serviceFallback: Any? = null) {
    if (this == null || !s.masterEnabled) return
    fun correctInt(name: String, resolve: (Int) -> Int) {
        runCatching {
            val field = findProfileField(name) ?: return
            if (field.type != Integer.TYPE || Modifier.isStatic(field.modifiers) || Modifier.isFinal(field.modifiers)) return
            val raw = field.getInt(this)
            val corrected = resolve(raw)
            if (raw != corrected) field.setInt(this, corrected)
        }.onFailure { hookWarning("codec.$name", it) }
    }
    // 状態機械が切り替え前の経路を保存しても、次のアクティブ化に持ち越さない。
    if (stateMachine && CodecPolicy.isOffloadAllowedForCodecIndex(s, type) == false)
        correctInt("mOffloadMode") { 0 }
    val service = profileField("mService") ?: profileField("mA2dpService") ?: serviceFallback
    if (canCorrectCodecId(s, type, service))
        correctInt("mCurCodecId") { CodecPolicy.normalizeBigDataCodecId(type, it, s.lhdcv5Supported) }
}

// RemoteDevices など、クラスやメソッドがパッケージ内に限定されている実装にも対応する。
internal fun Class<*>.profileMethod(name: String, vararg types: Class<*>): Method = try {
    getMethod(name, *types)
} catch (_: NoSuchMethodException) {
    getDeclaredMethod(name, *types)
}.apply { isAccessible = true }

internal fun Any?.profileCall(name: String, device: BluetoothDevice? = null): Any? = runCatching {
    this ?: return null
    if (device == null) javaClass.profileMethod(name).invoke(this)
    else javaClass.profileMethod(name, BluetoothDevice::class.java).invoke(this, device)
}.getOrNull()

// 戻り値が void の探索要求も受理済みとして扱い、呼び出せなかった場合だけ null を返す。
internal fun Any?.profileCall(name: String, device: BluetoothDevice, value: Int): Boolean? = runCatching {
    this ?: return null
    javaClass.profileMethod(name, BluetoothDevice::class.java, Integer.TYPE).invoke(this, device, value) != false
}.getOrNull()

internal fun ClassLoader.profileStatic(owner: String, name: String): Any? = runCatching {
    loadClass("com.android.bluetooth.$owner").profileMethod(name).invoke(null)
}.getOrNull()

internal fun ClassLoader.adapterService(): Any? =
    profileStatic("btservice.AdapterService", "getAdapterService")
        ?: profileStatic("btservice.AdapterService", "deprecatedGetAdapterService")

// Android 16 までの静的メソッドを優先し、Android 17 では AdapterService が返す Optional を展開する。
internal fun ClassLoader.profileService(
    owner: String, staticGetter: String, adapterGetter: String, adapter: Any? = null,
): Any? {
    val service = profileStatic(owner, staticGetter) ?: (adapter ?: adapterService()).profileCall(adapterGetter)
    return if (service is Optional<*>) service.orElse(null) else service
}

internal fun Any?.profileDevices(method: String): List<BluetoothDevice> = runCatching {
    (profileCall(method) as? Collection<*>)?.filterIsInstance<BluetoothDevice>().orEmpty()
}.getOrDefault(emptyList())

// アドレスもグループも不明な場合は、同じオブジェクトを参照できる間だけ照合する。
internal fun BluetoothDevice.audioKey(groupId: Int = -1) =
    liveAudioDeviceKey(address, groupId).ifEmpty { "device:${System.identityHashCode(this)}" }

internal fun connectedA2dpDevices(service: Any?, active: BluetoothDevice?): List<BluetoothDevice> =
    (listOfNotNull(active) + service.profileDevices("getConnectedDevices")).distinctBy { it.audioKey() }

internal data class LiveAudioTarget(val device: BluetoothDevice, val useLeAudio: Boolean)

// 表示時と接続状態が変わっていても、キーに一致する機器だけを操作する。
internal fun resolveAudioTarget(
    key: String, a2dp: List<BluetoothDevice>, leAudio: List<LeAudioLiveSnapshot> = emptyList(),
): LiveAudioTarget? {
    leAudio.firstNotNullOfOrNull { it.deviceForKey(key) }?.let { return LiveAudioTarget(it, true) }
    return a2dp.firstOrNull { it.audioKey() == key }?.let { LiveAudioTarget(it, false) }
}

// 機器名はライブ表示に限り、取得できない場合もアドレスで代用しない。
@SuppressLint("MissingPermission")
private fun BluetoothDevice.liveLabel(): String? {
    fun valid(value: String?) = value?.takeUnless { it.isBlank() || it.trim().equals(address, ignoreCase = true) }
    return valid(runCatching { alias }.getOrNull()) ?: valid(runCatching { name }.getOrNull())
}

internal fun collectLiveAudioState(
    now: Long, service: Any?, active: BluetoothDevice?, leAudio: LeAudioHooks,
    readCodecs: (BluetoothDevice) -> Pair<A2dpCodecEntry?, List<A2dpCodecEntry>>,
): LiveAudioState {
    val snapshots = leAudio.liveSnapshots()
    val merged = mutableSetOf<String>()
    val devices = mutableListOf<LiveAudioDevice>()
    var common = snapshots.firstOrNull()
    fun addDevice(a2dp: BluetoothDevice?, le: LeAudioLiveSnapshot) {
        if (le.connected && !merged.add(le.key)) return
        if (common == null) common = le
        val sources = listOfNotNull(le.device?.takeIf { le.active }, a2dp, le.device).distinct()
        val codecs = a2dp?.let(readCodecs)
        devices.add(LiveAudioDevice(
            key = a2dp?.audioKey() ?: le.key,
            label = sources.firstNotNullOfOrNull { it.liveLabel() }.orEmpty(),
            a2dpConnected = a2dp != null,
            a2dpActive = a2dp != null && a2dp.audioKey() == active?.audioKey(),
            a2dpCurrent = codecs?.first,
            a2dpSelectable = mergeSelectableCapabilities(codecs?.second.orEmpty()),
            leAudioDeviceSupported = le.supported,
            leAudioDeviceEnabled = le.enabled,
            leAudioConnected = le.connected,
            leAudioActive = le.active,
            leAudioGroupId = le.groupId,
            leAudioCurrentOut = le.currentOutput,
            leAudioCurrentIn = le.currentInput,
            leAudioSelectableOut = le.selectableOutputs,
        ))
    }
    // 両耳が A2DP にも現れる場合は、先に処理したアクティブ側のコーデックを残す。
    for (device in connectedA2dpDevices(service, active)) {
        addDevice(device, leAudio.snapshotForDevice(device, snapshots))
    }
    for (snapshot in snapshots) addDevice(null, snapshot)
    devices.sortWith(compareByDescending<LiveAudioDevice> { it.isActive }
        .thenByDescending { it.a2dpConnected }.thenByDescending { it.leAudioConnected }
        .thenBy { it.label.lowercase() }.thenBy { it.key })
    val shared = common ?: leAudio.liveSnapshot(null)
    return LiveAudioState(
        updatedAt = now, bluetoothOn = true, devices = devices,
        dualPlayActive = service.profileCall("isDualPlayEnabled") == true,
        leAudioServiceAvailable = shared.serviceAvailable,
        leAudioGameModeAvailable = shared.gameModeAvailable,
        leAudioInGame = shared.inGame,
    ).withPrimaryDevice(devices.firstOrNull() ?: LiveAudioDevice())
}

internal fun readProfileDiagnostics(
    loader: ClassLoader, service: Any?, helper: Any?, target: BluetoothDevice?,
    active: Result<BluetoothDevice?>, level: Int?,
): ProfileDiagnostics {
    val device = active.getOrNull() ?: target
    val adapter = A2dpSymbols(loader).getAdapterService(service, helper)
    val le = loader.profileService("le_audio.LeAudioService", "getLeAudioService", "getLeAudioService", adapter)
    val leDevices = le.profileCall("getConnectedDevices") as? Collection<*>
    val a2dpDevices = service.profileCall("getConnectedDevices") as? Collection<*>
    return ProfileDiagnostics(
        a2dpActive = active.map { it != null }.getOrNull(),
        a2dpConnected = runCatching { a2dpDevices?.size }.getOrNull(),
        multipointCount = device?.let { service.profileCall("getMultiPointConnectionCount", it) as? Int },
        dualPlay = service.profileCall("isDualPlayEnabled") as? Boolean,
        keepDual = service.profileCall("getKeepDualPlaying") as? Int,
        offloadMode = helper.profileCall("isOffloadEnabled") as? Boolean,
        multiSound = helper.profileField("mSemSoundAssistantManager").profileCall("isMultiSoundOn") as? Boolean,
        audioSharing = helper.profileField("mAudioSharingEnabled") as? Boolean,
        spatialLegacyHal = device?.let { helper.profileCall("useLegacyHalByManagerSettings", it) as? Boolean },
        leAudioEnabled = loader.profileStatic("le_audio.LeAudioService", "isEnabled") as? Boolean,
        dualModeAudio = loader.profileStatic("Utils", "isDualModeAudioEnabled") as? Boolean,
        leConnected = runCatching { leDevices?.size }.getOrNull(),
        leActive = runCatching { (le.profileCall("getActiveDevices") as? Collection<*>)?.any { it != null } }.getOrNull(),
        sameDeviceLe = runCatching { (target ?: device)?.let { leDevices?.contains(it) } }.getOrNull(),
        leBroadcast = le.profileCall("isBroadcastActive") as? Boolean,
        compatLevel = level,
    )
}

internal data class AdaptiveCounters(val rejHits: Long, val compatLevel: Int, val rspHits: Long)

internal fun adaptiveCounters(status: String): AdaptiveCounters? {
    fun value(key: String): String? {
        val offset = status.indexOf(key)
        if (offset < 0 || (offset > 0 && status[offset - 1] != ';')) return null
        val start = offset + key.length
        val end = status.indexOf(';', start)
        return status.substring(start, if (end < 0) status.length else end)
    }
    return AdaptiveCounters(
        rejHits = value("aptx_ad_avdt_rej_hits=")?.toLongOrNull() ?: return null,
        compatLevel = value("aptx_ad_compat_level=")?.toIntOrNull() ?: return null,
        rspHits = value("aptx_ad_avdt_rsp_hits=")?.toLongOrNull() ?: return null,
    )
}

internal inline fun resolveDeviceCodecIndex(
    device: BluetoothDevice?, read: (BluetoothDevice) -> Int?, active: () -> Int?,
): Int? = device?.let { runCatching { read(it) }.getOrNull() } ?: active()

// 接続一覧から一時的に消えていても、別のアクティブ機器があれば交渉を保護する。
internal fun shouldResetNegotiation(device: BluetoothDevice?, active: BluetoothDevice?, connected: Collection<*>?) =
    device == null || device == active || (active == null && connected != null && connected.all { it == device })

internal class LhdcReconnect(
    private val device: BluetoothDevice, private val action: (LhdcReconnect) -> Unit,
) : Runnable {
    fun matches(disconnected: BluetoothDevice?) = disconnected == null || device == disconnected
    override fun run() = action(this)
}

// 問い合わせの開始順を保存し、受理した要求と切断だけで既存の再試行を無効にする。retry のロック内で使う。
internal class PreferenceOrder {
    private var next = 0L
    var generation = 0L
        private set

    fun reserve() = ++next

    fun invalidate() {
        generation = reserve()
    }

    fun accept(sequence: Long, blockReason: String?): Boolean {
        if (blockReason != null || sequence <= generation) return false
        generation = sequence
        return true
    }
}

private class CodecRequest(
    val service: Any, val device: BluetoothDevice, val config: Config, val method: Method, val type: Int,
)

/** 自動同期が再入しても、別スレッドでの明示操作や例外後の呼び出しには影響させない。 */
internal class OptionalCodecSync {
    private val depth = ThreadLocal<Int>()
    val active get() = (depth.get() ?: 0) > 0

    inline fun <T> intercept(proceed: () -> T): T {
        val previous = depth.get() ?: 0
        depth.set(previous + 1)
        try {
            return proceed()
        } finally {
            if (previous == 0) depth.remove() else depth.set(previous)
        }
    }
}

// 初期化前はオフロード配列が未確定なので、従来どおり初期化時に再判定する。
private fun canNegotiateSbcXq(summary: String, dynamicOffloadGate: Boolean) =
    dynamicOffloadGate || (sbcOffloadPriority(summary) ?: -1) < 0

@ConsistentCopyVisibility
internal data class BluetoothConfiguration private constructor(
    val requested: CodecSettings,
    val qualcommBluetooth: Boolean,
    val adaptiveCompanion: Boolean,
    val sbcXqOffloadCompanion: Boolean,
    val offloadCapabilities: A2dpOffloadCapabilities,
) {
    constructor(requested: CodecSettings, props: Map<String, String>) : this(
        requested, SnapdragonGuard.hasQualcommBluetooth(props),
        SnapdragonGuard.aptxAdaptiveCompanionActive(props), SnapdragonGuard.sbcXqOffloadCompanionActive(props),
        SnapdragonGuard.a2dpOffloadCapabilities(props, propsReported = true),
    )

    // 診断用の要求値は保持し、アプリの起動を待たずに端末の対応範囲で適用する。
    val native = requested.copy(
        unlockAptxAdaptive = requested.unlockAptxAdaptive && adaptiveCompanion && offloadCapabilities.allowsAdaptive,
        ultraLowLatencyMode = requested.ultraLowLatencyMode && qualcommBluetooth,
        offloadAptxHd = requested.offloadAptxHd && offloadCapabilities.supportsCodec("aptxhd"),
        offloadAac = requested.offloadAac && offloadCapabilities.supportsCodec("aac"),
        offloadLdac = requested.offloadLdac && offloadCapabilities.supportsCodec("ldac"),
        sbcXqOffloadSupported = false,
    )

    inline fun hasActiveSbcXqOffloadGate(readStatus: () -> String) =
        native.sbcXqActive && hasSbcXqDynamicOffloadGate(readStatus())

    // 動的に抑止できない環境では、SBC がオフロード対象から外れるまで交渉を保留する。
    fun nativeForOffloading(summary: String, dynamicOffloadGate: Boolean = false): CodecSettings =
        if (native.sbcXqActive && !canNegotiateSbcXq(summary, dynamicOffloadGate))
            native.copy(sbcXqMode = SbcXqMode.OFF)
        else native
}

// 設定の読み直しとネイティブの初期化完了は独立している。成功した設定だけを記録する。
internal class NativeConfiguration {
    private var applied: CodecSettings? = null

    fun apply(next: CodecSettings, configure: (CodecSettings) -> Unit) {
        if (applied == next) return
        applied = null
        configure(next)
        applied = next
    }
}

internal class CodecReportGeneration {
    @Volatile var current = 0L
        private set

    @Synchronized fun advance(): Long = ++current

    @Synchronized fun update(generation: Long, action: () -> Boolean): Boolean =
        generation == current && action()
}

// 純正実装と同じ番号指定のビルダーを使用し、拡張型だけは元のオブジェクトを引き継ぐ。
@Suppress("DEPRECATION")
internal class A2dpHooks(
    private val module: HookEntry,
    val context: Context,
    val loader: ClassLoader,
    val bridge: NativeBridge,
    private val digestFuture: Future<String>,
    val epoch: Long,
    previous: Bundle?,
    initialProperties: Map<String, String>? = null,
) {
    fun awaitDigest(): String = digestFuture.get()

    private val cache = DexFeatureCache(context, DexFeatureCache.BLUETOOTH)
    private val autoDeoptimizer = InlineDeoptimizer(context, loader, DexFeatureCache.BLUETOOTH_DEOPT)
    private val hookedMethods = CopyOnWriteArraySet<Method>()
    @Volatile private var bindings = emptyMap<A2dpTarget, A2dpBinding>()
    private val disabled = CodecSettings(masterEnabled = false)
    @Volatile private var settings = disabled
    private val nativeConfiguration = NativeConfiguration()
    private val synchronizing = ThreadLocal<Boolean>()
    private var configuration: BluetoothConfiguration? = null
    @Volatile private var awaitingNative = false
    private val previousSettings = previous?.getBundle("requestedSettings")?.let(::settingsFrom)
    private val reports = CodecReportGeneration()
    private val reloadGate = HotReloadGate { context.hookError("a2dp.retire", it) }
    private val retired get() = reloadGate.isRetired
    @Volatile private var serviceRef = WeakReference<Any>(null)
    private val latencyOverrideLogged = AtomicBoolean()
    private val fastReconfigLogged = AtomicBoolean()
    private val resolver = A2dpSymbols(loader)
    private val lhdcAttempts = LhdcLatencyAttempts<BluetoothDevice>()
    private val lhdcBitrateAttempts = LhdcBitrateAttempts<BluetoothDevice>()
    private val explicitSbcGuard = ExplicitSbcGuard<BluetoothDevice>()
    private val optionalCodecSync = OptionalCodecSync()
    private val preferenceMethod = resolver.codecPreference()
    private val currentPeerMethod = resolver.currentPeerCodec()
    private val legacyRequest = if (currentPeerMethod?.parameterCount == 2) PeerCodecRequest<Config>() else null
    private val supportCodecMethod = resolver.supportCodec()
    private val nativePreferenceMethod = resolver.nativeCodecPreference()
    @Volatile private var nativeInterfaceRef = WeakReference<Any>(null)
    private val lastSyncedNativeMode = AtomicInteger(-1)
    private val automaticLhdcRequest = ThreadLocal<Config>()
    private val allowLatency = resolver.allowLowLatencyAudio()
    @Volatile private var properties = initialProperties ?: SnapdragonGuard.properties()
    private val summaries = CodecSummaries(
        previous?.getString("supportedCodecTypes").orEmpty(),
        previous?.getString("prioritiesSummary").orEmpty(),
        previous?.getString("offloadingSummary").orEmpty(),
    )
    @Volatile private var sinkMode = previous?.sinkMode()
    @Volatile private var sinkOpusBaseline = previous?.getLong("sinkOpusBaseline", -1L) ?: -1L
    @Volatile private var sinkAacBaseline = previous?.getLong("sinkAacBaseline", -1L) ?: -1L
    val ids = CopyOnWriteArraySet<String>()
    val hookReady get() = hooksReady(ids)
    private val missingHooks get() = (expectedHooks - hookNames(ids)).joinToString(",")
    private val codecStatusChanges = CodecStatusChanges()
    private var lastEffective: String? = null
    private val warnedEnabled = AtomicBoolean()
    private val profileDiag = AtomicReference(previous?.getString("profileDiag").orEmpty())
    private val lastPreferenceBlock = AtomicReference<String>()
    private val lastNormalization = AtomicReference<String>()
    private val lastPreference = AtomicReference<String>()
    private val lastActivation = AtomicReference<Int>()
    private val retry = AdaptiveRetryController()
    @Volatile private var pending: CodecRequest? = null
    private val preferenceOrder = PreferenceOrder()
    private val pendingActivate = AtomicReference<CodecRequest>()
    private val pendingLhdcReconnect = AtomicReference<LhdcReconnect>()
    private val lastCurrentOverride = AtomicReference<Int>()
    private val lastPeerOverride = AtomicReference<Int>()
    private val lastNativeState = AtomicReference<String>()
    private val attemptedDeopt = mutableSetOf<Executable>()
    private var deoptimized = 0

    private fun reportRegistration(stage: String, found: Set<A2dpTarget>) {
        context.diagnostic("java_hooks", "$stage count=${ids.size} ready=$hookReady deopt=$deoptimized/${attemptedDeopt.size} " +
            "missing=$missingHooks " +
            "resolved=${found.joinToString { it.methodName }}")
    }

    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var adapterOn = false
    private val liveAudioPushGate = LiveAudioPushGate(previous?.getBoolean("liveAudioPushActive", false) == true)
    private var lastLeAudioGroup: Int? = null
    private var pendingLeAudioDevice: BluetoothDevice? = null
    private val leAudio = LeAudioHooks(context, loader, handler, ::scheduleLiveAudioState) { groupId ->
        if (groupId != lastLeAudioGroup) {
            reports.advance()
            lastLeAudioGroup = groupId
            scheduleProfileRefresh()
        }
        publish()
    }
    fun leAudioReloadState() = leAudio.reloadState()
    private val headset = HeadsetHooks(context, loader, handler, previous?.getBundle("headset")) { publish() }
    @Synchronized fun reloadState() = snapshot().bundle().apply {
        putBundle("headset", headset.reloadState())
        putBoolean("liveAudioPushActive", liveAudioPushGate.isActive)
        sink.save(::putBoolean, ::putLong)
        configuration?.requested?.let { current ->
            putBundle("requestedSettings", Bundle().apply {
                current.writeSettings(::putBoolean, ::putString, ::putInt)
            })
        }
    }

    private var sink = previous?.let { SinkSession.restore(it::getBoolean, it::getLong) } ?: SinkSession()
    private val retrySettings = SyncBackoff(1_000L, 60_000L)
    private val restartSink = Runnable { syncSink() }
    private val reportSink = Runnable { publish() }
    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            syncSink()
            scheduleLiveAudioState()
        }
    }
    // LE Audio の操作も同じハンドラに積まれるため、次の取得はその処理の後に回す。
    private val drainAudioCommands = object : Runnable {
        override fun run() {
            if (retired) return
            val data = context.exchange(ConfigProvider.TAKE_AUDIO_COMMAND) ?: return
            runCatching {
                AudioControlCommand.fromBundle(data)?.let(::handleAudioCommand)
            }.onFailure { context.hookError("audio.command", it) }
            if (!retired) handler.post(this)
        }
    }
    private val audioCommandObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            if (retired || uri != ConfigProvider.AUDIO_COMMAND) return
            liveAudioPushGate.onCommandReceived()
            if (!handler.hasCallbacks(drainAudioCommands)) handler.post(drainAudioCommands)
        }
    }
    private val leAudioProbeObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            if (retired || uri != ConfigProvider.LE_AUDIO_PROBE) return
            if (context.exchange(ConfigProvider.TAKE_LE_AUDIO_PROBE) != null) leAudio.probeAndConnect()
        }
    }
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (retired) return
            scheduleLiveAudioState()
            if (intent.action == LeAudioHooks.CONNECTION_CHANGED) {
                if (intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1) == BluetoothProfile.STATE_DISCONNECTED) {
                    leAudio.connectionChanged()
                }
                return
            }
            if (intent.action == A2DP_ACTIVE_CHANGED) {
                scheduleProfileRefresh()
                return
            }
            reports.advance()
            if (intent.action == LeAudioHooks.ACTIVE_CHANGED) {
                runCatching {
                    val device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    leAudio.activeDeviceChanged(device != null)
                    pendingLeAudioDevice = device
                    scheduleProfileRefresh()
                }.onFailure { context.hookError("leaudio.active", it) }
                return
            }
            if (intent.action == BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED) {
                val device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                when (val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)) {
                    BluetoothProfile.STATE_DISCONNECTED -> disconnected(device)
                    BluetoothProfile.STATE_CONNECTING, BluetoothProfile.STATE_CONNECTED -> {
                        cancelLhdcReconnect()
                        lhdcAttempts.reset(device)
                        lhdcBitrateAttempts.reset(device)
                        val s = settings
                        if (state == BluetoothProfile.STATE_CONNECTED && device != null && s.masterEnabled &&
                            (s.lhdcv5Supported || s.unlockLhdcv5Beta)) {
                            a2dpService()?.let { applyCurrentLhdc(it, device, false) }
                            scheduleLhdcReconnectApply(device)
                        }
                    }
                }
                scheduleProfileRefresh()
                return
            }
            if (intent.action == BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED) {
                when (intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)) {
                    BluetoothProfile.STATE_CONNECTED -> headset.devicesChanged(connected = true)
                    BluetoothProfile.STATE_DISCONNECTED -> headset.devicesChanged(connected = false)
                }
                return
            }
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            syncSink(
                adapterState = state == BluetoothAdapter.STATE_ON,
                resetLeAudio = shouldResetLeAudioForAdapterState(state),
            )
            if (state == BluetoothAdapter.STATE_ON) headset.devicesChanged(connected = true)
        }
    }

    init {
        // 後から登録する受信処理と監視を解除してから、共有状態を片付ける。
        reloadGate.addRetireAction {
            synchronized(this) {
                reports.advance()
                leAudio.retire()
                headset.retire()
                serviceRef.clear()
                nativeInterfaceRef.clear()
                lastSyncedNativeMode.set(-1)
                explicitSbcGuard.clear()
                lastPreferenceBlock.set(null)
                lastNormalization.set(null)
                cancelActivation()
                cancelLhdcReconnect()
                cancelRetry()
                cache.retire()
                autoDeoptimizer.retire()
                handler.removeCallbacksAndMessages(null)
            }
        }
    }

    @Synchronized private fun disconnected(device: BluetoothDevice?) {
        if (retired) return
        val service = a2dpService()
        val reset = shouldResetNegotiation(device, activeDevice(service).getOrNull(),
            service.profileCall("getConnectedDevices") as? Collection<*>)
        synchronized(retry) {
            if (reset) preferenceOrder.invalidate()
            explicitSbcGuard.onDeviceDisconnected(device)
            if (device == null || pending?.device == device) cancelRetry()
            pendingActivate.get()?.takeIf { device == null || it.device == device }?.let { cancelActivation(it) }
        }
        lhdcAttempts.reset(device)
        lhdcBitrateAttempts.reset(device)
        cancelLhdcReconnect(device)
        if (reset) resetNegotiation("disconnected")
    }

    private fun resetNegotiation(reason: String) {
        lastPreference.set(null)
        lastPreferenceBlock.set(null)
        lastNormalization.set(null)
        lastActivation.set(null)
        lastPeerOverride.set(null)
        bridge.resetAdaptiveNegotiation(reason)
    }

    fun tryRetire(save: () -> Unit): Boolean = reloadGate.tryRetire(save)

    // 実行元は BLUETOOTH_CONNECT を持つ Bluetooth プロセス。
    @SuppressLint("MissingPermission")
    private fun adapterStateValue() =
        requireNotNull(context.getSystemService(BluetoothManager::class.java)?.adapter).state

    private fun requestSink(enable: Boolean) {
        val intent = Intent(SINK_ACTION).setPackage("com.android.bluetooth").putExtra(SINK_EXTRA, enable)
        context.diagnostic("InstantProfile", "enable=$enable")
        context.sendBroadcast(intent, Manifest.permission.BLUETOOTH_CONNECT)
        if (!enable && SINK_CLEANUP !in ids) sinkMode = null
    }

    @Synchronized private fun syncSink(adapterState: Boolean? = null, resetLeAudio: Boolean? = null) {
        if (retired) return
        handler.removeCallbacks(restartSink)
        runCatching {
            val state by lazy(LazyThreadSafetyMode.NONE) { adapterStateValue() }
            val on = adapterState ?: (state == BluetoothAdapter.STATE_ON)
            if (adapterOn != on) reports.advance()
            adapterOn = on
            if (!on) {
                synchronized(retry) {
                    preferenceOrder.invalidate()
                    explicitSbcGuard.clear()
                    cancelRetry()
                    cancelActivation()
                }
                handler.removeCallbacks(refreshProfiles)
                pendingLeAudioDevice = null
                profileDiag.set("")
                if (resetLeAudio ?: shouldResetLeAudioForAdapterState(state)) {
                    lastSyncedNativeMode.set(-1)
                    leAudio.bluetoothOff()
                    headset.bluetoothOff()
                }
                serviceRef.clear()
                nativeInterfaceRef.clear()
                lhdcAttempts.reset()
                lhdcBitrateAttempts.reset()
                cancelLhdcReconnect()
                resetNegotiation("bt_off")
                sink = SinkSession()
                sinkMode = false
            }
            val read = readSettings()
            val action = sink.decide(read, on, sinkMode == true, SystemClock.uptimeMillis())
            if (action == SinkAction.RETRY) {
                // 一時失敗では送信済みの要求と停止後の期限をそのまま保持する。
                scheduleSettingsRetry()
                return@runCatching
            }
            val next = (read as? SettingsRead.Available)?.settings ?: disabled
            if (!next.sinkEnabled && action != SinkAction.DISABLE) sink = SinkSession()
            val configured = refresh(next)
            // 起動に必要な同期が失敗したら、稼働中の受信サービスを先に停止しない。
            if (!configured && action != SinkAction.DISABLE) {
                scheduleSettingsRetry()
                return@runCatching
            }
            when (action) {
                SinkAction.ENABLE -> {
                    requestSink(true)
                    sink = SinkSession(next.sinkCodecs)
                }
                SinkAction.DISABLE, SinkAction.RESTART -> {
                    requestSink(false)
                    sink = if (action == SinkAction.RESTART) SinkSession(restartAt = SystemClock.uptimeMillis() + 1500L)
                        else SinkSession()
                }
                SinkAction.NONE -> if (sink.requested != null) sink = SinkSession(next.sinkCodecs)
                SinkAction.WAIT, SinkAction.RETRY -> Unit
            }
            if (!configured) scheduleSettingsRetry() else {
                retrySettings.reset()
                if (sink.restartAt > 0L) handler.postAtTime(restartSink, sink.restartAt)
            }
            if (on) scheduleProfileRefresh()
        }.onFailure {
            scheduleSettingsRetry()
            context.hookError("InstantProfile", it)
        }
        publish()
    }

    private fun scheduleSettingsRetry() {
        if (retired) return
        handler.removeCallbacks(restartSink)
        val now = SystemClock.uptimeMillis()
        handler.postAtTime(restartSink, sink.retryAt(now, retrySettings.delayMs()))
    }

    private fun readSettings(): SettingsRead = runCatching {
        val data = context.readConfiguration() ?: return SettingsRead.Unavailable
        properties = SnapdragonGuard.properties()
        SettingsRead.Available(settingsFrom(data))
    }.getOrDefault(SettingsRead.Unavailable)

    private fun rememberService(service: Any?) {
        if (service == null || retired || serviceRef.get() === service) return
        serviceRef = WeakReference(service)
        if (retired) serviceRef.clear()
    }

    private fun a2dpService() = serviceRef.get()
        ?: loader.profileService("a2dp.A2dpService", "getA2dpService", "getA2dpService")?.also(::rememberService)

    private fun a2dpDevice(service: Any?, active: BluetoothDevice? = activeDevice(service).getOrNull()) =
        active ?: (service.profileCall("getConnectedDevices") as? Collection<*>)
            ?.firstNotNullOfOrNull { it as? BluetoothDevice }

    private fun liveCodecStatus(service: Any?, device: BluetoothDevice?) = runCatching {
        if (device == null || service == null) return@runCatching null
        val getter = bindings[A2dpTarget.STATUS]?.method
        val status = if (getter != null) getter.invoke(service, device) else service.profileCall("getCodecStatus", device)
        status as? BluetoothCodecStatus
    }.getOrNull()

    private fun liveEntry(config: Config): A2dpCodecEntry {
        val codec = describe(config)
        return A2dpCodecEntry(codec.index, codec.name, codec.extendedCodecId ?: -1L,
            codec.sampleRate, codec.bitsPerSample, codec.channelMode, config.codecSpecific1, config.codecSpecific2,
            config.codecSpecific3, config.codecSpecific4, codec.priority)
    }

    private fun readLiveAudioState(): LiveAudioState {
        val now = System.currentTimeMillis()
        if (!adapterOn) return LiveAudioState(updatedAt = now)
        val service = a2dpService()
        return collectLiveAudioState(now, service, activeDevice(service).getOrNull(), leAudio) { device ->
            // 待機側の能力を取得できなくても、他の機器の状態は報告する。
            runCatching {
                val status = liveCodecStatus(service, device)
                status?.codecConfig?.let(::liveEntry) to status?.codecsSelectableCapabilities.orEmpty().map(::liveEntry)
            }.getOrDefault(null to emptyList())
        }
    }

    private fun audioTarget(key: String, service: Any?, includeLeAudio: Boolean = true): LiveAudioTarget? =
        resolveAudioTarget(key, connectedA2dpDevices(service, activeDevice(service).getOrNull()),
            if (includeLeAudio) leAudio.liveSnapshots() else emptyList())

    private val liveReport = Runnable { publishLiveAudioState() }
    private fun scheduleLiveAudioState() {
        if (retired || !liveAudioPushGate.isActive) return
        handler.removeCallbacks(liveReport)
        handler.postDelayed(liveReport, 80L)
    }

    // 完了後の通知が同じ操作の結果を消さないようにする。遅れて完了した旧要求では更新しない。
    private var lastCommandSeq = 0L
    private var lastCommandOk = true
    private var lastCommandReason = ""

    private fun publishLiveAudioState(
        seq: Long = lastCommandSeq, ok: Boolean = lastCommandOk, reason: String = lastCommandReason,
        force: Boolean = false,
    ) {
        if (retired || seq < lastCommandSeq) return
        if (!force && !liveAudioPushGate.isActive) return
        lastCommandSeq = seq
        lastCommandOk = ok
        lastCommandReason = reason
        // サービス照会と IPC は直列の作業スレッドへ移し、失敗してもフック側へ例外を返さない。
        runCatching {
            diagnosticWorker.execute {
                // 待ち行列に入った後で直前の報告が自動更新を止めることがある。
                if (retired || (!force && !liveAudioPushGate.isActive)) return@execute
                runCatching {
                    val state = readLiveAudioState().copy(lastCommandSeq = seq, lastCommandOk = ok,
                        lastCommandReason = reason)
                    if (retired) return@execute
                    val reportGen = liveAudioPushGate.beginReport()
                    val response = context.exchange(ConfigProvider.REPORT_LIVE_AUDIO, state.toBundle())
                    liveAudioPushGate.onReportResponse(reportGen, response)
                }
            }
        }
    }

    private fun handleAudioCommand(command: AudioControlCommand) {
        if (retired) return
        liveAudioPushGate.onCommandReceived()
        fun complete(ok: Boolean, reason: String, delay: Long) {
            // 操作結果は必ず返し、反映待ちの再照会は画面を閉じたら省く。
            publishLiveAudioState(command.seq, ok, reason, force = true)
            handler.postDelayed({ publishLiveAudioState(command.seq, ok, reason) }, delay)
        }
        runCatching {
            when (command) {
                // 更新要求には直前の操作結果も含め、未表示のエラーを消さない。
                is AudioControlCommand.Refresh -> publishLiveAudioState(force = true)
                is AudioControlCommand.SetA2dpPreference -> {
                    val reason = runCatching { applyLivePreference(command) }.getOrDefault("failed")
                    complete(reason.isEmpty(), reason, 500L)
                }
                is AudioControlCommand.SetLeAudioDeviceEnabled -> {
                    val service = a2dpService()
                    val explicit = command.targetKey.isNotEmpty()
                    val device = if (explicit) audioTarget(command.targetKey, service)?.device else a2dpDevice(service)
                    if (explicit && device == null) return@runCatching complete(false, "no_device", 600L)
                    leAudio.setDeviceLeAudioEnabled(command.enabled, device, explicitTarget = explicit) { ok, reason ->
                        complete(ok, reason, 600L)
                        // LE Audio の切断後、A2DP の再接続が完了した状態も反映する。
                        handler.postDelayed({ publishLiveAudioState() }, 1800L)
                    }
                }
                is AudioControlCommand.SetActiveDevice -> {
                    val service = a2dpService()
                    val target = audioTarget(command.targetKey, service)
                    fun activated(ok: Boolean, reason: String) {
                        complete(ok, reason, 300L)
                        handler.postDelayed({ publishLiveAudioState() }, 1000L)
                    }
                    when {
                        target == null -> activated(false, "no_device")
                        target.useLeAudio -> leAudio.activateDevice(target.device, ::activated)
                        service.profileCall("setActiveDevice", target.device) == true -> activated(true, "")
                        else -> activated(false, "failed")
                    }
                }
                is AudioControlCommand.SetLeAudioGameMode -> leAudio.requestManualGameMode(command.enabled) { ok, reason ->
                    complete(ok, reason, 300L)
                }
                is AudioControlCommand.SetLeAudioOutput ->
                    leAudio.requestManualOutput(command.output, command.groupId) { ok, reason ->
                        complete(ok, reason, 500L)
                    }
            }
        }.onFailure { publishLiveAudioState(command.seq, false, "failed", force = true) }
    }

    private fun disabledByUser(service: Any, device: BluetoothDevice?, checkIndex: Int) = device != null && runCatching {
        supportCodecMethod?.invoke(service, device, checkIndex) == 1 &&
            bindings[A2dpTarget.ENABLED]?.method?.invoke(service, device, checkIndex) == 0
    }.getOrDefault(false)

    private fun applyLivePreference(command: AudioControlCommand.SetA2dpPreference): String {
        val service = a2dpService() ?: return "no_device"
        val device = if (command.targetKey.isEmpty()) a2dpDevice(service)
            else audioTarget(command.targetKey, service, includeLeAudio = false)?.device
        if (device == null) return "no_device"
        if (service.profileCall("isDualPlayEnabled") == true) return "dual_play"
        val s = settings
        val disabled = when (command.codecIndex) {
            4 -> disabledByUser(service, device, 4)
            s.sscIndex + 1 -> uhqCodecDbKeys(s).any { disabledByUser(service, device, it) }
            else -> false
        }
        if (disabled) return "disabled"
        val method = preferenceMethod ?: return "failed"
        val status = liveCodecStatus(service, device) ?: return "failed"
        val matching = status.codecsSelectableCapabilities.orEmpty().filter { index(it) == command.codecIndex }
        val source = matching.firstOrNull() ?: return "not_selectable"
        // 表示後に接続先や能力が変わった場合も、現在選択できる値だけを要求する。
        val capability = mergeSelectableCapabilities(matching.map(::liveEntry)).first()
        if (!capability.selectableOn(SnapdragonGuard.hasQualcommBluetooth(properties))) return "not_selectable"
        val current = status.codecConfig?.takeIf { index(it) == command.codecIndex }
        fun invalid(value: Int, mask: Int, previous: Int?) =
            value != 0 && value != previous && !supportsAudioValue(mask, value)
        if (invalid(command.sampleRate, capability.sampleRate, current?.sampleRate) ||
            invalid(command.bitsPerSample, capability.bitsPerSample, current?.bitsPerSample) ||
            invalid(command.channelMode, capability.channelMode, current?.channelMode)) {
            return "not_selectable"
        }
        val builder = BluetoothCodecConfig.Builder()
        CodecCompat.setType(builder, command.codecIndex, source, settings)
        val config = builder.setCodecPriority(Config.CODEC_PRIORITY_HIGHEST)
            .setSampleRate(command.sampleRate).setBitsPerSample(command.bitsPerSample)
            .setChannelMode(command.channelMode).setCodecSpecific1(command.codecSpecific1)
            .setCodecSpecific2(command.codecSpecific2).setCodecSpecific3(command.codecSpecific3)
            .setCodecSpecific4(command.codecSpecific4).build()
        if (index(config) != command.codecIndex || retired) return "failed"
        // 純正の入口を通し、正規化・再試行・非アクティブ機器の有効化は既存フックに任せる。
        method.isAccessible = true
        return if (method.invoke(service, device, config) == false) "failed" else ""
    }

    private fun cancelLhdcReconnect(device: BluetoothDevice? = null) {
        val task = pendingLhdcReconnect.get() ?: return
        if (task.matches(device) && pendingLhdcReconnect.compareAndSet(task, null)) handler.removeCallbacks(task)
    }

    // @Fexture69 さんの提案に感謝。接続直後に能力が揃わなかった場合だけ再要求できるようにする。
    private fun scheduleLhdcReconnectApply(device: BluetoothDevice) {
        val s = settings
        if (retired || !CodecPolicy.shouldRecheckLhdc(s)) return
        val generation = synchronized(retry) { preferenceOrder.generation }
        val task = LhdcReconnect(device) { current ->
            if (!pendingLhdcReconnect.compareAndSet(current, null) || retired) return@LhdcReconnect
            val service = a2dpService() ?: return@LhdcReconnect
            if (service.profileCall("getConnectionState", device) != BluetoothProfile.STATE_CONNECTED)
                return@LhdcReconnect
            if (synchronized(retry) { generation != preferenceOrder.generation } || retired ||
                !CodecPolicy.shouldRecheckLhdc(settings)) return@LhdcReconnect
            applyCurrentLhdc(service, device, false)
        }
        pendingLhdcReconnect.getAndSet(task)?.let(handler::removeCallbacks)
        if (!handler.postDelayed(task, 300L)) pendingLhdcReconnect.compareAndSet(task, null)
    }

    private fun lhdcSelectableSampleRates(status: BluetoothCodecStatus, s: CodecSettings): Int =
        status.codecsSelectableCapabilities.orEmpty().fold(0) { mask, codec ->
            if (CodecCompat.index(codec, s.lhdcv5Supported) == s.lhdcv5Index) mask or codec.sampleRate else mask
        }

    private fun applyCurrentLhdc(service: Any, device: BluetoothDevice, latencyToggled: Boolean) {
        if (retired) return
        runCatching {
            val status = liveCodecStatus(service, device) ?: return
            val s = settings
            status.codecConfig?.let {
                applyLhdcBitrate(service, device, it, latencyToggled, lhdcSelectableSampleRates(status, s), s)
            }
        }.onFailure { context.hookError("lhdc_config", it) }
    }

    private fun applyCurrentSbcXq(service: Any, device: BluetoothDevice, next: CodecSettings) {
        if (retired || service.profileCall("isDualPlayEnabled") == true) return
        val current = liveCodecStatus(service, device)?.codecConfig ?: return
        if (index(current) != 0) return
        val ok = runCatching {
            // 優先度も音声形式も変えず、ネイティブで新しい OTA 構成を再計算させる。
            val request = build(0, current.codecPriority, current)
            if (current.codecPriority == Config.CODEC_PRIORITY_HIGHEST)
                explicitSbcGuard.onCodecPreference(device, 0, current.codecPriority)
            requestNativeCodecPreference(service, device, request)
        }.onFailure { context.hookError("sbc_xq_live", it) }.getOrDefault(false)
        context.diagnostic("sbc_xq_live", "mode=${next.sbcXqMode} applied=$ok")
        scheduleLiveAudioState()
        handler.postDelayed({ publish() }, 600L)
    }

    @Synchronized private fun applySettings(next: CodecSettings, sbcXqRouteReady: Boolean = false) {
        val sbcXqChanged = sbcXqRouteReady && adapterOn && next.sbcXqChangedFrom(settings)
        val latencyChanged = settings.lowLatencyEnabled != next.lowLatencyEnabled
        val indexChanged = settings.lhdcv5Index != next.lhdcv5Index
        val bitrateEnabled = CodecPolicy.unlock(next, next.lhdcv5Index)
        val bitrateChanged = bitrateEnabled && (indexChanged ||
            !CodecPolicy.unlock(settings, settings.lhdcv5Index) || settings.lhdcBitrate != next.lhdcBitrate)
        if (!bitrateEnabled || indexChanged) lhdcBitrateAttempts.reset()
        if (latencyChanged || indexChanged || !(next.lhdcv5Supported || next.unlockLhdcv5Beta)) lhdcAttempts.reset()
        if (indexChanged || !CodecPolicy.shouldRecheckLhdc(next)) cancelLhdcReconnect()
        // 再構成の通知から参照される Java 側のオフロード判定も、送信前に切り替える。
        settings = next
        if (!latencyChanged && !bitrateChanged && !sbcXqChanged) return
        if (latencyChanged) latencyOverrideLogged.set(false)
        // @Fexture69 さんの指摘に感謝。退役処理と逆順にロックを取るサービス呼び出しを分離する。
        handler.post {
            if (retired) return@post
            runCatching {
                val service = a2dpService() ?: return@post
                val device = activeDevice(service).getOrThrow() ?: return@post
                val current = settings
                if (sbcXqChanged && current.sbcXqMode == next.sbcXqMode && current.sbcXqActive == next.sbcXqActive)
                    applyCurrentSbcXq(service, device, current)
                if (!latencyChanged && !bitrateChanged) return@post
                if (current.lhdcv5Supported || current.unlockLhdcv5Beta)
                    applyCurrentLhdc(service, device, latencyChanged)
                if (!latencyChanged || retired || current.lowLatencyEnabled != next.lowLatencyEnabled) return@post
                val method = allowLatency ?: return@post
                val adapter = requireNotNull(resolver.getAdapterService(service))
                check(method.invoke(adapter, current.lowLatencyEnabled, device) == true)
            }.onFailure {
                val tag = when {
                    latencyChanged -> "low_latency_audio"
                    bitrateChanged -> "lhdc_bitrate"
                    else -> "sbc_xq_live"
                }
                context.diagnostic(tag, it.diagnosticSummary(), "W")
            }
        }
    }

    @Synchronized private fun refresh(requested: CodecSettings): Boolean {
        if (retired) return false
        val snapshot = BluetoothConfiguration(requested, properties)
        val changed = snapshot != configuration
        if (changed) {
            reports.advance()
            leAudio.apply(requested)
            configuration = snapshot
        }
        // 個別の機器で失敗した LC3 の復元は、同じ設定の再通知でも再試行する。
        headset.apply(requested)
        return updateNative(snapshot, changed)
    }

    private fun updateNative(snapshot: BluetoothConfiguration, changed: Boolean): Boolean {
        val requested = snapshot.requested
        val companion = snapshot.adaptiveCompanion
        val sbcXqOffloadCompanion = snapshot.sbcXqOffloadCompanion
        val preDynamicGate = snapshot.hasActiveSbcXqOffloadGate { bridge.status() }
        val next = snapshot.nativeForOffloading(summaries.offloading, preDynamicGate)
        runCatching { nativeConfiguration.apply(next, bridge::configure) }.onFailure {
            awaitingNative = true
            applySettings(disabled)
            cancelActivation()
            cancelRetry()
            context.diagnostic("native_configure", it.diagnosticSummary(), "E")
            hookWarning("configure", it)
            return false
        }
        val status = nativeStatus()
        // 初回の configure で常設フックが揃う場合があるので、登録後の状態で経路を確定する。
        val dynamicOffloadGate = hasSbcXqDynamicOffloadGate(status)
        val sbcXqRouteReady = canNegotiateSbcXq(summaries.offloading, dynamicOffloadGate)
        val measuredGate = CodecPolicy.measuredLhdcv5Gate(status)
        measuredGate?.let(summaries::reconcileSupportedIndexes)
        val hasLhdcv5 = measuredGate == true
        val swReady = CodecPolicy.lhdcv5SoftwareReady(status)
        // 認識できなかったネイティブ経路に Java 側から新しい設定を渡さない。
        val effectiveSettings = if (!status.contains("is_supported=1")) disabled else next.copy(
            lhdcv5Supported = hasLhdcv5,
            lhdcv5SwReady = swReady,
            unlockLhdcv5Beta = next.unlockLhdcv5Beta && swReady,
            unlockLhdcv5 = next.unlockLhdcv5 && hasLhdcv5,
            unlockAptxAdaptive = next.unlockAptxAdaptive && status.contains("aptx_ad_ready=1"),
            unlockAptxLl = next.unlockAptxLl && status.contains("aptx_ll_ready=1"),
            unlockOpus = next.unlockOpus && status.contains("create_codec=1"),
            offloadAptxHd = next.offloadAptxHd && status.contains("update_hal=1"),
            // 交渉を保留中でも、次の初期化に渡すオフロード配列には要求された設定を使う。
            sbcXqMode = effectiveSbcXqMode(requested.sbcXqMode, status, sbcXqOffloadCompanion),
            sbcXqDynamicOffloadGate = dynamicOffloadGate,
        )
        // ホット更新前のライブラリに残ったオフロード設定も解除する。
        if (status.contains("sbc_xq_offload=1")) bridge.setSbcXqOffload(false)
        // 旧ライブラリは HAL だけでも有効と報告するため、ソフトウェア経路を確認できるまで停止する。
        val targetMode = if (sbcXqRouteReady && effectiveSettings.sbcXqActive) effectiveSettings.sbcXqMode
            else SbcXqMode.OFF
        if (";sbc_xq_mode=${targetMode.nativeCode};" !in ";$status;") {
            bridge.setSbcXqMode(targetMode)
        }
        // 初期化が遅れている場合だけ、純正の初期化経路で設定を読み直さず対応状況を確認する。
        awaitingNative = next.masterEnabled && (!effectiveSettings.masterEnabled ||
            (next.unlockAptxAdaptive && !effectiveSettings.unlockAptxAdaptive) ||
            (next.unlockAptxLl && !effectiveSettings.unlockAptxLl) ||
            (next.unlockLhdcv5Beta && !hasLhdcv5 && !swReady) ||
            (sbcXqRouteReady && requested.sbcXqActive && targetMode == SbcXqMode.OFF))
        if (!changed && settings == effectiveSettings && lastEffective != null) return true
        if (settings != effectiveSettings) reports.advance()
        applySettings(effectiveSettings, sbcXqRouteReady)
        if (!settings.masterEnabled || !settings.unlockAptxAdaptive) cancelRetry()
        pendingActivate.get()?.let {
            if (!settings.masterEnabled || (it.type == 5 && !settings.unlockAptxAdaptive) ||
                (it.type == 10 && !settings.unlockAptxLl) ||
                (it.type == 11 && !CodecPolicy.unlock(settings, 11))) cancelActivation(it)
        }
        val ready = if (status.contains("aptx_ad_ready=1")) 1 else 0
        fun flag(request: Boolean, active: Boolean) = if (request == active) "$active" else "$active(requested=$request)"
        val effective = with(settings) {
            "master=${flag(requested.masterEnabled, masterEnabled)} " +
                "lowLatency=${flag(requested.lowLatencyMode, lowLatencyEnabled)} " +
                "ull=${flag(requested.ultraLowLatencyMode, ultraLowLatencyEnabled)} " +
                "ad=${flag(requested.unlockAptxAdaptive, masterEnabled && unlockAptxAdaptive)}(companion=$companion,ready=$ready) " +
                "ll=${flag(requested.unlockAptxLl, masterEnabled && unlockAptxLl)} " +
                "hd=${flag(requested.unlockAptxHd, masterEnabled && unlockAptxHd)}" +
                "(offload=${flag(requested.offloadAptxHd, masterEnabled && unlockAptxHd && offloadAptxHd)}) " +
                "lhdc=${flag(requested.unlockLhdcv5, masterEnabled && unlockLhdcv5)} " +
                "lhdcBeta=${flag(requested.unlockLhdcv5Beta, masterEnabled && unlockLhdcv5Beta)} " +
                "lhdcBitrate=$lhdcBitrate " +
                "opus=${flag(requested.unlockOpus, masterEnabled && unlockOpus)} " +
                "aacOffload=${flag(requested.offloadAac, masterEnabled && offloadAac)} " +
                "ldacOffload=${flag(requested.offloadLdac, masterEnabled && offloadLdac)} " +
                "sbcXq=${if (sbcXqActive) sbcXqMode else SbcXqMode.OFF} " +
                "sbcXqOffload=$sbcXqHardwareOffload(companion=$sbcXqOffloadCompanion) sbcSw=$sbcXqSoftwareOnly " +
                "sink=${flag(requested.a2dpSinkMode, sinkEnabled)} preset=$preset"
        }
        if (effective != lastEffective) {
            lastEffective = effective
            context.diagnostic("settings_effective", effective)
        }
        return true
    }

    private fun nativeLhdcv5Supported(status: String = nativeStatus()): Boolean =
        CodecPolicy.measuredLhdcv5Gate(status) ?: settings.lhdcv5Supported

    private fun nativeStatus(): String {
        val status = bridge.status()
        val state = nativeStateSignature(status)
        if (lastNativeState.getAndSet(state) != state) {
            val level = when (state.substringBefore(';')) {
                "state=hook_failed", "state=jni_error" -> "E"
                "state=partial", "state=signature_not_found" -> "W"
                else -> "I"
            }
            nativeInitLines(status).forEach { context.diagnostic("native_init", it, level) }
        }
        return status
    }

    fun snapshot(status: String = nativeStatus()) = Snapshot(
        moduleVersionCode = BuildConfig.VERSION_CODE,
        nativeStatus = status, nativeEvents = bridge.events(), supportedCodecTypes = summaries.supported,
        profileDiag = profileDiag.get(), leAudioState = leAudio.stateSummary(), hfpState = headset.stateSummary(),
        prioritiesSummary = summaries.priorities, offloadingSummary = summaries.offloading,
        hookReady = hookReady, snapdragonSupported = SnapdragonGuard.isSnapdragonSoc(properties),
        properties = properties.summary(), hooks = ids.joinToString(","), missingHooks = missingHooks, sinkMode = sinkMode,
        sinkOpusBaseline = sinkOpusBaseline, sinkAacBaseline = sinkAacBaseline,
    )

    fun publish(codecStatus: String? = null, generation: Long = reports.current) {
        if (retired || generation != reports.current) return
        val sequence = SystemClock.elapsedRealtimeNanos()
        val report = snapshot()
        if (retired || generation != reports.current) return
        if (codecStatus != null) {
            context.diagnostic("codec_status", codecStatus)
            // ログの 1 行上限を超えるため、同じ瞬間のネイティブ情報を分割して残す。
            nativeStatusParts(codecStatusChanges.nativeChanges(report.nativeStatus)).forEachIndexed { index, part ->
                context.diagnostic("codec_native", "part=${index + 1} $part")
            }
            codecStatusChanges.recentEvents(report.nativeEvents).forEach {
                context.diagnostic("codec_native_event", it)
            }
        }
        val data = report.bundle().apply { putLong(REPORT_SEQUENCE, sequence) }
        if (!retired && generation == reports.current) context.exchange("report", data)
    }

    private fun registerNative(
        resolver: A2dpSymbols, owner: String, name: String,
        sync: Boolean = false, before: ((Chain) -> Unit)? = null,
        after: (Method, Chain, Any?) -> Any?,
    ) {
        var registered = false
        resolver.nativeMethods(owner, name).forEachIndexed { position, method ->
            val suffix = if (position == 0) "" else ".overload$position"
            val success = register("codec.$owner.$name$suffix", method, sync, before) { chain, result ->
                after(method, chain, result)
            }
            if (success) registered = true
        }
        if (registered) deoptimizeCallers("deopt.$owner.$name", resolver.inlineCallers(owner, name))
    }

    @Synchronized private fun deoptimizeCallers(tag: String, callers: List<Executable>) {
        if (retired) return
        // 未コンパイルの場合は false が返る。例外が発生しても残りの呼び出し元を処理する。
        for (caller in callers) {
            if (!attemptedDeopt.add(caller)) continue
            runCatching { module.deoptimize(caller) }
                .onSuccess { if (it) deoptimized++ }
                .onFailure { context.hookError(tag, it) }
        }
    }

    private fun register(
        id: String, method: Method, sync: Boolean = false, before: ((Chain) -> Unit)? = null,
        after: (Chain, Any?) -> Any? = { _, result -> result },
    ) = registerAround(id, method) { chain ->
        val outermost = sync && synchronizing.get() != true
        if (outermost) synchronizing.set(true)
        try {
            // init 内の問い合わせを含め、同じ呼び出し中の再入では同期しない。
            if (outermost && awaitingNative && !retired) runCatching {
                synchronized(this) {
                    if (!retired && awaitingNative) configuration?.let { updateNative(it, changed = false) }
                }
            }.onFailure { context.hookError("refresh", it) }
            if (before != null && !retired) runCatching { before(chain) }.onFailure { context.hookError(id, it) }
            val original = chain.proceed()
            // init の末尾で取得した型一覧は、その呼び出し元がまとめて報告する。
            if (retired || (sync && !outermost && id.startsWith("codec.A2dpNativeInterface.getSupportedCodecTypes")))
                original
            else runCatching { after(chain, original) }
                .onFailure { context.hookError(id, it) }.getOrDefault(original)
        } finally {
            if (outermost) synchronizing.remove()
        }
    }

    private fun registerAround(id: String, method: Method, intercept: (Chain) -> Any?): Boolean =
        runCatching {
            module.hook(method).setId(id).intercept { chain ->
                reloadGate.invoke(chain) { intercept(chain) }
            }
            hookedMethods.add(method)
            ids.add(id)
        }.onFailure {
            // 自動停止の処理を持たない機種では、従来どおりシンボルの欠落を報告しない。
            if (id == A2dpTarget.AUTO_OFF.id && (it is ClassNotFoundException || it is NoSuchMethodException)) {
                return@onFailure
            }
            context.hookError(id, it)
        }.isSuccess

    private fun registerSinkAutoOff(method: Method): Boolean =
        registerAround(A2dpTarget.AUTO_OFF.id, method) { chain ->
            // 切断・再設定に伴う自動停止だけを抑止し、明示的な停止要求はそのまま届ける。
            if (InstantProfilePolicy.suppressAutoOff(settings, retired)) null else chain.proceed()
        }

    @Synchronized private fun recordSink(running: Boolean) {
        if (retired) return
        reports.advance()
        sinkMode = running
        context.diagnostic("A2dpSinkNativeInterface", if (running) "init" else "cleanup")
        handler.removeCallbacks(reportSink)
        publish()
        // ネイティブの initSink は bt_main_thread で非同期に完了する。
        if (running) handler.postDelayed(reportSink, 400L)
    }

    @SuppressLint("MissingPermission")
    private fun isCallActive(helper: Any?): Boolean = runCatching {
        val source = helper.profileField("mContext") as? Context ?: context
        val telephony = source.getSystemService(TelephonyManager::class.java)
        telephony != null && telephony.callState != TelephonyManager.CALL_STATE_IDLE
    }.getOrDefault(false)

    private fun installOffloadSync() {
        val nativeMode = resolver.nativeSetOffloadMode()
        // 純正の updateBtDevToAudio から切り替わった場合も、成功したモードだけを記録する。
        val trackingNativeMode = nativeMode?.let { method ->
            val id = "codec.A2dpNativeInterface.setOffloadMode"
            val installed = register(id, method) { chain, result ->
                if (result != false) (chain.args.getOrNull(0) as? Int)?.let { lastSyncedNativeMode.set(it) }
                result
            }
            if (installed) deoptimizeCallers("deopt.$id", resolver.setReconfigA2dpCallers())
            installed
        } == true
        resolver.notifyHalSwitchInAdvance()?.let { method ->
            val id = "codec.A2dpServiceHelper.notifyHalSwitchInAdvance"
            val installed = registerAround(id, method) { chain ->
                val s = settings
                if (retired || !s.masterEnabled) return@registerAround chain.proceed()
                val status = chain.args[2] as? BluetoothCodecStatus
                val type = runCatching { status?.codecConfig?.let(::index) }
                    .onFailure { context.hookError(id, it) }.getOrNull() ?: return@registerAround chain.proceed()
                val requested = chain.args[1] as? Boolean ?: false
                val effective = CodecPolicy.resolveOffloadAdvanceMode(s, type, requested)
                val helper = chain.thisObject
                val previousOffload = helper.profileCall("isOffloadEnabled") as? Boolean
                    ?: when (helper.profileField("mOffloadMode")) {
                        0, false -> false
                        1, true -> true
                        else -> null
                    }
                val targetNativeMode = resolveAdvanceNativeOffloadSync(
                    s, type, requested, previousOffload, lastSyncedNativeMode.get(),
                )
                // 経路変更に伴うネイティブの一時停止と再生開始が衝突しないよう、純正の通知まで保護する。
                val audioManager = if (targetNativeMode != null && !isCallActive(helper))
                    helper.profileField("mAudioManager") as? AudioManager else null
                val suspended = audioManager != null && runCatching {
                    if (!canSuspendA2dp(audioManager.mode, audioManager.getParameters("A2dpSuspended")))
                        return@runCatching false
                    audioManager.setParameters("A2dpSuspended=true")
                    true
                }.getOrDefault(false)
                val result = try {
                    val synced = targetNativeMode?.let { mode ->
                        runCatching { syncNativeOffloadMode(helper, nativeInterfaceRef.get(), nativeMode, mode) }
                            .onFailure { context.hookError("codec.A2dpNativeInterface.setOffloadMode", it) }.getOrNull()
                            .also { if (!trackingNativeMode && it == true) lastSyncedNativeMode.set(mode) }
                    }
                    if (effective != requested || synced == false || targetNativeMode == 1)
                        context.diagnostic("hal_switch_advance",
                            "codec=$type requested=$requested effective=$effective native=$synced target=$targetNativeMode")
                    if (effective == requested) chain.proceed()
                    else chain.proceed(arrayOf(chain.args[0], effective, status))
                } finally {
                    if (suspended) runCatching {
                        if (audioManager.mode == AudioManager.MODE_NORMAL && !isCallActive(helper))
                            audioManager.setParameters("A2dpSuspended=false")
                    }.onFailure { hookWarning(id, it) }
                }
                if (!retired && settings.masterEnabled)
                    helper.correctCodecState(s, type, stateMachine = false, serviceFallback = serviceRef.get())
                result
            }
            if (installed) deoptimizeCallers("deopt.$id", resolver.notifyHalSwitchInAdvanceCallers())
        }
        resolver.stateMachineCodecConfigEvent()?.let { method ->
            val id = "codec.A2dpStateMachine.processCodecConfigEvent"
            val installed = register(id, method) { chain, result ->
                val s = settings
                if (!s.masterEnabled) return@register result
                val status = chain.args[0] as? BluetoothCodecStatus
                val type = status?.codecConfig?.let(::index) ?: return@register result
                chain.thisObject.correctCodecState(s, type, stateMachine = true, serviceFallback = serviceRef.get())
                result
            }
            if (installed) deoptimizeCallers("deopt.$id", resolver.stateMachineCodecConfigEventCallers())
        }
    }

    private fun installOptionalCodecGuard() {
        val update = resolver.updateOptionalCodecsSupport() ?: return
        val enable = resolver.enableOptionalCodecs() ?: return
        val tracking = registerAround("codec.A2dpService.updateOptionalCodecsSupport", update) { chain ->
            optionalCodecSync.intercept { chain.proceed() }
        }
        if (!tracking) return
        val installed = registerAround("codec.A2dpService.enableOptionalCodecs", enable) { chain ->
            if (retired || !settings.masterEnabled) return@registerAround chain.proceed()
            val device = chain.args[0] as? BluetoothDevice ?: activeDevice(chain.thisObject).getOrNull()
                ?: return@registerAround chain.proceed()
            if (!explicitSbcGuard.shouldSuppressEnableOptionalCodecs(device, optionalCodecSync.active))
                return@registerAround chain.proceed()
            context.diagnostic("sbc_optional_guard", "suppressed=true")
            null
        }
        if (installed) deoptimizeCallers("deopt.A2dpService.optionalCodecs", resolver.optionalCodecCallers())
    }

    private fun installPreferenceChecks(resolver: A2dpSymbols) {
        if (Build.VERSION.SDK_INT >= 35) {
            val installed = CodecApi35.installAdaptiveFactories(module, resolver, "codec", ids,
                { id, error -> context.hookError(id, error) }, hookedMethods = hookedMethods, reloadGate = reloadGate,
                lhdcV5Sw = { !retired && CodecPolicy.unlock(settings, 11) },
                aptxLlEnabled = {
                    val s = settings
                    !retired && s.masterEnabled && s.unlockAptxLl
                }) {
                val s = settings
                !retired && s.masterEnabled && s.unlockAptxAdaptive
            }
            if (installed) deoptimizeCallers("deopt.Builder.setCodecType", resolver.codecTypeCallers())
        }
        val specific = resolver.sameCodecSpecificParameters()
        if (specific != null) {
            register("codec.BluetoothCodecConfig.sameCodecSpecificParameters", specific) { chain, result ->
                val s = settings
                if (result != true || !s.masterEnabled) return@register result
                val current = chain.thisObject as? Config ?: return@register result
                val requested = chain.args[0] as? Config ?: return@register result
                if (CodecPolicy.unlock(s, 11) && index(current) == 11 && index(requested) == 11)
                    return@register current.codecSpecific1 == requested.codecSpecific1 &&
                        current.codecSpecific2 == requested.codecSpecific2
                if (!s.unlockAptxAdaptive || index(current) != 5 || index(requested) != 5) return@register result
                sameAdaptiveCodecSpecific(current.codecSpecific4, requested.codecSpecific4)
            }
        }
        val method = currentPeerMethod ?: return
        val feeding = resolver.similarCodecFeedingParameters() ?: return
        if (specific == null) return
        val installed = register("codec.A2dpService.isCurrentPeerCodec", method) { chain, result ->
            if (result != true || !settings.masterEnabled) return@register result
            // 接続状態の通知では要求がなく、現行コーデックの照会も行わない。
            val device = chain.args[0] as? BluetoothDevice ?: return@register result
            val type = chain.args[1] as? Int ?: return@register result
            val requested = if (legacyRequest != null) {
                legacyRequest.get(chain.thisObject, device)?.takeIf { index(it) == type }
            } else chain.args[2] as? Config
            if (requested == null) return@register result
            val status = bindings[A2dpTarget.STATUS]?.method?.invoke(chain.thisObject, device) as? BluetoothCodecStatus
            val current = status?.codecConfig ?: return@register result
            if (index(current) != type || !shouldOverrideCurrentPeerCodec(
                    feeding.invoke(current, requested) as Boolean, specific.invoke(current, requested) as Boolean,
                )) return@register result
            if (lastCurrentOverride.getAndSet(type) != type)
                context.diagnostic("current_codec_override", "codec=$type")
            false
        }
        if (installed) deoptimizeCallers("deopt.A2dpService.isCurrentPeerCodec", resolver.currentPeerCodecCallers())
    }

    @Synchronized fun install(
        initial: CodecSettings?, onReady: () -> Unit, previousLeAudio: Array<*>? = null, onFinished: () -> Unit = {},
    ) {
        if (retired) return onFinished()
        reloadGate.track()
        runCatching {
            val startup = initial ?: when (val read = readSettings()) {
                is SettingsRead.Available -> read.settings
                SettingsRead.Unavailable -> previousSettings
            }
            if (startup != null) refresh(startup)
        }.onFailure { context.hookError("refresh", it) }
        val direct = A2dpTarget.entries.mapNotNull { target ->
            resolver.lookup(target)?.let { target to it }
        }.toMap()
        attach(resolver, direct)
        installOffloadSync()
        resolver.setReconfigA2dp()?.let { method ->
            val installed = registerAround("codec.A2dpServiceHelper.setReconfigA2dp", method) { chain ->
                val delay = chain.args[0] as? Int ?: return@registerAround chain.proceed()
                val current = settings
                val next = FastSwitchPolicy.shortenReconfigDelay(
                    !retired && current.masterEnabled && current.fastSampleRateSwitch, delay)
                if (next == delay) return@registerAround chain.proceed()
                if (fastReconfigLogged.compareAndSet(false, true))
                    context.diagnostic("fast_reconfig_a2dp", "from=$delay to=$next")
                chain.proceed(arrayOf(next))
            }
            if (installed) deoptimizeCallers("deopt.A2dpServiceHelper.setReconfigA2dp", resolver.setReconfigA2dpCallers())
        }
        allowLatency?.let { method ->
            val installed = registerAround("codec.AdapterService.allowLowLatencyAudio", method) { chain ->
                if (retired || !settings.lowLatencyEnabled || chain.args[0] != false) return@registerAround chain.proceed()
                if (latencyOverrideLogged.compareAndSet(false, true))
                    context.diagnostic("low_latency_audio", "allowed=true")
                chain.proceed(arrayOf(true, chain.args[1]))
            }
            if (installed) deoptimizeCallers("deopt.A2dpService.updateLowLatencyAudioSupport",
                resolver.updateLowLatencyAudioSupportCallers())
        }
        installPreferenceChecks(resolver)
        installOptionalCodecGuard()
        resolver.peerSupportedCodec()?.let { method ->
            val id = "codec.A2dpService.isPeerSupportedCodec"
            val registered = register(id, method) { chain, result ->
                if (result != false || !settings.masterEnabled) return@register result
                val device = chain.args[0] as? BluetoothDevice ?: return@register result
                val type = chain.args[1] as? Int ?: return@register result
                val status = bindings[A2dpTarget.STATUS]?.method?.invoke(chain.thisObject, device)
                    as? BluetoothCodecStatus ?: return@register result
                val selectable = status.codecsSelectableCapabilities.orEmpty().map(::index)
                if (!peerSupportsCodecIndex(selectable, type)) return@register result
                if (lastPeerOverride.getAndSet(type) != type)
                    context.diagnostic("peer_codec_override", "codec=$type")
                true
            }
            if (registered) deoptimizeCallers("deopt.A2dpService.isPeerSupportedCodec", resolver.peerSupportedCodecCallers())
        }
        preferenceMethod?.let { method ->
            val id = "codec.A2dpService.setCodecConfigPreference"
            val registered = registerAround(id, method) { chain ->
                if (retired) return@registerAround chain.proceed()
                val replacement = runCatching { recordPreference(chain, method) }
                    .onFailure { context.hookError(id, it) }.getOrNull()
                fun proceed() = if (replacement == null) chain.proceed()
                    else chain.proceed(arrayOf(chain.args[0], replacement))
                if (legacyRequest == null) return@registerAround proceed()
                // 純正の 2 引数版には、正規化後に実際に渡された設定を対応付ける。
                val device = chain.args[0] as? BluetoothDevice ?: activeDevice(chain.thisObject).getOrNull()
                legacyRequest.during(chain.thisObject, device, replacement ?: chain.args[1] as? Config, ::proceed)
            }
            if (registered) {
                deoptimizeCallers("deopt.A2dpService.setCodecConfigPreference", resolver.codecPreferenceCallers())
            }
        }
        registerNative(resolver, "A2dpSinkNativeInterface", "init",
            sync = true, before = {
                // 過去の初期化で蓄積したヒット数を今回の受信実績に含めない。
                val status = bridge.status()
                sinkOpusBaseline = sinkOpusHits(status)
                sinkAacBaseline = sinkAacHits(status)
            }) { _, _, result ->
            if (result != false) recordSink(true)
            else context.diagnostic("A2dpSinkNativeInterface", "init=false", "W")
            result
        }
        registerNative(resolver, "A2dpSinkNativeInterface", "cleanup") { _, _, result ->
            recordSink(false)
            result
        }
        val sourceOwner = "A2dpNativeInterface"
        val getter = resolver.nativeMethods(sourceOwner, "getSupportedCodecTypes").singleOrNull()
        registerNative(resolver, sourceOwner, "init", sync = true) { method, chain, result ->
            lastSyncedNativeMode.set(-1)
            if (result != false) nativeInterfaceRef = WeakReference(chain.thisObject)
            val (prioritySlot, offloadSlot) = resolver.configPositions(method)
            val configs = chain.args[prioritySlot]
            synchronized(this) {
                summaries.recordInit(summarize(configs), summarize(chain.args[offloadSlot])) { fallbackTypes(configs) }
                // 同じプロセスで再初期化された場合も、確定した経路に合わせて交渉を再開または停止する。
                configuration?.takeIf { it.native.sbcXqActive }?.let { updateNative(it, changed = false) }
            }
            if (getter != null) runCatching {
                getter.isAccessible = true
                CodecCompat.types(getter.invoke(chain.thisObject), nativeLhdcv5Supported())
            }.getOrNull()?.let(summaries::recordSupported)
            context.diagnostic("A2dpNativeInterface.init",
                "priorities=${summaries.priorities} offload=${summaries.offloading} supported=${summaries.supported}")
            publish()
            result
        }
        registerNative(resolver, sourceOwner, "getSupportedCodecTypes", sync = true) { _, _, result ->
            summaries.recordSupported(CodecCompat.types(result, nativeLhdcv5Supported()))
            publish()
            result
        }
        runCatching { leAudio.install(previousLeAudio, ::registerAround, ::deoptimizeCallers) }
            .onFailure { context.hookError("leaudio.install", it) }
        runCatching { headset.install(::registerAround, ::deoptimizeCallers) }
            .onFailure { context.hookError("hfp.install", it) }
        reportRegistration("standard", direct.keys)
        runCatching {
            context.contentResolver.registerContentObserver(ConfigProvider.REFRESH, false, observer)
            reloadGate.addRetireAction {
                runCatching { context.contentResolver.unregisterContentObserver(observer) }
                    .onFailure { context.hookError("unregister", it) }
            }
        }.onFailure { context.hookError("observer", it) }
        runCatching {
            context.contentResolver.registerContentObserver(ConfigProvider.AUDIO_COMMAND, false, audioCommandObserver)
            reloadGate.addRetireAction {
                runCatching { context.contentResolver.unregisterContentObserver(audioCommandObserver) }
            }
            // フックの再登録中に届いた通知も回収する。
            handler.post(drainAudioCommands)
        }.onFailure { context.hookError("audio.observer", it) }
        runCatching {
            context.contentResolver.registerContentObserver(ConfigProvider.LE_AUDIO_PROBE, false, leAudioProbeObserver)
            reloadGate.addRetireAction {
                runCatching { context.contentResolver.unregisterContentObserver(leAudioProbeObserver) }
                    .onFailure { context.hookError("leaudio.probe.unregister", it) }
            }
        }.onFailure { context.hookError("leaudio.probe.observer", it) }
        runCatching {
            val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
            filter.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            filter.addAction(A2DP_ACTIVE_CHANGED)
            filter.addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
            filter.addAction(LeAudioHooks.ACTIVE_CHANGED)
            filter.addAction(LeAudioHooks.CONNECTION_CHANGED)
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            reloadGate.addRetireAction {
                runCatching { context.unregisterReceiver(receiver) }.onFailure {
                    if (it !is IllegalArgumentException) context.hookError("unregisterReceiver", it)
                }
            }
        }.onFailure { context.hookError("registerReceiver", it) }
        syncSink()
        if (hookReady) onReady()
        val missing = A2dpTarget.entries.toSet() - direct.keys
        // 追加の探索が不一致でも、直接登録済みの A2DP と LE Audio はまとめて保護する。
        fun finishRegistration() {
            if (!retired) autoDeoptimizer.schedule(hookedMethods) { deoptimizeCallers("deopt.auto", it) }
            onFinished()
        }
        if (missing.isEmpty()) return finishRegistration()
        cache.resolve(
            onCleanup = ::finishRegistration,
            restore = { resolver.restore(missing, it) },
            scan = { resolver.scan(missing, it) },
        ) { resolved ->
            synchronized(this) {
                if (retired) return@synchronized
                val ready = hookReady
                attach(resolver, resolved)
                reportRegistration("DexKit", resolved.keys)
                publish()
                if (!ready && hookReady) onReady()
            }
        }
    }

    private fun attach(resolver: A2dpSymbols, resolved: Map<A2dpTarget, A2dpBinding>) {
        bindings = bindings + resolved
        fun attachTarget(target: A2dpTarget, installHook: (A2dpBinding) -> Boolean) {
            val binding = resolved[target] ?: return
            if (installHook(binding)) {
                deoptimizeCallers("deopt.${target.id}", resolver.inlineCallers(target, binding.method.declaringClass))
            }
        }
        fun hook(target: A2dpTarget, sync: Boolean = false, after: (Chain, Any?) -> Any?) {
            attachTarget(target) { register(target.id, it.method, sync, after = after) }
        }
        attachTarget(A2dpTarget.AUTO_OFF) { registerSinkAutoOff(it.method) }
        attachTarget(A2dpTarget.EVENT, ::registerCodecConfigEvent)
        // initNative 前の問い合わせは空配列をキャッシュするため、ここでは戻り値だけで補完する。
        hook(A2dpTarget.PRIORITIES, sync = true) { chain, result ->
            val s = settings
            val output = if (!s.masterEnabled) result else priorities(chain.thisObject!!, configs(result), s)
            if (summaries.recordPriorities(summarize(output)) { fallbackTypes(output) }) publish()
            output
        }
        hook(A2dpTarget.OFFLOAD, sync = true) { chain, result ->
            val s = settings
            val output = if (!s.masterEnabled) result else offloading(chain.thisObject!!, configs(result), s)
            if (summaries.recordOffloading(summarize(output))) publish()
            output
        }
        hook(A2dpTarget.STATUS) { chain, result ->
            rememberService(chain.thisObject)
            result
        }
        hook(A2dpTarget.SUPPORTED) { chain, result ->
            rememberService(chain.thisObject)
            val s = settings
            if (!s.masterEnabled) return@hook result
            val codecId = chain.args[0] as Int
            val activeIndex = if (s.lhdcv5Supported && codecId == CodecPolicy.CODEC_UNKNOWN) null
                else activeCodecIndex(chain.thisObject!!)
            if (activeIndex != 10 && !(activeIndex == 11 && CodecPolicy.unlock(s, 11)) && !s.unlockAptxAdaptive &&
                (activeIndex == 5 || codecId == CodecPolicy.CODEC_APTX_ADAPTIVE))
                return@hook result
            CodecPolicy.isOffloadSupportedCodec(s, codecId, result as Boolean, activeIndex)
        }
        hook(A2dpTarget.NEXT) { chain, result ->
            rememberService(chain.thisObject)
            val s = settings
            if (!s.masterEnabled) return@hook result
            val device = chain.args.getOrNull(0) as? BluetoothDevice
            val activeIndex = codecIndex(chain.thisObject!!, device)
            val peer = chain.args[1] as Int
            val checkPeer = result == false && (s.offloadAac || s.offloadLdac || s.unlockAptxAdaptive)
            val uhq = checkPeer && peer and CodecPolicy.SSC_UHQ != 0 && uhqCodecDbKeys(s).any { enabled(chain, it) }
            val ldac = checkPeer && peer and CodecPolicy.CODEC_LDAC != 0 && enabled(chain, 4)
            CodecPolicy.isOffloadSupportedNextCodec(s, result as Boolean, peer, ldac, uhq, activeIndex)
        }
        hook(A2dpTarget.HQ) { chain, result ->
            rememberService(chain.thisObject)
            val s = settings
            if (!s.masterEnabled) return@hook result
            val device = chain.args.getOrNull(0) as? BluetoothDevice
            val activeIndex = codecIndex(chain.thisObject!!, device)
            CodecPolicy.checkHqCodecState(s, result as Boolean, uhqCodecDbKeys(s).any { enabled(chain, it) }, activeIndex)
        }
    }

    private fun fallbackName(type: Int) = when (type) {
        5 -> if (settings.unlockAptxAdaptive) "aptX Adaptive" else "LC3"
        10 -> "aptX LL"
        settings.sscIndex -> "SSC"
        settings.sscIndex + 1 -> "SSC UHQ"
        else -> SettingsCodecListPolicy.legacyOption(type)?.second ?: "unknown"
    }

    private fun describe(config: Config): CodecDiagnostic {
        val type = index(config)
        val extended = if (Build.VERSION.SDK_INT >= 35) CodecApi35.option(config) else null
        return CodecDiagnostic(type, extended?.second ?: fallbackName(type), extended?.first, config.sampleRate, config.bitsPerSample,
            config.channelMode, config.codecPriority)
    }

    // null が正常な戻り値の場合とメソッドを取得できなかった場合を区別する。
    private fun activeDevice(service: Any?) = runCatching {
        val getter = bindings[A2dpTarget.ACTIVE]?.method ?: requireNotNull(service).javaClass.getMethod("getActiveDevice")
        getter.invoke(service) as BluetoothDevice?
    }

    // フックのチェーンやイベント本体を保持せず、診断の問い合わせと報告だけを直列に実行する。
    private fun reportAsync(generation: Long, action: () -> Unit) {
        runCatching {
            diagnosticWorker.execute {
                if (!retired && generation == reports.current)
                    runCatching(action).onFailure { context.hookError("codec_report", it) }
            }
        }.onFailure { hookWarning("codec_report", it) }
    }

    // グループの復元や切り替えと同時に届く通知を、メインスレッドの処理後に一度だけ照会する。
    private fun scheduleProfileRefresh() {
        if (retired || !adapterOn) return
        handler.removeCallbacks(refreshProfiles)
        handler.post(refreshProfiles)
    }

    private val refreshProfiles = Runnable {
        val device = pendingLeAudioDevice
        pendingLeAudioDevice = null
        val generation = reports.current
        reportAsync(generation) {
            if (!adapterOn) return@reportAsync
            val service = a2dpService()
            val active = activeDevice(service)
            val status = nativeStatus()
            if (updateProfiles(generation, service, service.profileField("mA2dpServiceHelper"), active.getOrNull() ?: device,
                    active, adaptiveCounters(status)?.compatLevel)) publish(generation = generation)
        }
    }

    private fun updateProfiles(
        generation: Long, service: Any?, helper: Any?, target: BluetoothDevice?, active: Result<BluetoothDevice?>, level: Int?,
    ): Boolean {
        val profile = readProfileDiagnostics(loader, service, helper, target, active, level).format()
        if (!reports.update(generation) { !retired && adapterOn && profileDiag.getAndSet(profile) != profile })
            return false
        context.diagnostic("profile_state", profile)
        return true
    }

    private fun cancelRetry() = synchronized(retry) {
        pending = null
        retry.reset()
    }

    private fun cancelActivation(request: CodecRequest? = pendingActivate.get()) {
        if (request != null && pendingActivate.compareAndSet(request, null))
            handler.removeCallbacksAndMessages(request)
    }

    private fun scheduleActivation(request: CodecRequest) {
        val service = request.service
        val device = request.device
        handler.postDelayed({
            if (pendingActivate.get() !== request) return@postDelayed
            val ready = !retired && settings.masterEnabled &&
                service.profileCall("getConnectionState", device) == BluetoothProfile.STATE_CONNECTED &&
                activeDevice(service).getOrNull() == device && runCatching {
                    val current = liveCodecStatus(service, device)?.codecConfig?.let(::liveEntry)
                    !liveEntry(request.config).matchesPlayback(current)
                }.getOrDefault(false)
            if (!pendingActivate.compareAndSet(request, null) || !ready || retired || !settings.masterEnabled)
                return@postDelayed
            val success = runCatching {
                retry.resend {
                    request.method.isAccessible = true
                    request.method.invoke(service, device, request.config)
                }
            }.isSuccess
            context.diagnostic("a2dp_activate_retry", "codec=${request.type} success=$success")
        }, request, 400L)
    }

    private fun normalizedAdaptiveConfig(config: Config, rates: Int, level: Int, settings: CodecSettings): Config? {
        val matches = Build.VERSION.SDK_INT < 35 ||
            CodecApi35.option(config)?.first == SettingsCodecListPolicy.CODEC_ID_APTX_ADAPTIVE
        val next = normalizeAdaptivePreference(config.sampleRate, config.bitsPerSample, config.channelMode,
            config.codecPriority, rates, level, matches)
        return rebuildPreference(config, 5, null, next, settings)
    }

    private fun rebuildPreference(
        config: Config, type: Int, source: Config?, next: NormalizedAdaptivePreference, settings: CodecSettings,
    ): Config? {
        if (!next.changed) return null
        val builder = BluetoothCodecConfig.Builder()
        CodecCompat.setType(builder, type, source, settings)
        return builder.setSampleRate(next.sampleRate).setBitsPerSample(next.bitsPerSample)
            .setChannelMode(next.channelMode).setCodecPriority(next.priority)
            .setCodecSpecific1(config.codecSpecific1).setCodecSpecific2(config.codecSpecific2)
            .setCodecSpecific3(config.codecSpecific3).setCodecSpecific4(config.codecSpecific4).build()
    }

    private fun lhdcConfig(
        config: Config, specific1: Long, specific2: Long, s: CodecSettings, sampleRate: Int = config.sampleRate,
    ): Config {
        val builder = BluetoothCodecConfig.Builder()
        CodecCompat.setType(builder, s.lhdcv5Index, config, s)
        return builder.setSampleRate(sampleRate).setBitsPerSample(config.bitsPerSample)
            .setChannelMode(config.channelMode).setCodecPriority(config.codecPriority)
            .setCodecSpecific1(specific1).setCodecSpecific2(specific2)
            .setCodecSpecific3(config.codecSpecific3).setCodecSpecific4(config.codecSpecific4).build()
    }

    private fun requestNativeCodecPreference(service: Any, device: BluetoothDevice, request: Config): Boolean {
        val method = nativePreferenceMethod ?: return false
        val receiver = nativeInterfaceRef.get() ?: service.profileField("mA2dpNativeInterface")
            ?: service.profileField("mNativeInterface")
            ?: service.profileField("mA2dpCodecConfig").profileField("mA2dpNativeInterface")
            ?: return false
        val argument: Any = if (method.parameterTypes[1].isArray) arrayOf(request) else request
        return runCatching { method.invoke(receiver, device, argument) != false }
            .onFailure { context.hookError("codec_preference_native", it) }.getOrDefault(false)
    }

    private fun applyLhdcBitrate(
        service: Any, device: BluetoothDevice, current: Config, latencyToggled: Boolean,
        selectableSampleRates: Int, s: CodecSettings,
    ) {
        if (retired || !s.masterEnabled || automaticLhdcRequest.get() != null || settings != s) return
        if (service.profileCall("isDualPlayEnabled") == true) return
        if (!(s.lhdcv5Supported || s.unlockLhdcv5Beta) ||
            CodecCompat.index(current, s.lhdcv5Supported) != s.lhdcv5Index) {
            lhdcAttempts.reset(device)
            lhdcBitrateAttempts.reset(device)
            return
        }
        val connectionState = service.profileCall("getConnectionState", device) as? Int
        if (!CodecPolicy.shouldApplyLhdcBitrate(latencyToggled, connectionState) || retired || settings != s) return
        val targetSampleRate = CodecPolicy.lhdcV5TargetSampleRate(s.lhdcBitrate, current.sampleRate, selectableSampleRates)
        // 同じ接続イベントで低遅延も変わる場合、古い構成からの二重要求で片方を消さない。
        val specific1 = if (CodecPolicy.unlock(s, s.lhdcv5Index))
            lhdcBitrateAttempts.request(device, current.codecSpecific1, s.lhdcBitrate, current.sampleRate,
                targetSampleRate) else null
        val specific2 = if (latencyToggled || s.lowLatencyEnabled)
            lhdcAttempts.request(device, current.codecSpecific2, s.lowLatencyEnabled) else null
        if (specific1 == null && specific2 == null) return
        val request = lhdcConfig(current, specific1 ?: current.codecSpecific1, specific2 ?: current.codecSpecific2,
            s, if (specific1 != null) targetSampleRate else current.sampleRate)
        // 自動適用を手動選択として扱うと、別の接続先がアクティブになることがある。
        automaticLhdcRequest.set(request)
        try {
            val native = (specific1 != null || (!s.lhdcv5Supported && s.unlockLhdcv5Beta)) &&
                requestNativeCodecPreference(service, device, request)
            if (!native) {
                val method = preferenceMethod ?: return
                method.isAccessible = true
                method.invoke(service, device, request)
            }
            if (specific1 != null) context.diagnostic("lhdc_bitrate", "requested=${s.lhdcBitrate} sr=$targetSampleRate native=$native")
            if (specific2 != null) context.diagnostic("lhdc_ll", "requested=${s.lowLatencyEnabled}")
        } finally {
            automaticLhdcRequest.remove()
        }
    }

    private fun recordPreference(chain: Chain, method: Method): Config? {
        if (retry.inRetry) return null
        automaticLhdcRequest.get()?.let { if (it === chain.args[1]) return null }
        val config = chain.args[1] as? Config ?: return null
        val service = chain.thisObject ?: return null
        val s = settings
        if (!s.masterEnabled) return null
        val sequence = synchronized(retry) { preferenceOrder.reserve() }
        val active = activeDevice(service)
        val device = chain.args[0] as? BluetoothDevice ?: active.getOrNull()
        val type = index(config)
        val native = bridge.status()
        val counters = adaptiveCounters(native)
        val status = liveCodecStatus(service, device)
        val capabilities = status?.codecsSelectableCapabilities.orEmpty()
        val normalized = if (s.unlockAptxAdaptive && type == 5) {
            val rates = capabilities.fold(0) { mask, codec ->
                if (index(codec) == 5) mask or codec.sampleRate else mask
            }
            normalizedAdaptiveConfig(config, rates, counters?.compatLevel ?: 0, s)
        } else if (CodecPolicy.unlock(s, type)) {
            val matching = capabilities.filter { index(it) == type }
            matching.firstOrNull()?.let { source ->
                val next = normalizeSelectablePreference(config.sampleRate, config.bitsPerSample,
                    config.channelMode, config.codecPriority,
                    matching.fold(0) { mask, codec -> mask or codec.sampleRate },
                    matching.fold(0) { mask, codec -> mask or codec.bitsPerSample },
                    matching.fold(0) { mask, codec -> mask or codec.channelMode })
                rebuildPreference(config, type, source, next, s)
            }
        } else null
        val specific1 = CodecPolicy.lhdcV5PreferenceSpecific1(s, type, config.codecSpecific1)
        val specific2 = if (s.lowLatencyEnabled && type == s.lhdcv5Index && (s.lhdcv5Supported || s.unlockLhdcv5Beta) &&
            !CodecPolicy.hasLhdcV5LlTag(config.codecSpecific2))
            CodecPolicy.lhdcV5LowLatencySpecific2(config.codecSpecific2, true) else config.codecSpecific2
        val replacement = if (specific1 != config.codecSpecific1 || specific2 != config.codecSpecific2)
            lhdcConfig(normalized ?: config, specific1, specific2, s) else normalized
        val effectiveConfig = replacement ?: config
        // 選択できない要求で別の機器の再試行やアクティブ化を取り消さない。
        val reason = runCatching {
            @Suppress("DEPRECATION")
            val invalidLegacy = effectiveConfig.codecType == BluetoothCodecConfig.SOURCE_CODEC_TYPE_INVALID &&
                (Build.VERSION.SDK_INT < 35 || CodecApi35.option(effectiveConfig) == null)
            detectPreferenceBlockReason(device != null, service.profileCall("isDualPlayEnabled") == true,
                status != null, capabilities.any { it.isMandatoryCodec },
                !invalidLegacy && status?.isCodecConfigSelectable(effectiveConfig) == true,
                ldacDisabled = type == 4 && disabledByUser(service, device, 4),
                uhqDisabled = type == s.sscIndex + 1 && uhqCodecDbKeys(s).any { disabledByUser(service, device, it) },
                invalidLegacyCodecType = invalidLegacy)
        }.getOrElse {
            context.hookError("codecPreferenceBlock", it)
            return replacement
        }
        runCatching {
            val block = reason?.let {
                if (it == "not_selectable" || it == "invalid_legacy_codec_type") {
                    val selectable = capabilities.joinToString(",") { codec -> describe(codec).selectable() }
                    "reason=$it requested=[${describe(effectiveConfig).preference()}] selectable=[$selectable]"
                } else "reason=$it codec=$type"
            }
            if (lastPreferenceBlock.getAndSet(block) != block && block != null)
                context.diagnostic("codec_preference_blocked", block, "W")
        }.onFailure { context.hookError("codecPreferenceBlock", it) }
        val request = device?.let { CodecRequest(service, it, effectiveConfig, method, type) }
        val activate = reason == null && request != null && active.isSuccess && device != active.getOrNull() &&
            service.profileCall("getConnectionState", device) == BluetoothProfile.STATE_CONNECTED
        synchronized(retry) {
            if (retired || !settings.masterEnabled) return null
            if (!preferenceOrder.accept(sequence, reason)) return replacement
            cancelActivation()
            if (activate) pendingActivate.set(request)
            if (device != null) explicitSbcGuard.onCodecPreference(device, type, effectiveConfig.codecPriority)
            if (pending?.device != device) retry.reset()
            pending = if (s.unlockAptxAdaptive && type == 5 && request != null && counters != null) {
                retry.recordRequest(type, counters.rejHits, counters.compatLevel, counters.rspHits)
                request
            } else {
                retry.reset()
                null
            }
        }
        if (replacement != null) {
            val change = "from=[${describe(config).preference()}] to=[${describe(replacement).preference()}]"
            if (lastNormalization.getAndSet(change) != change)
                context.diagnostic("codec_preference_normalized", change)
        } else lastNormalization.set(null)
        val reportGeneration = reports.advance()
        val detail = describe(effectiveConfig).preference(
            config.codecSpecific1, config.codecSpecific2, config.codecSpecific3, config.codecSpecific4)
        if (lastPreference.getAndSet(detail) != detail) context.diagnostic("codec_preference", detail)
        reportAsync(reportGeneration) {
            if (updateProfiles(reportGeneration, service, service.profileField("mA2dpServiceHelper"), device, active,
                    counters?.compatLevel)) publish(generation = reportGeneration)
        }
        if (!activate || retired || pendingActivate.get() !== request) {
            lastActivation.set(null)
            return replacement
        }
        val changed = lastActivation.getAndSet(type) != type
        if (changed) context.diagnostic("a2dp_activate", "requested_codec=$type reason=inactive_a2dp")
        if (service.profileCall("setActiveDevice", request.device) == true) {
            if (pendingActivate.get() === request) scheduleActivation(request)
        } else {
            cancelActivation(request)
            if (changed) context.diagnostic("a2dp_activate", "requested_codec=$type result=failed", "W")
        }
        return replacement
    }

    private fun retryIfRejected(device: BluetoothDevice?, current: Int?, counters: AdaptiveCounters?) {
        if (counters == null) return
        synchronized(retry) {
            val request = pending ?: return
            if (retired || device != request.device) return
            val shouldRetry = retry.shouldRetry(current, counters.rejHits, counters.compatLevel, counters.rspHits)
            if (!retry.hasPending) pending = null
            if (!shouldRetry) return
            val (hits, level) = counters
            val attempt = retry.attempt
            handler.postDelayed({
                // 待機中の選択変更、切断、成功、ホット更新を再送で上書きしない。
                if (retired || pending !== request || !settings.masterEnabled || !settings.unlockAptxAdaptive)
                    return@postDelayed
                if (request.service.profileCall("getConnectionState", device) != 2 ||
                    activeDevice(request.service).getOrNull() != device || activeCodecIndex(request.service) == 5 ||
                    adaptiveCounters(bridge.status()) != counters) return@postDelayed
                if (retired || pending !== request) return@postDelayed
                val relaxed = shouldRelaxSampleRateForRetry(request.config.sampleRate, level)
                context.diagnostic("aptx_ad_retry", "attempt=$attempt compatLevel=$level rejHits=$hits relaxed=$relaxed")
                runCatching {
                    val config = if (relaxed) build(5, Config.CODEC_PRIORITY_HIGHEST, request.config, relaxed = true)
                        else request.config
                    retry.resend {
                        request.method.isAccessible = true
                        request.method.invoke(request.service, device, config)
                    }
                }.onFailure { context.diagnostic("aptx_ad_retry", "attempt=$attempt result=failed", "W") }
            }, 200L)
        }
    }

    private fun registerCodecConfigEvent(binding: A2dpBinding): Boolean {
        val status = requireNotNull(binding.status)
        val value = requireNotNull(binding.value)
        val id = A2dpTarget.EVENT.id
        return registerAround(id, binding.method) { chain ->
            if (retired) return@registerAround chain.proceed()
            val helper = chain.thisObject
            val service = helper.profileField("mService")
            rememberService(service)
            if (!settings.masterEnabled) return@registerAround chain.proceed().also { scheduleLiveAudioState() }
            val generation = reports.advance()
            val event = chain.args[0]
            // 純正処理が mCurCodecId に保存する前に補正し、元の ID はこの呼び出しだけで保持する。
            val raw = runCatching {
                val original = value.getInt(event)
                val config = (status.get(event) as? BluetoothCodecStatus)?.codecConfig
                val type = config?.let(::index)
                val s = settings
                if (type != null && canCorrectCodecId(s, type, service)) {
                    val normalized = CodecPolicy.normalizeBigDataCodecId(type, original, s.lhdcv5Supported)
                    if (original != normalized) value.setInt(event, normalized)
                }
                original
            }.onFailure { context.hookError(id, it) }.getOrNull()
            val result = chain.proceed()
            scheduleLiveAudioState()
            // updateBtDevToAudio がオフロード状態を更新した後に一度だけ報告する。
            if (!retired && settings.masterEnabled && raw != null) runCatching {
                val codecStatus = status.get(event) as? BluetoothCodecStatus ?: return@runCatching
                val native = nativeStatus()
                val counters = adaptiveCounters(native)
                val active = activeDevice(service)
                val device = event.profileField("device") as? BluetoothDevice ?: active.getOrNull()
                val current = codecStatus.codecConfig?.let(::describe)
                if (settings.unlockAptxAdaptive) retryIfRejected(device, current?.index, counters)
                // 後続の通知で古くなるのは報告だけ。設定要求と再試行は各イベントで処理する。
                if (service != null && device != null) codecStatus.codecConfig?.let {
                    val s = settings
                    applyLhdcBitrate(service, device, it, false, lhdcSelectableSampleRates(codecStatus, s), s)
                }
                if (generation == reports.current) {
                    val selectable = codecStatus.codecsSelectableCapabilities.orEmpty().map(::describe)
                    val normalized = value.getInt(event)
                    reportAsync(generation) {
                        val profilesChanged = updateProfiles(generation, service, helper, device, active, counters?.compatLevel)
                        if (retired || generation != reports.current) return@reportAsync
                        val change = codecStatusChanges.changed(current, selectable, raw, normalized, native)
                        if (change != null || profilesChanged) publish(change, generation)
                    }
                }
            }.onFailure { context.hookError(id, it) }
            result
        }
    }

    private fun codecIndex(service: Any, device: BluetoothDevice?): Int? =
        resolveDeviceCodecIndex(device, { liveCodecStatus(service, it)?.codecConfig?.let(::index) }) {
            activeCodecIndex(service)
        }

    private fun activeCodecIndex(service: Any): Int? = runCatching {
        val device = activeDevice(service).getOrNull() ?: return@runCatching null
        liveCodecStatus(service, device)?.codecConfig?.let(::index)
    }.getOrNull()

    private fun enabled(chain: Chain, index: Int): Boolean {
        val method = bindings[A2dpTarget.ENABLED]?.method ?: run {
            if (!warnedEnabled.getAndSet(true)) context.diagnostic("codec_enabled", "unresolved", "W")
            return false
        }
        return method.invoke(chain.thisObject, chain.args[0], index) == 1
    }

    @Suppress("UNCHECKED_CAST")
    private fun configs(value: Any?): Array<Config?> {
        require(value is Array<*> && value.javaClass == Array<Config>::class.java)
        return value as Array<Config?>
    }

    private fun index(config: Config) = CodecCompat.index(config, settings.lhdcv5Supported)

    private fun build(index: Int, priority: Int, source: Config? = null, relaxed: Boolean = false): Config {
        val builder = BluetoothCodecConfig.Builder().setCodecPriority(priority)
        CodecCompat.setType(builder, index, source, settings)
        if (source != null) {
            builder.setSampleRate(if (relaxed) Config.SAMPLE_RATE_NONE else source.sampleRate)
                .setBitsPerSample(if (relaxed) Config.BITS_PER_SAMPLE_NONE else source.bitsPerSample)
                .setChannelMode(if (relaxed) Config.CHANNEL_MODE_NONE else source.channelMode)
                .setCodecSpecific1(source.codecSpecific1)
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

    private fun field(host: Any, type: Int) = runCatching {
        val suffix = fields[type] ?: return@runCatching null
        host.javaClass.getDeclaredField("mA2dpSourceCodecPriority$suffix")
            .takeIf { it.type == Integer.TYPE && !Modifier.isStatic(it.modifiers) }?.apply { isAccessible = true }
    }.getOrNull()

    private fun priorities(host: Any, original: Array<Config?>, s: CodecSettings): Array<Config?> {
        var result = original.copyOf()
        for ((slot, source) in original.withIndex()) {
            if (source == null) continue
            val type = index(source)
            if (!s.lhdcv5Supported && type in 7..9) continue
            if (type !in fields && !CodecPolicy.unlock(s, type)) continue
            val priority = CodecPolicy.priority(s, type, source.codecPriority)
            if (source.codecPriority != priority || type == 4) {
                result[slot] = runCatching { build(type, priority, source) }
                    .onFailure { context.hookError("priority $type", it) }.getOrDefault(source)
            }
        }
        for (type in intArrayOf(5, 10, 11)) {
            if (!CodecPolicy.unlock(s, type) || result.any { it != null && index(it) == type }) continue
            val added = runCatching { build(type, CodecPolicy.priority(s, type, -1)) }
                .onFailure { context.hookError("priority $type", it) }.getOrNull()
            if (added != null) {
                val slot = result.indexOf(null)
                if (slot < 0) result = result + added else result[slot] = added
            }
        }
        // 未知の番号と SSC UHQ はフィールドもオブジェクトも純正のまま保持する。
        for (config in result.filterNotNull()) {
            val type = index(config)
            if (!s.lhdcv5Supported && type in 7..9) continue
            if (type in fields) runCatching { field(host, type)?.setInt(host, config.codecPriority) }
                .onFailure { context.hookError("priority $type", it) }
        }
        return result
    }

    private fun offloading(host: Any, original: Array<Config?>, s: CodecSettings): Array<Config?> {
        val order = CodecPolicy.offloadOrder(s, original.map { it?.let(::index) })
        return original.copyOf(order.size).also { result ->
            for ((slot, type) in order.withIndex()) {
                if (type == null) continue
                val source = original.getOrNull(slot)
                result[slot] = runCatching {
                    val targetPriority = if (source != null) {
                        CodecPolicy.offloadPriority(s, type, source.codecPriority) ?: return@runCatching source
                    } else {
                        CodecPolicy.priority(s, type, field(host, type)?.getInt(host) ?: CodecPolicy.stock[type] ?: 0)
                    }
                    build(type, targetPriority, source)
                }.onFailure { context.hookError("offload $type", it) }.getOrDefault(source)
            }
        }
    }

    private fun summarize(value: Any?) = (value as? Array<*>)?.joinToString(",") {
        if (it is Config) "${index(it)}=${it.codecPriority}" else "-"
    }.orEmpty()

    private fun fallbackTypes(value: Any?) = (value as? Array<*>)?.filterIsInstance<Config>()
        ?.distinctBy(::index)?.joinToString(",") {
            val type = index(it)
            "$type=${fallbackName(type)}"
        }.orEmpty()
}
