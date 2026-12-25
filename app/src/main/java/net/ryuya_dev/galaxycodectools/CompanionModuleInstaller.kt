package net.ryuya_dev.galaxycodectools

import android.content.Context
import android.provider.Settings
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

internal data class RootResult(val success: Boolean, val output: String, val rootDenied: Boolean = false)

internal data class QhsToggleResult(
    val success: Boolean,
    val incompatibleNvm: Boolean = false,
    val unresolvedNvm: Boolean = false,
    val rootDenied: Boolean = false,
)

internal data class InstallResult(
    val success: Boolean,
    val output: String,
    val noMetamoduleWarning: Boolean,
    val rootDenied: Boolean,
) {
    constructor(result: RootResult) : this(
        result.success, result.output,
        "マウント用メタモジュールが見つかりません" in result.output || "No mount metamodule" in result.output,
        result.rootDenied,
    )
}

internal data class CompanionStage(
    val stagedVersionCode: Int,
    val stagedBootCount: Int,
    val noMetamoduleWarning: Boolean = false,
    val qhsEnabled: Boolean? = null,
    val qhsBootCount: Int? = null,
) {
    val modulePending get() = stagedVersionCode > 0

    // モジュール更新と QHS 切り替えは別々の起動で行われることがある。
    fun forBoot(currentBootCount: Int, bundledVersionCode: Int): CompanionStage? {
        val module = stagedVersionCode >= bundledVersionCode && stagedBootCount == currentBootCount
        val qhs = qhsEnabled.takeIf { qhsBootCount == currentBootCount }
        if (!module && qhs == null) return null
        return copy(stagedVersionCode = if (module) stagedVersionCode else 0,
            noMetamoduleWarning = module && noMetamoduleWarning, qhsEnabled = qhs)
    }

    fun isPendingReboot(currentBootCount: Int, bundledVersionCode: Int) =
        forBoot(currentBootCount, bundledVersionCode) != null
}

internal fun canStageQhs(props: Map<String, String>, stage: CompanionStage?) =
    maxOf(SnapdragonGuard.companionVersionCode(props), stage?.stagedVersionCode ?: 0) >=
        SnapdragonGuard.QHS_MIN_COMPANION_VERSION_CODE

internal fun nextQhsBootCount(enabled: Boolean, currentlyActive: Boolean, currentBootCount: Int): Int =
    if (enabled == currentlyActive) Int.MIN_VALUE else currentBootCount

internal fun qhsPreference(saved: Boolean, pending: Boolean?, state: QhsNvmState): Boolean =
    pending ?: when (state) {
        QhsNvmState.AUTO_ROLLBACK, QhsNvmState.BT_FAILED -> false
        QhsNvmState.ACTIVE -> true
        else -> saved
    }

internal object CompanionModuleInstaller {
    private const val ASSET = "companion/aptx_adaptive_companion.zip"
    private const val VERSION = "stagedVersionCode"
    private const val BOOT = "stagedBootCount"
    private const val QHS_ENABLED = "qhsEnabled"
    private const val QHS_BOOT = "qhsBootCount"
    private const val NO_METAMODULE = "stagedNoMetamoduleWarning"
    private const val ROOT_MARKER = "GCT_ROOT_GRANTED"

    private fun preferences(context: Context) =
        context.getSharedPreferences("companion_install", Context.MODE_PRIVATE)

