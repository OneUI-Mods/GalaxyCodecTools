package net.ryuya_dev.galaxycodectools

import net.ryuya_dev.galaxycodectools.LicensesActivity.LicenseEntry
import org.junit.Assert.assertEquals
import org.junit.Test

class LicenseEntryTest {
    @Test fun searchMatchesLibrariesAndCreditNotesWithoutReadingBodies() {
        val read = { error("検索時に本文を読み込んでいます") }
        val library = LicenseEntry("org.luckypray:dexkit", "DexKit", "Apache-2.0", "2.3.0", read = read)
        val emily = LicenseEntry("EmilyTsum", "EmilyTsum", "出典", note = "Shizuka / shizuka-galaxy", read = read)
        val luke = LicenseEntry("lukemarshburn", "lukemarshburn", "出典", note = "Shizuka（フォーク）", read = read)
        val entries = listOf(library, emily, luke)
        fun results(term: String) = entries.filter { it.matches(term) }

        assertEquals(entries, results(""))
        assertEquals(listOf(library), results("apache"))
        assertEquals(listOf(library), results("org.luckypray"))
        assertEquals(listOf(library), results("2.3.0"))
        assertEquals(listOf(emily), results("SHIZUKA-GALAXY"))
        assertEquals(listOf(luke), results("LukeMarshburn"))
        assertEquals(listOf(emily, luke), results("shizuka"))
        assertEquals(listOf(emily, luke), results("出典"))
        assertEquals(emptyList<LicenseEntry>(), results("unknown"))
    }
}
