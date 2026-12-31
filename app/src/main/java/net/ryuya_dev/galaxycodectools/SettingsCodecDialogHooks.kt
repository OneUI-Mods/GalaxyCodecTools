package net.ryuya_dev.galaxycodectools

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothCodecConfig
import android.bluetooth.BluetoothCodecStatus
import android.content.Context
import android.content.DialogInterface
import android.database.DataSetObserver
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ListAdapter
import android.widget.ListView
import dev.ryuya.xposedkit.HotReloadGate
import io.github.libxposed.api.XposedInterface.Chain
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.WeakHashMap
import java.util.concurrent.CopyOnWriteArraySet

internal data class DialogCodecTypes(
    val adaptive: Boolean = false, val aptxLl: Boolean = false, val lhdcV5Sw: Boolean = false,
) {
    fun save() = booleanArrayOf(adaptive, aptxLl, lhdcV5Sw)

    // @Fexture69 さんの指摘に感謝。純正の能力一覧と補完用の一覧に同じ条件を適用する。
    fun allows(id: Long, stockLhdc: Boolean): Boolean = when (id) {
        SettingsCodecListPolicy.CODEC_ID_APTX_ADAPTIVE -> adaptive
        SettingsCodecListPolicy.CODEC_ID_APTX_LL -> aptxLl
        SettingsCodecListPolicy.CODEC_ID_LHDCV5 -> stockLhdc || lhdcV5Sw
        else -> true
    }

    companion object {
        fun restore(values: BooleanArray?) =
            DialogCodecTypes(values?.getOrNull(0) == true, values?.getOrNull(1) == true, values?.getOrNull(2) == true)

        fun read(enabled: (String) -> Boolean): DialogCodecTypes {
            if (!enabled("masterEnabled")) return DialogCodecTypes()
            return DialogCodecTypes(
                enabled("unlockAptxAdaptive") && enabled("adaptiveReady"),
                enabled("unlockAptxLl") && enabled("aptxLlReady"),
                !enabled("lhdcv5Supported") && enabled("unlockLhdcv5Beta") && enabled("lhdcv5SwReady"),
            )
        }
    }
}

