package net.ryuya_dev.galaxycodectools

import android.bluetooth.BluetoothCodecConfig
import android.os.Bundle
import androidx.lifecycle.MutableLiveData

internal const val LDAC_QUALITY_HQ = 1000L
internal const val LDAC_QUALITY_SQ = 1001L
internal const val LDAC_QUALITY_MQ = 1002L
internal const val LDAC_QUALITY_ABR = 1003L

internal data class A2dpCodecEntry(
    val index: Int,
    val name: String,
    val extendedId: Long = -1L,
    val sampleRate: Int = 0,
    val bitsPerSample: Int = 0,
    val channelMode: Int = 0,
    val codecSpecific1: Long = 0L,
    val codecSpecific2: Long = 0L,
    val codecSpecific3: Long = 0L,
    val codecSpecific4: Long = 0L,
    val priority: Int = 0,
) {
    // 有効化後の再送では、表示名と選択優先度を除く再生パラメータを比較する。
    fun matchesPlayback(current: A2dpCodecEntry?) =
        current != null && index == current.index && sampleRate == current.sampleRate &&
            bitsPerSample == current.bitsPerSample && channelMode == current.channelMode &&
            codecSpecific1 == current.codecSpecific1 && codecSpecific2 == current.codecSpecific2 &&
            codecSpecific3 == current.codecSpecific3 && codecSpecific4 == current.codecSpecific4

    // 番号 5 を共有する純正の LC3 は制限しない。
    fun selectableOn(qualcommBluetooth: Boolean) =
        qualcommBluetooth || SettingsCodecListPolicy.codecIndex(extendedId, name) != 5
}

// 純正の候補順と拡張型を保ち、同じ番号に分かれて届く能力だけをまとめる。
internal fun mergeSelectableCapabilities(entries: List<A2dpCodecEntry>): List<A2dpCodecEntry> =
    entries.groupingBy { it.index }.reduce { _, first, next ->
        first.copy(
            sampleRate = first.sampleRate or next.sampleRate,
            bitsPerSample = first.bitsPerSample or next.bitsPerSample,
            channelMode = first.channelMode or next.channelMode,
        )
    }.values.toList()

internal fun supportsAudioValue(mask: Int, value: Int) =
    value > 0 && value.countOneBits() == 1 && (mask == 0 || mask and value != 0)

internal fun buildA2dpPreferenceParams(
    current: A2dpCodecEntry?,
    selectable: List<A2dpCodecEntry>,
    targetCodecIndex: Int? = null,
    targetSampleRate: Int? = null,
    targetBitsPerSample: Int? = null,
    targetChannelMode: Int? = null,
    targetCodecSpecific1: Long? = null,
): A2dpCodecEntry? {
    val index = targetCodecIndex ?: current?.index ?: return null
    val capability = mergeSelectableCapabilities(selectable).firstOrNull { it.index == index } ?: return null
    val priority = BluetoothCodecConfig.CODEC_PRIORITY_HIGHEST
    if (current == null || current.index != index) {
        // 切替先には元の設定も能力通知の固有値も渡さない。LDAC の既定値だけを能力ごとに確認する。
        return A2dpCodecEntry(
            index, capability.name, capability.extendedId,
            sampleRate = if (index == 4) capability.sampleRate and BluetoothCodecConfig.SAMPLE_RATE_96000 else 0,
            bitsPerSample = if (index == 4) capability.bitsPerSample and BluetoothCodecConfig.BITS_PER_SAMPLE_32 else 0,
            channelMode = if (index == 4) capability.channelMode and BluetoothCodecConfig.CHANNEL_MODE_STEREO else 0,
            priority = priority,
        )
    }
    if (targetSampleRate != null && !supportsAudioValue(capability.sampleRate, targetSampleRate) ||
        targetBitsPerSample != null && !supportsAudioValue(capability.bitsPerSample, targetBitsPerSample) ||
        targetChannelMode != null && !supportsAudioValue(capability.channelMode, targetChannelMode)) return null
    return current.copy(
        sampleRate = targetSampleRate ?: current.sampleRate,
        bitsPerSample = targetBitsPerSample ?: current.bitsPerSample,
        channelMode = targetChannelMode ?: current.channelMode,
        codecSpecific1 = targetCodecSpecific1 ?: current.codecSpecific1,
        priority = priority,
    )
}

