package io.github.happyviet2003.betterairplay.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import io.github.happyviet2003.betterairplay.BuildConfig
import io.github.happyviet2003.betterairplay.R
import io.github.happyviet2003.betterairplay.core.Log
import io.github.happyviet2003.betterairplay.service.ReceiverState
import io.github.happyviet2003.betterairplay.settings.AppSettings
import io.github.happyviet2003.betterairplay.settings.BufferMode
import io.github.happyviet2003.betterairplay.settings.Resolution
import io.github.happyviet2003.betterairplay.settings.SettingsStore
import io.github.happyviet2003.betterairplay.update.Updates
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class SettingsActivity : MenuActivity() {
    /** Eine Zeile holt sich bei jeder Änderung ihren aktuellen Text selbst. */
    private class Row(val view: View, val summary: () -> String, val value: () -> String)

    private val list by lazy { findViewById<ViewGroup>(R.id.list) }
    private val rows = mutableListOf<Row>()
    private val settings get() = SettingsStore.settings.value
    private var visibleScope: CoroutineScope? = null
    private var dialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        findViewById<TextView>(R.id.version).text = getString(R.string.version, BuildConfig.VERSION_NAME)

        header(R.string.section_receiver)
        row(R.string.setting_name, { getString(R.string.setting_name_summary) }, { settings.name }) { editName() }
        toggle(R.string.setting_boot, R.string.setting_boot_summary, { it.startOnBoot }) { s, on -> s.copy(startOnBoot = on) }
        // Vor Android 10 darf die App immer nach vorne kommen.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            row(
                R.string.setting_front,
                { getString(R.string.setting_front_summary) },
                { getString(if (Settings.canDrawOverlays(this)) R.string.allowed else R.string.not_allowed) },
            ) { explainOverlayPermission() }
        }
        toggle(R.string.setting_pin, R.string.setting_pin_summary, { it.pinRequired }) { s, on -> s.copy(pinRequired = on) }
        row(
            R.string.setting_forget,
            { getString(if (SettingsStore.trustedCount.value == 0) R.string.setting_forget_none else R.string.setting_forget_summary) },
            { SettingsStore.trustedCount.value.toString() },
        ) { confirmForget() }

        header(R.string.section_media)
        choice(R.string.setting_buffer, BufferMode.entries, ::bufferName, ::bufferSummary, { it.bufferMode }) { s, mode ->
            s.copy(bufferMode = mode)
        }
        choice(
            R.string.setting_resolution, Resolution.entries, { "${it.width} × ${it.height}" },
            { getString(resolutionSummary(it)) }, { it.resolution },
        ) { s, resolution -> s.copy(resolution = resolution) }
        choice(
            R.string.setting_fps, listOf(30, 60), { getString(R.string.fps, it) },
            { getString(if (it == 60) R.string.setting_fps_60 else R.string.setting_fps_30) }, { it.maxFps },
        ) { s, fps -> s.copy(maxFps = fps) }
        toggle(R.string.setting_audio, R.string.setting_audio_summary, { it.audioEnabled }) { s, on -> s.copy(audioEnabled = on) }
        toggle(R.string.setting_stats, R.string.setting_stats_summary, { it.showStats }) { s, on -> s.copy(showStats = on) }

        header(R.string.section_app)
        row(R.string.setting_updates, { Updates.status.value.message }, { Updates.status.value.version.orEmpty() }) {
            if (Updates.status.value.available) Updates.openDialog(this) else Updates.checkNow()
        }
        row(R.string.setting_whats_new) { Updates.openWhatsNew(this) }
        row(R.string.setting_licenses, { getString(R.string.setting_licenses_summary) }) {
            startActivity(Intent(this, LicensesActivity::class.java))
        }
        rows.first().view.requestFocus()
    }

    override fun onStart() {
        super.onStart()
        visibleScope = MainScope().apply {
            launch {
                combine(SettingsStore.settings, SettingsStore.trustedCount, Updates.status) { _, _, _ -> }.collect { refresh() }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refresh() // Die Freigabe zum Einblenden ändert sich außerhalb der App.
    }

    override fun onStop() {
        visibleScope?.cancel()
        super.onStop()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }

    // ---- Zeilen ----

    private fun refresh() = rows.forEach { row ->
        row.view.findViewById<TextView>(R.id.summary).apply {
            text = row.summary()
            isVisible = text.isNotEmpty()
        }
        row.view.findViewById<TextView>(R.id.value).text = row.value()
    }

    private fun header(title: Int) {
        val view = layoutInflater.inflate(R.layout.item_header, list, false) as TextView
        view.setText(title)
        list.addView(view)
    }

    private fun row(title: Int, summary: () -> String = { "" }, value: () -> String = { "" }, onClick: () -> Unit) {
        val view = layoutInflater.inflate(R.layout.item_setting, list, false)
        view.findViewById<TextView>(R.id.title).setText(title)
        view.setOnClickListener { onClick() }
        list.addView(view)
        rows += Row(view, summary, value)
    }

    private fun toggle(title: Int, summary: Int, read: (AppSettings) -> Boolean, write: (AppSettings, Boolean) -> AppSettings) =
        row(title, { getString(summary) }, { getString(if (read(settings)) R.string.on else R.string.off) }) {
            change { write(it, !read(it)) }
        }

    /** Eine laufende Übertragung behält ihre Einstellungen, das sagt die App dazu. */
    private fun change(change: (AppSettings) -> AppSettings) {
        val before = settings
        SettingsStore.update(change)
        if (ReceiverState.status.value.connected && !settings.sameReceiver(before)) toast(R.string.applies_next_time)
    }

    private fun toast(text: Int) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun <T> choice(
        title: Int,
        options: List<T>,
        label: (T) -> String,
        explain: (T) -> String,
        read: (AppSettings) -> T,
        write: (AppSettings, T) -> AppSettings,
    ) = row(title, { explain(read(settings)) }, { label(read(settings)) }) {
        val items = options.map { "${label(it)}\n${explain(it)}" }.toTypedArray()
        show(
            AlertDialog.Builder(this).setTitle(title)
                .setSingleChoiceItems(items, options.indexOf(read(settings))) { dialog, index ->
                    change { write(it, options[index]) }
                    dialog.dismiss()
                },
        )
    }

    private fun bufferName(mode: BufferMode) = getString(
        when (mode) {
            BufferMode.DIRECT -> R.string.buffer_direct
            BufferMode.BALANCED -> R.string.buffer_balanced
            BufferMode.SMOOTH -> R.string.buffer_smooth
        },
    )

    private fun bufferSummary(mode: BufferMode) = getString(
        when (mode) {
            BufferMode.DIRECT -> R.string.buffer_direct_summary
            BufferMode.BALANCED -> R.string.buffer_balanced_summary
            BufferMode.SMOOTH -> R.string.buffer_smooth_summary
        },
    )

    private fun resolutionSummary(resolution: Resolution) = when (resolution) {
        Resolution.HD -> R.string.resolution_hd_summary
        Resolution.FULL_HD -> R.string.resolution_full_hd_summary
        Resolution.QHD -> R.string.resolution_qhd_summary
    }

    // ---- Dialoge ----

    private fun show(builder: AlertDialog.Builder): AlertDialog {
        dialog?.dismiss()
        return builder.show().also { dialog = it }
    }

    private fun editName() {
        val input = EditText(this).apply {
            setText(settings.name)
            setSelection(text.length)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            imeOptions = EditorInfo.IME_ACTION_DONE
            filters = arrayOf(InputFilter.LengthFilter(SettingsStore.MAX_NAME_LENGTH))
        }
        fun save() = change { it.copy(name = input.text.toString()) }

        val margin = resources.getDimensionPixelSize(R.dimen.dialog_margin)
        val frame = FrameLayout(this).apply { setPadding(margin, margin / 2, margin, 0) }
        frame.addView(input)
        val shown = show(
            AlertDialog.Builder(this).setTitle(R.string.setting_name).setView(frame)
                .setPositiveButton(R.string.save) { _, _ -> save() }
                .setNegativeButton(R.string.cancel, null),
        )
        input.setOnEditorActionListener { _, _, _ ->
            save()
            shown.dismiss()
            true
        }
    }

    private fun confirmForget() {
        if (SettingsStore.trustedCount.value == 0) return toast(R.string.setting_forget_none)
        show(
            AlertDialog.Builder(this).setTitle(R.string.setting_forget).setMessage(R.string.forget_question)
                .setPositiveButton(R.string.forget) { _, _ -> SettingsStore.forgetTrusted() }
                .setNegativeButton(R.string.cancel, null),
        )
    }

    /** Viele Fire-TV-Geräte haben keine Seite für diese Freigabe, deshalb steht der adb-Befehl immer dabei. */
    private fun explainOverlayPermission() {
        val command = "adb shell appops set $packageName SYSTEM_ALERT_WINDOW allow"
        show(
            AlertDialog.Builder(this).setTitle(R.string.setting_front)
                .setMessage(getString(R.string.front_explanation, command))
                .setPositiveButton(R.string.open_system_settings) { _, _ -> openOverlaySettings() }
                .setNegativeButton(R.string.close, null),
        )
    }

    private fun openOverlaySettings() {
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        } catch (e: ActivityNotFoundException) {
            Log.w("Keine Seite für die Freigabe zum Einblenden", e)
            toast(R.string.front_no_page)
        }
    }
}
