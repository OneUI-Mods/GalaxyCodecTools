package net.ryuya_dev.galaxycodectools

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicLong

// 設定の保存と Bluetooth・システムサーバーへの受け渡しに同じキーを使う。
internal const val SINK_OPUS_KEY = "unlockSinkOpus"
internal const val SINK_AAC_KEY = "unlockSinkAac"
internal const val LHDC_BITRATE_KEY = "lhdcBitrate"
internal const val HFP_LC3_SWB_KEY = "hfpLc3Swb"
internal const val HFP_APTX_VOICE_KEY = "hfpAptxVoice"
internal const val KEEP_HIGH_QUALITY_IN_VOIP_KEY = "keepHighQualityInVoip"
internal const val DISABLE_BLUETOOTH_MIC_KEY = "disableBluetoothMic"
internal const val AURACAST_HIGH_QUALITY_KEY = "leAudioAuracastHighQuality"
internal const val LE_AUDIO_CODEC_EXTENSION_KEY = "leAudioCodecExtension"
internal const val HFP_STATE_KEY = "hfpState"

private fun isSystemCaller(caller: String?) = caller == null || caller == "android"

// @Fexture69 さんの指摘に感謝。共有 UID だけで許可せず、Bluetooth の報告元を限定する。
internal fun canAccessConfiguration(method: String, uid: Int, ownUid: Int, caller: String?): Boolean {
    val bluetooth = uid == Process.BLUETOOTH_UID && caller == "com.android.bluetooth"
    return when (method) {
        "report" -> uid == ownUid || bluetooth
        "read" -> uid == ownUid || bluetooth ||
            (uid == Process.SYSTEM_UID && (caller == "com.android.settings" || isSystemCaller(caller)))
        else -> false
    }
}

// 操作は受け付けた順に一度だけ渡す。更新通知がまとめられても操作は上書きしない。
internal class AudioCommandQueue(private val clock: () -> Long = SystemClock::elapsedRealtime) {
    private class Pending(val command: AudioControlCommand, val deadline: Long)
    private val capacity = 8
    private val queue = ArrayDeque<Pending>(capacity)

    fun enqueue(command: AudioControlCommand, notify: () -> Unit): Result<Long> {
        val pending = synchronized(queue) {
            val now = clock()
            queue.removeAll { it.deadline <= now }
            if (command is AudioControlCommand.Refresh || queue.size == capacity) {
                queue.removeAll { it.command is AudioControlCommand.Refresh }
            }
            when {
                queue.size < capacity -> Pending(command, now + 10_000L).also(queue::addLast)
                // 各操作の完了時にも状態を報告するので、満杯なら更新要求をそこにまとめる。
                command is AudioControlCommand.Refresh -> null
                else -> return Result.failure(IllegalStateException("音声操作の待ち行列が満杯です"))
            }
        }
        // 通知中の再入や、別スレッドからの取り出しを妨げない。
        return runCatching {
            notify()
            command.seq
        }.onFailure {
            if (pending != null) synchronized(queue) { queue.remove(pending) }
        }
    }

    fun take(): AudioControlCommand? = synchronized(queue) {
        val now = clock()
        while (queue.isNotEmpty()) {
            val pending = queue.removeFirst()
            if (pending.deadline > now) return@synchronized pending.command
        }
        null
    }
}

class ConfigProvider : ContentProvider() {
    private val store by lazy { ConfigStore(requireNotNull(context)) }

