package net.ryuya_dev.galaxycodectools.nativebridge

/** ホット更新をまたいで独立したローダーに一度だけ読み込む。 */
object NativeBindings {
    @JvmStatic fun load() = System.loadLibrary("galaxycodectools")

    @JvmStatic external fun configure(
        masterEnabled: Boolean,
        unlockAptxHd: Boolean,
        unlockLhdcv5: Boolean,
        unlockOpus: Boolean,
        offloadAptxHd: Boolean,
        opusPriority: Int,
        offloadLdac: Boolean,
    )

    @JvmStatic external fun configureLhdcv5Beta(enable: Boolean)
    @JvmStatic external fun configureAptxLl(enableAptxLl: Boolean)
    @JvmStatic external fun configureAptxAdaptive(enableAptxAdaptive: Boolean)

    @JvmStatic external fun configureUltraLowLatency(enabled: Boolean)
    @JvmStatic external fun configureLowLatency(enabled: Boolean)

    @JvmStatic external fun resetAptxAdaptiveNegotiation(reason: String)

    @JvmStatic external fun configureSink(enableSinkOpus: Boolean, enableSinkAac: Boolean)
    @JvmStatic external fun configureSbcXq(mode: Int)
    @JvmStatic external fun configureSbcXqOffload(offload: Boolean)
    @JvmStatic external fun configureLeAudio(enabled: Boolean)
    @JvmStatic external fun configureCallAudio(keepHighQualityInVoip: Boolean)
    @JvmStatic external fun configureBluetoothExtensions(enableHfpAptxVoice: Boolean, enableLeAudioCodecExt: Boolean)

    @JvmStatic external fun nativeStatus(): String

    @JvmStatic external fun nativeEvents(): String
}
