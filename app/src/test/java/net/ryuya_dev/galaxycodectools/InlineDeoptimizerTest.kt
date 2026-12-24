package net.ryuya_dev.galaxycodectools

import dev.ryuya.xposedkit.InlineDeoptimizer as KitInlineDeoptimizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Method
import java.util.function.Supplier

// xposed-runtime-kit の探索関数は internal のため、模擬グラフを渡すテストからだけ参照する。
@Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
private fun <T : Any> InlineDeoptimizer.Companion.collectCallers(
    targetDescriptors: Set<String>, maxCallers: Int,
    direct: (String) -> Iterable<T>, descriptor: (T) -> String?, transitive: (T) -> Iterable<T>,
): List<String> = KitInlineDeoptimizer.collectCallers(targetDescriptors, maxCallers, direct, descriptor, transitive)

class InlineDeoptimizerTest {
    private class Signatures {
        fun primitives(z: Boolean, b: Byte, c: Char, s: Short, i: Int, j: Long, f: Float, d: Double) = Unit
        fun arrays(text: String, one: IntArray, two: Array<LongArray>, nested: Array<Array<Signatures>>) =
            arrayOf(this)
        fun count() = 1
    }

    private val owner = "Lnet/ryuya_dev/galaxycodectools/InlineDeoptimizerTest\$Signatures;"
    private val constructor = "$owner-><init>()V"
    private val count = "$owner->count()I"

    @Test fun describesAllPrimitivesAndVoid() {
        val method = Signatures::class.java.declaredMethods.single { it.name == "primitives" }
        assertEquals("$owner->primitives(ZBCSIJFD)V", InlineDeoptimizer.methodDescriptor(method))
        assertEquals(count, InlineDeoptimizer.methodDescriptor(Signatures::class.java.getDeclaredMethod("count")))
    }

    @Test fun describesNestedReferencesAndArrayDimensions() {
        val method = Signatures::class.java.declaredMethods.single { it.name == "arrays" }
        val expected = "$owner->arrays(Ljava/lang/String;[I[[J[[$owner)[$owner"
        assertEquals(expected, InlineDeoptimizer.methodDescriptor(method))
        assertEquals(listOf(expected), InlineDeoptimizer.decodeCallers(mapOf("sig" to "s", "0" to expected), "s"))
    }

    private interface Root {
        fun lookup(id: Int): Any
        fun lookup(id: String): Any
    }
    private interface Left : Root {
        override fun lookup(id: Int): Any
    }
    private interface Right : Root {
        override fun lookup(id: Int): Any
    }
    private abstract class Base : Left {
        abstract override fun lookup(id: Int): Any
    }
    private abstract class Parent : Base() {
        abstract override fun lookup(id: Int): Any
    }
    private class Child : Parent(), Right {
        override fun lookup(id: Int) = id.toString()
        override fun lookup(id: String) = id
    }

    @Test fun expandsSuperclassAndInterfaceDiamondWithoutOtherOverloads() {
        val child = Child::class.java.getDeclaredMethod("lookup", Integer.TYPE)
        val expected = setOf(Child::class.java, Parent::class.java, Base::class.java,
            Left::class.java, Right::class.java, Root::class.java).map { type ->
            InlineDeoptimizer.methodDescriptor(type.getDeclaredMethod("lookup", Integer.TYPE))
        }.toSet()
        val actual = InlineDeoptimizer.expandTargetDescriptors(listOf(child, child))
        assertEquals(expected, actual)
        assertTrue(actual.any { it.endsWith("->lookup(I)Ljava/lang/String;") })
        assertTrue(actual.any { it.endsWith("->lookup(I)Ljava/lang/Object;") })
    }

    @Test fun hashesSortedUniqueTargetsAndInvalidatesChangedTargets() {
        assertEquals("e3b0c44298fc1c14", InlineDeoptimizer.signatureDigest(emptyList()))
        val signature = InlineDeoptimizer.signatureDigest(listOf(count, constructor))
        assertEquals(signature, InlineDeoptimizer.signatureDigest(listOf(constructor, count, count)))
        assertNotEquals(signature, InlineDeoptimizer.signatureDigest(listOf(count)))
    }

    @Test fun chunksRoundTripThroughFeatureCacheAtTheCallerLimit() {
        val callers = List(512) { "$owner->invoke$it()V" }
        val chunks = InlineDeoptimizer.encodeCallers("s", callers)
        assertEquals(27, chunks.size)
        assertEquals("s", chunks["sig"])
        assertEquals(callers.take(20).joinToString("\n"), chunks["0"])
        assertEquals(callers.drop(500).joinToString("\n"), chunks["25"])
        // 文字列順に並べ直しても 10 番目のチャンクが 2 番目より先に来てはいけない。
        val raw = DexFeatureCache.encode(DexFeatureCache.Entry(chunks.toSortedMap(), 1L))
        val restored = requireNotNull(DexFeatureCache.decode(raw))
        assertEquals(callers, InlineDeoptimizer.decodeCallers(restored.bindings, "s"))
    }

