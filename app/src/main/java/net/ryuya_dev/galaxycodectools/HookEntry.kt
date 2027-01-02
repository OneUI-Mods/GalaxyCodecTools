package net.ryuya_dev.galaxycodectools

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import dalvik.system.PathClassLoader
import dev.ryuya.xposedkit.ProcessGuards
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import java.io.File
import java.security.MessageDigest
import java.util.WeakHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

private const val HOST = "com.android.bluetooth"
private const val SETTINGS = "com.android.settings"
private const val LIBRARY = "libgalaxycodectools.so"
internal const val TAG = "GalaxyCodecTools"

internal fun Throwable.diagnosticSummary(): String {
    val frame = stackTrace.firstOrNull()
    val location = frame?.let { " @ ${it.fileName ?: it.className}:${it.lineNumber}" }.orEmpty()
    val prefix = DiagnosticText.line("${javaClass.simpleName}: ${message.orEmpty()}")
    val suffix = DiagnosticText.line(location).take(96)
    return prefix.take(200 - suffix.length) + suffix
}

internal fun Context.hookError(event: String, error: Throwable) {
    hookWarning(event, error)
    diagnostic(event, error.diagnosticSummary(), "W")
}

internal fun hookWarning(event: String, error: Throwable) {
    runCatching {
        Log.w(TAG, DiagnosticText.clean("$event\n${Log.getStackTraceString(error)}"))
    }
}

internal fun Context.exchange(method: String, extras: Bundle? = null): Bundle? = runCatching {
    // Binder 経由のサービス呼び出し元を設定プロバイダーに引き継がない。
    val token = Binder.clearCallingIdentity()
    try {
        contentResolver.call(ConfigProvider.URI, method, null, extras)
    } finally {
        Binder.restoreCallingIdentity(token)
    }
}.getOrNull()

// 空の応答を既定値で補ってマスターを有効にしない。
internal fun Context.readConfiguration() = exchange("read")?.takeIf { it.containsKey("masterEnabled") }

internal fun Context.reportSettings(state: String) {
    exchange("report_settings", Bundle().apply { putString("state", state) })
}

// 診断の IPC とファイル処理を純正の起動経路から切り離す。
internal fun Context.diagnostic(event: String, detail: String = "", level: String = "I") {
    runCatching {
        diagnosticWorker.execute {
            runCatching {
                exchange("append_log", Bundle().apply {
                    putString("source", if (packageName == SETTINGS) "SETTINGS" else "BT")
                    putString("level", level)
                    putString("event", DiagnosticText.line(event))
                    putString("detail", DiagnosticText.line(detail))
                })
            }
        }
    }
}

private fun nativeDigest(info: ApplicationInfo): String = ZipFile(info.sourceDir).use { zip ->
    val hash = MessageDigest.getInstance("SHA-256")
    zip.getInputStream(requireNotNull(zip.getEntry("lib/arm64-v8a/$LIBRARY"))).use { stream ->
        val buffer = ByteArray(32768)
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            hash.update(buffer, 0, count)
        }
    }
    hash.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
}

