package net.ryuya_dev.galaxycodectools

import android.content.Context
import dev.ryuya.xposedkit.DexKitDeoptScanner
import dev.ryuya.xposedkit.InlineDeoptimizer as KitInlineDeoptimizer
import org.luckypray.dexkit.DexKitBridge
import java.lang.reflect.Executable
import java.lang.reflect.Method

/** 起動直後の同期処理を補い、登録できたフックの呼び出し元をホストごとに一度だけ探索する。 */
internal class InlineDeoptimizer(
    private val context: Context,
    private val loader: ClassLoader,
    private val feature: String,
) {
    private val cache = DexFeatureCache(context, feature)

    fun retire() = cache.retire()

    fun schedule(hookedMethods: Collection<Method>, apply: (List<Executable>) -> Unit) {
        val methods = hookedMethods.toList()
        if (methods.isEmpty()) return
        // 登録時点の一覧だけを確定し、親型の探索と記述子の復元はキャッシュの作業スレッドで行う。
        val targets by lazy { expandTargetDescriptors(methods) }
        val signature by lazy { signatureDigest(targets) }
        // 作業スレッドを開始できなくても、起動の完了通知や旧フックの解放を妨げない。
        runCatching {
            cache.resolve(
                restore = { bindings ->
                    decodeCallers(bindings, signature)?.let { descriptors ->
                        val executables = resolveExecutables(loader, descriptors)
                        context.diagnostic("deopt_auto", "feature=$feature targets=${targets.size} " +
                            "callers=${descriptors.size} resolved=${executables.size}")
                        executables
                    }
                },
                scan = { bridge -> encodeCallers(signature, scanCallers(bridge, targets)) },
                install = apply,
            )
        }.onFailure { context.hookError("deopt_auto", it) }
    }

    companion object {
        fun methodDescriptor(method: Method): String = KitInlineDeoptimizer.methodDescriptor(method)

        /** 既存のキャッシュ署名を保つため、宣言クラス自身の未登録ブリッジだけを除く。 */
        fun expandTargetDescriptors(methods: Collection<Method>): Set<String> = buildSet {
            for (method in methods.distinct()) {
                val target = methodDescriptor(method)
                val owner = target.substringBefore("->")
                KitInlineDeoptimizer.expandTargetDescriptors(listOf(method)).filterTo(this) {
                    it == target || it.substringBefore("->") != owner
                }
            }
        }

        fun signatureDigest(descriptors: Collection<String>): String =
            KitInlineDeoptimizer.signatureDigest(descriptors)

        fun encodeCallers(signature: String, callers: List<String>, chunkSize: Int = 20): Map<String, String> =
            KitInlineDeoptimizer.encodeCallers(signature, callers, chunkSize)

        fun decodeCallers(bindings: Map<String, String>, expectedSignature: String): List<String>? =
            KitInlineDeoptimizer.decodeCallers(bindings, expectedSignature)

        fun classExecutables(vararg classes: Class<*>): List<Executable> =
            KitInlineDeoptimizer.classExecutables(*classes)

        fun scanCallers(
            bridge: DexKitBridge, targetDescriptors: Set<String>,
            maxCallers: Int = 512, transitiveMaxOpCodes: Int = 48,
        ): List<String> = DexKitDeoptScanner.scanCallers(bridge, targetDescriptors, maxCallers, transitiveMaxOpCodes)

        fun resolveExecutables(loader: ClassLoader, descriptors: Collection<String>): List<Executable> =
            KitInlineDeoptimizer.resolveExecutables(loader, descriptors)
    }
}
