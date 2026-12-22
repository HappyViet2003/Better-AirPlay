package io.github.happyviet2003.betterairplay.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.happyviet2003.betterairplay.settings.SettingsStore

/** Startet den Empfänger nach dem Einschalten und nach einem Update. Beides erlaubt Android auch aus dem Hintergrund. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val expected = intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
        if (expected && SettingsStore.settings.value.startOnBoot) ReceiverService.start(context)
    }
}
