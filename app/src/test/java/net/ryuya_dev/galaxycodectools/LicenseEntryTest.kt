package net.ryuya_dev.galaxycodectools

import net.ryuya_dev.galaxycodectools.LicensesActivity.LicenseEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LicenseEntryTest {
    @Test fun aospEncoderHasSearchableAttributionAndFullLicense() {
        val entry = licenseCatalog("") { File("src/main/assets", it).readText() }.single { it.matches("lhdcv5") }
        assertEquals("AOSP LHDC v5 Encoder (Rust)", entry.title)
        assertEquals("Apache License 2.0", entry.license)
        assertTrue(entry.matches("android open source project") && entry.matches("Rust"))
        assertTrue(entry.read().contains("Copyright (C) 2025 The Android Open Source Project"))
        assertTrue(entry.read().contains("END OF TERMS AND CONDITIONS"))
        assertTrue(File("src/main/cpp/third_party/lhdcv5/NOTICE").readText().contains(entry.note))
    }

    @Test fun kissFftNoticeIsIncludedVerbatim() {
        val fft = licenseCatalog("") { File("src/main/assets", it).readText() }.single { it.matches("Borgerding") }
        assertEquals("BSD-3-Clause", fft.license)
        val source = File("src/main/cpp/third_party/lhdcv5/src/kiss_fft.rs").readText()
        assertEquals(source.substringAfter("/*").substringBefore("*/").trim(), fft.read().trim())
    }

    @Test fun searchMatchesLibrariesAndCreditNotesWithoutReadingBodies() {
        val read = { error("検索時に本文を読み込んでいます") }
        val library = licenseCatalog("") { read() }.single { it.id == "org.luckypray:dexkit" }
        val emily = LicenseEntry("EmilyTsum", "EmilyTsum", "出典", note = "Shizuka / shizuka-galaxy", read = read)
        val luke = LicenseEntry("lukemarshburn", "lukemarshburn", "出典", note = "Shizuka（フォーク）", read = read)
        val entries = listOf(library, emily, luke)
        fun results(term: String) = entries.filter { it.matches(term) }

        assertEquals(entries, results(""))
        assertEquals("LGPL-3.0 / Apache-2.0", library.license)
        assertEquals(listOf(library), results("LGPL-3.0 / Apache-2.0"))
        assertEquals(listOf(library), results("lgpl"))
        assertEquals(listOf(library), results("apache"))
        assertEquals(listOf(library), results("org.luckypray"))
        assertEquals(listOf(library), results("2.3.1"))
        assertEquals(listOf(emily), results("SHIZUKA-GALAXY"))
        assertEquals(listOf(luke), results("LukeMarshburn"))
        assertEquals(listOf(emily, luke), results("shizuka"))
        assertEquals(listOf(emily, luke), results("出典"))
        assertEquals(emptyList<LicenseEntry>(), results("unknown"))
    }

    @Test fun dexKitAssetContainsLgplGplAndApacheLicenses() {
        val asset = File("src/main/assets/dexkit.txt")
        assertTrue(asset.absolutePath, asset.isFile)
        val dexKit = licenseCatalog("") { name ->
            assertEquals(asset.name, name)
            asset.readText()
        }.single { it.id == "org.luckypray:dexkit" }

        val body = dexKit.read()
        assertTrue(body.contains("GNU LESSER GENERAL PUBLIC LICENSE"))
        assertTrue(body.contains("GNU GENERAL PUBLIC LICENSE"))
        assertTrue(body.contains("Apache License"))
    }

    @Test fun flatBuffersUsesApacheLicense() {
        val flatBuffers = licenseCatalog("") { it }.single { it.id == "com.google.flatbuffers:flatbuffers-java" }
        assertEquals("FlatBuffers", flatBuffers.title)
        assertEquals("23.5.26", flatBuffers.version)
        assertEquals("Apache-2.0", flatBuffers.license)
        assertEquals("apache.txt", flatBuffers.read())
    }

    @Test fun xposedRuntimeKitListsVersionAndMitLicense() {
        val kit = licenseCatalog("") { it }.single { it.id == "dev.ryuya.xposedkit:xposed-runtime-kit" }
        assertEquals("0.2.3", kit.version)
        assertEquals("MIT", kit.license)
        assertEquals("xposed-runtime-kit.txt", kit.read())
    }
}