internal val a2dpSampleRates = listOf(1, 2, 4, 8, 16, 32)
internal val a2dpBitDepths = listOf(1, 2, 4)
internal val a2dpChannelModes = listOf(1, 2)

internal fun sampleRateLabel(mask: Int) = when (mask) {
    1 -> "44.1 kHz"
    2 -> "48 kHz"
    4 -> "88.2 kHz"
    8 -> "96 kHz"
    16 -> "176.4 kHz"
    32 -> "192 kHz"
    else -> "—"
}

internal fun bitsPerSampleLabel(mask: Int) = when (mask) {
    1 -> "16 bit"
    2 -> "24 bit"
    4 -> "32 bit"
    else -> "—"
}

internal fun channelModeLabel(mask: Int, mono: String = "Mono", stereo: String = "Stereo") = when (mask) {
    1 -> mono
    2 -> stereo
    else -> "—"
}

private const val MAX_AUDIO_DEVICES = 16
private const val MAX_AUDIO_OPTIONS = 64

// キーは操作対象を照合するためだけに使い、画面表示や診断記録には使わない。
internal fun liveAudioDeviceKey(address: String?, groupId: Int = -1): String =
    address.orEmpty().trim().uppercase().ifEmpty { if (groupId >= 0) "le:$groupId" else "" }

internal data class LiveAudioDevice(
    val key: String = "",
    val label: String = "",
    val a2dpConnected: Boolean = false,
    val a2dpActive: Boolean = false,
    val a2dpCurrent: A2dpCodecEntry? = null,
    val a2dpSelectable: List<A2dpCodecEntry> = emptyList(),
    val leAudioDeviceSupported: Boolean = false,
    val leAudioDeviceEnabled: Boolean = false,
    val leAudioConnected: Boolean = false,
    val leAudioActive: Boolean = false,
    val leAudioGroupId: Int = -1,
    val leAudioCurrentOut: LeAudioCodecSpec? = null,
    val leAudioCurrentIn: LeAudioCodecSpec? = null,
    val leAudioSelectableOut: List<LeAudioCodecSpec> = emptyList(),
) {
    val isConnected get() = a2dpConnected || leAudioConnected
    val isActive get() = a2dpActive || leAudioActive
    val useLeAudio get() = leAudioActive || (!a2dpActive && leAudioConnected)
}

