package net.ryuya_dev.galaxycodectools

import android.os.Bundle
import android.os.Handler
import android.os.Message
import android.os.SystemClock
import io.github.libxposed.api.XposedInterface.Chain
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong

private const val BROKER = "com.android.server.audio.AudioDeviceBroker"
private const val INVENTORY = "com.android.server.audio.AudioDeviceInventory"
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
        return InlineDeoptimizer.classExecutables(*classes.toTypedArray())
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

internal fun formatSystemAudioState(state: String, cfg: Long, unmute: Long, nomute: Long): String =
    "$state;cfg=$cfg;unmute=$unmute;nomute=$nomute"

internal class SystemAudioHooks(private val module: HookEntry, val loader: ClassLoader) {
    @Volatile private var retired = false
    @Volatile private var masterEnabled = true
    @Volatile private var fastSampleRateSwitch = true
    private val configShortenedHits = AtomicLong()
    private val unmuteShortenedHits = AtomicLong()
    private val muteSuppressedHits = AtomicLong()
    val ids = CopyOnWriteArraySet<String>()
    private val configChangeGuard = ConfigChangeGuard()
    private val pendingUnmuteDeadline = ThreadLocal<Long>()
    private val sync = SystemAudioSync(::reportState) { master, fast ->
        masterEnabled = master
        fastSampleRateSwitch = fast
    }

    private fun reportState(): String {
        // ミュート判定をフックできない端末でも、従来の短縮処理の稼働状態を維持する。
        if (CONFIG_ID !in ids && ids.none { it.startsWith("$CONFIG_ID.overload") }) return "unmatched"
        val state = if (SEND_ID in ids) "installed" else "partial"
        return formatSystemAudioState(state, configShortenedHits.get(), unmuteShortenedHits.get(),
            muteSuppressedHits.get())
    }

    fun reloadState() = Bundle().apply {
        putInt("version", BuildConfig.VERSION_CODE)
        putBoolean("installed", ids.isNotEmpty())
        putBoolean("masterEnabled", masterEnabled)
        putBoolean("fastSampleRateSwitch", fastSampleRateSwitch)
    }

    fun install(previous: Bundle? = null) {
        // 再取得までの間も無効化された設定を尊重する。
        masterEnabled = previous?.getBoolean("masterEnabled", true) ?: true
        fastSampleRateSwitch = previous?.getBoolean("fastSampleRateSwitch", true) ?: true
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
        // 送信ラッパーとその呼び出し元がまとめてインライン化された場合にもフックを通す。
        symbols.deoptimizeTargets().forEach {
            runCatching { module.deoptimize(it) }
                .onFailure { error -> hookWarning("system.deoptimize.${it.name}", error) }
        }
        sync.start(blocked = false)
    }

    fun reportBlocked() = sync.start(blocked = true)

    fun retire() {
        retired = true
        sync.retire()
    }

    private fun register(id: String, method: Method, intercept: (Chain) -> Any?): Boolean = runCatching {
        module.hook(method).setId(id).intercept { chain -> intercept(chain) }
        ids.add(id)
    }.onFailure { hookWarning(id, it) }.isSuccess

    private fun interceptMessageMutesMusic(chain: Chain, expectedConfigChangeMsg: Int): Boolean {
        // 設定変更だけを判定から外し、同時に待機中の切断や機器切替は純正の判定に任せる。
        val decision = runCatching {
            if (retired) return@runCatching null
            val msg = chain.args.firstOrNull() as? Int ?: return@runCatching null
            val enabled = masterEnabled && fastSampleRateSwitch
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
            val enabled = masterEnabled && fastSampleRateSwitch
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
            val deadline = pendingUnmuteDeadline.get()
            if (retired || deadline == null) return@runCatching null
            val args = chain.args
            val delay = args[5] as Int
            val (nextDelay, clear) = FastSwitchPolicy.shortenUnmuteSendDelay(
                masterEnabled && fastSampleRateSwitch, true, SystemClock.uptimeMillis(), deadline,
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
