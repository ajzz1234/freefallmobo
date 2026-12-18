package dev.freefall.android.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.freefall.android.FreefallApp

/** The notification's Stop: stops the running task (Esc twice), keeps Freefall ready. */
class StopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_STOP) FreefallApp.get().controller.stopPressed()
    }

    companion object {
        const val ACTION_STOP = "dev.freefall.android.STOP"
    }
}
