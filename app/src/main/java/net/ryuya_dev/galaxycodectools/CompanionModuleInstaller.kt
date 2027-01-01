package net.ryuya_dev.galaxycodectools

import android.content.Context
import android.provider.Settings
import androidx.core.content.edit
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.zip.ZipFile
import kotlin.concurrent.thread

internal data class RootResult(val success: Boolean, val output: String, val rootDenied: Boolean = false)

private const val BT_NOT_RUNNING_MARKER = "GCT_BT_NOT_RUNNING"

internal data class BluetoothRestartResult(
    val success: Boolean,
    val notRunning: Boolean = false,
    val rootDenied: Boolean = false,
    val output: String = "",
) {
    companion object {
        fun from(result: RootResult): BluetoothRestartResult {
            val notRunning = result.output.lineSequence().any { it.trim() == BT_NOT_RUNNING_MARKER }
            return BluetoothRestartResult(
                success = result.success && !notRunning,
                notRunning = notRunning,
                rootDenied = result.rootDenied,
                output = result.output,
            )
        }
    }
}

private fun String.hasMarker(marker: String) = lineSequence().any { it.trim() == marker }

internal data class QhsToggleResult(
    val success: Boolean,
    val incompatibleNvm: Boolean = false,
    val unresolvedNvm: Boolean = false,
    val rootDenied: Boolean = false,
    val liveApplied: Boolean = false,
    val btFailed: Boolean = false,
    val output: String = "",
) {
    fun bootCountForChange(current: Int, enabled: Boolean, active: Boolean) =
        if (success && !liveApplied && enabled != active) current else Int.MIN_VALUE

    companion object {
        fun from(result: RootResult): QhsToggleResult {
            val failed = result.output.hasMarker("GCT_QHS_BT_FAILED")
            val live = result.output.hasMarker("GCT_LIVE_APPLIED")
            val pending = result.output.hasMarker("GCT_NEEDS_REBOOT")
            val success = result.success && !result.rootDenied && !failed && (live || pending)
            return QhsToggleResult(
                success, result.output.hasMarker("GCT_QHS_INCOMPATIBLE"), result.output.hasMarker("GCT_QHS_UNRESOLVED"),
                result.rootDenied, liveApplied = success && live, btFailed = failed,
                output = result.output,
            )
        }
    }
}

internal enum class LiveInstallIssue(val label: Int) {
    LIVE_ONLY_ROOT(R.string.companion_live_only),
    PERSISTENCE_FAILED(R.string.companion_live_unsaved);

    companion object {
        fun forBoot(saved: String, savedBoot: Int, currentBoot: Int): LiveInstallIssue? =
            if (savedBoot == currentBoot) entries.firstOrNull { it.name == saved } else null
    }
}

