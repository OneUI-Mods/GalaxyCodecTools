package net.ryuya_dev.galaxycodectools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class CompanionModuleInstallerTest {
    private val stage = CompanionStage(stagedVersionCode = 14, stagedBootCount = 42)

    @Test fun missingBluetoothProcessIsNotASuccessfulRestart() {
        val output = "GCT_BT_NOT_RUNNING\nwarning"
        assertEquals(BluetoothRestartResult(false, notRunning = true, output = output),
            BluetoothRestartResult.from(RootResult(true, output)))
    }

    @Test fun bluetoothRestartPreservesSuccessDenialAndCommandFailure() {
        assertEquals(BluetoothRestartResult(true), BluetoothRestartResult.from(RootResult(true, "")))
        assertEquals(BluetoothRestartResult(false, rootDenied = true, output = "Denied"),
            BluetoothRestartResult.from(RootResult(false, "Denied", rootDenied = true)))
        assertEquals(BluetoothRestartResult(false, output = "Timeout"),
            BluetoothRestartResult.from(RootResult(false, "Timeout")))
    }

    @Test fun sameBootKeepsPendingVersion() {
        assertTrue(stage.isPendingReboot(currentBootCount = 42, bundledVersionCode = 14))
        assertTrue(stage.isPendingReboot(currentBootCount = 42, bundledVersionCode = 13))
    }

    @Test fun fullRebootClearsPendingVersion() {
        assertFalse(stage.isPendingReboot(currentBootCount = 43, bundledVersionCode = 14))
    }

    @Test fun newBundleCanReplaceStagedVersion() {
        assertFalse(stage.isPendingReboot(currentBootCount = 42, bundledVersionCode = 15))
    }

    @Test fun successfulInstallCanWarnAboutMissingMetamodule() {
        val output = "- Install\n! WARNING: No mount metamodule (e.g. Hybrid Mount) detected.\n- Done\nGCT_PERSISTED"
        val result = InstallResult(RootResult(true, output))
        assertTrue(result.success)
        assertTrue(result.noMetamoduleWarning)
        assertFalse(result.rootDenied)
        assertFalse(InstallResult(RootResult(true, "- Done")).noMetamoduleWarning)
    }

    @Test fun liveAndPersistentResultsAreIndependent() {
        val both = InstallResult(RootResult(true, "GCT_PERSISTED\r\nGCT_LIVE_APPLIED\n"))
        assertTrue(both.success && both.liveApplied)
        assertFalse(both.liveOnlyRoot || both.persistenceFailed)
        val temporary = InstallResult(RootResult(true, "GCT_LIVE_ONLY_ROOT\nGCT_LIVE_APPLIED"))
        assertTrue(temporary.success && temporary.liveApplied && temporary.liveOnlyRoot)
        val failedPersistence = InstallResult(RootResult(true, "GCT_INSTALL_FAILED\nGCT_LIVE_APPLIED"))
        assertTrue(failedPersistence.success && failedPersistence.persistenceFailed)
        val fallback = InstallResult(RootResult(true, "GCT_PERSISTED\nmount failed"))
        assertTrue(fallback.success)
        assertFalse(fallback.liveApplied)
        assertFalse(InstallResult(RootResult(false, "GCT_LIVE_ONLY_ROOT")).success)
        assertFalse(InstallResult(RootResult(false, "GCT_INSTALL_FAILED")).success)
        assertFalse(InstallResult(RootResult(true, "missing GCT_LIVE_APPLIED")).success)
        val rollback = InstallResult(RootResult(true, "GCT_PERSISTED\nGCT_QHS_BT_FAILED\nGCT_LIVE_APPLIED"))
        assertTrue(rollback.btFailed && rollback.liveApplied)
        assertFalse(rollback.qhsApplied)
        val enabled = InstallResult(RootResult(true, "GCT_PERSISTED\nGCT_QHS_ACTIVE\nGCT_LIVE_APPLIED"))
        assertTrue(enabled.qhsApplied)
        assertFalse(both.qhsApplied)
    }

    @Test fun qhsRequiresAnExplicitSuccessfulOutcomeAndDetectsRollback() {
        fun parse(output: String, status: Boolean = true) = QhsToggleResult.from(RootResult(status, output))
        fun check(output: String, expected: QhsToggleResult) {
            assertEquals(expected.copy(output = output), parse(output, expected.success))
        }
        check("log\nGCT_LIVE_APPLIED", QhsToggleResult(true, liveApplied = true))
        check("GCT_NEEDS_REBOOT", QhsToggleResult(true))
        check("GCT_QHS_BT_FAILED", QhsToggleResult(false, btFailed = true))
        check("GCT_QHS_INCOMPATIBLE", QhsToggleResult(false, incompatibleNvm = true))
        check("GCT_QHS_UNRESOLVED", QhsToggleResult(false, unresolvedNvm = true))
        assertFalse(parse("GCT_LIVE_APPLIED\nGCT_QHS_BT_FAILED").success)
        assertFalse(parse("GCT_NEEDS_REBOOT", false).success)
        assertFalse(parse("GCT_LIVE_APPLIED_suffix").success)
        assertFalse(parse("").success)
        assertTrue(QhsToggleResult.from(RootResult(false, "Denied", true)).rootDenied)
    }

    @Test fun qhsPreservesDiagnosticsWithoutAnOutcomeMarker() {
        val output = "QHS persist_qhs failed (modules_update)\nQHS clear_qhs failed"
        assertEquals(QhsToggleResult(false, output = output), QhsToggleResult.from(RootResult(false, output)))
        assertEquals(QhsToggleResult(false, rootDenied = true, output = "Denied"),
            QhsToggleResult.from(RootResult(false, "Denied", rootDenied = true)))
    }

    @Test fun liveDirectoriesRejectLinksAndCheckRootOwnershipBeforeRepairingPermissions() {
        val checks = $$"""
            [ ! -L "$LIVE_DIR" ] && mkdir -p "$LIVE_DIR" &&
                [ "$(stat -c '%u' "$LIVE_DIR")" = 0 ] && chmod 0700 "$LIVE_DIR" &&
                [ ! -L "$LIVE_DIR/bin" ] && mkdir -p "$LIVE_DIR/bin" &&
                [ "$(stat -c '%u' "$LIVE_DIR/bin")" = 0 ] && chmod 0700 "$LIVE_DIR/bin" || return 1
        """.trimIndent().replace(Regex("\\s+"), " ")
        for (action in listOf("apply", "qhs-on 'chip.b3f'", "qhs-off")) {
            val command = CompanionModuleInstaller.bundleCommand(File("companion"), action)
            val prepare = command.substringAfter("prepare_live() {").substringBefore("work=$(mktemp")
            assertTrue(action, checks in prepare.replace(Regex("\\s+"), " "))
            assertFalse(action, "%u:%a" in prepare)
        }
    }

    @Test fun installUsesOnlyAnIsolatedRootDirectoryAndCleansItOnExit() {
        val command = CompanionModuleInstaller.bundleCommand(File("companion"), "apply")
        assertTrue("install_dir=$(mktemp -d /data/adb/gct_companion_install.XXXXXX) || return 1" in command)
        assertFalse("/data/local/tmp" in command)
        assertTrue("trap cleanup EXIT" in command)
        assertTrue($$"""rm -rf "$install_dir"""" in command)
    }

    @Test fun liveExtractionUsesOnlyKnownFilesAndRejectsAnIncompleteBundle() {
        val root = Files.createTempDirectory("companion-test").toFile()
        try {
            val zip = root.resolve("module.zip")
            val live = root.resolve("live")
            val entries = listOf("bin/codec_patcher", "live_apply.sh", "qhs.sh", "apm.sh", "audio.sh", "module.prop")
            fun writeBundle(names: List<String>) {
                ZipOutputStream(zip.outputStream()).use { stream ->
                    for (name in names) {
                        stream.putNextEntry(ZipEntry(name))
                        stream.write(name.toByteArray())
                        stream.closeEntry()
                    }
                }
            }
            writeBundle(entries + listOf("../outside", "service.sh", "system/vendor/firmware/nvm"))
            CompanionModuleInstaller.extractLiveFiles(zip, live)
            for (name in entries) assertEquals(name, live.resolve(name).readText())
            assertFalse(root.resolve("outside").exists())
            assertFalse(live.resolve("service.sh").exists())
            assertFalse(live.resolve("system").exists())
            writeBundle(entries - "live_apply.sh")
            assertTrue(runCatching { CompanionModuleInstaller.extractLiveFiles(zip, live) }.isFailure)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun rootDenialIsDistinctFromInstallerFailure() {
        assertTrue(InstallResult(RootResult(false, "Denied", rootDenied = true)).rootDenied)
        assertFalse(InstallResult(RootResult(false, "Unsupported HAL")).rootDenied)
    }

    @Test fun outputIsBoundedAndInheritedPipeDoesNotDiscardTheMarker() {
        val stream = "a".repeat(100000).byteInputStream()
        assertTrue(CompanionModuleInstaller.Output(stream).collect().length == 65536)
        assertTrue(stream.available() == 0)
        val pipe = java.io.PipedInputStream()
        java.io.PipedOutputStream(pipe).use { writer ->
            writer.write("GCT_ROOT_GRANTED".toByteArray())
            val output = CompanionModuleInstaller.Output(pipe)
            assertTrue(output.collect(500) == "GCT_ROOT_GRANTED")
            assertTrue(output.timedOut)
            assertTrue(runCatching { writer.write(0) }.isFailure)
        }
    }
}
