package net.ryuya_dev.galaxycodectools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DexFeatureCacheTest {
    @Test fun generationIncludesEveryHostAndModuleInput() {
        val apks = listOf("/split.apk:2:30", "/base.apk:10:20")
        fun key(
            feature: String = "dialog", schema: Int = 1, module: Int = 10, sdk: Int = 37,
            fingerprint: String = "fp", version: Long = 21, updated: Long = 34, specs: List<String> = apks,
        ) = DexFeatureCache.buildKey(feature, schema, module, sdk, fingerprint, version, updated, specs)

        assertEquals("dialog|1|10|37|fp|21|34|/base.apk:10:20,/split.apk:2:30", key())
        assertEquals(key(), key(specs = apks.reversed()))
        for (other in listOf(
            key(feature = "a2dp"), key(schema = 2), key(module = 11), key(sdk = 38),
            key(fingerprint = "other"), key(version = 22), key(updated = 35), key(specs = apks.drop(1)),
            key(specs = apks.drop(1) + "/split.apk:3:30"), key(specs = apks.drop(1) + "/split.apk:2:31"),
            key(specs = apks.drop(1) + "/other.apk:2:30"),
        )) assertNotEquals(key(), other)
    }

    @Test fun roundTripIncludesTimestampAndNegativeResult() {
        val names = mapOf("builder" to "a.b\$c", "field|=" to "値\n|=")
        for (bindings in listOf(names, emptyMap())) {
            val entry = DexFeatureCache.Entry(bindings, 1234567890123L)
            assertEquals(entry, DexFeatureCache.decode(DexFeatureCache.encode(entry)))
        }
    }

    @Test fun malformedOrTruncatedEntriesAreMisses() {
        for (raw in listOf("", "time|0", "-1|0", "1|1|YQ", "1|1|!!|YQ", "1|2|YQ|YQ|YQ|Yg", "2|0|")) {
            assertNull(raw, DexFeatureCache.decode(raw))
        }
    }

    @Test fun replacementRemovesOnlyOlderGenerationsOfSameFeature() {
        val existing = mapOf("a|1" to 1L, "a|2" to 2L, "a|3" to 3L, "ab|1" to 1L)
        assertEquals(listOf("a|1", "a|2"), DexFeatureCache.selectEvictionKeys(existing, "a|3"))
    }

    @Test fun evictOnlyOverflowAfterGenerationCleanup() {
        val full = (1..32).associate { "f$it|1" to it.toLong() }
        assertEquals(emptyList<String>(), DexFeatureCache.selectEvictionKeys(full, "f32|1"))
        assertEquals(listOf("f32|1"), DexFeatureCache.selectEvictionKeys(full, "f32|2"))
        assertEquals(listOf("f1|1"), DexFeatureCache.selectEvictionKeys(full, "new|1"))
        val overflow = full + ("old|1" to 0L) + ("new|0" to 50L)
        assertEquals(listOf("new|0", "old|1", "f1|1"), DexFeatureCache.selectEvictionKeys(overflow, "new|1"))
    }
}
