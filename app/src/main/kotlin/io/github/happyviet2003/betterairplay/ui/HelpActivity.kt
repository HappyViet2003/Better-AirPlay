package io.github.happyviet2003.betterairplay.ui

import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import io.github.happyviet2003.betterairplay.R
import io.github.happyviet2003.betterairplay.service.ReceiverState

/** Hilfe bei den häufigsten Problemen, damit am Fernseher niemand die README braucht. */
class HelpActivity : MenuActivity() {
    private val scroll by lazy { findViewById<ScrollView>(R.id.scroll) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_help)
        topic(R.id.help_not_found, R.string.help_not_found_text)
        topic(R.id.help_stutter, R.string.help_stutter_text)
        topic(R.id.help_aborts, R.string.help_aborts_text)
        topic(R.id.help_no_picture, R.string.help_no_picture_text)
        topic(R.id.help_quit, R.string.help_quit_text)
        findViewById<View>(R.id.help_not_found).requestFocus()
    }

    /** Der Text erscheint schon, während man mit dem Steuerkreuz durch die Themen geht. */
    private fun topic(button: Int, text: Int) = findViewById<Button>(button).run {
        setOnFocusChangeListener { _, focused -> if (focused) show(text) }
        setOnClickListener { show(text) }
    }

    private fun show(text: Int) {
        val network = ReceiverState.status.value.network?.let { getString(R.string.network, it.label, it.ip) }
        findViewById<TextView>(R.id.text).text = getString(text, network ?: getString(R.string.network_none))
        scroll.scrollTo(0, 0)
        // Nur ein Text, der nicht ganz passt, braucht den Fokus zum Blättern.
        scroll.post { scroll.isFocusable = scroll.canScrollVertically(1) || scroll.canScrollVertically(-1) }
    }
}