internal class SettingsCodecDialogHooks(
    private val module: HookEntry,
    val context: Context,
    val loader: ClassLoader,
    val epoch: Long,
    val flags: WeakHashMap<Any, BooleanArray>,
    initial: DialogCodecTypes,
) {
    val ids = CopyOnWriteArraySet<String>()
    private val hookedMethods = CopyOnWriteArraySet<Method>()
    private val attemptedDeopt = mutableSetOf<Executable>()
    private val autoDeoptimizer = InlineDeoptimizer(context, loader, DexFeatureCache.SETTINGS_DEOPT)
    private val reloadGate = HotReloadGate { context.hookError("settings.retire", it) }
    private val retired get() = reloadGate.isRetired
    @Volatile var types = initial
        private set

    private val cache = DexFeatureCache(context, DexFeatureCache.SETTINGS) {
        if (!retired) context.reportSettings("startup_error")
    }
    private lateinit var symbols: SettingsSymbols
    private val skipped = mutableMapOf<String, String>()

    init {
        reloadGate.addRetireAction {
            synchronized(this) {
                cache.retire()
                autoDeoptimizer.retire()
            }
        }
    }

    private fun skip(stage: String, reason: String) {
        if (synchronized(skipped) { skipped.put(stage, reason) != reason }) {
            context.diagnostic("settings_skip", "$stage $reason", "W")
        }
    }

    private fun resumed(stage: String) {
        synchronized(skipped) { skipped.remove(stage) }
    }

    fun tryRetire(save: () -> Unit): Boolean = reloadGate.tryRetire(save)

    fun install(
        onReady: () -> Unit, onFinished: (matched: Boolean) -> Unit = {}, onCleanup: () -> Unit = {},
    ) {
        if (SettingsSymbols.hasLegacyRadioDialog(loader)) {
            // 固定の選択番号に一覧用の値を渡すと別のコーデックが保存されるため拡張しない。
            try {
                context.diagnostic("settings_controller", "legacy_radio_dialog")
                onFinished(false)
            } finally {
                onCleanup()
            }
            return
        }
        cache.resolve(
            restore = { SettingsSymbols(loader, it.toMutableMap()) },
            standard = { SettingsSymbols.standard(loader) },
            scan = { SettingsSymbols.scan(loader, it) },
            onFinished = onFinished,
            onCleanup = onCleanup,
        ) { resolved -> attach(resolved, onReady) }
    }

    @Synchronized private fun attach(resolved: SettingsSymbols, onReady: () -> Unit) {
        if (retired) return
        reloadGate.track()
        symbols = resolved
        context.diagnostic("settings_controller", resolved.controller.name)
        // 両方の選択防止処理が登録できてから一覧の拡張を開始する。
        after(symbols.prepare, "codec.Settings.onPrepareDialogBuilder") { chain, _ ->
            val dialog = chain.thisObject!!
            val enabled = dialogFlags(dialog) ?: return@after
            guardClicks(dialog, chain.args[0]!!, enabled)
        }
        deoptimize("deopt.Settings.onCreateDialog", symbols.create)
        after(symbols.create, "codec.Settings.onCreateDialog") { chain, result ->
            if (!symbols.listFragment.isInstance(chain.thisObject) || !symbols.dialog.isInstance(result)) return@after
            val enabled = dialogFlags(chain.thisObject!!) ?: return@after
            wrapAdapter(result!!, enabled)
        }
        after(symbols.update, "codec.Settings.updateState") { chain, _ ->
            val host = chain.thisObject!!
            if (!symbols.controller.isInstance(host)) return@after
            val pref = symbols.list.get(host) ?: return@after
            if (symbols.isCodecPreference(pref)) updateState(host, pref)
        }
        if (Build.VERSION.SDK_INT >= 35) {
            val resolver = A2dpSymbols(loader)
            val installed = CodecApi35.installAdaptiveFactories(module, resolver, "codec.Settings", ids,
                { id, error -> context.hookError(id, error) }, hookedMethods = hookedMethods, reloadGate = reloadGate,
                lhdcV5Sw = { !retired && types.lhdcV5Sw },
                aptxLlEnabled = { !retired && types.aptxLl }) { !retired && types.adaptive }
            if (installed) resolver.codecTypeCallers().forEach { caller ->
                deoptimize("deopt.Settings.Builder.setCodecType", caller)
            }
        }
        if (retired) return
        autoDeoptimizer.schedule(hookedMethods) { callers ->
            callers.forEach { deoptimize("deopt.auto", it) }
        }
        context.diagnostic("settings_hooks", "count=${ids.size} ${ids.joinToString()}")
        onReady()
    }

    // 同期処理と自動探索が同じ呼び出し元を見つけても、同一世代では一度だけ処理する。
    @Synchronized private fun deoptimize(tag: String, caller: Executable) {
        if (retired || !attemptedDeopt.add(caller)) return
        runCatching { module.deoptimize(caller) }.onFailure { context.hookError(tag, it) }
    }

    private fun after(method: Method, id: String, action: (Chain, Any?) -> Unit) {
        check(!Modifier.isStatic(method.modifiers))
        module.hook(method).setId(id).intercept { chain ->
            reloadGate.invoke(chain) {
                val original = chain.proceed()
                if (!retired) runCatching { action(chain, original) }.onFailure { context.hookError(id, it) }
                original
            }
        }
        hookedMethods.add(method)
        ids.add(id)
    }

    // この Xposed フックは BLUETOOTH_PRIVILEGED を持つ com.android.settings プロセス内で実行される。
    @SuppressLint("MissingPermission")
    private fun updateState(controller: Any, pref: Any) {
        // 純正表示に戻った場合や取得失敗時に、直前の選択可否を流用しない。
        synchronized(flags) { flags.remove(pref) }
        val settings = context.readConfiguration()
        val dialogTypes = settings?.let { DialogCodecTypes.read(it::getBoolean) } ?: DialogCodecTypes()
        types = dialogTypes
        val (adaptive, aptxLl, lhdcV5Sw) = dialogTypes
        if (settings == null) return skip("updateState", "no_settings")
        if (!settings.getBoolean("masterEnabled")) return resumed("updateState")
        val a2dp = symbols.a2dp.get(controller) as? BluetoothA2dp ?: return skip("updateState", "no_a2dp")
        val status = symbols.status.invoke(controller) as BluetoothCodecStatus?
        val stockLhdc = settings.getBoolean("lhdcv5Supported", !lhdcV5Sw && Build.VERSION.SDK_INT >= 37)
        fun option(config: BluetoothCodecConfig) = CodecCompat.option(config, adaptive, aptxLl, lhdcV5Sw, stockLhdc)
        val local = status?.codecsLocalCapabilities.orEmpty().mapNotNull(::option)
        // 接続中の能力一覧から省かれた端末側のコーデックも末尾に補い、重複時は前者を優先する。
        val supported = runCatching { CodecCompat.supported(a2dp) }
            .onFailure { context.hookError("Settings.getSupportedCodecTypes", it) }.getOrDefault(emptyList())
        val selectable = status?.codecsSelectableCapabilities.orEmpty()
            .mapNotNull { option(it)?.first }.toSet()
        val hd = status != null && symbols.hd.invoke(controller) == true
        val ui = symbols.uiContext(pref) ?: context
        // 繁体字中国語（zh-TW / zh-Hant）と簡体字中国語（zh-CN）を区別できるよう言語タグ全体を渡す。
        val language = ui.resources.configuration.locales[0]?.toLanguageTag()
        val plan = SettingsCodecListPolicy.buildPlan(
            localCodecs = (local + supported).filter { (id, _) -> dialogTypes.allows(id, stockLhdc) },
            selectableCodecIds = selectable,
            activeCodec = status?.codecConfig?.let(::option),
            hdAudioEnabled = hd,
            deviceConnected = status != null,
            unsupportedSuffix = SettingsCodecListPolicy.unsupportedSuffix(language),
        )
        if (plan.entries.isEmpty()) return skip("updateState", "empty")
        applyPlan(pref, plan)
        synchronized(flags) { flags[pref] = plan.enabled.toBooleanArray() }
        resumed("updateState")
    }

    private fun applyPlan(pref: Any, plan: CodecDialogPlan) {
        val entries = plan.entries.toTypedArray()
        val values = plan.entryValues.toTypedArray()
        with(symbols) {
            if (setEntries != null) setEntries.invoke(pref, entries)
            else requireNotNull(entriesField).set(pref, entries)
            if (setValues != null) setValues.invoke(pref, values)
            else requireNotNull(valuesField).set(pref, values)
            setValue.invoke(pref, plan.activeValue)
            setSummary.invoke(pref, plan.summary)
            setEnabled.invoke(pref, true)
        }
    }

    private fun dialogFlags(fragment: Any): BooleanArray? {
        fun unavailable(reason: String): BooleanArray? {
            skip("dialogFlags", reason)
            return null
        }
        if (synchronized(flags) { flags.isEmpty() }) return null
        val pref = symbols.getPreference.invoke(fragment) ?: return unavailable("no_preference")
        if (!symbols.isCodecPreference(pref)) return null
        val enabled = synchronized(flags) { flags[pref] } ?: return unavailable("no_flags")
        val values = (symbols.getValues?.invoke(pref) ?: symbols.valuesField?.get(pref)) as? Array<*>
            ?: return unavailable("no_values")
        if (enabled.size != values.size) return unavailable("size=${enabled.size}/${values.size}")
        // 画面回転で復元されたダイアログと現在の一覧の並びが違う場合は介入しない。
        val saved = symbols.savedValues?.get(fragment) as? Array<*>
        if (saved != null && !saved.contentEquals(values)) return unavailable("saved_values_changed")
        resumed("dialogFlags")
        return enabled
    }

    private fun guardClicks(fragment: Any, builder: Any, enabled: BooleanArray) {
        val params = symbols.params.get(builder) ?: return skip("guardClicks", "no_params")
        val items = symbols.items?.get(params) as? Array<*>
        if (items != null && items.size != enabled.size) return skip("guardClicks", "size=${items.size}/${enabled.size}")
        val listener = symbols.listener
        val original = listener.get(params) as? DialogInterface.OnClickListener ?: return skip("guardClicks", "no_listener")
        listener.set(params, DialogInterface.OnClickListener { dialog, which ->
            if (which !in enabled.indices || !enabled[which]) return@OnClickListener
            // 表示中に切断や接続先の変更があった場合も古い選択を渡さない。
            val allowed = runCatching { dialogFlags(fragment)?.getOrNull(which) == true }
                .onFailure { context.hookError("guardClicks", it) }.getOrDefault(false)
            if (allowed) original.onClick(dialog, which)
        })
        resumed("guardClicks")
    }

    private fun wrapAdapter(dialog: Any, enabled: BooleanArray) {
        val alert = symbols.alert.get(dialog) ?: return skip("wrapAdapter", "no_alert")
        val adapter = symbols.adapter
        val original = adapter.get(alert) as? ListAdapter ?: return skip("wrapAdapter", "no_adapter")
        if (original.count != enabled.size) return skip("wrapAdapter", "size=${original.count}/${enabled.size}")
        val list = symbols.listView.get(alert) as? ListView
        val wrapped = CodecAdapter(original, enabled)
        adapter.set(alert, wrapped)
        if (list?.adapter != null) list.adapter = wrapped
        resumed("wrapAdapter")
    }
}

private class CodecAdapter(
    private val original: ListAdapter,
    private val enabled: BooleanArray,
) : BaseAdapter() {
    override fun areAllItemsEnabled() = false
    override fun isEnabled(position: Int) = position in enabled.indices && enabled[position]

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
        original.getView(position, convertView, parent).apply {
            // 純正の行を再利用するため、選択可能な行の不透明度も毎回戻す。
            val selectable = isEnabled(position)
            isEnabled = selectable
            alpha = if (selectable) 1.0f else 0.38f
        }

    override fun getCount() = original.count
    override fun getItem(position: Int): Any? = original.getItem(position)
    override fun getItemId(position: Int) = original.getItemId(position)
    override fun hasStableIds() = original.hasStableIds()
    override fun getItemViewType(position: Int) = original.getItemViewType(position)
    override fun getViewTypeCount() = original.viewTypeCount
    override fun registerDataSetObserver(observer: DataSetObserver) = original.registerDataSetObserver(observer)
    override fun unregisterDataSetObserver(observer: DataSetObserver) = original.unregisterDataSetObserver(observer)
}
