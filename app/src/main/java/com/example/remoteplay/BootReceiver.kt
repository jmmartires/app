package com.example.remoteplay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

/** Restarts the receiver after the phone reboots, if it was switched on before. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val enabled = context.getSharedPreferences("remoteplay", Context.MODE_PRIVATE)
            .getBoolean(ReceiverService.KEY_ENABLED, false)
        if (enabled) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, ReceiverService::class.java).setAction(ReceiverService.ACTION_START)
            )
        }
    }
}
