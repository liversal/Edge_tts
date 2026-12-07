package com.liversal.edgettsmp3

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

/**
 * Récepteur Broadcast exporté destiné à recevoir l'Intent MacroDroid
 * com.liversal.edgettsmp3.ACTION_CONVERT et démarrer immédiatement
 * TtsForegroundService en arrière-plan sans aucune interface visible.
 */
class TtsCommandReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != TtsForegroundService.ACTION_CONVERT) return

        val serviceIntent = Intent(context, TtsForegroundService::class.java).apply {
            action = TtsForegroundService.ACTION_CONVERT
            putExtra(TtsForegroundService.EXTRA_TEXT, intent.getStringExtra(TtsForegroundService.EXTRA_TEXT))
            putExtra(TtsForegroundService.EXTRA_TEXT_FILE, intent.getStringExtra(TtsForegroundService.EXTRA_TEXT_FILE))
            putExtra(
                TtsForegroundService.EXTRA_EXTRACTED_TEXT_FILE,
                intent.getStringExtra(TtsForegroundService.EXTRA_EXTRACTED_TEXT_FILE)
            )
            putExtra(
                TtsForegroundService.EXTRA_AUDIO_FILE,
                intent.getStringExtra(TtsForegroundService.EXTRA_AUDIO_FILE)
            )
            putExtra(TtsForegroundService.EXTRA_VOICE, intent.getStringExtra(TtsForegroundService.EXTRA_VOICE))
        }

        try {
            ContextCompat.startForegroundService(context, serviceIntent)
        } catch (t: Throwable) {
            TtsForegroundService.sendResultBroadcast(
                context = context,
                success = false,
                audioFile = "",
                error = "Impossible de démarrer TtsForegroundService : ${t.message ?: t.javaClass.simpleName}"
            )
        }
    }
}