    private val logs by lazy { DiagnosticLogStore(requireNotNull(context)) }
    private val dexCache by lazy {
        requireNotNull(context).createDeviceProtectedStorageContext()
            .getSharedPreferences("dexkit_feature_cache", Context.MODE_PRIVATE)
    }

    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val uid = Binder.getCallingUid()
        if (method == TAKE_AUDIO_COMMAND || method == REPORT_LIVE_AUDIO || method == TAKE_LE_AUDIO_PROBE) {
            if (uid != Process.myUid() && !(uid == Process.BLUETOOTH_UID && callingPackage == "com.android.bluetooth")) {
                throw SecurityException("UID $uid")
            }
            return when (method) {
                TAKE_AUDIO_COMMAND -> audioCommands.take()?.toBundle()
                REPORT_LIVE_AUDIO -> {
                    LiveAudioStore.update(LiveAudioState.fromBundle(extras ?: return null))
                    Bundle().apply { putBoolean(LIVE_AUDIO_ACTIVE_KEY, LiveAudioStore.hasActiveObservers()) }
                }
                else -> {
                    val deadline = probeRequestDeadline.getAndSet(0L)
                    if (SystemClock.elapsedRealtime() < deadline) Bundle.EMPTY else null
                }
            }
        }
        if (method == "report_system") {
            if (uid != Process.myUid() && !(uid == Process.SYSTEM_UID && isSystemCaller(callingPackage))) {
                throw SecurityException("UID $uid")
            }
            val state = extras?.getString("state") ?: return null
            store.reportSystem(DiagnosticText.clean(state).take(SYSTEM_AUDIO_STATE_LIMIT))
            return Bundle.EMPTY
        }
        if (method == "report_settings") {
            if (uid != Process.myUid() && !(uid == Process.SYSTEM_UID && callingPackage == "com.android.settings")) {
                throw SecurityException("UID $uid")
            }
            val state = extras?.getString("state") ?: return null
            store.reportSettings(DiagnosticText.clean(state).take(64))
            return Bundle.EMPTY
        }
        if (method == "append_log") {
            val source = when {
                uid == Process.myUid() -> "APP"
                uid == Process.BLUETOOTH_UID && callingPackage == "com.android.bluetooth" -> "BT"
                uid == Process.SYSTEM_UID && callingPackage == "com.android.settings" -> "SETTINGS"
                uid == Process.SYSTEM_UID && isSystemCaller(callingPackage) -> "SYSTEM"
                else -> throw SecurityException("UID $uid")
            }
            if (extras == null || extras.getString("source") != source) return null
            val level = extras.getString("level") ?: return null
            val event = extras.getString("event") ?: return null
            val detail = extras.getString("detail").orEmpty()
            return runCatching {
                if (logs.append(level, source, event, detail)) {
                    context?.contentResolver?.notifyChange(LOGS, null, 0)
                }
                Bundle.EMPTY
            }.getOrNull()
        }
        if (method == DexFeatureCache.METHOD_READ || method == DexFeatureCache.METHOD_WRITE) {
            val features = when {
                uid == Process.myUid() -> null
                uid == Process.BLUETOOTH_UID && callingPackage == "com.android.bluetooth" ->
                    setOf(DexFeatureCache.BLUETOOTH, DexFeatureCache.BLUETOOTH_DEOPT)
                uid == Process.SYSTEM_UID && callingPackage == "com.android.settings" ->
                    setOf(DexFeatureCache.SETTINGS, DexFeatureCache.SETTINGS_DEOPT)
                else -> throw SecurityException("UID $uid")
            }
            val key = extras?.getString(DexFeatureCache.KEY) ?: return null
            if (features != null && features.none { key.startsWith("$it|") }) throw SecurityException("UID $uid")
            // 古い探索条件の解析結果が新世代を追い出さないようにする。
            if (key.split('|', limit = 4).getOrNull(2) != DexFeatureCache.QUERY_VERSION.toString()) return null
            if (method == DexFeatureCache.METHOD_READ) return Bundle().apply {
                putString(DexFeatureCache.DATA, dexCache.getString(key, null))
            }
            val raw = extras.getString(DexFeatureCache.DATA) ?: return null
            val entry = DexFeatureCache.decode(raw) ?: return null
            return if (writeCache(key, entry)) Bundle.EMPTY else null
        }
        if (!canAccessConfiguration(method, uid, Process.myUid(), callingPackage))
            throw SecurityException("UID $uid")
        return when (method) {
            "read" -> store.read().apply {
                if (uid == Process.SYSTEM_UID && callingPackage == "com.android.settings") {
                    val report = store.snapshot()
                    val status = report.status
                    CodecPolicy.measuredLhdcv5Gate(report.nativeStatus)?.let { putBoolean("lhdcv5Supported", it) }
                    putBoolean("lhdcv5SwReady", CodecPolicy.lhdcv5SoftwareReady(report.nativeStatus))
                    putBoolean("aptxLlReady", status["aptx_ll_ready"] == "1" &&
                        status["state"] in setOf("installed", "partial"))
                    val props = report.deviceProperties()
                    putBoolean("adaptiveReady", status["aptx_ad_ready"] == "1" &&
                        status["state"] in setOf("installed", "partial") &&
                        SnapdragonGuard.canSetAptxAdaptive(true, props, report.offloadCapabilities(props)))
                }
            }
            "report" -> {
                // 外部からの Bluetooth 報告では他プロセスの状態を変更させない。
                val report = Snapshot.from(extras ?: return null)
                store.report(if (uid == Process.myUid()) report else report.copy(settingsState = "", systemState = ""),
                    extras.getLong(REPORT_SEQUENCE))
                Bundle.EMPTY
            }
            else -> null
        }
    }

    @Synchronized private fun writeCache(key: String, entry: DexFeatureCache.Entry): Boolean {
        val ages = dexCache.all.mapValues { (_, value) ->
            (value as? String)?.substringBefore('|')?.toLongOrNull() ?: 0L
        }
        val editor = dexCache.edit()
        DexFeatureCache.selectEvictionKeys(ages, key).forEach { editor.remove(it) }
        val encoded = DexFeatureCache.encode(entry.copy(updatedAt = System.currentTimeMillis()))
        return editor.putString(key, encoded).commit()
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

    companion object {
        internal val URI: Uri = Uri.parse("content://${BuildConfig.APPLICATION_ID}.config")
        internal val LOGS: Uri = URI.buildUpon().appendPath("logs").build()
        internal val REFRESH: Uri = URI.buildUpon().appendPath("refresh").build()
        internal val LE_AUDIO_PROBE: Uri = URI.buildUpon().appendPath("le_audio_probe").build()
        internal const val TAKE_LE_AUDIO_PROBE = "take_le_audio_probe"
        internal val AUDIO_COMMAND: Uri = URI.buildUpon().appendPath("audio_command").build()
        internal const val TAKE_AUDIO_COMMAND = "take_audio_command"
        internal const val REPORT_LIVE_AUDIO = "report_live_audio"
        internal const val LIVE_AUDIO_ACTIVE_KEY = "active"

        private val audioCommands = AudioCommandQueue()

        internal fun enqueueAudioCommand(command: AudioControlCommand, notify: () -> Unit): Result<Long> =
            audioCommands.enqueue(command, notify)

        // URI の通知だけでは送信元を確認できない。画面での操作をアプリ側で一度だけ受け付ける。
        private val probeRequestDeadline = AtomicLong()
        internal fun requestLeAudioProbe(notify: () -> Unit): Result<Unit> {
            probeRequestDeadline.set(SystemClock.elapsedRealtime() + LE_AUDIO_PROBE_TIMEOUT_MS)
            return runCatching(notify).onFailure { probeRequestDeadline.set(0L) }
        }
    }
}