// 機器名を含むため、診断用の Snapshot や設定の保存経路から独立させる。
internal data class LiveAudioState(
    val updatedAt: Long = 0L,
    val bluetoothOn: Boolean = false,
    val deviceLabel: String = "",
    val a2dpConnected: Boolean = false,
    val a2dpActive: Boolean = false,
    val dualPlayActive: Boolean = false,
    val a2dpCurrent: A2dpCodecEntry? = null,
    val a2dpSelectable: List<A2dpCodecEntry> = emptyList(),
    val leAudioServiceAvailable: Boolean = false,
    val leAudioDeviceSupported: Boolean = false,
    val leAudioDeviceEnabled: Boolean = false,
    val leAudioGameModeAvailable: Boolean = false,
    val leAudioInGame: Boolean = false,
    val leAudioConnected: Boolean = false,
    val leAudioActive: Boolean = false,
    val leAudioGroupId: Int = -1,
    val leAudioCurrentOut: LeAudioCodecSpec? = null,
    val leAudioCurrentIn: LeAudioCodecSpec? = null,
    val leAudioSelectableOut: List<LeAudioCodecSpec> = emptyList(),
    val lastCommandSeq: Long = 0L,
    val lastCommandOk: Boolean = true,
    val lastCommandReason: String = "",
    val devices: List<LiveAudioDevice> = emptyList(),
) {
    private fun flatDevice() = LiveAudioDevice(
        label = deviceLabel, a2dpConnected = a2dpConnected, a2dpActive = a2dpActive,
        a2dpCurrent = a2dpCurrent, a2dpSelectable = a2dpSelectable,
        leAudioDeviceSupported = leAudioDeviceSupported, leAudioDeviceEnabled = leAudioDeviceEnabled,
        leAudioConnected = leAudioConnected, leAudioActive = leAudioActive, leAudioGroupId = leAudioGroupId,
        leAudioCurrentOut = leAudioCurrentOut, leAudioCurrentIn = leAudioCurrentIn,
        leAudioSelectableOut = leAudioSelectableOut,
    )

    fun resolveDevices(): List<LiveAudioDevice> = when {
        devices.isNotEmpty() -> devices
        a2dpConnected || leAudioConnected || deviceLabel.isNotEmpty() ||
            leAudioDeviceSupported || leAudioDeviceEnabled -> listOf(flatDevice())
        else -> emptyList()
    }

    // 切断時の代替選択は表示専用。操作の宛先解決には使用しない。
    fun selectedDevice(selectedKey: String?): LiveAudioDevice? {
        val items = resolveDevices()
        if (!selectedKey.isNullOrEmpty()) items.firstOrNull { it.key == selectedKey }?.let { return it }
        return items.firstOrNull { it.isActive } ?: items.firstOrNull()
    }

    fun withPrimaryDevice(primary: LiveAudioDevice) = copy(
        deviceLabel = primary.label, a2dpConnected = primary.a2dpConnected, a2dpActive = primary.a2dpActive,
        a2dpCurrent = primary.a2dpCurrent, a2dpSelectable = primary.a2dpSelectable,
        leAudioDeviceSupported = primary.leAudioDeviceSupported, leAudioDeviceEnabled = primary.leAudioDeviceEnabled,
        leAudioConnected = primary.leAudioConnected, leAudioActive = primary.leAudioActive,
        leAudioGroupId = primary.leAudioGroupId, leAudioCurrentOut = primary.leAudioCurrentOut,
        leAudioCurrentIn = primary.leAudioCurrentIn, leAudioSelectableOut = primary.leAudioSelectableOut,
    )

    fun toBundle() = Bundle().apply {
        putLong("updatedAt", updatedAt)
        putBoolean("bluetoothOn", bluetoothOn)
        putDevice(flatDevice())
        putBoolean("dualPlayActive", dualPlayActive)
        putBoolean("leAudioServiceAvailable", leAudioServiceAvailable)
        putBoolean("leAudioGameModeAvailable", leAudioGameModeAvailable)
        putBoolean("leAudioInGame", leAudioInGame)
        putLong("lastCommandSeq", lastCommandSeq)
        putBoolean("lastCommandOk", lastCommandOk)
        putString("lastCommandReason", lastCommandReason)
        devices.take(MAX_AUDIO_DEVICES).forEachIndexed { i, device ->
            putBundle("dev$i", Bundle().apply { putDevice(device) })
        }
    }

    companion object {
        fun fromBundle(data: Bundle) = with(data) {
            val primary = readDevice()
            LiveAudioState(
                updatedAt = getLong("updatedAt"),
                bluetoothOn = getBoolean("bluetoothOn"),
                dualPlayActive = getBoolean("dualPlayActive"),
                leAudioServiceAvailable = getBoolean("leAudioServiceAvailable"),
                leAudioGameModeAvailable = getBoolean("leAudioGameModeAvailable"),
                leAudioInGame = getBoolean("leAudioInGame"),
                lastCommandSeq = getLong("lastCommandSeq"),
                lastCommandOk = getBoolean("lastCommandOk", true),
                lastCommandReason = getString("lastCommandReason").orEmpty(),
                devices = buildList {
                    while (size < MAX_AUDIO_DEVICES) add(getBundle("dev$size")?.readDevice() ?: break)
                },
            ).withPrimaryDevice(primary.copy(a2dpSelectable = mergeSelectableCapabilities(primary.a2dpSelectable)))
        }
    }
}

// 旧版との通信では最上位の同じ項目を使い、機器キーは個別の Bundle にだけ入れる。
private fun Bundle.putDevice(device: LiveAudioDevice) = with(device) {
    if (key.isNotEmpty()) putString("key", key)
    putString("deviceLabel", label)
    putBoolean("a2dpConnected", a2dpConnected)
    putBoolean("a2dpActive", a2dpActive)
    a2dpCurrent?.let { putA2dp("current", it) }
    a2dpSelectable.take(MAX_AUDIO_OPTIONS).forEachIndexed { i, entry -> putA2dp("a2dp$i", entry) }
    putBoolean("leAudioDeviceSupported", leAudioDeviceSupported)
    putBoolean("leAudioDeviceEnabled", leAudioDeviceEnabled)
    putBoolean("leAudioConnected", leAudioConnected)
    putBoolean("leAudioActive", leAudioActive)
    putInt("leAudioGroupId", leAudioGroupId)
    leAudioCurrentOut?.let { putLeSpec("out", it) }
    leAudioCurrentIn?.let { putLeSpec("in", it) }
    leAudioSelectableOut.take(MAX_AUDIO_OPTIONS).forEachIndexed { i, spec -> putLeSpec("le$i", spec) }
}

