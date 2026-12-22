package io.github.happyviet2003.betterairplay.ui

import androidx.appcompat.app.AppCompatActivity
import io.github.happyviet2003.betterairplay.service.ReceiverState
import io.github.happyviet2003.betterairplay.update.Updates

/** Gemeinsames aller Seiten neben der Startseite. */
abstract class MenuActivity : AppCompatActivity() {
    override fun onStart() {
        super.onStart()
        ReceiverState.menuScreens++
        Updates.attach(this)
    }

    override fun onStop() {
        Updates.detach(this)
        ReceiverState.menuScreens--
        super.onStop()
    }
}