internal class NativeBridge(val loader: ClassLoader) {
    private val bindings = loader.loadClass("net.ryuya_dev.galaxycodectools.nativebridge.NativeBindings")
        .also { check(it.classLoader === loader) }
    private val configure = runCatching {
        bindings.getMethod("configure", Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
    }.getOrNull()
    private val configureLegacy = if (configure == null) {
        bindings.getMethod("configure", Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType)
    } else null
    private val configureLhdcv5Beta = runCatching {
        bindings.getMethod("configureLhdcv5Beta", Boolean::class.javaPrimitiveType)
    }.getOrNull()
    private val configureAptxLl = runCatching {
        bindings.getMethod("configureAptxLl", Boolean::class.javaPrimitiveType)
    }.getOrNull()
    private val configureAdaptive = runCatching {
        bindings.getMethod("configureAptxAdaptive", Boolean::class.javaPrimitiveType)
    }.getOrNull()
    private val configureUltraLowLatency = runCatching {
        bindings.getMethod("configureUltraLowLatency", Boolean::class.javaPrimitiveType)
    }.getOrNull()
    private val configureLowLatency = runCatching {
        bindings.getMethod("configureLowLatency", Boolean::class.javaPrimitiveType)
    }.getOrNull()
    private val configureSbcXq = runCatching {
        bindings.getMethod("configureSbcXq", Int::class.javaPrimitiveType)
    }.getOrNull()
    private val configureSbcXqOffload = runCatching {
        bindings.getMethod("configureSbcXqOffload", Boolean::class.javaPrimitiveType)
    }.getOrNull()
    private val configureLeAudio = runCatching {
        bindings.getMethod("configureLeAudio", Boolean::class.javaPrimitiveType)
    }.getOrNull()
    private val configureCallAudio = runCatching {
        bindings.getMethod("configureCallAudio", Boolean::class.javaPrimitiveType)
    }.getOrNull()
    private val configureBluetoothExtensions = runCatching {
        bindings.getMethod("configureBluetoothExtensions",
            Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
    }.getOrNull()
    private val configureSink = bindings.getMethod("configureSink",
        Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
    private val status = bindings.getMethod("nativeStatus")

    private val events = runCatching { bindings.getMethod("nativeEvents") }.getOrNull()

    private val resetAdaptive = runCatching {
        bindings.getMethod("resetAptxAdaptiveNegotiation", String::class.java)
    }.getOrNull()

    fun resetAdaptiveNegotiation(reason: String) {
        runCatching { resetAdaptive?.invoke(null, reason) }
            .onFailure { hookWarning("resetAptxAdaptiveNegotiation", it) }
    }

    fun events() = runCatching { events?.invoke(null) as? String }.getOrNull().orEmpty()
    fun load() { bindings.getMethod("load").invoke(null) }
    fun setSbcXqMode(mode: SbcXqMode) {
        runCatching { configureSbcXq?.invoke(null, mode.nativeCode) }
            .onFailure { hookWarning("configureSbcXq", it) }
    }

    fun setSbcXqOffload(offload: Boolean) {
        runCatching { configureSbcXqOffload?.invoke(null, offload) }
            .onFailure { hookWarning("configureSbcXqOffload", it) }
    }

    fun configure(s: CodecSettings) {
        runCatching { configureCallAudio?.invoke(null, s.keepHighQualityInVoipActive || s.disableBluetoothMicActive) }
            .onFailure { hookWarning("configureCallAudio", it) }
        // 初回の configure でフックが登録されるため、プロパティの判定条件を先に渡す。
        runCatching { configureBluetoothExtensions?.invoke(null, s.hfpAptxVoiceActive, s.leAudioCodecExtensionActive) }
            .onFailure { hookWarning("configureBluetoothExtensions", it) }
        if (configure != null) {
            configure.invoke(null, s.masterEnabled, s.unlockAptxHd, s.unlockLhdcv5, s.unlockOpus,
                s.offloadAptxHd, CodecPolicy.priority(s, 6), s.offloadLdac)
        } else {
            // ホット更新前の旧ライブラリ（6引数版）でも設定適用を維持する。
            configureLegacy?.invoke(null, s.masterEnabled, s.unlockAptxHd, s.unlockLhdcv5, s.unlockOpus,
                s.offloadAptxHd, CodecPolicy.priority(s, 6))
        }
        // ホット更新前のライブラリに追加の JNI 入口がなくても従来の設定を適用する。
        setSbcXqOffload(false)
        setSbcXqMode(if (s.sbcXqActive) s.sbcXqMode else SbcXqMode.OFF)
        runCatching { configureAdaptive?.invoke(null, s.masterEnabled && s.unlockAptxAdaptive) }
            .onFailure { hookWarning("configureAptxAdaptive", it) }
        runCatching { configureLhdcv5Beta?.invoke(null, s.masterEnabled && s.unlockLhdcv5Beta) }
            .onFailure { hookWarning("configureLhdcv5Beta", it) }
        runCatching { configureAptxLl?.invoke(null, s.masterEnabled && s.unlockAptxLl) }
            .onFailure { hookWarning("configureAptxLl", it) }
        runCatching { configureLowLatency?.invoke(null, s.lowLatencyEnabled) }
            .onFailure { hookWarning("configureLowLatency", it) }
        runCatching { configureUltraLowLatency?.invoke(null, s.ultraLowLatencyEnabled) }
            .onFailure { hookWarning("configureUltraLowLatency", it) }
        runCatching { configureLeAudio?.invoke(null, s.leAudioActive) }
            .onFailure { hookWarning("configureLeAudio", it) }
        configureSink.invoke(null, CodecPolicy.shouldUnlockSinkOpus(s), CodecPolicy.shouldUnlockSinkAac(s))
    }
    fun status() = runCatching { status.invoke(null) as String }.getOrDefault("state=jni_error")
}

internal fun <T> unhookStale(
    handles: Collection<T>, activeIds: Set<String>, done: AtomicBoolean,
    id: (T) -> String?, unhook: (T) -> Unit, onError: (Throwable) -> Unit,
) {
    if (!done.compareAndSet(false, true)) return
    handles.forEach { old ->
        runCatching { if (id(old) !in activeIds) unhook(old) }.onFailure(onError)
    }
}

class HookEntry : XposedModule() {
    @Volatile private var processName: String? = null
    @Volatile private var current: A2dpHooks? = null
    @Volatile private var settingsHooks: SettingsCodecDialogHooks? = null
    @Volatile private var systemHooks: SystemAudioHooks? = null
    @Volatile private var systemLoader: ClassLoader? = null
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var waiting: PendingStart? = null
    private var retired = false

    private inner class PendingStart(
        val app: Application, val loader: ClassLoader, val onReady: () -> Unit,
    ) : Runnable {
        val backoff = SyncBackoff(1_000L, 60_000L)

        override fun run() {
            runCatching { resumeStart(this) }.onFailure { app.hookError("startup", it) }
        }
    }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        processName = param.processName
    }

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        runCatching {
            if (systemLoader == null) startSystem(param.classLoader)
        }.onFailure { hookWarning("system_start", it) }
    }

    private fun startSystem(
        loader: ClassLoader, previous: Bundle? = null, previousBroker: Any? = null,
        redirectedSco: RedirectedScoTracker = RedirectedScoTracker(),
    ) {
        systemLoader = loader
        // 同一バージョンのホット更新は同じ起動の続きとして扱う。
        val continuing = previous?.getInt("version") == BuildConfig.VERSION_CODE &&
            previous.getBoolean("installed")
        val allowed = continuing || SystemServerCrashGuard.beginAttempt()
        val hooks = SystemAudioHooks(this, loader, redirectedSco)
        systemHooks = hooks
        if (!allowed) {
            runCatching { Log.w(TAG, "SYSTEM_GUARD_BLOCKED") }
            hooks.reportBlocked()
            return
        }
        hooks.install(previous, previousBroker)
    }

    // モジュール読み込み時点では Context がないため、取得できた時点で開始を記録する。
    private fun recordStart(context: Context, props: Map<String, String>) {
        context.diagnostic("module_load", "process=$processName version=${BuildConfig.VERSION_NAME}")
        val detail = if (context.packageName == SETTINGS) {
            "companion=${SnapdragonGuard.companionState(props).name.lowercase()}(${SnapdragonGuard.companionVersionCode(props)})"
        } else props.summary()
        context.diagnostic("bluetooth_capabilities", "qualcommBt=${SnapdragonGuard.hasQualcommBluetooth(props)} $detail")
    }

    private fun withApplication(target: String, action: (Application) -> Unit) {
        main.post {
            runCatching {
                val app = Class.forName("android.app.ActivityThread")
                    .getDeclaredMethod("currentApplication").invoke(null) as? Application
                if (app?.packageName == target) action(app)
            }
        }
    }

    override fun onPackageReady(param: PackageReadyParam) {
        runCatching {
            val target = param.packageName
            if (target != HOST && target != SETTINGS) return
            if (!ProcessGuards.isEligibleAppProcess(
                    packageName = target,
                    processName = processName,
                    isFirstPackage = param.isFirstPackage,
                    requireMainProcess = true,
                )) return
            val loader = param.classLoader
            val attach = Application::class.java.getDeclaredMethod("attach", Context::class.java)
            hook(attach).setId("codec.attach").intercept { chain ->
                val result = chain.proceed()
                runCatching {
                    val app = chain.thisObject as Application
                    if (app.packageName == target && current == null && settingsHooks == null) start(app, loader)
                }.onFailure { error ->
                    (chain.thisObject as? Context)?.diagnostic("startup_error", error.diagnosticSummary(), "E")
                    hookWarning("attach", error)
                }
                result
            }
        }.onFailure { error ->
            withApplication(param.packageName) { it.diagnostic("package_error", error.diagnosticSummary(), "E") }
            hookWarning("package", error)
        }
    }

    @Synchronized private fun start(app: Application, loader: ClassLoader, onReady: () -> Unit = {}) {
        if (retired || current != null || settingsHooks != null) return
        val previous = waiting
        if (previous != null && (previous.app !== app || previous.loader !== loader)) return
        val pending = previous ?: PendingStart(app, loader, onReady).also { waiting = it }
        resumeStart(pending)
    }

    @Synchronized private fun resumeStart(pending: PendingStart) {
        if (retired || waiting !== pending || current != null || settingsHooks != null) return
        main.removeCallbacks(pending)
        val context = pending.app
        val loader = pending.loader
        val props = SnapdragonGuard.properties()
        fun stop(reason: String, detail: String = "") {
            context.diagnostic(reason, detail, if (reason == "startup_error") "E" else "W")
            // 設定アプリから Bluetooth 側の診断情報を上書きしない。
            if (context.packageName == SETTINGS) return context.reportSettings(reason)
            context.exchange("report", Snapshot(nativeStatus = "state=$reason",
                moduleVersionCode = BuildConfig.VERSION_CODE,
                snapdragonSupported = SnapdragonGuard.isSnapdragonSoc(props), properties = props.summary()).bundle())
        }
        val data = context.readConfiguration()
        if (data == null) {
            // 未取得の間は起動失敗として数えず、同じプロセスに一つだけ予約を残す。
            val delay = pending.backoff.delayMs()
            main.postDelayed(pending, delay)
            if (delay == 1_000L) stop("config_unavailable")
            return
        }
        waiting = null
        recordStart(context, props)
        DexFeatureCache.configureModule(moduleApplicationInfo)
        val storage = context.createDeviceProtectedStorageContext()
        val epoch = data.getLong(RESET_EPOCH)
        if (!CrashGuard.beginAttempt(storage, resetEpoch = epoch)) return stop("crash_guard")
        runCatching {
            if (context.packageName == SETTINGS) {
                connectSettings(context, loader, epoch, DialogCodecTypes.read(data::getBoolean), onReady = pending.onReady)
                return
            }
            val info = moduleApplicationInfo
            // 同一性の確認はホットリロード時だけ必要なので、起動時には計算完了を待たない。
            val digestFuture = diagnosticWorker.submit<String> { nativeDigest(info) }
            val libraries = if (File(info.nativeLibraryDir, LIBRARY).isFile) info.nativeLibraryDir
                else "${info.sourceDir}!/lib/arm64-v8a"
            val bridge = NativeBridge(PathClassLoader(info.sourceDir, libraries, ClassLoader.getSystemClassLoader()))
            bridge.load()
            connect(context, loader, bridge, digestFuture, epoch, null, settingsFrom(data), pending.onReady,
                initialProperties = props)
        }.onFailure {
            hookWarning("startup", it)
            stop("startup_error", it.diagnosticSummary())
        }
    }

    private fun connectSettings(
        context: Context, loader: ClassLoader, epoch: Long, initial: DialogCodecTypes,
        flags: WeakHashMap<Any, BooleanArray> = WeakHashMap(), onReady: () -> Unit = {},
        onCleanup: (Set<String>) -> Unit = {},
    ): SettingsCodecDialogHooks {
        val hooks = SettingsCodecDialogHooks(this, context, loader, epoch, flags, initial)
        settingsHooks = hooks
        hooks.install(
            onCleanup = { onCleanup(hooks.ids) },
            onReady = {
                onReady()
                context.reportSettings("installed")
            },
            // 設定アプリは短時間で終了するため、非対応の場合も探索が正常に終われば成功とする。
            onFinished = { matched ->
                if (settingsHooks === hooks) {
                    CrashGuard.markHealthy(context.createDeviceProtectedStorageContext(), resetEpoch = epoch)
                    if (!matched) context.reportSettings("unmatched")
                }
            },
        )
        return hooks
    }

    private fun connect(
        context: Context, loader: ClassLoader, bridge: NativeBridge, digestFuture: Future<String>, epoch: Long,
        previous: Bundle?, startup: CodecSettings? = null, onReady: () -> Unit = {},
        previousLeAudio: Array<*>? = null,
        initialProperties: Map<String, String>? = null,
        onCleanup: (Set<String>) -> Unit = {},
    ): A2dpHooks {
        val hooks = A2dpHooks(this, context, loader, bridge, digestFuture, epoch, previous, initialProperties)
        current = hooks
        hooks.install(startup, onReady, previousLeAudio) { onCleanup(hooks.ids) }
        main.postDelayed({
            runCatching {
                if (current === hooks) {
                    CrashGuard.markHealthy(context.createDeviceProtectedStorageContext(), resetEpoch = epoch)
                    hooks.publish()
                }
            }.onFailure { context.hookError("health", it) }
        }, 15000)
        return hooks
    }

    @Synchronized override fun onHotReloading(param: HotReloadingParam): Boolean = runCatching {
        waiting?.let { pending ->
            param.setSavedInstanceState(arrayOf(pending.app, pending.loader))
            retired = true
            waiting = null
            main.removeCallbacks(pending)
            return true
        }
        systemLoader?.let { loader ->
            val host = systemHooks
            if (host == null) {
                param.setSavedInstanceState(arrayOf(loader, null, null))
                systemLoader = null
                return true
            }
            if (!host.tryRetire {
                    param.setSavedInstanceState(arrayOf(
                        loader, host.reloadState(), host.currentBroker(), host.redirectedScoState()))
                }) return false
            systemHooks = null
            systemLoader = null
            return true
        }
        settingsHooks?.let { host ->
            if (!host.tryRetire {
                    // 一覧を表示したまま更新しても、次の状態更新まで選択制限を引き継ぐ。
                    param.setSavedInstanceState(arrayOf(host.context, host.loader, host.epoch, host.flags, host.types.save()))
                }) return false
            host.context.diagnostic("hot_reload", "start")
            retired = true
            settingsHooks = null
            main.removeCallbacksAndMessages(null)
            return true
        }
        val host = current ?: return false
        val currentDigest = host.awaitDigest()
        @Suppress("DEPRECATION")
        val latest = host.context.packageManager.getApplicationInfo(BuildConfig.APPLICATION_ID, 0)
        if (nativeDigest(latest) != currentDigest) {
            host.context.diagnostic("hot_reload", "native_changed", "W")
            return false
        }
        if (!host.tryRetire {
                param.setSavedInstanceState(arrayOf(host.context, host.loader, host.bridge.loader,
                    currentDigest, host.epoch, host.reloadState(), host.leAudioReloadState()))
            }) return false
        host.context.diagnostic("hot_reload", "start")
        retired = true
        current = null
        main.removeCallbacksAndMessages(null)
        true
    }.onFailure { error ->
        (current?.context ?: settingsHooks?.context)?.hookError("hot_reload", error)
            ?: hookWarning("hot_reload", error)
    }.getOrDefault(false)

    override fun onHotReloaded(param: HotReloadedParam) {
        runCatching { reload(param) }.onFailure { hookWarning("reload", it) }
    }

    private fun reload(param: HotReloadedParam) {
        val done = AtomicBoolean()
        val handles = param.oldHookHandles.toList()
        fun logReady() {
            log(Log.INFO, TAG, "ONEUI_MODS_HOT_RELOAD " +
                "package=${BuildConfig.APPLICATION_ID} version=${BuildConfig.VERSION_CODE} pid=${Process.myPid()}")
        }
        fun cleanup(context: Context?, ids: Set<String>) {
            unhookStale(handles, ids, done, { it.id }, { it.unhook() }) {
                context?.hookError("unhook", it) ?: hookWarning("unhook", it)
            }
        }
        runCatching {
            val saved = param.savedInstanceState as Array<*>
            if (saved.firstOrNull() is ClassLoader || param.isSystemServer) {
                onModuleLoaded(param)
                @Suppress("UNCHECKED_CAST")
                val clients = saved.getOrNull(3) as? WeakHashMap<Any, Any> ?: WeakHashMap()
                startSystem(saved[0] as ClassLoader, saved.getOrNull(1) as? Bundle, saved.getOrNull(2),
                    RedirectedScoTracker(clients))
                cleanup(null, systemHooks?.ids ?: emptySet())
                if (systemHooks?.ids?.isNotEmpty() == true) logReady()
                return
            }
            val context = saved[0] as Context
            check(context.packageName == param.processName)
            onModuleLoaded(param)
            DexFeatureCache.configureModule(moduleApplicationInfo)
            val loader = saved[1] as ClassLoader
            fun ready() {
                context.diagnostic("hot_reload", "ready version=${BuildConfig.VERSION_CODE}")
                logReady()
            }
            if (saved.size == 2) {
                // 設定待ちの旧世代には attach フックしかない。再接続は新世代だけで行う。
                cleanup(context, emptySet())
                start(context as Application, loader, ::ready)
                return
            }
            when (param.processName) {
                SETTINGS -> {
                    @Suppress("UNCHECKED_CAST")
                    val flags = saved[3] as WeakHashMap<Any, BooleanArray>
                    val initial = context.readConfiguration()?.let { DialogCodecTypes.read(it::getBoolean) }
                        ?: DialogCodecTypes.restore(saved.getOrNull(4) as? BooleanArray)
                    connectSettings(context, loader, saved[2] as Long, initial, flags, ::ready) { cleanup(context, it) }
                }
                HOST -> {
                    val digest = saved[3] as String
                    check(nativeDigest(moduleApplicationInfo) == digest)
                    connect(context, loader, NativeBridge(saved[2] as ClassLoader),
                        CompletableFuture.completedFuture(digest), saved[4] as Long, saved[5] as Bundle, onReady = ::ready,
                        previousLeAudio = saved.getOrNull(6) as? Array<*>) { cleanup(context, it) }
                }
                else -> cleanup(context, emptySet())
            }
        }.onFailure { error ->
            // 旧世代は停止済み。同期登録の途中で失敗した場合も登録済みの ID は残す。
            cleanup(current?.context ?: settingsHooks?.context,
                systemHooks?.ids ?: current?.ids ?: settingsHooks?.ids ?: emptySet())
            if (param.processName == HOST || param.processName == SETTINGS) {
                withApplication(param.processName) { it.diagnostic("hot_reload", error.diagnosticSummary(), "E") }
            }
            hookWarning("reload", error)
        }
    }
}

internal fun Map<String, String>.summary() = DiagnosticText.clean(entries.joinToString("\n") { "${it.key}=${it.value}" })