    private fun bootCount(context: Context) =
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)

    fun pendingStage(context: Context): CompanionStage? {
        val prefs = preferences(context)
        val stage = CompanionStage(
            prefs.getInt(VERSION, 0), prefs.getInt(BOOT, -1), prefs.getBoolean(NO_METAMODULE, false),
            prefs.getBoolean(QHS_ENABLED, false), prefs.getInt(QHS_BOOT, Int.MIN_VALUE),
        )
        return stage.forBoot(bootCount(context), BuildConfig.COMPANION_VERSION_CODE)
    }

    fun qhsRequested(context: Context, props: Map<String, String>, stage: CompanionStage?): Boolean {
        val prefs = preferences(context)
        val saved = prefs.getBoolean(QHS_ENABLED, false)
        // 復帰を行った起動でアプリを開かなかった場合も、明示的な無効状態を反映する。
        val requested = qhsPreference(saved && props[SnapdragonGuard.QHS_NVM_STATE] != "disabled",
            stage?.qhsEnabled, SnapdragonGuard.qhsNvmState(props))
        if (saved != requested) prefs.edit().putBoolean(QHS_ENABLED, requested).apply()
        return requested
    }

    fun setQhsNvmEnabled(context: Context, enabled: Boolean, expectedNvmFile: String? = null): QhsToggleResult {
        if (enabled && expectedNvmFile != null &&
            SnapdragonGuard.extractBtNvmFileName(expectedNvmFile) != expectedNvmFile) {
            return QhsToggleResult(false, unresolvedNvm = true)
        }
        val result = runRoot(qhsCommand(enabled, expectedNvmFile.orEmpty()), 30)
        if (result.success) {
            val currentlyActive = SnapdragonGuard.qhsNvmActive(SnapdragonGuard.properties())
            preferences(context).edit().putBoolean(QHS_ENABLED, enabled)
                .putInt(QHS_BOOT, nextQhsBootCount(enabled, currentlyActive, bootCount(context))).commit()
        }
        return QhsToggleResult(
            result.success, "GCT_QHS_INCOMPATIBLE" in result.output,
            "GCT_QHS_UNRESOLVED" in result.output, result.rootDenied,
        )
    }

    // 対象名は検証済みのベース名だけを渡し、root 側でもライブ値を再取得して一致を確認する。
    private fun qhsCommand(enabled: Boolean, expected: String): String {
        val module = BuildConfig.COMPANION_MODULE_ID
        if (!enabled) return $$"""
            rm -f /data/adb/galaxy_codec_tools_qhs_enabled /data/adb/galaxy_codec_tools_qhs_boot_pending || exit 1
            for base in /data/adb/modules /data/adb/modules_update; do
                MODDIR="$base/$$module"
                [ ! -L "$MODDIR" ] && [ ! -L "$MODDIR/system" ] && [ ! -L "$MODDIR/system/vendor" ] || exit 1
                rm -rf "$MODDIR/system/vendor/firmware" || exit 1
            done
        """.trimIndent()
        return $$"""
            for base in /data/adb/modules_update /data/adb/modules; do
                MODDIR="$base/$$module"
                [ -f "$MODDIR/qhs.sh" ] || continue
                [ -x "$MODDIR/bin/codec_patcher" ] || [ -x "$MODDIR/bin/patch_bt_nvm" ] || continue
                . "$MODDIR/qhs.sh" || exit 1
                qhs_enable '$$expected'
                exit $?
            done
            echo "QHS 対応の追加モジュールが見つかりません" >&2
            exit 1
        """.trimIndent()
    }

    fun installBundled(context: Context): InstallResult {
        val zip = File(context.cacheDir, ASSET)
        return try {
            zip.parentFile?.mkdirs()
            context.assets.open(ASSET).use { input -> zip.outputStream().use { input.copyTo(it) } }
            val result = InstallResult(runRoot(installCommand(zip), 150))
            if (result.success) {
                // プロセス終了後も同じ起動中は再起動待ちと注意文を一緒に復元する。
                preferences(context).edit()
                    .putInt(VERSION, BuildConfig.COMPANION_VERSION_CODE)
                    .putInt(BOOT, bootCount(context))
                    .putBoolean(NO_METAMODULE, result.noMetamoduleWarning)
                    .commit()
            }
            result
        } catch (e: Exception) {
            InstallResult(RootResult(false, e.toString()))
        } finally {
            zip.delete()
        }
    }

    fun rebootDevice(): RootResult = runRoot("svc power reboot || reboot", 30)

    private fun installCommand(zip: File): String {
        val source = zip.absolutePath.replace("'", "'\\''")
        return $$"""
            TMP_ZIP=/data/local/tmp/gct_companion_install.zip
            if [ -d "$TMP_ZIP" ] && [ ! -L "$TMP_ZIP" ]; then
                echo "一時ファイルの保存先がディレクトリです（$TMP_ZIP）" >&2
                exit 1
            fi
            rm -f "$TMP_ZIP"
            old_mask=$(umask)
            umask 077
            set -C
            {
                trap 'rm -f "$TMP_ZIP"' EXIT
                trap 'exit 1' HUP INT TERM
                cat '$$source'
            } > "$TMP_ZIP" || exit 1
            set +C
            umask "$old_mask"
            chmod 0600 "$TMP_ZIP" || exit 1

            if [ -x /data/adb/ksud ]; then
                set -- /data/adb/ksud module install "$TMP_ZIP"
            elif [ -x /data/adb/ksu/bin/ksud ]; then
                set -- /data/adb/ksu/bin/ksud module install "$TMP_ZIP"
            elif [ -x /data/adb/apd ]; then
                set -- /data/adb/apd module install "$TMP_ZIP"
            elif [ -x /data/adb/ap/bin/apd ]; then
                set -- /data/adb/ap/bin/apd module install "$TMP_ZIP"
            elif command -v magisk >/dev/null 2>&1; then
                set -- magisk --install-module "$TMP_ZIP"
            elif [ -x /data/adb/magisk/magisk ]; then
                set -- /data/adb/magisk/magisk --install-module "$TMP_ZIP"
            else
                echo "モジュールのインストーラーが見つかりません（KernelSU、APatch、Magisk）。" >&2
                exit 1
            fi
            timeout -k 5 90 "$@"
        """.trimIndent()
    }

    internal class Output(stream: InputStream, maxBytes: Int = 64 * 1024) {
        var timedOut = false
            private set
        private val bytes = ByteArrayOutputStream()
        private val reader = FutureTask {
            runCatching {
                stream.use {
                    val buffer = ByteArray(4096)
                    while (true) {
                        val count = it.read(buffer)
                        if (count < 0) break
                        // 上限以降もパイプを空にし、出力待ちで処理が停止するのを防ぐ。
                        val keep = minOf(count, maxBytes - bytes.size())
                        if (keep > 0) bytes.write(buffer, 0, keep)
                    }
                }
            }
            Unit
        }

        init {
            thread(isDaemon = true, name = "CompanionOutput") { reader.run() }
        }

        fun collect(timeoutMs: Long = 2000): String {
            try {
                reader.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                // 子孫がパイプを保持していても、取得済みのマーカーと終了コードを使う。
                timedOut = true
                reader.cancel(true)
            } catch (_: Exception) {
                reader.cancel(true)
            }
            return bytes.toString("UTF-8")
        }
    }

    internal fun runRoot(command: String, timeoutSeconds: Long, maxOutputBytes: Int = 64 * 1024): RootResult {
        // su が拒否された場合と、権限取得後に処理が失敗した場合を区別する。
        val script = "[ \"\$(id -u)\" = 0 ] || exit 1\necho $ROOT_MARKER\n$command"
        val process = try {
            ProcessBuilder("su", "-c", script).start()
        } catch (e: Exception) {
            return RootResult(false, e.toString(), rootDenied = true)
        }
        return try {
            process.outputStream.close()
            val stdout = Output(process.inputStream, maxOutputBytes)
            val stderr = Output(process.errorStream)
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                // 一時ファイルを片付けるシェルの終了処理を待ってから、必要な場合だけ強制終了する。
                process.destroy()
                if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
                return RootResult(false, "su がタイムアウトしました")
            }
            // 子プロセスがパイプを継承していても無期限には待たない。
            val exitCode = process.exitValue()
            val out = stdout.collect()
            val err = stderr.collect()
            // 読み取りが未完了ならマーカーの欠落だけで権限拒否と判定しない。
            val denied = ROOT_MARKER !in out && !stdout.timedOut
            val output = (out.replace(ROOT_MARKER, "").trim() + "\n" + err.trim()).trim()
            RootResult(!denied && exitCode == 0, output, denied)
        } catch (e: Exception) {
            process.destroyForcibly()
            RootResult(false, e.toString())
        }
    }
}
