package net.ryuya_dev.galaxycodectools

import android.os.Bundle
import android.os.Message
import android.os.SystemClock
import io.github.libxposed.api.XposedInterface.Chain
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong

private const val BROKER = "com.android.server.audio.AudioDeviceBroker"
private const val INVENTORY = "com.android.server.audio.AudioDeviceInventory"
private const val SEND_ID = "system.AudioDeviceBroker.sendIILMsg"
private const val CONFIG_ID = "system.AudioDeviceInventory.onBluetoothDeviceConfigChange"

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

    fun sendMessage(): Method? = runCatching {
        val int = Integer.TYPE
        val signature = arrayOf(int, int, int, int, Any::class.java, int)
        methods(BROKER, "sendIILMsg", Void.TYPE).singleOrNull { it.parameterTypes.contentEquals(signature) }
    }.getOrNull()

    fun checkMuteMusic(): Int = runCatching {
        val field = loader.loadClass(BROKER).getDeclaredField("MSG_CHECK_MUTE_MUSIC")
        check(Modifier.isStatic(field.modifiers) && field.type == Integer.TYPE)
        field.isAccessible = true
        field.getInt(null)
    }.getOrDefault(FastSwitchPolicy.DEFAULT_MSG_CHECK_MUTE_MUSIC)

    fun brokerHandler(): Method? = runCatching {
        loader.loadClass("$BROKER\$BrokerHandler").getDeclaredMethod("handleMessage", Message::class.java)
    }.getOrNull()
}

internal class SystemAudioHooks(private val module: HookEntry, val loader: ClassLoader) {
    @Volatile private var retired = false
    @Volatile private var masterEnabled = true
    @Volatile private var fastSampleRateSwitch = true
    private val configShortenedHits = AtomicLong()
    private val unmuteShortenedHits = AtomicLong()
    val ids = CopyOnWriteArraySet<String>()
    private val pendingUnmuteDeadline = ThreadLocal<Long>()
    private val sync = SystemAudioSync(::reportState) { master, fast ->
        masterEnabled = master
        fastSampleRateSwitch = fast
    }

    private fun reportState(): String {
        if (CONFIG_ID !in ids && ids.none { it.startsWith("$CONFIG_ID.overload") }) return "unmatched"
        val state = if (SEND_ID in ids) "installed" else "partial"
        return "$state;cfg=${configShortenedHits.get()};unmute=${unmuteShortenedHits.get()}"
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
        val hasSendHook = symbols.sendMessage()?.let { method ->
            register(SEND_ID, method) { chain -> interceptSend(chain, expectedMsg) }
        } == true
        symbols.configChanges().forEachIndexed { index, (method, profile) ->
            val id = if (index == 0) CONFIG_ID else "$CONFIG_ID.overload$index"
            register(id, method) { chain -> interceptConfigChange(chain, profile, hasSendHook) }
        }
        runCatching { symbols.brokerHandler()?.let { module.deoptimize(it) } }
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

    private fun interceptConfigChange(chain: Chain, profileField: Field, hasSendHook: Boolean): Any? {
        // 前の通知が消費されていなくても、次の失敗や別プロファイルに持ち越さない。
        runCatching { pendingUnmuteDeadline.remove() }
        // AudioSystem への反映を含む純正処理は必ず一度だけ実行する。
        val original = runCatching { chain.proceed() }.getOrDefault(0)
        return runCatching {
            // 別のオーバーロードに委譲された場合も、外側の結果で最終判断する。
            pendingUnmuteDeadline.remove()
            if (retired || original !is Int || original <= 0) return original
            val profile = chain.args.firstOrNull()?.let { profileField.getInt(it) }
            val (nextDelay, arm) = FastSwitchPolicy.shortenConfigChangeReturn(
                masterEnabled && fastSampleRateSwitch, profile, original, hasSendHook)
            if (arm) {
                pendingUnmuteDeadline.set(SystemClock.uptimeMillis() + FastSwitchPolicy.PENDING_UNMUTE_WINDOW_MS)
            }
            if (nextDelay != original) {
                configShortenedHits.incrementAndGet()
                sync.scheduleAsyncSync(forceReport = false)
            }
            nextDelay
        }.getOrDefault(original)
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
