package net.ryuya_dev.galaxycodectools

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.text.format.DateFormat
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat.Type
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.MutableLiveData
import com.google.android.material.R as M
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.radiobutton.MaterialRadioButton
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.io.File
import java.util.Date
import kotlin.concurrent.thread

internal fun needsBluetoothToggleForAdaptive(
    settings: CodecSettings, report: Snapshot, companionActive: Boolean,
): Boolean = report.updatedAt > 0 && settings.masterEnabled && settings.unlockAptxAdaptive && companionActive &&
    report.status["aptx_ad_ready"] == "1" && 5 !in CodecEvidence.from(report).supported

internal fun needsBluetoothToggleForAptxLl(settings: CodecSettings, report: Snapshot): Boolean =
    report.updatedAt > 0 && settings.masterEnabled && settings.unlockAptxLl &&
        report.status["aptx_ll_ready"] == "1" && 10 !in CodecEvidence.from(report).supported

class MainActivity : AppCompatActivity() {
    private val bundledVersion = BuildConfig.COMPANION_VERSION_NAME
    private val pendingStage get() = CompanionModuleInstaller.pendingStage(this)
    private val pendingReboot get() = pendingStage != null
    private val modulePending get() = pendingStage?.modulePending == true
    private val store by lazy { ConfigStore(this) }
    private val logs by lazy { DiagnosticLogStore(applicationContext) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private var started = false
    private var observingLog = false
    private var logPreview: LogPreviewRefresh? = null
    private val logObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) = refreshLog()
    }

    private fun refreshLog() {
        if (started) logPreview?.request()
    }

    private fun observeLog() {
        if (!started || observingLog || logPreview == null) return
        contentResolver.registerContentObserver(ConfigProvider.LOGS, false, logObserver)
        observingLog = true
        refreshLog()
    }

    private fun stopLogPreview() {
        if (observingLog) contentResolver.unregisterContentObserver(logObserver)
        observingLog = false
        logPreview?.cancel()
    }
    private val exportReport = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) diagnosticTask(R.string.diagnostic_save_failed, {
            val report = fullReport()
            requireNotNull(contentResolver.openOutputStream(uri, "wt")).bufferedWriter().use { it.write(report) }
        }) { message(R.string.diagnostic_saved) }
    }

    private lateinit var settings: CodecSettings
    private lateinit var navigation: BottomNavigationView
    private lateinit var content: LinearLayout
    private lateinit var scroll: ScrollView
    private val customEdits = CustomPriorityEdits(
        current = { settings.custom },
        schedule = { task, delay -> scroll.postDelayed(task, delay) },
        cancel = { scroll.removeCallbacks(it) },
        save = { save(settings.copy(custom = it), showMessage = false) },
    )
    private var filter: Category? = null
    private var update: (Snapshot) -> Unit = {}
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            "updatedAt", "settingsState", "systemState", "leAudioState", HFP_STATE_KEY -> update(store.snapshot())
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        settings = settingsFrom(store.read())
        filter = CodecCatalog.categories.find { it.name == state?.getString("filter") }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val root = column()
        val surface = color(M.attr.colorSurface)
        root.setBackgroundColor(surface)
        val frame = FrameLayout(this)
        scroll = ScrollView(this).apply {
            isSaveEnabled = false
            isVerticalScrollBarEnabled = false
        }
        content = column().apply { setPadding(dp(16), dp(16), dp(16), dp(28)) }
        scroll.addView(content, -1, -2)
        frame.addView(scroll, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER_HORIZONTAL))
        frame.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val width = (right - left).coerceAtMost(dp(704))
            if (width > 0 && scroll.layoutParams.width != width) {
                scroll.layoutParams = scroll.layoutParams.apply { this.width = width }
            }
        }
        root.addView(frame, LayoutParams(-1, 0, 1f))
        navigation = BottomNavigationView(this).apply {
            inflateMenu(R.menu.navigation)
            isSaveEnabled = false
            setOnItemSelectedListener { item ->
                show(item.itemId)
                true
            }
            setOnItemReselectedListener { scroll.smoothScrollTo(0, 0) }
        }
        root.addView(navigation, -1, -2)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safe = insets.getInsets(Type.systemBars() or Type.displayCutout() or Type.ime())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            androidx.core.view.WindowInsetsCompat.CONSUMED
        }
        setContentView(root)
        WindowCompat.getInsetsController(window, root).apply {
            val light = ColorUtils.calculateLuminance(surface) > 0.5
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
        ConfigStore.playbackUpdates.observe(this) {
            if (navigation.selectedItemId == R.id.nav_diagnostics) update(store.snapshot())
        }
        CompanionSession.operation.observe(this) {
            update(store.snapshot())
            if (!isFinishing && !isDestroyed) showCompanionResult()
        }
        val tab = state?.getInt("tab") ?: R.id.nav_settings
        if (tab == navigation.selectedItemId) show(tab) else navigation.selectedItemId = tab
        if (state != null) scroll.post { scroll.scrollTo(0, state.getInt("scroll")) }
    }

    override fun onStart() {
        super.onStart()
        checkCompanionUpdate(automatic = true)
        store.reports.registerOnSharedPreferenceChangeListener(listener)
        started = true
        observeLog()
        if (navigation.selectedItemId == R.id.nav_diagnostics) {
            runCatching { contentResolver.notifyChange(ConfigProvider.REFRESH, null, 0) }
        }
        update(store.snapshot())
    }

    override fun onStop() {
        customEdits.flush()
        scroll.removeCallbacks(reminder)
        store.reports.unregisterOnSharedPreferenceChangeListener(listener)
        started = false
        stopLogPreview()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("tab", navigation.selectedItemId)
        outState.putInt("scroll", scroll.scrollY)
        outState.putString("filter", filter?.name)
        super.onSaveInstanceState(outState)
    }

    private fun show(tab: Int) {
        customEdits.flush()
        WindowCompat.getInsetsController(window, scroll).hide(Type.ime())
        stopLogPreview()
        logPreview = null
        content.removeAllViews()
        val heading = when (tab) {
            R.id.nav_catalog -> R.string.catalog
            R.id.nav_diagnostics -> R.string.diagnostics
            else -> R.string.app_name
        }
        content.label(getString(heading), M.style.TextAppearance_Material3_HeadlineMedium, M.attr.colorOnSurface)
            .apply {
                isAccessibilityHeading = true
                setPadding(dp(4), dp(8), 0, dp(18))
            }
        when (tab) {
            R.id.nav_catalog -> catalog()
            R.id.nav_diagnostics -> diagnostics()
            else -> preferences()
        }
        update(store.snapshot())
        scroll.scrollTo(0, 0)
    }

    private fun companionBanner(): (CompanionOperation?, CompanionStage?) -> Unit {
        val banner = card()
        val container = banner.parent as MaterialCardView
        container.setCardBackgroundColor(color(M.attr.colorPrimaryContainer))
        val status = banner.label("", M.style.TextAppearance_Material3_TitleMedium, M.attr.colorOnPrimaryContainer)
        val progress = LinearProgressIndicator(this).apply {
            isIndeterminate = true
            banner.addView(this, LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }
        val ready = banner.label(getString(R.string.companion_ready, bundledVersion), attr = M.attr.colorOnPrimaryContainer)
        val qhs = banner.label("", attr = M.attr.colorOnPrimaryContainer)
        val warning = banner.label(getString(R.string.companion_metamodule_warning), attr = M.attr.colorOnPrimaryContainer)
        val reboot = MaterialButton(this).apply {
            setText(R.string.companion_reboot_now)
            setOnClickListener { confirmReboot() }
            banner.addView(this, -1, -2)
        }
        return { operation, stage ->
            val pending = stage != null
            container.isVisible = operation != null || pending
            status.text = when (operation) {
                CompanionOperation.INSTALL -> getString(R.string.companion_installing, bundledVersion)
                CompanionOperation.UPDATE -> getString(R.string.companion_updating, bundledVersion)
                CompanionOperation.QHS -> getString(R.string.qhs_preparing)
                CompanionOperation.ADSP_CAPTURE -> getString(R.string.adsp_capturing)
                CompanionOperation.REBOOT -> getString(R.string.companion_rebooting)
                null -> getString(R.string.companion_pending)
            }
            progress.isVisible = operation != null
            ready.isVisible = stage?.modulePending == true
            qhs.isVisible = stage?.qhsEnabled != null
            qhs.setText(if (stage?.qhsEnabled == true) R.string.qhs_pending_on else R.string.qhs_pending_off)
            warning.isVisible = stage?.noMetamoduleWarning == true
            reboot.isVisible = pending
            reboot.isEnabled = operation == null
        }
    }

    private fun preferences() {
        val updateBanner = companionBanner()
        val status = sectionCard(R.string.status_title)
        val badges = status.row()
        val badge = badges.badge()
        val module = badges.badge()
        val summary = status.label("")
        val reset = status.button(R.string.reset) {
            store.reset()
            requestRefresh()
            update(store.snapshot())
            appEvent("crash_guard_reset")
            message(R.string.reset_done)
        }
        status.divider()
        val master = status.toggle(getString(R.string.master), R.string.master_hint,
            settings.masterEnabled, singleLineHint = true) {
            save(settings.copy(masterEnabled = it))
        }
        status.divider()
        val shortcuts = status.row()
        shortcuts.rowButton(R.string.open_bt) { open(Settings.ACTION_BLUETOOTH_SETTINGS) }
        shortcuts.rowButton(R.string.open_dev) { open(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS) }

        val updateLeAudio = leAudioCard()
        val updateCalls = callsCard()

        val codecs = sectionCard(R.string.section_a2dp, R.string.unlock)
        val unlock = codecs.childColumn()
        val hd = unlock.toggle("aptX HD", R.string.unlock_hd, settings.unlockAptxHd, singleLineHint = true) {
            save(settings.copy(unlockAptxHd = it))
        }
        unlock.divider()
        val adaptive = unlock.toggle(getString(R.string.adaptive_experimental), R.string.adaptive_summary,
            settings.unlockAptxAdaptive)
        unlock.divider()
        val qhs = unlock.toggle(getString(R.string.qhs_switch), R.string.qhs_summary, false)
        unlock.divider()
        unlock.toggle("LHDC v5", R.string.unlock_lhdc, settings.unlockLhdcv5, singleLineHint = true) {
            save(settings.copy(unlockLhdcv5 = it))
        }
        unlock.divider()
        unlock.toggle("Opus (A2DP)", R.string.unlock_opus, settings.unlockOpus, singleLineHint = true) {
            save(settings.copy(unlockOpus = it))
        }
        unlock.divider()
        val aptxLl = unlock.toggle("aptX Low Latency", R.string.aptx_ll_summary, settings.unlockAptxLl) {
            save(settings.copy(unlockAptxLl = it))
        }
        codecs.expandableDetails(R.string.details_show, listOf(
            adaptive.text to R.string.unlock_adaptive,
            qhs.text to R.string.qhs_hint,
            aptxLl.text to R.string.unlock_aptx_ll,
        ))
        val updateCodecs = codecs.bindControls(unlock)
        val updateTuning = playbackTuningCard(hd)
        val updatePriority = priorityCard()

        val companionPanel = sectionCard(R.string.section_companion)
        val statusColor = color(M.attr.colorOnSurfaceVariant)
        val errorColor = color(androidx.appcompat.R.attr.colorError)
        val companion = companionPanel.label("")
        val qhsState = companionPanel.label("")
        val measured = companionPanel.label("", attr = androidx.appcompat.R.attr.colorPrimary).apply {
            layoutParams.width = LayoutParams.MATCH_PARENT
            ellipsize = TextUtils.TruncateAt.END
            fitSingleLine()
        }
        val actions = companionPanel.row()
        val action = actions.rowButton(R.string.companion_install, M.attr.materialButtonTonalStyle) {
            installCompanion()
        }
        val check = actions.rowButton(R.string.check_companion_update) { checkCompanionUpdate(automatic = false) }
        val openDiagnostics = companionPanel.button(R.string.adsp_open_diagnostics) {
            navigation.selectedItemId = R.id.nav_diagnostics
        }

        val updateSink = sinkCard()
        appearanceCard()

        var requestedQhs = false
        qhs.setOnCheckedChangeListener { button, enable ->
            if (enable == requestedQhs) return@setOnCheckedChangeListener
            // 確認を取り消した場合や準備に失敗した場合は元の設定を維持する。
            button.isChecked = requestedQhs
            requestQhs(enable)
        }
        fun updateCompanion(props: Map<String, String>, supported: Boolean) {
            val stage = pendingStage
            val pending = stage?.modulePending == true
            val state = companionInstallState(props, pending)
            val operation = CompanionSession.operation.value
            updateBanner(operation, stage)
            // 再起動待ちはバナーで案内し、ここには現在の適用状態を表示する。
            companion.text = companionStatus(props)
            val failed = when (SnapdragonGuard.companionState(props)) {
                CompanionState.NO_METAMODULE, CompanionState.MOUNT_FAILED, CompanionState.PATCH_FAILED -> true
                else -> false
            }
            companion.setTextColor(if (failed) errorColor else statusColor)
            val canManage = supported && operation == null
            check.isEnabled = canManage
            action.isEnabled = canManage
            openDiagnostics.isEnabled = canManage
            action.text = getString(state.actionLabel, bundledVersion)
            requestedQhs = CompanionModuleInstaller.qhsRequested(this, props, stage)
            qhs.isChecked = requestedQhs
            qhs.isEnabled = master.isChecked && (supported || qhs.isChecked) && operation == null
            qhsState.text = qhsStatus(props)
            val qhsFailed = when (SnapdragonGuard.qhsNvmState(props)) {
                QhsNvmState.PATCH_FAILED, QhsNvmState.UNRESOLVED_NVM, QhsNvmState.NO_METAMODULE,
                QhsNvmState.MOUNT_FAILED, QhsNvmState.AUTO_ROLLBACK, QhsNvmState.BT_FAILED -> true
                QhsNvmState.ACTIVE, QhsNvmState.DISABLED -> false
            }
            qhsState.setTextColor(if (qhsFailed) errorColor else statusColor)
            val last = CompanionSession.lastAdspTelemetry
            measured.isVisible = last != null
            measured.text = last?.let { adspSummary(it) }
            adaptive.isEnabled = supported && master.isChecked && operation == null
        }
        adaptive.setOnCheckedChangeListener { button, on ->
            // スイッチを保存済みの状態に戻したときは、変更処理を繰り返さない。
            if (on == settings.unlockAptxAdaptive) return@setOnCheckedChangeListener
            val props = deviceProperties(store.snapshot())
            if (!SnapdragonGuard.canSetAptxAdaptive(on, props)) {
                button.isChecked = false
                update(store.snapshot())
                showCompanionWarning(SnapdragonGuard.companionState(props))
                return@setOnCheckedChangeListener
            }
            save(settings.copy(unlockAptxAdaptive = on))
        }

        val local = SnapdragonGuard.supported(SnapdragonGuard.properties())
        update = { report ->
            val known = report.updatedAt > 0
            val supported = if (known) report.snapdragonSupported else local
            badge.pill(if (supported) R.string.supported else R.string.status_unsupported,
                if (supported) Tone.PRIMARY else Tone.ERROR)
            val state = report.status["state"]
            val btBlocked = state == "crash_guard"
            val settingsBlocked = report.settingsState == "crash_guard"
            val systemBlocked = report.systemState == "crash_guard"
            val crashGuard = btBlocked || settingsBlocked || systemBlocked
            reset.isVisible = crashGuard
            when {
                crashGuard -> module.pill(R.string.status_protected, Tone.ERROR)
                !supported -> module.pill(R.string.status_stopped, Tone.ERROR)
                !master.isChecked || state == "disabled" -> module.pill(R.string.status_stopped, Tone.NEUTRAL)
                !known || state == "waiting_api" || state == "waiting_library" || state == "config_unavailable" ->
                    module.pill(R.string.status_waiting, Tone.NEUTRAL)
                report.hookReady && state == "installed" -> module.pill(R.string.running, Tone.SECONDARY)
                else -> module.pill(R.string.status_partial, Tone.ERROR)
            }
            val nativeState = when (state) {
                "installed" -> R.string.installed
                "partial" -> R.string.partial
                "waiting_api", "waiting_library" -> R.string.unknown
                "signature_not_found" -> R.string.signature_missing
                "hook_failed", "startup_error", "jni_error" -> R.string.hook_failed
                "config_unavailable" -> R.string.config_unavailable
                else -> R.string.missing
            }
            val props = deviceProperties(report)
            summary.text = buildList {
                if (known) {
                    add("${getString(R.string.native_hooks)} · ${getString(nativeState)}")
                    add(updated(report))
                }
                if (systemBlocked) {
                    add(getString(R.string.system_blocked))
                } else if (supported && settings.masterEnabled &&
                    (settings.fastSampleRateSwitch || settings.keepHighQualityInVoip || settings.disableBluetoothMic)) {
                    val systemStatus = when (report.systemState.substringBefore(';')) {
                        "installed" -> R.string.system_running
                        "partial" -> R.string.system_partial
                        "unmatched" -> R.string.system_unmatched
                        else -> R.string.status_system_waiting
                    }
                    add(getString(systemStatus))
                }
                if (needsBluetoothToggleForAdaptive(settings, report, SnapdragonGuard.aptxAdaptiveCompanionActive(props)))
                    add(getString(R.string.adaptive_bt_toggle_required))
                if (needsBluetoothToggleForAptxLl(settings, report))
                    add(getString(R.string.aptx_ll_bt_toggle_required))
                if (btBlocked) add(getString(R.string.blocked))
                if (settingsBlocked) add(getString(R.string.settings_blocked))
            }.joinToString("\n")
            summary.isVisible = summary.text.isNotEmpty()
            master.isEnabled = supported
            val available = supported && master.isChecked
            updateLeAudio(available)
            updateCalls(available)
            updateCodecs(available)
            updateTuning(available)
            updatePriority(available)
            updateSink(available)
            // 一括設定の後で、処理中のスイッチと主スイッチに依存しない追加モジュールの操作可否を反映する。
            updateCompanion(props, supported)
        }
    }

    private fun View.enableTree(enabled: Boolean) {
        isEnabled = enabled
        if (this is android.view.ViewGroup) for (i in 0 until childCount) getChildAt(i).enableTree(enabled)
    }

    private fun LinearLayout.bindControls(
        controls: LinearLayout, updateChildren: (Boolean) -> Unit = {},
    ): (Boolean) -> Unit {
        val card = parent as MaterialCardView
        return { enabled ->
            // 補足パネルは設定を無効にしている間も開閉できるようにする。
            card.alpha = if (enabled) 1f else 0.55f
            controls.enableTree(enabled)
            updateChildren(enabled)
        }
    }

    private fun leAudioCard(): (Boolean) -> Unit {
        val panel = sectionCard(R.string.section_le_audio)
        val controls = panel.childColumn()
        val enabled = controls.toggle(getString(R.string.le_audio_enable), R.string.le_audio_summary,
            settings.leAudioEnabled) {
            save(settings.copy(leAudioEnabled = it))
        }
        val leAudioOptions = controls.childColumn()
        leAudioOptions.divider()
        val profile = leAudioOptions.subheading(R.string.le_audio_mode)
        val group = MaterialButtonToggleGroup(this).apply {
            orientation = LinearLayout.HORIZONTAL
            isSingleSelection = true
            isSelectionRequired = true
        }
        leAudioOptions.addView(group, -1, -2)
        for (mode in LeAudioMode.entries) {
            val button = MaterialButton(this, null, M.attr.materialButtonOutlinedStyle).apply {
                id = View.generateViewId()
                setText(when (mode) {
                    LeAudioMode.AUTO -> R.string.le_audio_auto
                    LeAudioMode.HIGH_QUALITY -> R.string.le_audio_quality
                    LeAudioMode.LOW_LATENCY -> R.string.le_audio_latency
                })
                setPaddingRelative(dp(4), paddingTop, dp(4), paddingBottom)
                fitSingleLine()
            }
            group.addView(button, LayoutParams(0, -2, 1f))
            if (settings.leAudioMode == mode) group.check(button.id)
            button.addOnCheckedChangeListener { _, checked ->
                if (checked) save(settings.copy(leAudioMode = mode))
            }
        }
        leAudioOptions.divider()
        val opus = leAudioOptions.toggle(getString(R.string.le_audio_opus), R.string.le_audio_opus_summary,
            settings.leAudioUnlockOpus) {
            save(settings.copy(leAudioUnlockOpus = it))
        }
        controls.divider()
        val auracast = controls.toggle(getString(R.string.le_audio_auracast),
            R.string.le_audio_auracast_summary, settings.leAudioAuracastHighQuality, singleLineHint = true) {
            save(settings.copy(leAudioAuracastHighQuality = it))
        }
        val probe = MaterialButton(this, null, M.attr.materialButtonTonalStyle).apply {
            setText(R.string.le_audio_probe)
            setOnClickListener {
                appEvent("leaudio_probe", "request")
                ConfigProvider.requestLeAudioProbe {
                    contentResolver.notifyChange(ConfigProvider.LE_AUDIO_PROBE, null, 0)
                }.onSuccess { message(R.string.le_audio_probe_sent) }
                    .onFailure { message(R.string.le_audio_probe_failed) }
            }
        }
        controls.addView(probe, LayoutParams(-1, -2).apply { topMargin = dp(10) })
        controls.divider()
        val codecExtension = controls.toggle(getString(R.string.le_audio_codec_extension),
            R.string.le_audio_codec_extension_summary, settings.leAudioCodecExtension, singleLineHint = true) {
            save(settings.copy(leAudioCodecExtension = it))
        }
        panel.expandableDetails(R.string.details_show, listOf(
            enabled.text to R.string.le_audio_hint,
            profile.text to R.string.le_audio_mode_hint,
            opus.text to R.string.le_audio_opus_hint,
            auracast.text to R.string.le_audio_auracast_hint,
            probe.text to R.string.le_audio_probe_hint,
            codecExtension.text to R.string.le_audio_codec_extension_hint,
        ))
        return panel.bindControls(controls) {
            leAudioOptions.isVisible = enabled.isChecked
            probe.isVisible = enabled.isChecked || auracast.isChecked
        }
    }

    private fun callsCard(): (Boolean) -> Unit {
        val panel = sectionCard(R.string.section_hfp)
        val controls = panel.childColumn()
        val keepQuality = controls.toggle(getString(R.string.keep_quality_voip), R.string.keep_quality_voip_summary,
            settings.keepHighQualityInVoip) {
            save(settings.copy(keepHighQualityInVoip = it))
        }
        controls.divider()
        val disableMic = controls.toggle(getString(R.string.disable_bluetooth_mic), R.string.disable_bluetooth_mic_summary,
            settings.disableBluetoothMic) {
            save(settings.copy(disableBluetoothMic = it))
        }
        controls.divider()
        val lc3Swb = controls.toggle(getString(R.string.hfp_lc3_swb), R.string.hfp_lc3_swb_summary,
            settings.hfpLc3Swb) {
            save(settings.copy(hfpLc3Swb = it))
        }
        controls.divider()
        val aptxVoice = controls.toggle(getString(R.string.hfp_aptx_voice), R.string.hfp_aptx_voice_summary,
            settings.hfpAptxVoice) {
            save(settings.copy(hfpAptxVoice = it))
        }
        panel.expandableDetails(R.string.details_show, listOf(
            keepQuality.text to R.string.keep_quality_voip_hint,
            disableMic.text to R.string.disable_bluetooth_mic_hint,
            lc3Swb.text to R.string.hfp_lc3_swb_hint,
            aptxVoice.text to R.string.hfp_aptx_voice_hint,
        ))
        return panel.bindControls(controls)
    }

    private fun playbackTuningCard(hd: MaterialSwitch): (Boolean) -> Unit {
        val panel = card(R.string.playback_tuning)
        val controls = panel.childColumn()
        val fast = controls.toggle(getString(R.string.fast_sample_rate_switch), R.string.fast_sample_rate_summary,
            settings.fastSampleRateSwitch) {
            save(settings.copy(fastSampleRateSwitch = it))
        }
        controls.divider()
        val lowLatency = controls.toggle(getString(R.string.low_latency_mode), R.string.low_latency_summary,
            settings.lowLatencyMode) {
            save(settings.copy(lowLatencyMode = it))
        }
        val ullContainer = controls.childColumn().apply { setPaddingRelative(dp(12), 0, 0, 0) }
        val ultraLowLatency = ullContainer.toggle(getString(R.string.ultra_low_latency_mode),
            R.string.ultra_low_latency_hint, settings.ultraLowLatencyMode) {
            save(settings.copy(ultraLowLatencyMode = it))
        }
        controls.divider()
        controls.subheading(R.string.offload)
        controls.label(getString(R.string.offload_hint)).apply {
            layoutParams.width = LayoutParams.MATCH_PARENT
            fitSingleLine()
        }
        val hdOffload = controls.toggle("aptX HD", R.string.offload_hd, settings.offloadAptxHd) {
            save(settings.copy(offloadAptxHd = it))
        }
        controls.toggle("AAC", R.string.offload_aac, settings.offloadAac) {
            save(settings.copy(offloadAac = it))
        }
        val ldac = controls.toggle("LDAC", R.string.offload_ldac_summary, settings.offloadLdac) {
            save(settings.copy(offloadLdac = it))
        }
        panel.expandableDetails(R.string.details_show, listOf(
            fast.text to R.string.fast_sample_rate_hint,
            lowLatency.text to R.string.low_latency_hint,
            ultraLowLatency.text to R.string.ultra_low_latency_hint,
            ldac.text to R.string.offload_ldac,
        ))
        return panel.bindControls(controls) { available ->
            ullContainer.isVisible = lowLatency.isChecked
            hdOffload.isEnabled = available && hd.isChecked
        }
    }

    private fun priorityCard(): (Boolean) -> Unit {
        val panel = card(R.string.preset)
        val controls = panel.childColumn()
        val group = RadioGroup(this)
        controls.addView(group, -1, -2)
        val custom = column()
        for (preset in PriorityPreset.entries) {
            val (title, hint) = when (preset) {
                PriorityPreset.STOCK_ORDER -> R.string.stock_order to null
                PriorityPreset.UNIVERSAL_HQ -> R.string.priority_quality to R.string.priority_quality_summary
                PriorityPreset.LOW_LATENCY -> R.string.priority_latency to R.string.priority_latency_summary
                PriorityPreset.CUSTOM -> R.string.custom to null
            }
            val radio = MaterialRadioButton(this).apply {
                id = View.generateViewId()
                setText(title)
                minHeight = dp(48)
                isChecked = preset == settings.preset
                setOnClickListener {
                    customEdits.flush()
                    custom.isVisible = preset == PriorityPreset.CUSTOM
                    save(settings.copy(preset = preset))
                }
            }
            group.addView(radio, -1, -2)
            if (hint != null) {
                group.label(getString(hint), M.style.TextAppearance_Material3_BodySmall).apply {
                    layoutParams.width = LayoutParams.MATCH_PARENT
                    setPadding(dp(4), 0, 0, dp(8))
                    fitSingleLine()
                    setOnClickListener { radio.performClick() }
                }
            }
        }
        controls.addView(custom, -1, -2)
        custom.isVisible = settings.preset == PriorityPreset.CUSTOM
        custom.label(getString(R.string.custom_hint))
        for (entry in CodecCatalog.entries) {
            if (entry.domain != CodecDomain.A2DP) continue
            val index = entry.index ?: continue
            val field = TextInputLayout(this)
            field.hint = entry.name.substringBefore(" /")
            val input = TextInputEditText(field.context).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                filters = arrayOf(InputFilter.LengthFilter(6))
                setSingleLine()
                setText(settings.custom.getValue(index).toString())
                var formatting = false
                doAfterTextChanged { value ->
                    if (!formatting) customEdits.edit(index, value.toString().toIntOrNull())
                }
                setOnFocusChangeListener { _, focused ->
                    if (!focused) {
                        customEdits.flush()
                        val committed = settings.custom.getValue(index).toString()
                        if (text.toString() != committed) {
                            formatting = true
                            setText(committed)
                            formatting = false
                        }
                    }
                }
            }
            field.addView(input, -1, -2)
            custom.addView(field, LayoutParams(-1, -2).apply { topMargin = dp(10) })
        }
        return panel.bindControls(controls)
    }

    private fun sinkCard(): (Boolean) -> Unit {
        val panel = sectionCard(R.string.section_sink)
        val controls = panel.childColumn()
        val sinkMode = controls.toggle(getString(R.string.sink_mode), R.string.sink_mode_summary, settings.a2dpSinkMode) {
            save(settings.copy(a2dpSinkMode = it))
        }
        val sinkOptions = controls.childColumn()
        sinkOptions.divider()
        val sinkAac = sinkOptions.toggle(getString(R.string.sink_aac), R.string.sink_aac_summary,
            settings.unlockSinkAac) {
            save(settings.copy(unlockSinkAac = it))
        }
        sinkOptions.divider()
        val sinkOpus = sinkOptions.toggle(getString(R.string.sink_opus), R.string.sink_opus_summary,
            settings.unlockSinkOpus) {
            save(settings.copy(unlockSinkOpus = it))
        }
        panel.expandableDetails(R.string.sink_details_show, listOf(
            sinkMode.text to R.string.sink_mode_hint,
            sinkAac.text to R.string.sink_aac_hint,
            sinkOpus.text to R.string.sink_opus_hint,
            getString(R.string.sink_avdtp_title) to R.string.sink_avdtp_hint,
        ))
        return panel.bindControls(controls) {
            sinkOptions.isVisible = sinkMode.isChecked
        }
    }

    private fun appearanceCard() {
        val info = sectionCard(R.string.appearance)
        val dynamic = isMaterialYouSupported()
        info.toggle(getString(R.string.dynamic_color),
            if (dynamic) R.string.material_you_summary else R.string.material_you_unavailable,
            dynamic && isMaterialYouEnabled(this)) {
            setMaterialYouEnabled(this, it)
            appEvent("settings", "dynamic=$it")
            recreate()
        }.isEnabled = dynamic
        info.divider()
        info.button(R.string.credits_licenses) { startActivity(Intent(this, LicensesActivity::class.java)) }
        info.label(getString(R.string.version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE))
    }

    private fun requestRefresh() = runCatching {
        contentResolver.notifyChange(ConfigProvider.REFRESH, null, 0)
    }.onFailure { message(R.string.refresh_failed) }

    private fun save(next: CodecSettings, showMessage: Boolean = true) {
        if (next == settings) return
        val latencyChanged = settings.lowLatencyMode != next.lowLatencyMode ||
            settings.ultraLowLatencyMode != next.ultraLowLatencyMode
        val sinkChanged = settings.a2dpSinkMode != next.a2dpSinkMode ||
            settings.sinkCodecs != next.sinkCodecs
        val previous = DiagnosticReportBuilder.settingsFields(settings)
        val changes = DiagnosticReportBuilder.settingsFields(next).filter { (key, value) -> previous[key] != value }
        appEvent("settings", changes.entries.joinToString())
        settings = next
        store.save(next)
        scroll.removeCallbacks(reminder)
        if (showMessage) update(store.snapshot())
        if (requestRefresh().isFailure) return
        if (showMessage) {
            message(when {
                changes.keys == setOf("fastSampleRateSwitch") -> R.string.fast_sample_rate_saved
                LE_AUDIO_CODEC_EXTENSION_KEY in changes || "leAudioUnlockOpus" in changes ||
                    ("leAudioEnabled" in changes && next.leAudioUnlockOpus) -> R.string.le_audio_offload_saved
                AURACAST_HIGH_QUALITY_KEY in changes || "leAudioEnabled" in changes ||
                    "leAudioMode" in changes -> R.string.le_audio_saved
                HFP_LC3_SWB_KEY in changes || HFP_APTX_VOICE_KEY in changes -> R.string.hfp_saved
                KEEP_HIGH_QUALITY_IN_VOIP_KEY in changes || DISABLE_BLUETOOTH_MIC_KEY in changes ->
                    R.string.call_audio_saved
                latencyChanged -> R.string.low_latency_saved
                sinkChanged -> R.string.sink_saved
                else -> R.string.restart
            })
        } else {
            scroll.postDelayed(reminder, 750)
        }
    }

    private val reminder = Runnable { message(R.string.restart) }

    private fun domainLabel(domain: CodecDomain) = getString(when (domain) {
        CodecDomain.A2DP -> R.string.domain_a2dp
        CodecDomain.LE_AUDIO -> R.string.domain_le_audio
        CodecDomain.HFP -> R.string.domain_hfp
    })

    private fun profileSummary(report: Snapshot, props: Map<String, String>): String {
        val qhs = SnapdragonGuard.qhsNvmActive(props)
        val source = CodecCatalog.sourceCodecs(report, qhs)
            .joinToString(", ").ifBlank { getString(R.string.unknown) }
        val sink = when (report.sinkMode) {
            true -> CodecCatalog.sinkCodecs(report).joinToString(" / ")
            false -> getString(R.string.disabled)
            null -> getString(R.string.unknown)
        }
        return buildString {
            append(getString(R.string.profile_summary, source, sink))
            for (domain in listOf(CodecDomain.LE_AUDIO, CodecDomain.HFP)) {
                val codecs = CodecCatalog.entries.filter { it.domain == domain }.mapNotNull { entry ->
                    when (CodecCatalog.state(entry, report, qhs)) {
                        CodecState.DISABLED, CodecState.UNSUPPORTED -> null
                        else -> entry.name.removeSuffix(" (LE Audio)").removeSuffix(" (Broadcast)").removePrefix("HFP ")
                    }
                }
                val summary = codecs.joinToString(", ").ifBlank {
                    getString(if (CodecCatalog.waiting(domain, report)) R.string.unknown else R.string.no_enabled_codecs)
                }
                append("\n${domainLabel(domain)} · $summary")
            }
        }
    }

    private fun catalog() {
        val profiles = card(R.string.profiles).label("")
        val chips = ChipGroup(this).apply {
            isSingleSelection = true
            isSelectionRequired = true
        }
        content.addView(chips, -1, -2)
        val entries = CodecCatalog.entries
        content.label(getString(R.string.counts, entries.size, entries.count { it.category == Category.UNLOCKABLE },
            entries.count { it.category == Category.STOCK_ENHANCEABLE }, entries.count { it.category == Category.UNSUPPORTED }),
            M.style.TextAppearance_Material3_TitleSmall, androidx.appcompat.R.attr.colorPrimary)
        val note = content.label("")
        val panels = entries.associateWith { entry ->
            val panel = card()
            val header = panel.row()
            header.label(domainLabel(entry.domain), M.style.TextAppearance_Material3_LabelLarge,
                androidx.appcompat.R.attr.colorPrimary).layoutParams = LayoutParams(0, -2, 1f)
            val badge = header.label("")
            panel.label(entry.name, M.style.TextAppearance_Material3_TitleLarge, M.attr.colorOnSurface)
                .isAccessibilityHeading = true
            val specs = entry.specs { getString(R.string.bitrate_limit, it) }
            panel.label(specs, M.style.TextAppearance_Material3_BodyMedium, androidx.appcompat.R.attr.colorPrimary)
            panel.section(R.string.stock_label, entry.stock)
            panel.section(if (entry.category == Category.UNSUPPORTED) R.string.reason else R.string.change_label, entry.change)
            (panel.parent as View) to badge
        }
        val filters = listOf(null to R.string.all, Category.UNLOCKABLE to R.string.unlockable,
            Category.STOCK_ENHANCEABLE to R.string.standard, Category.UNSUPPORTED to R.string.excluded)
        for ((category, title) in filters) {
            if (category != null && category !in CodecCatalog.categories) continue
            chips.addView(Chip(this).apply {
                id = View.generateViewId()
                setText(title)
                isCheckable = true
                isChecked = category == filter
                setOnClickListener {
                    filter = category
                    update(store.snapshot())
                }
            })
        }
        update = { report ->
            val props = deviceProperties(report)
            profiles.text = profileSummary(report, props)
            val qhs = SnapdragonGuard.qhsNvmActive(props)
            note.text = getString(if (CodecDomain.entries.all { CodecCatalog.waiting(it, report) })
                R.string.no_data else R.string.evidence)
            for ((entry, views) in panels) {
                val (card, badge) = views
                card.isVisible = filter == null || entry.category == filter
                if (entry.category != Category.UNSUPPORTED && CodecCatalog.waiting(entry.domain, report)) {
                    badge.pill(R.string.unknown, Tone.NEUTRAL)
                } else when (CodecCatalog.state(entry, report, qhs)) {
                    CodecState.ACTIVE_ADSP -> badge.pill(R.string.active_adsp, Tone.PRIMARY)
                    CodecState.ACTIVE_SW -> badge.pill(R.string.active_sw, Tone.SECONDARY)
                    CodecState.UNLOCKED_ADSP -> badge.pill(R.string.unlocked_adsp, Tone.PRIMARY)
                    CodecState.UNLOCKED_SW -> badge.pill(R.string.unlocked_sw, Tone.SECONDARY)
                    CodecState.UNSUPPORTED -> badge.pill(R.string.excluded, Tone.ERROR)
                    CodecState.DISABLED -> badge.pill(R.string.disabled, Tone.NEUTRAL)
                }
            }
        }
    }

    private fun appEvent(event: String, detail: String = "") {
        runCatching {
            val app = applicationContext
            diagnosticWorker.execute {
                runCatching {
                    if (logs.append("I", "APP", event, detail)) {
                        app.contentResolver.notifyChange(ConfigProvider.LOGS, null, 0)
                    }
                }
            }
        }
    }

    private fun <T> diagnosticTask(failure: Int, work: () -> T, complete: (T) -> Unit) {
        diagnosticWorker.execute {
            val result = runCatching(work)
            runOnUiThread {
                if (!isDestroyed && !isFinishing) {
                    runCatching { complete(result.getOrThrow()) }.onFailure { message(failure) }
                }
            }
        }
    }

    private fun deviceProperties(snapshot: Snapshot) =
        SnapdragonGuard.deviceProperties(SnapdragonGuard.properties(), snapshot.properties)

    private fun fullReport(): String {
        val snapshot = store.snapshot()
        val props = deviceProperties(snapshot)
        val device = linkedMapOf(
            "Manufacturer" to Build.MANUFACTURER, "Model" to Build.MODEL, "Device" to Build.DEVICE,
            "Android" to Build.VERSION.RELEASE, "SDK" to Build.VERSION.SDK_INT.toString(),
            "One UI" to SnapdragonGuard.oneUi(props), "Display" to Build.DISPLAY,
            "Fingerprint" to Build.FINGERPRINT, "profiles" to profileSummary(snapshot, props),
        )
        device.putAll(props)
        for (name in listOf("com.android.bluetooth", "com.android.settings")) {
            device[name] = runCatching {
                val info = packageManager.getPackageInfo(name, PackageManager.PackageInfoFlags.of(0))
                "${info.versionName} (${info.longVersionCode})"
            }.getOrDefault("—")
        }
        return DiagnosticReportBuilder.build(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE,
            device, settingsFrom(store.read()), snapshot, logs.readLines(),
            adspTelemetry = CompanionSession.lastAdspTelemetry)
    }

    private fun shareReport() {
        diagnosticTask(R.string.diagnostic_share_failed, {
            val directory = File(cacheDir, "diagnostics")
            check(directory.isDirectory || directory.mkdirs())
            val expiry = System.currentTimeMillis() - 86_400_000L
            directory.listFiles()?.filter { it.isFile && it.lastModified() < expiry }?.forEach { it.delete() }
            val name = DiagnosticReportBuilder.fileName()
            val file = File(directory, name).let {
                if (it.exists()) File.createTempFile(name.removeSuffix(".txt") + "-", ".txt", directory) else it
            }
            file.writeText(fullReport(), Charsets.UTF_8)
            FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        }) { uri ->
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri(null, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, getString(R.string.diagnostic_share)))
        }
    }

    private fun diagnosticLogCard() {
        val panel = card(R.string.diagnostic_log)
        val count = panel.label("")
        panel.button(R.string.diagnostic_export) {
            runCatching { exportReport.launch(DiagnosticReportBuilder.fileName()) }
                .onFailure { message(R.string.diagnostic_save_failed) }
        }
        panel.button(R.string.diagnostic_share) { shareReport() }
        panel.button(R.string.copy) {
            diagnosticTask(R.string.diagnostic_copy_failed, ::fullReport) { report ->
                requireNotNull(getSystemService(ClipboardManager::class.java))
                    .setPrimaryClip(ClipData.newPlainText(title, report))
                message(R.string.catalog_copied)
            }
        }
        panel.button(R.string.diagnostic_clear) {
            diagnosticTask(R.string.diagnostic_clear_failed, { logs.clear() }) {
                refreshLog()
                message(R.string.diagnostic_cleared)
            }
        }
        val preview = panel.reportText()
        logPreview = LogPreviewRefresh(
            schedule = { mainHandler.postDelayed(it, 120L) },
            cancelScheduled = mainHandler::removeCallbacks,
            execute = { diagnosticWorker.execute(it) },
            cancelQueued = { diagnosticWorker.remove(it) },
            dispatch = { mainHandler.post(it) },
            read = { logs.preview() },
        ) { result ->
            if (isFinishing || isDestroyed) return@LogPreviewRefresh
            result.onSuccess { (total, recent) ->
                count.text = if (total == 0) getString(R.string.diagnostic_empty)
                    else getString(R.string.diagnostic_count, total, recent.size)
                preview.text = recent.joinToString("\n")
                preview.isVisible = recent.isNotEmpty()
            }.onFailure { message(R.string.diagnostic_read_failed) }
        }
        observeLog()
    }

    private fun requestQhs(enabled: Boolean) {
        if (CompanionSession.operation.value != null) return
        if (!enabled) {
            changeQhs(false, null)
            return
        }
        val props = SnapdragonGuard.properties()
        if (!canStageQhs(props, pendingStage)) {
            val state = companionInstallState(props, modulePending)
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.qhs_title)
                .setMessage(R.string.qhs_requires_companion)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(getString(state.actionLabel, bundledVersion)) { _, _ ->
                    installCompanion(state = state)
                }.show()
            return
        }
        val expected = SnapdragonGuard.extractBtNvmFileName(props[SnapdragonGuard.BT_NV_VER])
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.qhs_title)
            .setMessage(R.string.qhs_confirm)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.qhs_enable) { _, _ -> changeQhs(true, expected) }
            .show()
    }

    private fun changeQhs(enabled: Boolean, expected: String?) {
        if (CompanionSession.operation.value != null) return
        CompanionSession.operation.value = CompanionOperation.QHS
        scroll.smoothScrollTo(0, 0)
        val app = applicationContext
        thread(name = "CompanionQhs") {
            val result = runCatching { CompanionModuleInstaller.setQhsNvmEnabled(app, enabled, expected) }
                .getOrElse { QhsToggleResult(false) }
            try {
                val appended = DiagnosticLogStore(app).append(
                    if (result.success) "I" else "E", "APP", if (enabled) "qhs_enable" else "qhs_disable",
                    "success=${result.success} rootDenied=${result.rootDenied} " +
                        "incompatible=${result.incompatibleNvm} unresolved=${result.unresolvedNvm}",
                )
                if (appended) app.contentResolver.notifyChange(ConfigProvider.LOGS, null, 0)
            } catch (_: Exception) {
                // ログの保存や通知に失敗しても、切り替え結果は画面に反映する。
            }
            app.mainExecutor.execute {
                CompanionSession.qhsResult = result
                CompanionSession.operation.value = null
            }
        }
    }

    private fun checkCompanionUpdate(automatic: Boolean) {
        if (CompanionSession.operation.value != null || (automatic && CompanionSession.autoUpdateAttempted)) return
        val props = SnapdragonGuard.properties()
        val state = companionInstallState(props, modulePending)
        if (automatic) {
            installCompanion(automatic = true, state = state)
            return
        }
        update(store.snapshot())
        when (state) {
            CompanionInstallState.OUTDATED -> installCompanion(state = state)
            CompanionInstallState.PENDING -> {
                scroll.smoothScrollTo(0, 0)
                message(getString(R.string.companion_already_staged, bundledVersion))
            }
            CompanionInstallState.CURRENT -> {
                if (SnapdragonGuard.companionVersionCode(props) == BuildConfig.COMPANION_VERSION_CODE) {
                    message(getString(R.string.companion_latest, bundledVersion))
                } else {
                    message(companionStatus(props))
                }
            }
            CompanionInstallState.INACTIVE -> message(companionStatus(props))
        }
    }

    private fun installCompanion(
        automatic: Boolean = false,
        force: Boolean = false,
        state: CompanionInstallState = companionInstallState(SnapdragonGuard.properties(), modulePending),
    ) {
        if (CompanionSession.operation.value != null) return
        if (automatic && state != CompanionInstallState.OUTDATED) return
        if (!force && state.requiresConfirmation) {
            MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.companion_confirm_reinstall, bundledVersion))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.companion_reinstall_now) { _, _ -> installCompanion(force = true) }
                .show()
            return
        }
        val action = if (state == CompanionInstallState.OUTDATED) CompanionOperation.UPDATE else CompanionOperation.INSTALL
        if (action == CompanionOperation.UPDATE) CompanionSession.autoUpdateAttempted = true
        CompanionSession.operation.value = action
        if (!automatic) scroll.smoothScrollTo(0, 0)
        val app = applicationContext
        thread(name = "CompanionInstall") {
            val result = CompanionModuleInstaller.installBundled(app)
            val detail = "automatic=$automatic rootDenied=${result.rootDenied} warning=${result.noMetamoduleWarning}"
            runCatching {
                val appended = DiagnosticLogStore(app).append(
                    if (result.success) "I" else "E", "APP", "companion_${action.name.lowercase()}",
                    if (result.success) detail else "$detail ${result.output.takeLast(600)}",
                )
                if (appended) app.contentResolver.notifyChange(ConfigProvider.LOGS, null, 0)
            }
            app.mainExecutor.execute {
                CompanionSession.result = result
                CompanionSession.resultAutomatic = automatic
                CompanionSession.operation.value = null
            }
        }
    }

    private fun captureAdsp() {
        if (CompanionSession.operation.value != null) return
        CompanionSession.operation.value = CompanionOperation.ADSP_CAPTURE
        val app = applicationContext
        thread(name = "AdspCapture") {
            val result = runCatching { AdspTelemetryReader.capture(app) }.getOrElse { AdspCaptureResult(false) }
            app.mainExecutor.execute {
                // 未検出や失敗時にも、時刻付きの直近の計測値を残す。
                if (result.success) CompanionSession.lastAdspTelemetry = result.snapshot
                CompanionSession.adspMessage = when {
                    result.success -> null
                    result.rootDenied -> R.string.companion_root_denied
                    result.toolUnavailable -> R.string.adsp_tool_unavailable
                    result.noAudioData -> R.string.adsp_no_audio
                    else -> R.string.adsp_capture_failed
                }
                CompanionSession.operation.value = null
            }
        }
    }

    private fun showCompanionResult() {
        CompanionSession.adspMessage?.let {
            CompanionSession.adspMessage = null
            Snackbar.make(content, it, Snackbar.LENGTH_LONG).setTextMaxLines(4).setAnchorView(navigation).show()
            return
        }
        CompanionSession.qhsResult?.let { result ->
            CompanionSession.qhsResult = null
            message(when {
                result.success -> when (pendingStage?.qhsEnabled) {
                    true -> R.string.qhs_pending_on
                    false -> R.string.qhs_pending_off
                    null -> R.string.qhs_change_canceled
                }
                result.rootDenied -> R.string.companion_root_denied
                result.incompatibleNvm -> R.string.qhs_incompatible
                result.unresolvedNvm -> R.string.qhs_unresolved
                else -> R.string.qhs_toggle_failed
            })
            return
        }
        val result = CompanionSession.result ?: return
        CompanionSession.result = null
        if (!result.success) {
            if (CompanionSession.resultAutomatic) {
                message(if (result.rootDenied) R.string.companion_root_denied else R.string.companion_install_failed)
                return
            }
            val reason = if (result.rootDenied) getString(R.string.companion_root_denied)
                else result.output.takeLast(1200).ifBlank { getString(R.string.companion_check_log) }
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.companion_install_failed)
                .setMessage(reason)
                .setPositiveButton(R.string.ok, null)
                .show()
            return
        }
        message(R.string.companion_complete)
    }

    private fun showCompanionWarning(state: CompanionState) {
        appEvent("settings", "aptx_adaptive_blocked=${state.name.lowercase()}")
        val stage = pendingStage
        if (stage?.modulePending == true) {
            val message = buildString {
                append(getString(R.string.companion_pending_message))
                if (stage.noMetamoduleWarning) append("\n\n" + getString(R.string.companion_metamodule_warning))
            }
            showRebootPrompt(R.string.companion_pending, message)
            return
        }
        val (title, message) = when (state) {
            CompanionState.NO_METAMODULE ->
                R.string.companion_no_metamodule_title to R.string.companion_no_metamodule_message
            CompanionState.MOUNT_FAILED ->
                R.string.companion_mount_failed_title to R.string.companion_mount_failed_message
            CompanionState.PATCH_FAILED ->
                R.string.companion_patch_failed_title to R.string.companion_patch_failed_message
            else -> R.string.companion_missing_title to R.string.companion_missing_message
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(getString(R.string.companion_install, bundledVersion)) { _, _ -> installCompanion() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showRebootPrompt(title: Int, message: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(R.string.companion_reboot_now) { _, _ -> confirmReboot() }
            .setNegativeButton(R.string.companion_later, null)
            .show()
    }

    private fun confirmReboot() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.companion_confirm_reboot)
            .setMessage(R.string.companion_save_work)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.companion_reboot) { _, _ ->
                if (!pendingReboot || CompanionSession.operation.value != null) return@setPositiveButton
                CompanionSession.operation.value = CompanionOperation.REBOOT
                thread(name = "CompanionReboot") {
                    val result = CompanionModuleInstaller.rebootDevice()
                    runOnUiThread {
                        CompanionSession.operation.value = null
                        if (!result.success && !isFinishing && !isDestroyed) message(R.string.companion_reboot_failed)
                    }
                }
            }
            .show()
    }

    private fun qhsStatusLabel(props: Map<String, String>) =
        when (SnapdragonGuard.qhsNvmState(props)) {
            QhsNvmState.ACTIVE -> R.string.qhs_active
            QhsNvmState.DISABLED -> if (props[SnapdragonGuard.QHS_NVM_STATE] == "pending_mount")
                R.string.qhs_verifying else R.string.qhs_disabled
            QhsNvmState.PATCH_FAILED -> R.string.qhs_patch_failed
            QhsNvmState.UNRESOLVED_NVM -> R.string.qhs_unresolved
            QhsNvmState.NO_METAMODULE -> R.string.qhs_no_metamodule
            QhsNvmState.MOUNT_FAILED -> R.string.qhs_mount_failed
            QhsNvmState.AUTO_ROLLBACK -> R.string.qhs_auto_rollback
            QhsNvmState.BT_FAILED -> R.string.qhs_bt_failed
        }

    private fun qhsStatus(props: Map<String, String>): String {
        val label = qhsStatusLabel(props)
        val file = SnapdragonGuard.extractBtNvmFileName(props[SnapdragonGuard.QHS_NVM_FILE])
            ?.takeUnless { it == "none" }
        return "QHS BT NVM · ${getString(label)}" + file?.let { " · $it" }.orEmpty()
    }

    private fun companionStatus(props: Map<String, String>): String {
        val version = when (val code = SnapdragonGuard.companionVersionCode(props)) {
            BuildConfig.COMPANION_VERSION_CODE -> bundledVersion
            0 -> getString(R.string.companion_unknown_version)
            else -> getString(R.string.companion_version_code, code)
        }
        return when (SnapdragonGuard.companionState(props)) {
            CompanionState.ACTIVE_R22 -> getString(R.string.companion_active_r22, version)
            CompanionState.ACTIVE -> getString(R.string.companion_active, version)
            CompanionState.NO_METAMODULE -> getString(R.string.companion_no_metamodule)
            CompanionState.MOUNT_FAILED -> getString(R.string.companion_mount_failed)
            CompanionState.PATCH_FAILED -> getString(R.string.companion_patch_failed)
            CompanionState.INACTIVE -> getString(R.string.companion_missing)
        }
    }

    private val AdspTelemetrySnapshot.isLosslessState12: Boolean
        get() = encoderFamily == "R2.2/R3" && encoderLevel == 12 && losslessActive

    private fun adspSummary(data: AdspTelemetrySnapshot): String = with(data) {
        val qhs = when (qhsSupport) {
            true -> "1"
            false -> "0"
            null -> "—"
        }
        val encoder = when {
            isLosslessState12 -> "Lv.5 (Lossless)"
            encoderLevel != null && losslessActive -> "Lv.$encoderLevel (Lossless)"
            losslessActive -> "Lossless"
            encoderLevel != null -> "Lv.$encoderLevel"
            bitrateKbps != null -> "$bitrateKbps kbps"
            else -> "—"
        }
        getString(R.string.adsp_summary, qhs, btLevel?.toString() ?: "—", encoder)
    }

    private fun encoderReading(data: AdspTelemetrySnapshot): String = with(data) {
        val level = encoderLevel?.let { getString(R.string.adsp_level, it) }
        val rate = bitrateKbps?.let { "$it kbps" }
        val mode = when {
            losslessActive -> "Lossless"
            encoderMode.isNotEmpty() -> encoderMode
            encoderFamily == "R2.2/R3" && level != null -> "HQ"
            else -> ""
        }
        val readings = buildList {
            val primary = level ?: rate
            if (isLosslessState12) {
                add(getString(R.string.adsp_lossless_state_12))
            } else if (primary != null) {
                val detail = if (level == null) listOf(encoderFamily, mode).filter { it.isNotBlank() }.joinToString(" ")
                    else mode
                add(if (detail.isEmpty()) primary else getString(R.string.adsp_detail, primary, detail))
            } else {
                add(if (losslessActive) "Lossless" else getString(R.string.adsp_unmeasured))
                if (!losslessActive && mode.isNotBlank()) add(mode)
            }
            if (level != null && rate != null) add(rate)
            if ((level != null || rate == null) && encoderFamily.isNotBlank()) add(encoderFamily)
        }
        val sizes = listOfNotNull(
            packetSizeBytes?.let { getString(R.string.adsp_packet, it) },
            payloadSizeBytes?.let { getString(R.string.adsp_payload, it) },
        )
        readings.joinToString(" · ") + if (sizes.isEmpty()) "" else "\n" + sizes.joinToString(" · ")
    }

    private fun adspTelemetryCard(): (Map<String, String>) -> Unit {
        val panel = card(R.string.adsp_title)
        fun heading(title: Int) = panel.label(getString(title),
            M.style.TextAppearance_Material3_TitleSmall, M.attr.colorOnSurface)
        heading(R.string.adsp_qhs)
        val qhs = panel.label("")
        heading(R.string.adsp_bluetooth_level)
        val bluetooth = panel.label("")
        heading(R.string.adsp_encoder_level)
        val encoder = panel.label("")
        val environmentTitle = heading(R.string.adsp_environment)
        val environment = panel.label("")
        val capturedAt = panel.label("")
        panel.label(getString(R.string.adsp_hint))
        val progress = LinearProgressIndicator(this).apply {
            isIndeterminate = true
            panel.addView(this, LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }
        val capture = MaterialButton(this).apply {
            setOnClickListener { captureAdsp() }
            panel.addView(this, -1, -2)
        }
        val unmeasured = getString(R.string.adsp_unmeasured)
        return { props ->
            val operation = CompanionSession.operation.value
            val running = operation == CompanionOperation.ADSP_CAPTURE
            capture.isEnabled = operation == null
            capture.setText(if (running) R.string.adsp_capturing else R.string.adsp_capture)
            progress.isVisible = running

            val last = CompanionSession.lastAdspTelemetry
            val overlay = when (pendingStage?.qhsEnabled) {
                true -> R.string.adsp_pending_on
                false -> R.string.adsp_pending_off
                null -> qhsStatusLabel(props)
            }
            val measured = when (last?.qhsSupport) {
                true -> R.string.adsp_qhs_on
                false -> R.string.adsp_qhs_off
                null -> R.string.adsp_unmeasured
            }
            qhs.text = getString(R.string.adsp_qhs_status, getString(overlay), getString(measured))
            val level = last?.btLevel?.let { getString(R.string.adsp_level, it) } ?: unmeasured
            bluetooth.text = last?.rfLevelCap?.let {
                getString(R.string.adsp_detail, level, getString(R.string.adsp_level_cap, it))
            } ?: level
            encoder.text = last?.let { encoderReading(it) } ?: unmeasured
            val radio = listOfNotNull(
                last?.rssiDbm?.let { "RSSI $it dBm" },
                last?.wifi24GhzActive?.let { getString(if (it) R.string.adsp_wifi_on else R.string.adsp_wifi_off) },
            )
            environmentTitle.isVisible = radio.isNotEmpty()
            environment.isVisible = radio.isNotEmpty()
            environment.text = radio.joinToString(" · ")
            capturedAt.isVisible = last != null
            capturedAt.text = last?.let {
                getString(R.string.adsp_captured_at, DateFormat.format("yyyy-MM-dd HH:mm:ss", Date(it.capturedAtMs)))
            }
        }
    }

    private fun diagnostics() {
        val updateAdsp = adspTelemetryCard()
        val hardware = card(R.string.hardware).reportText()
        val routing = card(R.string.audio_routing).reportText()
        val native = card(R.string.native_hooks).reportText()
        val host = card(R.string.snapshot).reportText()
        content.button(R.string.refresh) {
            appEvent("manual_refresh")
            requestRefresh()
            update(store.snapshot())
            refreshLog()
        }
        // 診断タブを開いた時点で、ファイル保存を伴わない最新の再生診断をメモリへ同期する。
        runCatching { contentResolver.notifyChange(ConfigProvider.REFRESH, null, 0) }
        diagnosticLogCard()
        update = { report ->
            val data = report.status
            val props = deviceProperties(report)
            updateAdsp(props)
            val compatible = if (report.updatedAt > 0) report.snapdragonSupported else SnapdragonGuard.supported(props)
            hardware.text = DiagnosticText.clean(listOf(
                getString(if (compatible) R.string.supported else R.string.unsupported),
                getString(R.string.diagnostic_model, Build.MODEL, SnapdragonGuard.oneUi(props)),
                profileSummary(report, props),
                props.summary(),
            ).joinToString("\n"))
            fun stateLines(state: String) = DiagnosticText.clean(state).replace(';', '\n')
                .ifBlank { getString(R.string.unknown) }
            routing.text = listOf(
                getString(R.string.system_audio_state, stateLines(report.systemState)),
                getString(R.string.hfp_state, stateLines(report.hfpState)),
                getString(R.string.le_audio_state, stateLines(report.leAudioState)),
            ).joinToString("\n\n")
            native.text = buildString {
                appendLine(companionStatus(props))
                appendLine(qhsStatus(props))
                appendLine("libbluetooth_jni.so")
                appendLine("Build ID  ${data["build_id"].orEmpty().ifBlank { "—" }}")
                appendLine("state  ${data["state"] ?: "—"}")
                for ((key, name) in listOf("is_supported" to "isSupportedCodecSs",
                    "aptx_ad_ready" to "aptX Adaptive",
                    "aptx_ll_ready" to "aptX Low Latency",
                    "create_codec" to "createCodec", "update_hal" to "updateHalCodecInfo",
                    "sink_supported" to "A2DP_IsSinkCodecSupported",
                    "sink_decoder" to "A2DP_GetDecoderInterface",
                    "le_pref_match_ready" to "LE Audio 2-ASE match",
                    "le_voip_ctx_ready" to "LE Audio VoIP ctx",
                    "aptx_voice_prop_ready" to "aptX Voice prop",
                    "osi_prop_bool_ready" to "LE Audio ext prop")) {
                    val label = if (data[key] == "1") R.string.installed else R.string.missing
                    appendLine("$name  ${getString(label)}")
                    if (key == "le_voip_ctx_ready") appendLine("rva_le_voip_ctx  ${data["rva_le_voip_ctx"] ?: "—"}")
                }
                for ((key, value) in data) {
                    if (key == "rva_le_voip_ctx") continue
                    if (key.startsWith("rva_") || key.endsWith("_idx") || key in setOf("scan_mask", "conflicts", "gates"))
                        appendLine("$key  $value")
                }
                appendLine("\n${getString(R.string.hits)}")
                appendLine(getString(R.string.adaptive_hits, data["aptx_ad_hits"] ?: "—",
                    data["aptx_ad_hal_hits"] ?: "—", data["aptx_ad_offload_hits"] ?: "—"))
                val lossless = if (SnapdragonGuard.qhsNvmActive(props)) R.string.lossless_hits_qhs else R.string.lossless_hits
                appendLine(getString(lossless, data["aptx_ad_lossless_hits"] ?: "—",
                    data["aptx_ad_rate"]?.takeUnless { it == "0" } ?: "—"))
                appendLine("aptX HD  ${data["aptx_hd_hits"] ?: "—"}   LHDC v5  ${data["lhdcv5_hits"] ?: "—"}")
                appendLine("Opus  ${data["opus_hits"] ?: "—"}")
                appendLine(getString(R.string.sink_aac_hits, data["sink_aac_hits"] ?: "—"))
                appendLine(getString(R.string.sink_aac_decoder_hits, data["sink_aac_decoder_hits"] ?: "—"))
                appendLine(getString(R.string.sink_opus_hits, data["sink_opus_hits"] ?: "—"))
                appendLine(getString(R.string.sink_codec_hits, data["sink_codec_hits"] ?: "—"))
                appendLine("Opus priority  ${data["priority_hits"] ?: "—"}   HAL  ${data["hal_hits"] ?: "—"}")
                fun counter(key: String) = data[key]?.ifBlank { "—" } ?: "—"
                appendLine("LE Audio 2-ASE  ${counter("le_pref_match_hits")}")
                appendLine("LE Audio VoIP ctx  ${counter("le_voip_ctx_hits")}")
                appendLine("aptX Voice prop  ${counter("aptx_voice_prop_hits")}   " +
                    "LE Audio ext prop  ${counter("le_codec_ext_prop_hits")}")
                appendLine("aptX AD compat  ${counter("aptx_ad_compat_level")}   R2.2 peer  ${counter("aptx_ad_r22_peer_cap")}")
                if ("rva_btm_vsc" in data) {
                    appendLine("BTM VSC  ${counter("rva_btm_vsc")}   QTI START / STOP  " +
                        "${counter("qti_offload_start_hits")} / ${counter("qti_offload_stop_hits")}")
                }
                appendLine("AVDTP reject / AD / response  ${counter("avdt_rej_hits")} / " +
                    "${counter("aptx_ad_avdt_rej_hits")} / ${counter("avdt_rsp_hits")}")
                append("AD failures peer / config / HAL  ${counter("aptx_ad_setpeer_fail")} / " +
                    "${counter("aptx_ad_setcfg_fail")} / ${counter("aptx_ad_hal_cfg_fail")}")
            }
            host.text = buildString {
                appendLine("com.android.bluetooth  PID ${report.pid}")
                appendLine(updated(report))
                appendLine("hookReady=${report.hookReady}")
                appendLine("settingsState=${report.settingsState}")
                appendLine("snapdragonSupported=${report.snapdragonSupported}")
                appendLine("nativeStatus=${report.nativeStatus}")
                appendLine("\n[Adaptive Diagnosis]")
                DiagnosticReportBuilder.diagnosisHints(settings, report).forEach { appendLine(it) }
                appendLine("\n[Multipoint & LE Audio]")
                appendLine(DiagnosticText.clean(report.profileDiag).ifBlank { "(unavailable)" })
                appendLine("\n[Native Event Ring]")
                appendLine(DiagnosticText.clean(report.nativeEvents).ifBlank { "(empty)" })
                appendLine(report.hooks.replace("codec.", "").replace(",", "\n"))
                if (report.missingHooks.isNotBlank()) {
                    appendLine(getString(R.string.diagnostic_missing_hooks))
                    appendLine(report.missingHooks.replace("codec.", "").replace(",", "\n"))
                }
                appendLine("\nsinkMode=${report.sinkMode}")
                appendLine("sinkAacBaseline=${report.sinkAacBaseline}")
                appendLine("sinkOpusBaseline=${report.sinkOpusBaseline}")
                appendLine("\nsupportedCodecTypes\n${report.supportedCodecTypes}")
                appendLine("\ncodecConfigPriorities\n${report.prioritiesSummary}")
                append("\ncodecConfigOffloading\n${report.offloadingSummary}")
            }
        }
    }

    private fun updated(report: Snapshot) = if (report.updatedAt <= 0) getString(R.string.awaiting)
        else getString(R.string.updated, DateFormat.format("yyyy-MM-dd HH:mm:ss", Date(report.updatedAt)))

    private fun open(action: String) {
        runCatching { startActivity(Intent(action)) }.onFailure { message(R.string.unavailable) }
    }

    private fun message(res: Int) = message(getString(res))

    private fun message(text: String) {
        Snackbar.make(content, text, Snackbar.LENGTH_SHORT).setAnchorView(navigation).show()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()
    private fun color(attr: Int) = MaterialColors.getColor(this, attr, "GalaxyCodecTools")
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun sectionCard(heading: Int, title: Int = 0): LinearLayout {
        content.label(getString(heading), M.style.TextAppearance_Material3_LabelLarge,
            androidx.appcompat.R.attr.colorPrimary).apply {
            isAccessibilityHeading = true
            setPadding(0, 0, 0, 0)
            layoutParams = LayoutParams(-1, -2).apply {
                topMargin = dp(18)
                bottomMargin = dp(4)
                marginStart = dp(6)
            }
        }
        return card(title, spacing = 0)
    }

    private fun card(title: Int = 0, spacing: Int = 10): LinearLayout {
        val card = MaterialCardView(this).apply {
            radius = dp(22).toFloat()
            strokeWidth = 0
            cardElevation = 0f
            setCardBackgroundColor(color(M.attr.colorSurfaceContainerLow))
        }
        content.addView(card, LayoutParams(-1, -2).apply { topMargin = dp(spacing) })
        return column().also {
            card.addView(it, -1, -2)
            it.setPadding(dp(18), dp(14), dp(18), dp(14))
            if (title != 0) it.label(getString(title), M.style.TextAppearance_Material3_TitleMedium,
                androidx.appcompat.R.attr.colorPrimary).isAccessibilityHeading = true
        }
    }

    private fun LinearLayout.label(
        value: String, style: Int = M.style.TextAppearance_Material3_BodyMedium,
        attr: Int = M.attr.colorOnSurfaceVariant,
    ) = TextView(context).also {
        it.setTextAppearance(style)
        it.setTextColor(color(attr))
        it.text = value
        it.setPadding(0, dp(5), 0, dp(5))
        addView(it, -2, -2)
    }

    private fun LinearLayout.section(heading: Int, description: Int) {
        label(getString(heading), M.style.TextAppearance_Material3_LabelLarge, M.attr.colorOnSurface)
        label(getString(description))
    }

    private fun LinearLayout.reportText() = label("").apply {
        typeface = Typeface.MONOSPACE
        setTextIsSelectable(true)
        textSize = 13f
    }

    private fun LinearLayout.button(title: Int, action: () -> Unit) =
        MaterialButton(context, null, M.attr.materialButtonOutlinedStyle).also {
            it.setText(title)
            it.setOnClickListener { action() }
            addView(it, -1, -2)
        }

    private fun LinearLayout.childColumn() = column().also { addView(it, -1, -2) }

    private fun LinearLayout.subheading(title: Int) =
        label(getString(title), M.style.TextAppearance_Material3_TitleSmall, M.attr.colorOnSurface)
            .apply { isAccessibilityHeading = true }

    private fun LinearLayout.divider() {
        val line = View(context).apply { setBackgroundColor(color(M.attr.colorOutlineVariant)) }
        addView(line, LayoutParams(-1, dp(1)).apply {
            topMargin = dp(4)
            bottomMargin = dp(4)
        })
    }

    private fun LinearLayout.row() = LinearLayout(context).also {
        it.orientation = LinearLayout.HORIZONTAL
        it.gravity = Gravity.CENTER_VERTICAL
        addView(it, -1, -2)
    }

    private fun LinearLayout.rowItemParams() = LayoutParams(0, -2, 1f).apply {
        if (childCount > 0) marginStart = dp(8)
    }

    private fun TextView.fitSingleLine() {
        maxLines = 1
        setAutoSizeTextTypeUniformWithConfiguration(11, 14, 1, TypedValue.COMPLEX_UNIT_SP)
    }

    private fun LinearLayout.badge() = TextView(context).also {
        it.gravity = Gravity.CENTER
        it.fitSingleLine()
        addView(it, rowItemParams())
    }

    private fun LinearLayout.rowButton(
        title: Int, style: Int = M.attr.materialButtonOutlinedStyle, action: () -> Unit,
    ) = MaterialButton(context, null, style).also {
        it.setText(title)
        it.setPaddingRelative(dp(6), it.paddingTop, dp(6), it.paddingBottom)
        it.fitSingleLine()
        it.setOnClickListener { action() }
        addView(it, rowItemParams())
    }

    private fun LinearLayout.expandableDetails(labelRes: Int, lines: List<Pair<CharSequence, Int>>) {
        val button = MaterialButton(context, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
            setText(labelRes)
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPaddingRelative(dp(4), paddingTop, dp(4), paddingBottom)
        }
        addView(button, -1, -2)
        val box = childColumn().apply {
            isVisible = false
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(color(M.attr.colorSurfaceContainer))
            }
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        for ((title, hint) in lines) {
            box.label(title.toString(), M.style.TextAppearance_Material3_LabelLarge, M.attr.colorOnSurface)
                .isAccessibilityHeading = true
            box.label(getString(hint))
        }
        button.setOnClickListener {
            box.isVisible = !box.isVisible
            button.setText(if (box.isVisible) R.string.details_hide else labelRes)
        }
    }

    private fun LinearLayout.toggle(
        title: String, hint: Int, checked: Boolean, singleLineHint: Boolean = false,
        change: ((Boolean) -> Unit)? = null,
    ) = MaterialSwitch(context).also {
        it.text = title
        it.isChecked = checked
        it.minHeight = dp(48)
        it.setTextAppearance(M.style.TextAppearance_Material3_TitleMedium)
        if (change != null) it.setOnCheckedChangeListener { _, on -> change(on) }
        addView(it, -1, -2)
        label(getString(hint)).apply {
            setPadding(0, 0, 0, dp(10))
            if (singleLineHint) {
                layoutParams.width = LayoutParams.MATCH_PARENT
                fitSingleLine()
            }
        }
    }

    private enum class Tone(val background: Int, val foreground: Int) {
        PRIMARY(M.attr.colorPrimaryContainer, M.attr.colorOnPrimaryContainer),
        SECONDARY(M.attr.colorTertiaryContainer, M.attr.colorOnTertiaryContainer),
        ERROR(M.attr.colorErrorContainer, M.attr.colorOnErrorContainer),
        NEUTRAL(M.attr.colorSurfaceContainerHighest, M.attr.colorOnSurfaceVariant),
    }

    private fun TextView.pill(title: Int, tone: Tone) {
        setTextAppearance(M.style.TextAppearance_Material3_LabelLarge)
        setText(title)
        background = GradientDrawable().apply {
            cornerRadius = dp(20).toFloat()
            setColor(color(tone.background))
        }
        setTextColor(color(tone.foreground))
        setPadding(dp(12), dp(5), dp(12), dp(5))
    }
}

private enum class CompanionOperation { INSTALL, UPDATE, QHS, ADSP_CAPTURE, REBOOT }

internal enum class CompanionInstallState(val actionLabel: Int) {
    INACTIVE(R.string.companion_install),
    OUTDATED(R.string.companion_update),
    CURRENT(R.string.companion_reinstall),
    PENDING(R.string.companion_reinstall);

    val requiresConfirmation get() = this == CURRENT || this == PENDING
}

internal fun companionInstallState(props: Map<String, String>, pendingReboot: Boolean) = when {
    // 再起動までは旧版または未適用のプロパティが残る。
    pendingReboot -> CompanionInstallState.PENDING
    SnapdragonGuard.isCompanionOutdated(props, BuildConfig.COMPANION_VERSION_CODE, pendingReboot) ->
        CompanionInstallState.OUTDATED
    SnapdragonGuard.companionActive(props) -> CompanionInstallState.CURRENT
    else -> CompanionInstallState.INACTIVE
}

// 画面再生成やタブ移動をまたいで処理と未表示の結果を共有する。状態変更はメインスレッドのみ。
private object CompanionSession {
    val operation = MutableLiveData<CompanionOperation?>(null)
    var autoUpdateAttempted = false
    var resultAutomatic = false
    var result: InstallResult? = null
    var qhsResult: QhsToggleResult? = null
    var adspMessage: Int? = null
    // 診断レポートの生成スレッドからも、同じ不変の計測結果を参照する。
    @Volatile var lastAdspTelemetry: AdspTelemetrySnapshot? = null
}