internal data class InstallResult(
    val success: Boolean,
    val output: String,
    val noMetamoduleWarning: Boolean,
    val rootDenied: Boolean,
    val liveApplied: Boolean = false,
    val liveOnlyRoot: Boolean = false,
) {
    constructor(result: RootResult) : this(
        result.success && !result.rootDenied &&
            (result.output.hasMarker("GCT_LIVE_APPLIED") || result.output.hasMarker("GCT_PERSISTED")),
        result.output,
        "マウント用メタモジュールが見つかりません" in result.output || "No mount metamodule" in result.output,
        result.rootDenied,
        liveApplied = result.success && !result.rootDenied && result.output.hasMarker("GCT_LIVE_APPLIED"),
        liveOnlyRoot = result.output.hasMarker("GCT_LIVE_ONLY_ROOT"),
    )

    val persistenceFailed get() = liveApplied && output.hasMarker("GCT_INSTALL_FAILED")
    val liveIssue get() = when {
        !liveApplied || output.hasMarker("GCT_PERSISTED") -> null
        liveOnlyRoot -> LiveInstallIssue.LIVE_ONLY_ROOT
        persistenceFailed -> LiveInstallIssue.PERSISTENCE_FAILED
        else -> null
    }
    val btFailed get() = output.hasMarker("GCT_QHS_BT_FAILED")
    val qhsApplied get() = liveApplied && output.hasMarker("GCT_QHS_ACTIVE")

    fun pendingModule(version: Int, boot: Int): CompanionStage? =
        if (success && !liveApplied) CompanionStage(version, boot, noMetamoduleWarning) else null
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
    SnapdragonGuard.hasQualcommBluetooth(props) &&
        maxOf(SnapdragonGuard.companionVersionCode(props), stage?.stagedVersionCode ?: 0) >=
            SnapdragonGuard.QHS_MIN_COMPANION_VERSION_CODE

internal fun qhsPreference(saved: Boolean, stage: CompanionStage?, props: Map<String, String>): Boolean {
    stage?.qhsEnabled?.let { return it }
    val state = props[SnapdragonGuard.QHS_NVM_STATE]
    return when (SnapdragonGuard.qhsNvmState(props)) {
        QhsNvmState.AUTO_ROLLBACK, QhsNvmState.BT_FAILED -> false
        QhsNvmState.ACTIVE -> true
        // 外部で無効化された場合や未永続のまま再起動した場合は、以前の希望値を残さない。
        else -> saved && state != "disabled" &&
            (stage != null || SnapdragonGuard.companionActive(props) || !state.isNullOrBlank())
    }
}

internal object CompanionModuleInstaller {
    private const val ASSET = "companion/aptx_adaptive_companion.zip"
    private const val VERSION = "stagedVersionCode"
    private const val BOOT = "stagedBootCount"
    private const val LIVE_ISSUE = "liveInstallIssue"
    private const val LIVE_BOOT = "liveInstallBootCount"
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

    fun liveIssue(context: Context): LiveInstallIssue? {
        val prefs = preferences(context)
        val saved = prefs.getString(LIVE_ISSUE, null) ?: return null
        val issue = LiveInstallIssue.forBoot(saved, prefs.getInt(LIVE_BOOT, Int.MIN_VALUE), bootCount(context))
        if (issue == null) prefs.edit {
            remove(LIVE_ISSUE)
            remove(LIVE_BOOT)
        }
        return issue
    }

    fun qhsRequested(context: Context, props: Map<String, String>, stage: CompanionStage?): Boolean {
        val prefs = preferences(context)
        val saved = prefs.getBoolean(QHS_ENABLED, false)
        val requested = qhsPreference(saved, stage, props)
        if (saved != requested) prefs.edit { putBoolean(QHS_ENABLED, requested) }
        return requested
    }

    fun setQhsNvmEnabled(context: Context, enabled: Boolean, expectedNvmFile: String? = null): QhsToggleResult {
        val props = ConfigStore(context).snapshot().deviceProperties()
        if (enabled) {
            // 確認画面を開いた後の状態変化も検査する。解除は無線情報が消えても妨げない。
            if (!canStageQhs(props, pendingStage(context)) ||
                expectedNvmFile != null && SnapdragonGuard.extractBtNvmFileName(expectedNvmFile) != expectedNvmFile) {
                return QhsToggleResult(false, unresolvedNvm = true)
            }
        }
        val command = if (enabled) "qhs-on '${expectedNvmFile.orEmpty()}'" else "qhs-off"
        val result = QhsToggleResult.from(runBundled(context, command))
        if (result.success || result.btFailed) {
            preferences(context).edit(commit = true) {
                putBoolean(QHS_ENABLED, enabled && result.success)
                // 実際の適用状態に戻した場合は、同じ起動中でも予約を残さない。
                putInt(QHS_BOOT, result.bootCountForChange(bootCount(context), enabled, SnapdragonGuard.qhsNvmActive(props)))
            }
        }
        return result
    }

    fun installBundled(context: Context): InstallResult {
        val result = InstallResult(runBundled(context, "apply"))
        if (result.success) {
            val boot = bootCount(context)
            val stage = result.pendingModule(BuildConfig.COMPANION_VERSION_CODE, boot)
            val issue = result.liveIssue
            preferences(context).edit(commit = true) {
                if (issue == null) {
                    remove(LIVE_ISSUE).remove(LIVE_BOOT)
                } else {
                    putString(LIVE_ISSUE, issue.name).putInt(LIVE_BOOT, boot)
                }
                if (stage == null) {
                    remove(VERSION).remove(BOOT).remove(NO_METAMODULE)
                } else {
                    putInt(VERSION, stage.stagedVersionCode)
                    putInt(BOOT, stage.stagedBootCount)
                    putBoolean(NO_METAMODULE, stage.noMetamoduleWarning)
                }
                // 旧版で予約した有効化も今回反映できた場合だけ解消し、未反映の無効化は残す。
                if (result.btFailed || result.qhsApplied) {
                    putBoolean(QHS_ENABLED, result.qhsApplied && !result.btFailed)
                    putInt(QHS_BOOT, Int.MIN_VALUE)
                }
            }
        }
        return result
    }

    private val liveFiles = listOf("bin/codec_patcher", "audio.sh", "apm.sh", "qhs.sh", "module.prop", "live_apply.sh")

    // ZIP の名前から保存先を組み立てず、必要なファイルだけをアプリの専用領域に展開する。
    internal fun extractLiveFiles(zip: File, directory: File) {
        ZipFile(zip).use { archive ->
            for (name in liveFiles) {
                val entry = requireNotNull(archive.getEntry(name)) { "同梱ファイルがありません（$name）" }
                val target = directory.resolve(name)
                target.parentFile?.mkdirs()
                archive.getInputStream(entry).use { input -> target.outputStream().use { input.copyTo(it) } }
            }
        }
    }

    private fun runBundled(context: Context, command: String): RootResult = try {
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "companion-").toFile()
        try {
            val zip = directory.resolve("companion.zip")
            context.assets.open(ASSET).use { input -> zip.outputStream().use { input.copyTo(it) } }
            extractLiveFiles(zip, directory)
            runRoot(bundleCommand(directory, command), if (command == "apply") 180 else 60)
        } finally {
            directory.deleteRecursively()
        }
    } catch (e: Exception) {
        RootResult(false, e.toString())
    }

    fun rebootDevice(): RootResult = runRoot("svc power reboot || reboot", 30)

    fun restartBluetooth(): BluetoothRestartResult {
        // Bluetooth が有効なら、終了したプロセスの再起動は Android に任せる。
        val command = $$"""
            pids=$(pidof com.android.bluetooth 2>/dev/null || true)
            if [ -z "$pids" ]; then
                echo "$$BT_NOT_RUNNING_MARKER"
                exit 0
            fi
            kill $pids 2>/dev/null || killall com.android.bluetooth 2>/dev/null || exit 1
        """.trimIndent()
        return BluetoothRestartResult.from(runRoot(command, timeoutSeconds = 15))
    }

    // マネージャーの長いログは標準エラーに分け、標準出力の結果マーカーが欠けるのを防ぐ。
    private val installCommand = $$"""
        install_module() {
            if [ -x /data/adb/ksud ]; then
                set -- /data/adb/ksud module install
            elif [ -x /data/adb/ksu/bin/ksud ]; then
                set -- /data/adb/ksu/bin/ksud module install
            elif [ -x /data/adb/apd ]; then
                set -- /data/adb/apd module install
            elif [ -x /data/adb/ap/bin/apd ]; then
                set -- /data/adb/ap/bin/apd module install
            elif command -v magisk >/dev/null 2>&1; then
                set -- magisk --install-module
            elif [ -x /data/adb/magisk/magisk ]; then
                set -- /data/adb/magisk/magisk --install-module
            else
                echo GCT_LIVE_ONLY_ROOT
                return 0
            fi
            # @Fexture69 さんの提案に感謝。インストール用の ZIP は root 専用の領域だけに置く。
            install_dir=$(mktemp -d /data/adb/gct_companion_install.XXXXXX) || return 1
            chmod 0700 "$install_dir" || return 1
            cat "$source/companion.zip" > "$install_dir/companion.zip" &&
                (umask 022; timeout -k 5 90 "$@" "$install_dir/companion.zip" >&2) || return 1
            echo GCT_PERSISTED
            persisted=1
        }
        install_module || echo GCT_INSTALL_FAILED
    """.trimIndent()

    internal fun bundleCommand(directory: File, command: String): String {
        val path = directory.absolutePath.replace("'", "'\\''")
        val install = command == "apply"
        return $$"""
            umask 077
            source='$$path'
            LIVE_DIR=${GALAXY_CODEC_LIVE_DIR:-/data/adb/galaxy_codec_tools_live}
            cleanup() {
                [ -z "$work" ] || rm -rf "$work"
                [ -z "$install_dir" ] || rm -rf "$install_dir"
            }
            work=
            install_dir=
            trap cleanup EXIT
            trap 'exit 1' HUP INT TERM
            prepare_live() {
                # リンクと別ユーザー所有のディレクトリを拒否し、root 所有なら権限を揃える。
                [ ! -L "$LIVE_DIR" ] && mkdir -p "$LIVE_DIR" &&
                    [ "$(stat -c '%u' "$LIVE_DIR")" = 0 ] && chmod 0700 "$LIVE_DIR" &&
                    [ ! -L "$LIVE_DIR/bin" ] && mkdir -p "$LIVE_DIR/bin" &&
                    [ "$(stat -c '%u' "$LIVE_DIR/bin")" = 0 ] && chmod 0700 "$LIVE_DIR/bin" || return 1
                export GALAXY_CODEC_LIVE_DIR="$LIVE_DIR"
                work=$(mktemp -d "$LIVE_DIR/.install.XXXXXX") || return 1
                # 古い版や欠けたファイルがあっても、常に同じ ZIP の組み合わせに揃える。
                for name in $${liveFiles.joinToString(" ")}; do
                    file="$LIVE_DIR/$name"
                    [ ! -L "$file" ] && [ ! -d "$file" ] &&
                        cat "$source/$name" > "$work/file" || return 1
                    case "$name" in
                        module.prop) chmod 0644 "$work/file" || return 1 ;;
                        *) chmod 0755 "$work/file" || return 1 ;;
                    esac
                    mv -f "$work/file" "$file" || return 1
                done
            }
            ready=0
            persisted=0
            prepare_live && ready=1
            $${if (install) installCommand else ""}
            if [ "$ready" = 1 ] && sh "$LIVE_DIR/live_apply.sh" $$command; then
                exit 0
            fi
            [ "$persisted" = 1 ]
        """.trimIndent()
    }

    internal class Output(private val stream: InputStream, maxBytes: Int = 64 * 1024) {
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
            }.getOrDefault(Unit)
        }

        init {
            thread(isDaemon = true, name = "CompanionOutput") { reader.run() }
        }

        fun close() {
            reader.cancel(true)
            runCatching { stream.close() }.getOrDefault(Unit)
        }

        fun collect(timeoutMs: Long = 2000): String {
            try {
                reader.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                // 子孫がパイプを保持していても、取得済みのマーカーと終了コードを使う。
                timedOut = true
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (_: java.util.concurrent.CancellationException) {
                // 既に呼び出し側で閉じられている。
            } catch (_: java.util.concurrent.ExecutionException) {
                // 読み取り済みのマーカーだけを利用する。
            } finally {
                close()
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
        var stdout: Output? = null
        var stderr: Output? = null
        return try {
            process.outputStream.close()
            stdout = Output(process.inputStream, maxOutputBytes)
            stderr = Output(process.errorStream)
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
        } finally {
            stdout?.close()
            stderr?.close()
        }
    }
}
