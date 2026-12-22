package io.github.happyviet2003.betterairplay.ui

import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.RawRes
import io.github.happyviet2003.betterairplay.R

/** Vollständige Hinweise und Lizenztexte. MIT und Apache-2.0 verlangen sie auch in der ausgelieferten App. */
class LicensesActivity : MenuActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_licenses)
        page(R.id.show_notice, R.raw.notice)
        page(R.id.show_gpl, R.raw.gpl_3_0)
        page(R.id.show_apache, R.raw.apache_2_0)
        findViewById<View>(R.id.show_notice).requestFocus()
        show(R.raw.notice)
    }

    private fun page(button: Int, @RawRes text: Int) {
        findViewById<Button>(button).setOnClickListener {
            show(text)
            findViewById<View>(R.id.scroll).requestFocus()
        }
    }

    private fun show(@RawRes text: Int) {
        findViewById<TextView>(R.id.text).text = resources.openRawResource(text).bufferedReader().use { it.readText() }
        findViewById<ScrollView>(R.id.scroll).scrollTo(0, 0)
    }
}
