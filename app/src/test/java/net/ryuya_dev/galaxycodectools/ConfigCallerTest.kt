package net.ryuya_dev.galaxycodectools

import android.os.Process
import org.junit.Assert.assertEquals
import org.junit.Test

class ConfigCallerTest {
    @Test fun bluetoothReportsRequireBothThePackageAndUid() {
        val app = 12345
        val bt = Process.BLUETOOTH_UID
        val system = Process.SYSTEM_UID
        fun check(uid: Int, caller: String?, read: Boolean, report: Boolean) {
            fun allowed(method: String) = canAccessConfiguration(method, uid, app, caller)
            assertEquals(read, allowed("read"))
            assertEquals(report, allowed("report"))
            assertEquals(false, allowed("unknown"))
        }
        check(app, null, true, true)
        check(bt, "com.android.bluetooth", true, true)
        check(bt, null, false, false)
        check(bt, "com.android.settings", false, false)
        check(system, null, true, false)
        check(system, "android", true, false)
        check(system, "com.android.settings", true, false)
        check(system, "com.android.bluetooth", false, false)
        check(system, "other", false, false)
        check(54321, "com.android.bluetooth", false, false)
        check(54321, "android", false, false)
    }
}
