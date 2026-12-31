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
) {
    fun toBundle() = Bundle().apply {
        putLong("updatedAt", updatedAt)
        putBoolean("bluetoothOn", bluetoothOn)
        putString("deviceLabel", deviceLabel)
        putBoolean("a2dpConnected", a2dpConnected)
        putBoolean("a2dpActive", a2dpActive)
        putBoolean("dualPlayActive", dualPlayActive)
        a2dpCurrent?.let { putA2dp("current", it) }
        a2dpSelectable.forEachIndexed { i, entry -> putA2dp("a2dp$i", entry) }
        putBoolean("leAudioServiceAvailable", leAudioServiceAvailable)
        putBoolean("leAudioDeviceSupported", leAudioDeviceSupported)
        putBoolean("leAudioDeviceEnabled", leAudioDeviceEnabled)
        putBoolean("leAudioGameModeAvailable", leAudioGameModeAvailable)
        putBoolean("leAudioInGame", leAudioInGame)
        putBoolean("leAudioConnected", leAudioConnected)
        putBoolean("leAudioActive", leAudioActive)
        putInt("leAudioGroupId", leAudioGroupId)
        leAudioCurrentOut?.let { putLeSpec("out", it) }
        leAudioCurrentIn?.let { putLeSpec("in", it) }
        leAudioSelectableOut.forEachIndexed { i, spec -> putLeSpec("le$i", spec) }
        putLong("lastCommandSeq", lastCommandSeq)
        putBoolean("lastCommandOk", lastCommandOk)
        putString("lastCommandReason", lastCommandReason)
    }

    companion object {
        fun fromBundle(data: Bundle) = with(data) {
            LiveAudioState(
                updatedAt = getLong("updatedAt"),
                bluetoothOn = getBoolean("bluetoothOn"),
                deviceLabel = getString("deviceLabel").orEmpty(),
                a2dpConnected = getBoolean("a2dpConnected"),
                a2dpActive = getBoolean("a2dpActive"),
                dualPlayActive = getBoolean("dualPlayActive"),
                a2dpCurrent = getA2dp("current"),
                a2dpSelectable = mergeSelectableCapabilities(buildList {
                    while (size < 64) add(getA2dp("a2dp$size") ?: break)
                }),
                leAudioServiceAvailable = getBoolean("leAudioServiceAvailable"),
                leAudioDeviceSupported = getBoolean("leAudioDeviceSupported"),
                leAudioDeviceEnabled = getBoolean("leAudioDeviceEnabled"),
                leAudioGameModeAvailable = getBoolean("leAudioGameModeAvailable"),
                leAudioInGame = getBoolean("leAudioInGame"),
                leAudioConnected = getBoolean("leAudioConnected"),
                leAudioActive = getBoolean("leAudioActive"),
                leAudioGroupId = getInt("leAudioGroupId", -1),
                leAudioCurrentOut = getLeSpec("out"),
                leAudioCurrentIn = getLeSpec("in"),
                leAudioSelectableOut = buildList {
                    while (size < 64) add(getLeSpec("le$size") ?: break)
                },
                lastCommandSeq = getLong("lastCommandSeq"),
                lastCommandOk = getBoolean("lastCommandOk", true),
                lastCommandReason = getString("lastCommandReason").orEmpty(),
            )
        }
    }
}

internal sealed class AudioControlCommand(open val seq: Long) {
    data class Refresh(override val seq: Long) : AudioControlCommand(seq)
    data class SetA2dpPreference(
        override val seq: Long, val codecIndex: Int, val sampleRate: Int, val bitsPerSample: Int,
        val channelMode: Int, val codecSpecific1: Long, val codecSpecific2: Long,
        val codecSpecific3: Long, val codecSpecific4: Long,
    ) : AudioControlCommand(seq)
    data class SetLeAudioDeviceEnabled(override val seq: Long, val enabled: Boolean) : AudioControlCommand(seq)
    data class SetLeAudioGameMode(override val seq: Long, val enabled: Boolean) : AudioControlCommand(seq)
    data class SetLeAudioOutput(override val seq: Long, val output: LeAudioCodecSpec?) : AudioControlCommand(seq)

    fun toBundle() = Bundle().apply {
        putLong("seq", seq)
        when (val command = this@AudioControlCommand) {
            is Refresh -> putString("command", "refresh")
            is SetA2dpPreference -> {
                putString("command", "a2dp")
                putInt("codecIndex", command.codecIndex)
                putInt("sampleRate", command.sampleRate)
                putInt("bitsPerSample", command.bitsPerSample)
                putInt("channelMode", command.channelMode)
                putLongArray("specific", longArrayOf(command.codecSpecific1, command.codecSpecific2,
                    command.codecSpecific3, command.codecSpecific4))
            }
            is SetLeAudioDeviceEnabled -> {
                putString("command", "toggle")
                putBoolean("enabled", command.enabled)
            }
            is SetLeAudioGameMode -> {
                putString("command", "game")
                putBoolean("enabled", command.enabled)
            }
            is SetLeAudioOutput -> {
                putString("command", "output")
                putBoolean("auto", command.output == null)
                command.output?.let { putLeSpec("output", it) }
            }
        }
    }

    companion object {
        fun fromBundle(data: Bundle): AudioControlCommand? = with(data) {
            if (!containsKey("seq")) return@with null
            val seq = getLong("seq")
            when (getString("command")) {
                "refresh" -> Refresh(seq)
                "a2dp" -> {
                    if (!containsKey("codecIndex") || !containsKey("sampleRate") ||
                        !containsKey("bitsPerSample") || !containsKey("channelMode")) return@with null
                    val values = getLongArray("specific")?.takeIf { it.size == 4 } ?: return@with null
                    SetA2dpPreference(seq, getInt("codecIndex"), getInt("sampleRate"), getInt("bitsPerSample"),
                        getInt("channelMode"), values[0], values[1], values[2], values[3])
                }
                "toggle" -> if (containsKey("enabled")) SetLeAudioDeviceEnabled(seq, getBoolean("enabled")) else null
                "game" -> if (containsKey("enabled")) SetLeAudioGameMode(seq, getBoolean("enabled")) else null
                "output" -> if (getBoolean("auto")) SetLeAudioOutput(seq, null)
                    else getLeSpec("output")?.let { SetLeAudioOutput(seq, it) }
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

    fun update(state: LiveAudioState) {
        current = state
        updates.postValue(state)
    }
}
