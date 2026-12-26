package com.leitor.reflow

import android.app.ActivityManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder

/**
 * Percebe quando o app é arrastado para fora da lista de "recentes": se não sobrou nenhuma janela
 * dele, encerra o processo, para a próxima abertura começar limpa na tela inicial.
 * A página de leitura já foi gravada antes (onPause/onStop).
 */
class CloseService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val windowLeft = am.appTasks.any {
            try { it.taskInfo.numActivities > 0 } catch (_: Exception) { false }
        }
        if (!windowLeft) {
            stopSelf()
            android.os.Process.killProcess(android.os.Process.myPid())
        }
    }
}
