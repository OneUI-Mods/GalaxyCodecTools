package net.ryuya_dev.galaxycodectools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SnapdragonGuardTest {
    @Test fun qualcommOrRadio() {
        assertTrue(isSnapdragonEnvironment("QTI", "", "ganges"))
        assertTrue(isSnapdragonEnvironment(" Qualcomm Technologies, Inc. ", "", ""))
        assertTrue(isSnapdragonEnvironment("", "wcn", "ganges"))
        assertTrue(isSnapdragonEnvironment("qti", "", ""))
    }

    @Test fun otherChipsOverrideRadioHint() {
        for ((vendor, board) in listOf("Samsung" to "exynos", "MediaTek" to "mt6991",
            "Google" to "Tensor", "" to "s5e9945", "" to "gs201", "" to "zuma",
            "Exynos" to "", "" to "mt6983", "" to "tensor")) {
            assertFalse(isSnapdragonEnvironment(vendor, "qcom", board))
        }
    }

    @Test fun missingProperties() {
        assertFalse(isSnapdragonEnvironment("", "", ""))
        assertFalse(isSnapdragonEnvironment("unknown", " ", "ganges"))
    }
}
