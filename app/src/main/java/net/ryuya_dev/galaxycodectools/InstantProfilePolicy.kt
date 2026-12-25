package net.ryuya_dev.galaxycodectools

internal enum class SinkAction { NONE, ENABLE, DISABLE, RESTART, WAIT, RETRY }

internal sealed interface SettingsRead {
    data class Available(val settings: CodecSettings) : SettingsRead
    data object Unavailable : SettingsRead
    data object Unsupported : SettingsRead
}

internal data class SinkSession(val requested: SinkCodecs? = null, val restartAt: Long = 0L) {
    fun decide(read: SettingsRead, on: Boolean, running: Boolean, now: Long): SinkAction = when (read) {
        SettingsRead.Unavailable -> SinkAction.RETRY
        SettingsRead.Unsupported -> if (on && requested != null) SinkAction.DISABLE else SinkAction.NONE
        is SettingsRead.Available -> InstantProfilePolicy.decide(read.settings, on, requested, running, restartAt > now)
    }

    fun retryAt(now: Long, delayMs: Long): Long {
        val retry = now + delayMs
        return if (restartAt > now) minOf(retry, restartAt) else retry
    }

    fun save(putBoolean: (String, Boolean) -> Unit, putLong: (String, Long) -> Unit) {
        putBoolean("sinkRequested", requested != null)
        requested?.let {
            putBoolean(SINK_OPUS_KEY, it.opus)
            putBoolean(SINK_AAC_KEY, it.aac)
        }
        putLong("sinkRestartAt", restartAt)
    }

    companion object {
        fun restore(getBoolean: (String) -> Boolean, getLong: (String) -> Long) = SinkSession(
            if (getBoolean("sinkRequested")) SinkCodecs(getBoolean(SINK_OPUS_KEY), getBoolean(SINK_AAC_KEY)) else null,
            getLong("sinkRestartAt"),
        )
    }
}

internal data class SinkCodecs(val opus: Boolean, val aac: Boolean)

internal val CodecSettings.sinkCodecs get() = SinkCodecs(unlockSinkOpus, unlockSinkAac)

internal object InstantProfilePolicy {
    fun suppressAutoOff(settings: CodecSettings, retired: Boolean) = !retired && settings.sinkEnabled

    // 最後に起動要求した受信コーデック設定を保持する。未要求・停止要求済みの場合は null。
    // 純正機能が独自に起動した受信サービスには停止要求を出さない。
    fun decide(
        settings: CodecSettings, adapterOn: Boolean, requestedSinkCodecs: SinkCodecs?,
        running: Boolean, restartPending: Boolean,
    ): SinkAction = when {
        !adapterOn -> SinkAction.NONE
        !settings.sinkEnabled -> if (requestedSinkCodecs != null) SinkAction.DISABLE else SinkAction.NONE
        restartPending -> SinkAction.WAIT
        requestedSinkCodecs == null -> SinkAction.ENABLE
        running && requestedSinkCodecs != settings.sinkCodecs -> SinkAction.RESTART
        else -> SinkAction.NONE
    }
}
