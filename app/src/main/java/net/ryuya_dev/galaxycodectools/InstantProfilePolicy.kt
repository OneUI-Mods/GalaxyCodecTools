package net.ryuya_dev.galaxycodectools

internal enum class SinkAction { NONE, ENABLE, DISABLE, RESTART, WAIT }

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
