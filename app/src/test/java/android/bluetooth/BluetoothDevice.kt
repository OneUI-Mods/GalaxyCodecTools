package android.bluetooth

// 同じアドレスの別インスタンスを作り、機器の重複排除を検証する。
class BluetoothDevice(val address: String, val name: String? = null, val alias: String? = null)
