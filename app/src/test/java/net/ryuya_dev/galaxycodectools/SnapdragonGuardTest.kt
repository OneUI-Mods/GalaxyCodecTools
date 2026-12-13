package net.ryuya_dev.galaxycodectools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SnapdragonGuardTest {
    @Test fun losslessNeedsActiveCompanionAndR22Property() {
        val companion = mapOf(SnapdragonGuard.COMPANION to "1")
        val r22 = "persist.vendor.qcom.bluetooth.aptxadaptiver2_2_support"
        assertFalse(SnapdragonGuard.aptxLosslessR22Active(mapOf(r22 to "true")))
        assertFalse(SnapdragonGuard.aptxLosslessR22Active(companion))
        assertFalse(SnapdragonGuard.aptxLosslessR22Active(companion + (r22 to "false")))
        assertTrue(SnapdragonGuard.aptxLosslessR22Active(companion + (r22 to "true")))
    }

    @Test fun samsungSnapdragonGenerations() {
        for (board in listOf("kalama", "pineapple", "sun", "canoe")) {
            val props = mapOf("ro.soc.manufacturer" to "Qualcomm", "ro.board.platform" to board,
                "ro.hardware" to "qcom", "persist.vendor.qcom.bluetooth.soc" to "wcn")
            assertTrue(board, isSamsungSnapdragon("Samsung", props))
            assertFalse(board, isSamsungSnapdragon("Google", props))
            for (model in listOf("Exynos 2400", "MT6989", "Tensor G3")) {
                assertFalse(model, isSamsungSnapdragon("samsung", props + ("ro.soc.model" to model)))
            }
            assertTrue(board, isSnapdragonEnvironment("Qualcomm", "", board))
            assertTrue(board, isSnapdragonEnvironment("QTI", "wcn", board))
        }
        for (board in listOf("exynos2400", "mt6989", "tensor", "gs201", "s5e9945")) {
            assertFalse(board, isSnapdragonEnvironment("QTI", "wcn", board))
        }
    }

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