private fun Bundle.readDevice() = LiveAudioDevice(
    key = getString("key").orEmpty(),
    label = getString("deviceLabel").orEmpty(),
    a2dpConnected = getBoolean("a2dpConnected"),
    a2dpActive = getBoolean("a2dpActive"),
    a2dpCurrent = getA2dp("current"),
    a2dpSelectable = buildList {
        while (size < MAX_AUDIO_OPTIONS) add(getA2dp("a2dp$size") ?: break)
    },
    leAudioDeviceSupported = getBoolean("leAudioDeviceSupported"),
    leAudioDeviceEnabled = getBoolean("leAudioDeviceEnabled"),
    leAudioConnected = getBoolean("leAudioConnected"),
    leAudioActive = getBoolean("leAudioActive"),
    leAudioGroupId = getInt("leAudioGroupId", -1),
    leAudioCurrentOut = getLeSpec("out"),
    leAudioCurrentIn = getLeSpec("in"),
    leAudioSelectableOut = buildList {
        while (size < MAX_AUDIO_OPTIONS) add(getLeSpec("le$size") ?: break)
    },
)

internal sealed class AudioControlCommand(open val seq: Long) {
    data class Refresh(override val seq: Long) : AudioControlCommand(seq)
    data class SetA2dpPreference(
        override val seq: Long, val codecIndex: Int, val sampleRate: Int, val bitsPerSample: Int,
        val channelMode: Int, val codecSpecific1: Long, val codecSpecific2: Long,
        val codecSpecific3: Long, val codecSpecific4: Long, val targetKey: String = "",
    ) : AudioControlCommand(seq)
    data class SetLeAudioDeviceEnabled(
        override val seq: Long, val enabled: Boolean, val targetKey: String = "",
    ) : AudioControlCommand(seq)
    data class SetLeAudioGameMode(override val seq: Long, val enabled: Boolean) : AudioControlCommand(seq)
    data class SetLeAudioOutput(
        override val seq: Long, val output: LeAudioCodecSpec?, val groupId: Int = -1,
    ) : AudioControlCommand(seq)
    data class SetActiveDevice(override val seq: Long, val targetKey: String) : AudioControlCommand(seq)

    fun toBundle() = Bundle().apply {
        putLong("seq", seq)
        when (val command = this@AudioControlCommand) {
            is Refresh -> putString("command", "refresh")
            is SetA2dpPreference -> {
                putString("command", "a2dp")
                putString("targetKey", command.targetKey)
                putInt("codecIndex", command.codecIndex)
                putInt("sampleRate", command.sampleRate)
                putInt("bitsPerSample", command.bitsPerSample)
                putInt("channelMode", command.channelMode)
                putLongArray("specific", longArrayOf(command.codecSpecific1, command.codecSpecific2,
                    command.codecSpecific3, command.codecSpecific4))
            }
            is SetLeAudioDeviceEnabled -> {
                putString("command", "toggle")
                putString("targetKey", command.targetKey)
                putBoolean("enabled", command.enabled)
            }
            is SetLeAudioGameMode -> {
                putString("command", "game")
                putBoolean("enabled", command.enabled)
            }
            is SetLeAudioOutput -> {
                putString("command", "output")
                putInt("groupId", command.groupId)
                putBoolean("auto", command.output == null)
                command.output?.let { putLeSpec("output", it) }
            }
            is SetActiveDevice -> {
                putString("command", "activate")
                putString("targetKey", command.targetKey)
            }
        }
    }

