package net.ryuya_dev.galaxycodectools

import android.app.Dialog
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothCodecStatus
import android.content.Context
import android.content.DialogInterface
import android.os.Bundle
import android.widget.ListAdapter
import android.widget.ListView
import org.luckypray.dexkit.DexKitBridge
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

internal const val CODEC_KEY = "bluetooth_audio_codec_settings_list"
private val codecKeys = setOf(CODEC_KEY, "bluetooth_select_a2dp_codec")
private const val LEGACY_CONTROLLER = "com.android.settings.development.bluetooth.BluetoothCodecDialogPreferenceController"
private const val CONTROLLER = "com.android.settings.development.bluetooth.BluetoothCodecListPreferenceController"
private const val PREFERENCE = "androidx.preference."
private const val ALERT = "androidx.appcompat.app.AlertDialog"

private fun Class<*>.hierarchy() = generateSequence<Class<*>>(this) { it.superclass }
    .takeWhile { it != Any::class.java }

private fun Class<*>.instanceFields() = hierarchy().flatMap { it.declaredFields.asSequence() }
    .filterNot { Modifier.isStatic(it.modifiers) }

private fun Class<*>.instanceMethods() = hierarchy().flatMap { it.declaredMethods.asSequence() }
    .filterNot { Modifier.isStatic(it.modifiers) || Modifier.isAbstract(it.modifiers) || it.isBridge }

private fun Method.takes(vararg types: Class<*>) = parameterTypes.contentEquals(types)

