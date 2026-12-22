package io.github.happyviet2003.betterairplay.update

import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDialog
import androidx.core.view.isVisible
import io.github.happyviet2003.betterairplay.R

internal class Page(
    val title: String,
    val text: CharSequence? = null,
    val subtitle: String? = null,
    /** 0 bis 100, [UNKNOWN_PROGRESS] ohne Prozentwert, null ohne Balken. */
    val progress: Int? = null,
    /** Beschriftung und Aktion. Der erste Knopf bekommt den Fokus. */
    val buttons: List<Pair<Int, () -> Unit>>,
    /** Zurück-Taste, null sperrt sie. */
    val onBack: (() -> Unit)?,
) {
    companion object {
        const val UNKNOWN_PROGRESS = -1
    }
}

/** Ein Dialog für alle Update-Seiten, mit dem Steuerkreuz bedienbar. */
internal class UpdateDialog(private val activity: AppCompatActivity) {
    private val dialog = AppCompatDialog(activity, R.style.UpdateDialog).apply {
        setContentView(R.layout.update_dialog)
        setCanceledOnTouchOutside(false)
    }
    private val title = view<TextView>(R.id.update_title)
    private val subtitle = view<TextView>(R.id.update_subtitle)
    private val scroll = view<ScrollView>(R.id.update_scroll)
    private val text = view<TextView>(R.id.update_text)
    private val progress = view<ProgressBar>(R.id.update_progress)
    private val buttons = view<LinearLayout>(R.id.update_buttons)
    private var labels = emptyList<Int>()

    private fun <T : android.view.View> view(id: Int): T = checkNotNull(dialog.findViewById(id))

    fun show(page: Page) {
        dialog.setCancelable(page.onBack != null)
        dialog.setOnCancelListener { page.onBack?.invoke() }
        title.text = page.title
        subtitle.text = page.subtitle
        subtitle.isVisible = page.subtitle != null
        scroll.isVisible = page.text != null
        if (text.text.toString() != page.text?.toString().orEmpty()) {
            text.text = page.text
            scroll.scrollTo(0, 0)
        }
        progress.isVisible = page.progress != null
        progress.isIndeterminate = page.progress == Page.UNKNOWN_PROGRESS
        progress.progress = page.progress ?: 0
        showButtons(page)
        if (!dialog.isShowing) open()
        // Nur ein Text, der nicht ganz passt, braucht den Fokus zum Blättern.
        scroll.post { scroll.isFocusable = scroll.canScrollVertically(1) || scroll.canScrollVertically(-1) }
    }

    fun dismiss() = dialog.dismiss()

    private fun showButtons(page: Page) {
        val density = activity.resources.displayMetrics.density
        // Nur bei neuen Knöpfen neu aufbauen, sonst verlöre der gewählte bei jedem Prozent den Fokus.
        if (labels != page.buttons.map { it.first }) {
            labels = page.buttons.map { it.first }
            buttons.removeAllViews()
            for (label in labels) {
                val button = Button(activity, null, 0, R.style.UpdateButton)
                button.setText(label)
                buttons.addView(button, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = (12 * density).toInt() })
            }
            buttons.getChildAt(0).requestFocus()
        }
        page.buttons.forEachIndexed { index, (_, action) -> buttons.getChildAt(index).setOnClickListener { action() } }
    }

    private fun open() {
        dialog.show()
        val metrics = activity.resources.displayMetrics
        val margin = (24 * metrics.density).toInt()
        dialog.window?.run {
            setLayout((metrics.widthPixels * 0.85f).toInt(), WRAP_CONTENT)
            decorView.setPadding(0, margin, 0, margin)
        }
        buttons.getChildAt(0).requestFocus()
    }
}