    companion object {
        fun fromBundle(data: Bundle): AudioControlCommand? = with(data) {
            if (!containsKey("seq")) return@with null
            val seq = getLong("seq")
            // 指定された宛先の型が不正なときは、旧版の宛先省略として扱わない。
            val targetKey = if (containsKey("targetKey")) getString("targetKey") ?: return@with null else ""
            when (getString("command")) {
                "refresh" -> Refresh(seq)
                "activate" -> if (targetKey.isNotBlank()) SetActiveDevice(seq, targetKey) else null
                "a2dp" -> {
                    if (!containsKey("codecIndex") || !containsKey("sampleRate") ||
                        !containsKey("bitsPerSample") || !containsKey("channelMode")) return@with null
                    val values = getLongArray("specific")?.takeIf { it.size == 4 } ?: return@with null
                    SetA2dpPreference(seq, getInt("codecIndex"), getInt("sampleRate"), getInt("bitsPerSample"),
                        getInt("channelMode"), values[0], values[1], values[2], values[3], targetKey)
                }
                "toggle" -> if (containsKey("enabled")) SetLeAudioDeviceEnabled(seq, getBoolean("enabled"), targetKey) else null
                "game" -> if (containsKey("enabled")) SetLeAudioGameMode(seq, getBoolean("enabled")) else null
                "output" -> {
                    val groupId = if (containsKey("groupId")) getInt("groupId", Int.MIN_VALUE) else -1
                    if (groupId < -1) return@with null
                    if (getBoolean("auto")) SetLeAudioOutput(seq, null, groupId)
                    else getLeSpec("output")?.let { SetLeAudioOutput(seq, it, groupId) }
                }
                else -> null
            }
        }
    }
}

// プロセス間で独自クラスを復元しないよう、数値配列と文字列だけで構成を渡す。
private fun Bundle.putA2dp(key: String, entry: A2dpCodecEntry) = with(entry) {
    putLongArray(key, longArrayOf(index.toLong(), extendedId, sampleRate.toLong(), bitsPerSample.toLong(),
        channelMode.toLong(), codecSpecific1, codecSpecific2, codecSpecific3, codecSpecific4, priority.toLong()))
    putString("$key.name", name)
}

private fun Bundle.getA2dp(key: String): A2dpCodecEntry? {
    val values = getLongArray(key)?.takeIf { it.size == 10 } ?: return null
    return A2dpCodecEntry(values[0].toInt(), getString("$key.name").orEmpty(), values[1],
        values[2].toInt(), values[3].toInt(), values[4].toInt(), values[5], values[6], values[7], values[8],
        values[9].toInt())
}

private fun Bundle.putLeSpec(key: String, spec: LeAudioCodecSpec) = with(spec) {
    putIntArray(key, intArrayOf(codecType, priority, sampleRate, bitsPerSample, channelCount, frameDuration,
        octetsPerFrame, minOctetsPerFrame, maxOctetsPerFrame))
    vendorLabel?.let { putString("$key.vendor", it) }
}

private fun Bundle.getLeSpec(key: String): LeAudioCodecSpec? {
    val values = getIntArray(key)?.takeIf { it.size == 9 } ?: return null
    return LeAudioCodecSpec(values[0], values[1], values[2], values[3], values[4], values[5],
        values[6], values[7], values[8], getString("$key.vendor"))
}

internal object LiveAudioStore {
    val updates = MutableLiveData<LiveAudioState>()
    @Volatile var current = LiveAudioState()
        private set

    fun hasActiveObservers(): Boolean = updates.hasActiveObservers()

    fun update(state: LiveAudioState) {
        current = state
        updates.postValue(state)
    }
}

internal class LiveAudioPushGate(initialActive: Boolean = false) {
    @Volatile private var active = initialActive
    private var generation = 0L

    val isActive: Boolean get() = active

    @Synchronized fun onCommandReceived() {
        generation++
        active = true
    }

    @Synchronized fun beginReport(): Long = generation

    @Synchronized fun onReportResponse(reportGeneration: Long, response: Bundle?) {
        // 送信中に画面が再表示された場合、古い応答で自動更新を止めない。
        if (reportGeneration != generation) return
        active = when {
            response == null -> false
            response.containsKey(ConfigProvider.LIVE_AUDIO_ACTIVE_KEY) ->
                response.getBoolean(ConfigProvider.LIVE_AUDIO_ACTIVE_KEY, false)
            // 旧版のプロバイダーは表示状態を返さないため、従来どおり更新を続ける。
            else -> true
        }
    }
}
