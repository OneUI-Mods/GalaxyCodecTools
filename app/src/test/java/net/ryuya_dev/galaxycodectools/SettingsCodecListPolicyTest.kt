package net.ryuya_dev.galaxycodectools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SettingsCodecListPolicyTest {
    @Test fun disabledExtensionsAreExcludedWithoutHidingStockCodecs() {
        for (active in listOf(false, true)) {
            val types = DialogCodecTypes(active, active, active)
            assertEquals(active, types.allows(SettingsCodecListPolicy.CODEC_ID_APTX_ADAPTIVE, false))
            assertEquals(active, types.allows(SettingsCodecListPolicy.CODEC_ID_APTX_LL, false))
            assertEquals(active, types.allows(SettingsCodecListPolicy.CODEC_ID_LHDCV5, false))
            assertEquals(true, types.allows(SettingsCodecListPolicy.CODEC_ID_LHDCV5, true))
            assertEquals(true, types.allows(0L, false))
        }
    }

    // コンストラクタの消えた一覧クラスをインターフェースで再現する。
    private interface ListStub
    private class LegacyController {
        fun convertCfgToBtnIndex(type: Int) = type
        fun writeConfigurationValues(index: Int) = Unit
    }
    private class RadioDialog {
        fun getRadioButtonGroupId() = 1
    }

    @Test fun missingOrConstructorlessListStillRequiresAVerifiedRadioDialog() {
        fun detect(list: Class<*>?, controller: Class<*>, dialog: Class<*>?) =
            SettingsSymbols.hasLegacyRadioDialog(object : ClassLoader(javaClass.classLoader) {
                override fun loadClass(name: String) = when (name.substringAfterLast('.')) {
                    "BluetoothCodecListPreferenceController" -> list ?: throw ClassNotFoundException(name)
                    "BluetoothCodecDialogPreferenceController" -> controller
                    "BluetoothCodecDialogPreference" -> dialog ?: throw ClassNotFoundException(name)
                    else -> super.loadClass(name)
                }
            })
        val stub = ListStub::class.java
        val legacy = LegacyController::class.java
        val radio = RadioDialog::class.java
        assertEquals(true, detect(null, legacy, radio))
        assertEquals(false, detect(null, legacy, null))
        assertEquals(false, detect(null, Any::class.java, radio))
        assertEquals(true, detect(stub, legacy, radio))
        assertEquals(false, detect(Any::class.java, legacy, radio))
        assertEquals(false, detect(stub, Any::class.java, radio))
        assertEquals(false, detect(stub, legacy, null))
    }

    @Test fun extendedLc3KeepsItsIdentityWhenAdaptiveAlsoUsesIndexFive() {
        val adaptive = SettingsCodecListPolicy.legacyOption(5)
        assertEquals(adaptive, CodecCompat.adaptiveOption(null))
        assertEquals(adaptive, CodecCompat.adaptiveOption(SettingsCodecListPolicy.CODEC_ID_APTX_ADAPTIVE to "AptX-Adaptive"))
        for (extended in listOf(6L to "LC3", 0x123456L to "Vendor")) {
            assertEquals(extended, CodecCompat.adaptiveOption(extended))
        }
    }

    @Test fun lhdcNameFallbackFollowsTheFirmwareGeneration() {
        for (name in listOf("LHDC V5", "LHDCv5", "lhdc-V5", " LHDC  V5 ")) {
            assertEquals(11, SettingsCodecListPolicy.codecIndex(-1, name, lhdcV5Sw = true))
            assertEquals(7, SettingsCodecListPolicy.codecIndex(-1, name, lhdcV5Sw = false))
        }
        assertEquals(8, SettingsCodecListPolicy.codecIndex(-1, "SSC", lhdcV5Sw = true))
        assertEquals(-1, SettingsCodecListPolicy.codecIndex(-1, "LHDC", lhdcV5Sw = true))
    }

    @Test fun softwareLhdcNeedsConfirmationAndRuntimeReadiness() {
        val flags = setOf("masterEnabled", "unlockLhdcv5Beta", "lhdcv5SwReady")
        for (absent in flags) assertEquals(false, DialogCodecTypes.read((flags - absent)::contains).lhdcV5Sw)
        assertEquals(false, DialogCodecTypes.read((flags + "lhdcv5Supported")::contains).lhdcV5Sw)
        val types = DialogCodecTypes.read(flags::contains)
        assertEquals(DialogCodecTypes(lhdcV5Sw = true), types)
        assertEquals(types, DialogCodecTypes.restore(types.save()))
        assertEquals(false, DialogCodecTypes.restore(booleanArrayOf(true, true)).lhdcV5Sw)
        val option = 327307049727L to "LHDC V5"
        assertEquals(option, SettingsCodecListPolicy.legacyOption(11))
        assertEquals(11, SettingsCodecListPolicy.codecIndex(option.first, option.second, true))
        assertEquals(7, SettingsCodecListPolicy.codecIndex(option.first, option.second, false))
        val plan = SettingsCodecListPolicy.buildPlan(listOf(option, option), setOf(option.first), option,
            true, true, "(Unsupported)")
        assertEquals(listOf(true), plan.enabled)
        assertEquals("327307049727", plan.activeValue)
        assertEquals(listOf("LHDC V5"), plan.entries)
    }

    private val standard = listOf(
        0L to "SBC", 2L to "AAC", 16797695L to "aptX", 604035071L to "aptX HD",
        2852204031L to "LDAC", 327307049727L to "LHDC v5", 16834815L to "Opus", 99L to "SSC",
    )
    private val allIds = standard.map { it.first }.toSet()

    private fun plan(
        local: List<Pair<Long, String>> = standard.reversed(),
        selectable: Set<Long> = allIds,
        active: Pair<Long, String>? = 2L to "AAC",
        hd: Boolean = true,
        connected: Boolean = true,
        suffix: String = "（非対応）",
    ) = SettingsCodecListPolicy.buildPlan(local, selectable, active, hd, connected, suffix)

    @Test fun unsupportedSuffixUsesSettingsLanguageAndFallsBackToEnglish() {
        val cases = listOf(
            "ja" to "（非対応）",
            "ja-JP" to "（非対応）",
            "zh" to "（不支持）",
            "zh-CN" to "（不支持）",
            "zh-Hans" to "（不支持）",
            "zh-TW" to "（不支援）",
            "zh-Hant" to "（不支援）",
            "zh-Hant-TW" to "（不支援）",
            "zh-HK" to "（不支援）",
            "zh_TW" to "（不支援）",
            "ko" to "(미지원)",
            "ko-KR" to "(미지원)",
            "ru" to "(Не поддерживается)",
            "ru-RU" to "(Не поддерживается)",
            "pt" to "(Não compatível)",
            "pt-BR" to "(Não compatível)",
            "in" to "(Tidak didukung)",
            "id" to "(Tidak didukung)",
            "id-ID" to "(Tidak didukung)",
            "tr" to "(Desteklenmiyor)",
            "tr-TR" to "(Desteklenmiyor)",
            "es" to "(No compatible)",
            "es-ES" to "(No compatible)",
            "en" to "(Unsupported)",
            "fr" to "(Unsupported)",
            "" to "(Unsupported)",
            null to "(Unsupported)",
        )
        for ((language, expected) in cases) {
            val suffix = SettingsCodecListPolicy.unsupportedSuffix(language)
            assertEquals("language=$language", expected, suffix)
            val result = plan(selectable = setOf(0L), suffix = suffix)
            assertEquals("SBC", result.entries[0])
            assertEquals("AAC $expected", result.entries[1])
            assertEquals("AAC", plan(connected = false, suffix = suffix).entries[1])
        }
    }

    @Test fun aptxLlHasItsOwnIdBetweenClassicAndHd() {
        val option = 33557247L to "aptX LL"
        assertEquals(option.first, SettingsCodecListPolicy.CODEC_ID_APTX_LL)
        assertEquals(option, SettingsCodecListPolicy.legacyOption(10))
        assertEquals(10, SettingsCodecListPolicy.codecIndex(option.first, ""))
        for (name in listOf("AptX-LL", "aptxll", "aptX LL", "aptX Low Latency"))
            assertEquals(10, SettingsCodecListPolicy.codecIndex(-1, name))
        val result = plan(standard + option, allIds + option.first, option)
        assertEquals(listOf("aptX", "aptX LL", "aptX HD"), result.entries.subList(2, 5))
        assertEquals("33557247", result.activeValue)
        assertEquals("aptX LL", result.summary)
        assertEquals(true, result.enabled[3])
        assertEquals(false, plan(standard + option).enabled[3])
    }

    @Test fun android14LegacyMapping() {
        val expected = mapOf(0 to (0L to "SBC"), 1 to (2L to "AAC"), 2 to (16797695L to "aptX"),
            3 to (604035071L to "aptX HD"), 4 to (2852204031L to "LDAC"), 6 to (16834815L to "Opus"),
            7 to (327307049727L to "LHDCv5"), 8 to (4345329151L to "SSC"))
        for ((type, option) in expected) {
            assertEquals(option, SettingsCodecListPolicy.legacyOption(type))
            assertEquals(type, SettingsCodecListPolicy.codecIndex(option.first, option.second))
        }
        for (type in listOf(-1, 9, 22)) assertNull(SettingsCodecListPolicy.legacyOption(type))
        assertEquals(4, SettingsCodecListPolicy.codecIndex(-1442763265L, "LDAC"))
        assertEquals(9, SettingsCodecListPolicy.codecIndex(4345329151L, "SSC UHQ"))
    }

    @Test fun dialogTypesAreReadyBeforeFirstUpdateAfterReload() {
        val all = setOf("masterEnabled", "unlockAptxAdaptive", "adaptiveReady", "unlockAptxLl", "aptxLlReady")
        for (disabled in all + "none") {
            val enabled = all - disabled
            val current = DialogCodecTypes.read(enabled::contains)
            assertEquals(disabled !in setOf("masterEnabled", "unlockAptxAdaptive", "adaptiveReady"), current.adaptive)
            assertEquals(disabled !in setOf("masterEnabled", "unlockAptxLl", "aptxLlReady"), current.aptxLl)
            assertEquals(current, DialogCodecTypes.restore(current.save()))
        }
        assertEquals(DialogCodecTypes(), DialogCodecTypes.restore(null))
    }

    @Test fun standardOrder() {
        val plan = plan()
        assertEquals(standard.map { it.second }, plan.entries)
        assertEquals(standard.map { it.first.toString() }, plan.entryValues)
        assertEquals(List(8) { true }, plan.enabled)
    }

    @Test fun m08OnlySupportsSbcAacAndOpus() {
        val plan = plan(selectable = setOf(0L, 2L, 16834815L), active = 2L to "AAC (LC)")
        assertEquals(listOf(true, true, false, false, false, false, true, false), plan.enabled)
        assertEquals(listOf(
            "SBC", "AAC", "aptX （非対応）", "aptX HD （非対応）", "LDAC （非対応）",
            "LHDC v5 （非対応）", "Opus", "SSC （非対応）",
        ), plan.entries)
        assertEquals("2", plan.activeValue)
        assertEquals("AAC (LC)", plan.summary)
    }

    @Test fun hdAudioOffStillRequiresReceiverSupportForSbc() {
        val plan = plan(hd = false, active = 0L to "SBC", suffix = "(Unsupported)")
        assertEquals(List(8) { it == 0 }, plan.enabled)
        assertEquals("AAC (Unsupported)", plan.entries[1])
        assertEquals(List(8) { false }, plan(hd = false, selectable = setOf(2L)).enabled)
    }

    @Test fun disconnectedIgnoresStaleSelectionAndCapabilities() {
        val plan = plan(connected = false)
        assertEquals(standard.map { it.second }, plan.entries)
        assertEquals(List(8) { false }, plan.enabled)
        assertNull(plan.activeValue)
        assertNull(plan.summary)
    }

    @Test fun duplicateIdsKeepFirstName() {
        val plan = plan(local = standard + standard + (2L to "別名"))
        assertEquals(standard.map { it.second }, plan.entries)
        assertEquals(8, plan.entryValues.distinct().size)
        assertEquals(8, plan.enabled.size)
    }

    @Test fun signedLdacAndSamsungNamesPrecedeUnknownIds() {
        for (name in listOf("Samsung Scalable Codec", "Samsung Seamless Codec", "SSC UHQ")) {
            val local = listOf(31L to "Z", 99L to name, 16834815L to "Opus", -1442763265L to "LDAC", 3L to "A")
            val plan = plan(local = local, suffix = "")
            assertEquals(listOf("LDAC", "Opus", name, "A", "Z"), plan.entries)
            assertEquals(listOf("-1442763265", "16834815", "99", "3", "31"), plan.entryValues)
            assertNull(plan.activeValue)
            assertNull(plan.summary)
        }
    }

    @Test fun adaptiveUsesUnsignedIdImmediatelyAfterHd() {
        val adaptive = 2902513663L to "aptX Adaptive"
        assertEquals(adaptive, SettingsCodecListPolicy.legacyOption(5))
        assertEquals(5, SettingsCodecListPolicy.codecIndex(adaptive.first, "vendor"))
        for (name in listOf("AptX-Adaptive", "APTXADAPTIVE", "aptX Adaptive"))
            assertEquals(5, SettingsCodecListPolicy.codecIndex(-1, name))
        val plan = plan(standard + adaptive, allIds + adaptive.first, adaptive)
        assertEquals("aptX Adaptive", plan.entries[4])
        assertEquals("2902513663", plan.entryValues[4])
        assertEquals("2902513663", plan.activeValue)
        assertEquals(true, plan.enabled[4])
        assertEquals(false, plan(standard + adaptive).enabled[4])
    }

    @Test fun ldacMatchesBothRepresentationsAndReturnsFirstLocalIdIntact() {
        val signed = -1442763265L
        val unsigned = 2852204031L
        val lhdc = 327307049727L
        val distinct = unsigned + (1L shl 32)
        for ((local, remote) in listOf(signed to unsigned, unsigned to signed)) {
            val result = plan(listOf(local to "LDAC", remote to "別名", lhdc to "LHDC", distinct to "別形式"),
                setOf(remote, lhdc), remote to "LDAC")
            assertEquals(listOf(local, lhdc, distinct).map { it.toString() }, result.entryValues)
            assertEquals(listOf(true, true, false), result.enabled)
            assertEquals(local.toString(), result.activeValue)
            assertEquals("LDAC", result.summary)
        }
        assertEquals(-1L, SettingsCodecListPolicy.comparisonId(-1L))
        assertEquals(lhdc, SettingsCodecListPolicy.comparisonId(lhdc))
    }
}
