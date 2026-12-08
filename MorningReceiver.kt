package com.kvu.offline

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Утренний будильник (ставит задачу «Читать N минут») и восстановление его после перезагрузки. */
class MorningReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val action = intent.action
        val pending = goAsync()
        Thread {
            try {
                if (action == GTasks.ACTION_MORNING) GTasks.runMorning(app) else GTasks.catchUp(app)
            } catch (e: Exception) {
            } finally {
                pending.finish()
            }
        }.start()
    }
}