/** 標準名・保存名・探索結果に同じ型検査を適用する。探索時だけ名前を収集し、再接続時に引き直す。 */
internal class SettingsSymbols(
    private val loader: ClassLoader,
    private val names: MutableMap<String, String>,
    private val dex: DexKitBridge? = null,
) {
    private fun load(name: String) = runCatching { loader.loadClass(name) }.getOrNull()

    private fun type(default: String, search: (DexKitBridge) -> Class<*>): Class<*> {
        val selected = load(names[default] ?: default) ?: search(requireNotNull(dex) { default })
        names[default] = selected.name
        return selected
    }

    private fun method(
        owner: Class<*>, name: String, caller: Method? = null, matches: (Method) -> Boolean,
    ): Method {
        val expected = names[name] ?: name
        val declaring = names["$name.owner"]
        val methods = owner.instanceMethods().filter {
            (declaring == null || it.declaringClass.name == declaring) && matches(it)
        }
        val selected = methods.firstOrNull { it.name == expected } ?: run {
            val bridge = requireNotNull(dex) { name }
            // 短い同名メソッドを混同しないように、呼び出し先のクラスと引数型も照合する。
            val calls = caller?.let { bridge.getMethodData(it)?.invokes }.orEmpty()
            val candidates = methods.toList()
            candidates.filter { candidate ->
                calls.any { call ->
                    call.name == candidate.name && call.paramCount == candidate.parameterCount &&
                        runCatching { call.getMethodInstance(loader) }.getOrNull() == candidate
                }
            }.singleOrNull() ?: candidates.single()
        }
        names[name] = selected.name
        names["$name.owner"] = selected.declaringClass.name
        return selected.apply { isAccessible = true }
    }

    private fun field(
        owner: Class<*>, name: String, from: Method? = null, matches: (Class<*>) -> Boolean,
    ): Field {
        val expected = names[name] ?: name
        val declaring = names["$name.owner"]
        val fields = owner.instanceFields().filter { declaring == null || it.declaringClass.name == declaring }
        val selected = fields.firstOrNull { it.name == expected && matches(it.type) } ?: run {
            val candidates = fields.filter { matches(it.type) }.toList()
            candidates.singleOrNull() ?: run {
                val method = requireNotNull(dex?.getMethodData(requireNotNull(from))) { name }
                // AlertParams には各ボタン用のリスナーもあるため、一覧の構築経路だけをたどる。
                val setters = if (name == "mOnClickListener") {
                    method.invokes.filter { it.declaredClassName == builder.name && it.name != "<init>" }
                } else emptyList()
                val references = (listOf(method) + setters).flatMap { it.usingFields }
                candidates.single { candidate ->
                    references.any { it.field.declaredClassName == candidate.declaringClass.name &&
                        it.field.name == candidate.name }
                }
            }
        }
        names[name] = selected.name
        names["$name.owner"] = selected.declaringClass.name
        return selected.apply { isAccessible = true }
    }

    val controller = requireNotNull(load(names[CONTROLLER] ?: CONTROLLER))
    val a2dp = field(controller, "mBluetoothA2dp") { it == BluetoothA2dp::class.java }
    private val preference = type(PREFERENCE + "Preference") {
        // 引数型と一覧の格納先の両方が一致する Preference 基底を探す。
        controller.declaredMethods.filter { it.returnType == Void.TYPE && it.parameterCount == 1 }
            .map { it.parameterTypes[0] }.distinct().filter { param ->
                !param.name.startsWith("java.") && !param.name.startsWith("android.") &&
                    param.instanceFields().any { it.type == Context::class.java } &&
                    controller.instanceFields().any { param.isAssignableFrom(it.type) }
            }.single()
    }
    val update = method(controller, "updateState") {
        it.takes(preference) && it.returnType == Void.TYPE &&
            (it.declaringClass == controller || it.name == "updateState")
    }
    val status = method(controller, "getBluetoothCodecStatus", update) {
        it.parameterCount == 0 && it.returnType == BluetoothCodecStatus::class.java
    }
    val hd = method(controller, "isHDAudioEnabled", update) {
        it.parameterCount == 0 && it.returnType == java.lang.Boolean.TYPE
    }
    private val listPreference = type(PREFERENCE + "ListPreference") { bridge ->
        fun isList(candidate: Class<*>) = preference.isAssignableFrom(candidate) &&
            candidate.instanceFields().count { it.type == Array<CharSequence>::class.java } >= 2
        controller.instanceFields().map { it.type }.filter(::isList).distinct().singleOrNull()
            ?: bridge.findClass { matcher { usingStrings("ListPreference") } }
                .mapNotNull { load(it.name) }.filter(::isList).single()
    }
    val list = field(controller, "mListPreference", update) { listPreference.isAssignableFrom(it) || it == preference }

    // R8 がアクセサを消した場合は格納先を使う。同型の配列は値の検索処理で区別する。
    private val arrayType = Array<CharSequence>::class.java
    private fun arrayAccessor(name: String, setter: Boolean): Method? =
        listPreference.instanceMethods().firstOrNull {
            it.name == name && (if (setter) it.takes(arrayType) && it.returnType == Void.TYPE
                else it.takes() && it.returnType == arrayType)
        }?.apply { isAccessible = true }

    val setEntries = arrayAccessor("setEntries", true)
    val setValues = arrayAccessor("setEntryValues", true)
    val getValues = arrayAccessor("getEntryValues", false)
    val valuesField = if (setValues != null && getValues != null && setEntries != null) null else {
        val index = listPreference.instanceMethods().firstOrNull {
            it.declaringClass == listPreference && it.takes(String::class.java) && it.returnType == Integer.TYPE
        }
        field(listPreference, "mEntryValues", index) { it == arrayType }
    }
    val entriesField = if (setEntries != null) null else {
        val arrays = listPreference.instanceFields().filter { it.type == arrayType && it != valuesField }
        arrays.single().apply { isAccessible = true }
    }

    private fun setter(name: String, arg: Class<*>) = method(listPreference, name, update) {
        it.takes(arg) && it.returnType == Void.TYPE
    }
    val setValue = setter("setValue", String::class.java)
    val setSummary = setter("setSummary", CharSequence::class.java)
    val setEnabled = setter("setEnabled", java.lang.Boolean.TYPE)

    private val contextGetter = preference.instanceMethods().firstOrNull {
        it.name == "getContext" && it.takes() && it.returnType == Context::class.java
    }?.apply { isAccessible = true }
    private val contextField = preference.instanceFields().filter { it.type == Context::class.java }
        .singleOrNull()?.apply { isAccessible = true }

    fun uiContext(pref: Any) = (contextGetter?.invoke(pref) ?: contextField?.get(pref)) as? Context

    private val keyGetter = preference.instanceMethods().firstOrNull {
        it.name == "getKey" && it.takes() && it.returnType == String::class.java
    }?.apply { isAccessible = true }
    private val keys = preference.instanceFields().filter { it.type == String::class.java }
        .map { it.apply { isAccessible = true } }.toList()
    fun isCodecPreference(pref: Any): Boolean {
        if (!listPreference.isInstance(pref)) return false
        if (keyGetter != null) return (keyGetter.invoke(pref) as? String) in codecKeys
        val key = keys.firstOrNull { it.name == "mKey" }
        return if (key != null) (key.get(pref) as? String) in codecKeys
            else keys.any { (it.get(pref) as? String) in codecKeys }
    }

    val listFragment = type(PREFERENCE + "ListPreferenceDialogFragmentCompat") { bridge ->
        bridge.findClass { matcher { usingStrings("ListPreferenceDialogFragment.index") } }
            .mapNotNull { load(it.name) }.singleOrNull()
            ?: bridge.findClass { matcher { usingStrings("ListPreference requires an entries array") } }
                .mapNotNull { load(it.name) }.single()
    }
    val savedValues = listFragment.instanceFields().firstOrNull {
        it.name == "mEntryValues" && it.type == arrayType
    }?.apply { isAccessible = true }

    private val fragment = type(PREFERENCE + "PreferenceDialogFragmentCompat") {
        requireNotNull(listFragment.superclass)
    }
    val create = method(fragment, "onCreateDialog") {
        it.declaringClass == fragment && Dialog::class.java.isAssignableFrom(it.returnType) &&
            (it.takes(Bundle::class.java) || it.takes())
    }
    val getPreference = method(fragment, "getPreference", create) {
        it.parameterCount == 0 && preference.isAssignableFrom(it.returnType)
    }

    private fun isParams(candidate: Class<*>) = candidate.instanceFields().any {
        it.type == DialogInterface.OnClickListener::class.java
    }
    private val builder: Class<*> = type(ALERT + "\$Builder") {
        listFragment.declaredMethods.filter { it.returnType == Void.TYPE && it.parameterCount == 1 }
            .map { it.parameterTypes[0] }.distinct().filter { candidate ->
                candidate.instanceFields().any { isParams(it.type) }
            }.single()
    }
    val prepare = method(listFragment, "onPrepareDialogBuilder", create) {
        it.declaringClass == listFragment && it.returnType == Void.TYPE && it.takes(builder)
    }
    val params = field(builder, "P", matches = ::isParams)
    val listener = field(params.type, "mOnClickListener", prepare) { it == DialogInterface.OnClickListener::class.java }

    val items = params.type.instanceFields().filter { it.type == arrayType }.toList().let { fields ->
        fields.firstOrNull { it.name == "mItems" } ?: fields.singleOrNull()
    }?.apply { isAccessible = true }

    private fun isController(candidate: Class<*>) = candidate.instanceFields().any {
        it.type == ListAdapter::class.java
    } && candidate.instanceFields().any { ListView::class.java.isAssignableFrom(it.type) }

    val dialog = type(ALERT) { bridge ->
        // 最適化で内部クラス名が失われても、ビルダーとダイアログ生成処理の戻り値から追跡する。
        val calls = bridge.getMethodData(create)?.invokes.orEmpty()
        val results = builder.declaredMethods.map { it.returnType } + calls.mapNotNull { load(it.returnTypeName) }
        results.distinct().filter { candidate ->
            Dialog::class.java.isAssignableFrom(candidate) && candidate.instanceFields().any { isController(it.type) }
        }.single()
    }
    val alert = field(dialog, "mAlert", matches = ::isController)
    val adapter = field(alert.type, "mAdapter") { it == ListAdapter::class.java }
    val listView = field(alert.type, "mListView") { ListView::class.java.isAssignableFrom(it) }

    init {
        check(preference.isAssignableFrom(listPreference) && fragment.isAssignableFrom(listFragment))
        check(Dialog::class.java.isAssignableFrom(dialog))
    }

    companion object {
        // One UI 7 の一覧側にはコンストラクタがなく、実体は固定のラジオボタンを使う。
        // 旧クラスが併存するだけの端末や、構成を確認できない版では通常の探索を続ける。
        fun hasLegacyRadioDialog(loader: ClassLoader): Boolean = runCatching {
            val hasList = runCatching {
                loader.loadClass(CONTROLLER).declaredConstructors.isNotEmpty()
            }.getOrDefault(false)
            if (hasList) return false
            val controller = loader.loadClass(LEGACY_CONTROLLER)
            val dialog = loader.loadClass("com.android.settings.development.bluetooth.BluetoothCodecDialogPreference")
            controller.getDeclaredMethod("convertCfgToBtnIndex", Integer.TYPE).returnType == Integer.TYPE &&
                controller.getDeclaredMethod("writeConfigurationValues", Integer.TYPE).returnType == Void.TYPE &&
                dialog.getDeclaredMethod("getRadioButtonGroupId").returnType == Integer.TYPE
        }.getOrDefault(false)

        private val controllers = if (android.os.Build.VERSION.SDK_INT >= 35)
            listOf(CONTROLLER, LEGACY_CONTROLLER) else listOf(LEGACY_CONTROLLER, CONTROLLER)

        fun standard(loader: ClassLoader) = controllers.firstNotNullOfOrNull { name ->
            runCatching { SettingsSymbols(loader, mutableMapOf(CONTROLLER to name)) }.getOrNull()
        }

        fun scan(loader: ClassLoader, bridge: DexKitBridge): Map<String, String> {
            fun resolve(name: String): Map<String, String>? {
                val names = mutableMapOf(CONTROLLER to name)
                return try {
                    SettingsSymbols(loader, names, bridge)
                    names
                } catch (_: NoSuchElementException) {
                    null
                } catch (_: IllegalArgumentException) {
                    null
                }
            }
            // 標準名が残っていてもメンバーが異なる場合は文字列から再探索する。
            controllers.firstNotNullOfOrNull(::resolve)?.let { return it }
            val candidates = codecKeys.flatMap { key ->
                bridge.findClass { matcher { usingStrings(key) } }.map { it.name }
            }.distinct().filter { name ->
                runCatching {
                    loader.loadClass(name).instanceFields().any { it.type == BluetoothA2dp::class.java }
                }.getOrDefault(false)
            }
            return candidates.mapNotNull(::resolve).singleOrNull().orEmpty()
        }
    }
}
