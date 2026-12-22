package net.ryuya_dev.galaxycodectools

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.Handler
import io.github.libxposed.api.XposedInterface.Chain
import java.lang.ref.WeakReference
import java.lang.reflect.Array as ReflectArray
import java.lang.reflect.Executable
import java.lang.reflect.Method

private const val CONFIG = "android.bluetooth.BluetoothLeAudioCodecConfig"
private const val PACKAGE = "com.android.bluetooth.le_audio."
private const val NATIVE = "LeAudioNativeInterface"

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

// 非公開の型を直接参照せず、対象プロセスのクラスローダーで解決する。
private class LeAudioConfigs(loader: ClassLoader) {
    val type: Class<*> = loader.loadClass(CONFIG)
    val arrayType: Class<*> = ReflectArray.newInstance(type, 0).javaClass
    private val builder by lazy { loader.loadClass("$CONFIG\$Builder") }
    private val codecType by lazy { type.getMethod("getCodecType") }

    fun types(values: Array<*>) = values.mapNotNull { value -> value?.let { codecType.invoke(it) as Int } }

    fun read(value: Any?): LeAudioCodecSpec? {
        if (value == null) return null
        fun get(name: String) = type.getMethod(name).invoke(value) as Int
        return LeAudioCodecSpec(
            get("getCodecType"), get("getCodecPriority"), get("getSampleRate"), get("getBitsPerSample"),
            get("getChannelCount"), get("getFrameDuration"), get("getOctetsPerFrame"),
            get("getMinOctetsPerFrame"), get("getMaxOctetsPerFrame"),
        )
    }

    fun list(values: Any?) = (values as? Array<*>)?.mapNotNull(::read).orEmpty()