    @Test fun restoresFirstOccurrenceOrderAndSkipsBlankLines() {
        val chunks = InlineDeoptimizer.encodeCallers("s", listOf(count, constructor, count), chunkSize = 2)
        assertEquals(mapOf("sig" to "s", "0" to "$count\n$constructor", "1" to count), chunks)
        val noisy = chunks + ("0" to "\n$count\n\n$constructor\n")
        assertEquals(listOf(count, constructor), InlineDeoptimizer.decodeCallers(noisy, "s"))
    }

    @Test fun emptyResultIsAHitOnlyForTheSameSignature() {
        val chunks = InlineDeoptimizer.encodeCallers("s", emptyList())
        assertEquals(mapOf("sig" to "s"), chunks)
        assertEquals(emptyList<String>(), InlineDeoptimizer.decodeCallers(chunks, "s"))
        assertNull(InlineDeoptimizer.decodeCallers(chunks, "別の署名"))
        assertNull(InlineDeoptimizer.decodeCallers(emptyMap(), "s"))
    }

    @Test fun malformedKeysAndDamagedChunksRequestAnotherScan() {
        val signature = mapOf("sig" to "s")
        for (key in listOf("1", "-1", "00", "+0", "不正", "2147483648")) {
            assertNull(key, InlineDeoptimizer.decodeCallers(signature + (key to count), "s"))
        }
        for (value in listOf("", "\n", "破損", "$count\n$owner->broken([)V", "$owner-><clinit>()V")) {
            assertNull(value, InlineDeoptimizer.decodeCallers(signature + ("0" to value), "s"))
        }
    }

    private abstract class Members() : Supplier<String> {
        constructor(id: Int) : this()
        private fun helper() = 1
        override fun get() = "値"
        abstract fun missing()
        external fun nativeCall()
    }

    @Test fun collectsPrivateMethodsConstructorsAndSyntheticBridges() {
        val type = Members::class.java
        val members = InlineDeoptimizer.classExecutables(type, type, Signatures::class.java)
        assertEquals(members.size, members.toSet().size)
        assertTrue(type.getDeclaredConstructor() in members)
        assertTrue(type.getDeclaredConstructor(Integer.TYPE) in members)
        assertTrue(type.getDeclaredMethod("helper") in members)
        assertTrue(type.getDeclaredMethod("get") in members)
        assertTrue(members.any { it is Method && it.isBridge && it.isSynthetic })
        assertTrue(Signatures::class.java.getDeclaredMethod("count") in members)
        assertFalse(type.getDeclaredMethod("missing") in members)
        assertFalse(type.getDeclaredMethod("nativeCall") in members)
    }

    @Test fun directCallersTakePriorityAndOnlyOneMoreHopIsFollowed() {
        val graph = mapOf(
            "対象1" to listOf("仲介1", "除外", "仲介1"),
            "対象2" to listOf("仲介2"),
            "仲介1" to listOf("仲介2", "呼び出し元1", "除外"),
            "仲介2" to listOf("仲介1", "呼び出し元1", "呼び出し元2"),
            "呼び出し元1" to listOf("三段目"),
        )
        fun scan(limit: Int) = InlineDeoptimizer.collectCallers(
            linkedSetOf("対象1", "対象2"), limit,
            direct = graph::getValue,
            descriptor = { it.takeUnless { name -> name == "除外" } },
            transitive = graph::getValue,
        )
        assertEquals(listOf("仲介1", "仲介2", "呼び出し元1", "呼び出し元2"), scan(512))
        assertEquals(listOf("仲介1", "仲介2", "呼び出し元1"), scan(3))
    }

    @Test fun reachingTheLimitStopsFurtherLookups() {
        val queries = mutableListOf<String>()
        fun scan(limit: Int) = InlineDeoptimizer.collectCallers(
            linkedSetOf("対象1", "対象2"), limit,
            direct = { queries.add(it); listOf("先頭", "次") },
            descriptor = { it },
            transitive = { error("上限到達後の二段目の探索") },
        )
        assertTrue(scan(0).isEmpty())
        assertTrue(queries.isEmpty())
        assertEquals(listOf("先頭"), scan(1))
        assertEquals(listOf("対象1"), queries)
    }

    @Test fun unresolvedEntriesDoNotPreventResolvingMethodsAndConstructors() {
        val type = Signatures::class.java
        val entries = listOf(constructor, "Lmissing/Type;->run()V", "破損", "$owner-><clinit>()V", count)
        assertEquals(listOf(type.getDeclaredConstructor(), type.getDeclaredMethod("count")),
            InlineDeoptimizer.resolveExecutables(requireNotNull(type.classLoader), entries))
    }
}
