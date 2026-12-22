package net.ryuya_dev.galaxycodectools

import android.content.Context
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.result.MethodData
import org.luckypray.dexkit.wrap.DexMethod
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.security.MessageDigest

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
        // 配列のクラス名は既に次元数と要素型を含む。内部クラスの区切りの $ はそのまま残す。
        private fun Class<*>.typeDescriptor(): String = when (this) {
            Void.TYPE -> "V"
            java.lang.Boolean.TYPE -> "Z"
            java.lang.Byte.TYPE -> "B"
            Character.TYPE -> "C"
            java.lang.Short.TYPE -> "S"
            Integer.TYPE -> "I"
            java.lang.Long.TYPE -> "J"
            java.lang.Float.TYPE -> "F"
            java.lang.Double.TYPE -> "D"
            else -> if (isArray) name.replace('.', '/') else "L${name.replace('.', '/')};"
        }

        /** DEX の呼び出し命令が参照する宣言型、メソッド名、引数型と戻り値型を連結する。 */
        fun methodDescriptor(method: Method): String = buildString {
            append(method.declaringClass.typeDescriptor()).append("->").append(method.name).append('(')
            for (type in method.parameterTypes) append(type.typeDescriptor())
            append(')').append(method.returnType.typeDescriptor())
        }

        /** 親クラスやインターフェースを静的なレシーバ型とする呼び出しも探索対象にする。 */
        fun expandTargetDescriptors(methods: Collection<Method>): Set<String> {
            val targets = linkedSetOf<String>()
            for (method in methods) {
                val descriptor = runCatching { methodDescriptor(method) }.getOrNull() ?: continue
                if (!targets.add(descriptor)) continue
                val visited = mutableSetOf<Class<*>>()
                fun visit(type: Class<*>) {
                    if (!visited.add(type)) return
                    if (type != method.declaringClass) {
                        // 共変戻り値に伴うブリッジも含め、同じ引数型を持つ宣言をすべて拾う。
                        for (parent in runCatching { type.declaredMethods }.getOrNull().orEmpty()) {
                            if (parent.name != method.name) continue
                            runCatching {
                                if (parent.parameterTypes.contentEquals(method.parameterTypes)) {
                                    targets.add(methodDescriptor(parent))
                                }
                            }
                        }
                    }
                    runCatching { type.superclass }.getOrNull()?.let(::visit)
                    runCatching { type.interfaces }.getOrNull().orEmpty().forEach(::visit)
                }
                visit(method.declaringClass)
            }
            return targets
        }

        /** 登録順や重複に左右されず、同じホストでも対象が変われば再探索する。 */
        fun signatureDigest(descriptors: Collection<String>): String {
            val bytes = descriptors.toSortedSet().joinToString("\n").toByteArray()
            return MessageDigest.getInstance("SHA-256").digest(bytes).take(8)
                .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        }

        /** 512 件でも署名を含めて 27 項目に収め、呼び出し元がない場合も探索済みとする。 */
        fun encodeCallers(signature: String, callers: List<String>, chunkSize: Int = 20): Map<String, String> =
            buildMap {
                put("sig", signature)
                callers.chunked(chunkSize).forEachIndexed { index, chunk ->
                    put(index.toString(), chunk.joinToString("\n"))
                }
            }

        // 破損した型や途中で切れた記述子を空の探索結果として固定しない。
        private const val OBJECT_TYPE = """L[^.;\[\r\n]+;"""
        private const val VALUE_TYPE = """\[*(?:[ZBCSIJFD]|$OBJECT_TYPE)"""
        private val callerPattern by lazy {
            Regex("""$OBJECT_TYPE->(?:<init>\((?:$VALUE_TYPE)*\)V|[^<>();\r\n]+\((?:$VALUE_TYPE)*\)(?:V|$VALUE_TYPE))""")
        }

        fun decodeCallers(bindings: Map<String, String>, expectedSignature: String): List<String>? {
            if (bindings["sig"] != expectedSignature) return null
            val callers = linkedSetOf<String>()
            // 0 からの連番を直接引けば、順序を復元しつつ欠番や余分なキーも検出できる。
            repeat(bindings.size - 1) { index ->
                val chunk = bindings[index.toString()] ?: return null
                if (chunk.isBlank()) return null
                for (line in chunk.lineSequence()) {
                    if (line.isBlank()) continue
                    if (!callerPattern.matches(line)) return null
                    callers.add(line)
                }
            }
            return callers.toList()
        }

        private fun isConcrete(modifiers: Int) =
            !Modifier.isAbstract(modifiers) && !Modifier.isNative(modifiers)

        /** 片方の列挙で型解決に失敗しても、もう片方や別のクラスの処理は続ける。 */
        fun classExecutables(vararg classes: Class<*>): List<Executable> {
            val result = mutableListOf<Executable>()
            for (type in classes.distinct()) {
                val constructors = runCatching { type.declaredConstructors }.getOrNull().orEmpty()
                val methods = runCatching { type.declaredMethods }.getOrNull().orEmpty()
                // ラムダの実装やブリッジにもインライン展開されるため、合成メンバーを除外しない。
                result.addAll(constructors)
                result.addAll(methods)
            }
            return result.filter { runCatching { isConcrete(it.modifiers) }.getOrDefault(false) }
        }

        /** 直接の呼び出し元を優先し、短いラッパー自体も展開された場合に備えてもう一段だけ遡る。 */
        fun scanCallers(
            bridge: DexKitBridge, targetDescriptors: Set<String>,
            maxCallers: Int = 512, transitiveMaxOpCodes: Int = 48,
        ): List<String> = collectCallers<MethodData>(
            targetDescriptors, maxCallers,
            direct = { desc ->
                // APK 内に宣言がないフレームワークのメソッドは、呼び出し命令から直接探す。
                bridge.getMethodData(desc)?.callers ?: bridge.findMethod {
                    matcher { addInvoke { descriptor = desc } }
                }
            },
            descriptor = { caller ->
                caller.descriptor.takeIf {
                    (caller.isMethod || caller.isConstructor) && !caller.isStaticInitializer &&
                        isConcrete(caller.modifiers)
                }
            },
            transitive = { caller ->
                if (caller.isMethod && !caller.isStaticInitializer &&
                    caller.opCodes.size in 1..transitiveMaxOpCodes) caller.callers else emptyList()
            },
        )

        /** 呼び出し元の取得を遅延させ、上限に達した後は逆引きを行わない。 */
        internal fun <T : Any> collectCallers(
            targetDescriptors: Set<String>, maxCallers: Int,
            direct: (String) -> Iterable<T>, descriptor: (T) -> String?, transitive: (T) -> Iterable<T>,
        ): List<String> {
            if (maxCallers <= 0) return emptyList()
            val found = linkedMapOf<String, T>()
            fun collect(callers: Iterable<T>) {
                for (caller in callers) {
                    val desc = descriptor(caller) ?: continue
                    found.putIfAbsent(desc, caller)
                    if (found.size == maxCallers) break
                }
            }

            for (desc in targetDescriptors) {
                if (Thread.currentThread().isInterrupted || found.size == maxCallers) break
                collect(direct(desc))
            }
            // 最初の一段だけを固定してから追加し、循環や多段の連鎖で探索範囲が広がるのを防ぐ。
            for (caller in found.values.toList()) {
                if (Thread.currentThread().isInterrupted || found.size == maxCallers) break
                collect(transitive(caller))
            }
            return found.keys.toList()
        }

        /** ホストで解決できない型があっても、その記述子だけを飛ばす。 */
        fun resolveExecutables(loader: ClassLoader, descriptors: Collection<String>): List<Executable> =
            descriptors.mapNotNull { desc ->
                runCatching {
                    val method = DexMethod(desc)
                    when {
                        method.isConstructor -> method.getConstructorInstance(loader)
                        method.isMethod -> method.getMethodInstance(loader)
                        else -> null
                    }
                }.getOrNull()
            }
    }
}