    fun build(spec: LeAudioCodecSpec): Any {
        val instance = builder.getConstructor().newInstance()
        fun set(name: String, value: Int) {
            builder.getMethod(name, Integer.TYPE).invoke(instance, value)
        }
        set("setCodecType", spec.codecType)
        set("setCodecPriority", spec.priority)
        set("setSampleRate", spec.sampleRate)
        set("setBitsPerSample", spec.bitsPerSample)
        set("setChannelCount", spec.channelCount)
        set("setFrameDuration", spec.frameDuration)
        set("setOctetsPerFrame", spec.octetsPerFrame)
        set("setMinOctetsPerFrame", spec.minOctetsPerFrame)
        set("setMaxOctetsPerFrame", spec.maxOctetsPerFrame)
        return requireNotNull(builder.getMethod("build").invoke(instance))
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

internal class LeAudioHooks(
    private val context: Context,
    private val loader: ClassLoader,
    private val handler: Handler,
    private val publish: () -> Unit,
) {
    companion object {
        const val ACTIVE_CHANGED = "android.bluetooth.action.LE_AUDIO_ACTIVE_DEVICE_CHANGED"
    }

    private data class Group(
        val id: Int,
        val input: Any? = null,
        val output: Any? = null,
        val inputs: Array<*>? = null,
        val outputs: Array<*>? = null,
    )

    // 設定と要求履歴を一緒に差し替え、反映待ちの間に届いた通知でも二重送信を防ぐ。
    private class Preferences(val settings: CodecSettings) {
        val attempts = LeAudioPreferenceAttempts()
    }

    private val configs by lazy { LeAudioConfigs(loader) }
    private val ownGameCall = ThreadLocal<Boolean>()
    @Volatile private var preferences = Preferences(CodecSettings(masterEnabled = false))
    private val settings get() = preferences.settings
    @Volatile private var retired = false
    @Volatile private var status = "unmatched"
    @Volatile private var summary = ""
    private val groups = mutableMapOf<Int, Group>()
    @Volatile private var selected: Group? = null
    @Volatile private var native = WeakReference<Any>(null)
    @Volatile private var inGame: Boolean? = null
    @Volatile private var gameRequested = false
    @Volatile private var offloadTypes: List<Int>? = null
    @Volatile private var gameMethod: Method? = null

    private val CodecSettings.gameMode get() = leAudioActive && leAudioMode == LeAudioMode.LOW_LATENCY

    fun stateSummary() = summary.ifEmpty { status }

    // 旧モジュールの型を持ち越さず、接続中の純正オブジェクトと要求の所有権だけを渡す。
    fun reloadState(): Array<Any?> {
        val group = selected
        return arrayOf(native.get(), inGame, gameRequested, group?.id, group?.input, group?.output,
            group?.inputs, group?.outputs, offloadTypes?.toIntArray())
    }

    fun retire() {
        retired = true
        native.clear()
    }

    private fun guarded(event: String, action: () -> Unit) {
        runCatching(action).onFailure { context.hookError("leaudio.$event", it) }
    }

    // 純正コールバックの処理が終わってから、グループ更新・要求・診断通知を直列化する。
    private fun post(event: String, action: () -> Unit) {
        if (retired) return
        guarded(event) {
            handler.post task@{
                if (retired) return@task
                guarded(event, action)
                guarded("report", ::report)
            }
        }
    }

    private fun report() {
        val group = selected
        val current = settings
        val next = LeAudioPolicy.formatStateSummary(
            status, group?.id, group?.output?.let { configs.read(it) },
            group?.outputs?.let { configs.list(it) }.orEmpty(), current.leAudioMode, inGame,
            current.leAudioActive, group?.input?.let { configs.read(it) }, offloadTypes,
        )
        if (next != summary && !retired) {
            summary = next
            publish()
        }
    }

    fun apply(newSettings: CodecSettings) {
        val old = settings
        if (old.leAudioActive == newSettings.leAudioActive && old.leAudioMode == newSettings.leAudioMode &&
            old.leAudioUnlockOpus == newSettings.leAudioUnlockOpus) return
        preferences = Preferences(newSettings)
        post("apply") { native.get()?.let { reconcile(it) } }
    }

    fun bluetoothOff() = post("off") { reset() }

    private fun reset() {
        groups.clear()
        selected = null
        preferences.attempts.reset()
        native.clear()
        inGame = null
        gameRequested = false
        offloadTypes = null
    }

    fun activeDeviceChanged(connected: Boolean) = post("active") {
        if (!connected) {
            selected = null
            preferences.attempts.reset()
        } else {
            native.get()?.let { reconcile(it) }
        }
    }

    private fun remember(instance: Any) {
        if (native.get() === instance) return
        reset()
        native = WeakReference(instance)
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

    private fun reconcile(instance: Any, observed: Int? = selected?.id, request: Boolean = true) {
        val service = instance.profileField("mService")
        val id = activeGroup(service, observed)
        val group = id?.let { groups[it] ?: Group(it) }
        val policy = preferences
        if (selected?.id != id) selected?.let { policy.attempts.reset(it.id) }
        selected = group
        val current = policy.settings
        guarded("setInGame") { syncGame(instance, current.gameMode) }
        if (retired || !request || !current.leAudioActive || group?.outputs.isNullOrEmpty()) return
        val output = LeAudioPolicy.selectPreferredOutput(configs.list(group.outputs), configs.read(group.output),
            current.leAudioMode, current.leAudioUnlockOpus) ?: return
        if (!policy.attempts.request(group.id, output)) return
        val input = LeAudioPolicy.selectMatchingInput(configs.list(group.inputs), configs.read(group.input), output)
        val arguments = arrayOf(Integer.TYPE, configs.type, configs.type)
        val setter = service?.let {
            runCatching { it.javaClass.getMethod("setCodecConfigPreference", *arguments) }.getOrNull()
        }
        // サービスの呼び出し自体が失敗した場合は、その検証を迂回して再送しない。
        val method = setter ?: instance.javaClass.getMethod("setCodecConfigPreference", *arguments)
        method.isAccessible = true
        val inputConfig = configs.build(input)
        val outputConfig = configs.build(output)
        if (retired || preferences !== policy) return
        method.invoke(if (setter != null) service else instance, group.id, inputConfig, outputConfig)
    }

    private fun syncGame(instance: Any, enable: Boolean) {
        // 無効化時の一度の復元を除き、外部が設定したゲームモードには触れない。
        if (retired || enable != settings.gameMode) return
        if (enable && inGame == true || !enable && !gameRequested) return
        val method = gameMethod ?: return
        if (!enable) gameRequested = false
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

    fun install(
        previous: Array<*>?,
        register: (String, Method, (Chain) -> Any?) -> Boolean,
        deoptimize: (String, List<Executable>) -> Unit = { _, _ -> },
    ) {
        var installed = 0
        fun hook(owner: String, name: String, resolve: () -> Method?, intercept: (Chain) -> Any?): Boolean {
            var registered = false
            guarded("$owner.$name") {
                val method = resolve() ?: return@guarded
                if (owner == NATIVE) check(method.returnType == Void.TYPE)
                registered = register("leaudio.$owner.$name", method, intercept)
                if (registered) {
                    installed++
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
                            selected = null
                            preferences.attempts.reset()
                        } else {
                            val group = groups[id] ?: Group(id)
                            groups[id] = if (selectable) {
                                if ((output as? Array<*>).isNullOrEmpty()) preferences.attempts.reset(id)
                                group.copy(inputs = input as? Array<*>, outputs = output as? Array<*>)
                            } else group.copy(input = input, output = output)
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
        // メソッドが存在して登録に失敗した場合は、部分稼働として報告する。
        var hasSetInGame = true
        val gameHooked = hook(NATIVE, "setInGame", {
            val method = leAudioGameMethod(loader.loadClass(PACKAGE + NATIVE))
            hasSetInGame = method != null
            method?.apply { isAccessible = true }
        }) { chain ->
            if (retired || ownGameCall.get() == true) return@hook chain.proceed()
            val enable = chain.args[0] == true
            val suppress = !enable && settings.gameMode
            val result = if (suppress) null else chain.proceed()
            chain.thisObject?.let { instance ->
                post("game") {
                    remember(instance)
                    if (!suppress) {
                        gameRequested = false
                        inGame = enable
                    }
                    syncGame(instance, settings.gameMode)
                }
            }
            result
        }
        if (serviceClass != null && gameHooked) {
            guarded("deopt.setInGame") {
                deoptimize("deopt.LeAudioService.setInGame", leAudioGameCallers(serviceClass))
            }
        }
        status = leAudioHookStatus(installed, hasSetInGame)
        post("install") {
            val instance = previous?.getOrNull(0)
            val id = previous?.getOrNull(3) as? Int
            if (instance == null) {
                // 起動済みのサービスに後から接続した場合は、現在のインスタンスを取得する。
                val current = loader.profileStatic("le_audio.LeAudioService", "getLeAudioService")
                    ?.profileField("mNativeInterface") ?: return@post
                remember(current)
                reconcile(current, id)
                return@post
            }
            remember(instance)
            inGame = previous.getOrNull(1) as? Boolean
            gameRequested = previous.getOrNull(2) == true
            if (id != null && previous.size >= 8) {
                groups[id] = Group(id, previous[4], previous[5], previous[6] as? Array<*>, previous[7] as? Array<*>)
            }
            offloadTypes = (previous.getOrNull(8) as? IntArray)?.toList()
            reconcile(instance, id)
        }
    }
}
