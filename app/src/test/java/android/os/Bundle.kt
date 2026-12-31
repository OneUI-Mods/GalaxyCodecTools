package android.os

// ローカルの単体テストでは Android SDK のスタブに値を保存できないため、報告に使う型だけを扱う。
class Bundle {
    private val values = mutableMapOf<String, Any?>()

    fun putBundle(key: String, value: Bundle?) { values[key] = value }
    fun getBundle(key: String) = values[key] as? Bundle
    fun putString(key: String, value: String?) { values[key] = value }
    fun putBoolean(key: String, value: Boolean) { values[key] = value }
    fun putInt(key: String, value: Int) { values[key] = value }
    fun putLong(key: String, value: Long) { values[key] = value }
    fun putIntArray(key: String, value: IntArray?) { values[key] = value }
    fun putLongArray(key: String, value: LongArray?) { values[key] = value }
    fun getIntArray(key: String) = values[key] as? IntArray
    fun getLongArray(key: String) = values[key] as? LongArray
    fun getString(key: String) = values[key] as? String
    @JvmOverloads fun getBoolean(key: String, default: Boolean = false) = values[key] as? Boolean ?: default
    @JvmOverloads fun getInt(key: String, default: Int = 0) = values[key] as? Int ?: default
    @JvmOverloads fun getLong(key: String, default: Long = 0L) = values[key] as? Long ?: default
    fun containsKey(key: String) = values.containsKey(key)
    fun remove(key: String) { values.remove(key) }
}
