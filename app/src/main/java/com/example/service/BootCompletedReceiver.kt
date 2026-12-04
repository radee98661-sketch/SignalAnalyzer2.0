package com.example.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.SignalAnalyzerApp
import com.example.data.local.AppDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * On device boot or APK upgrade (MY_PACKAGE_REPLACED), schedules safe WorkManager reconciliation
 * and restarts SignalProcessingService when permitted by Android's foreground-service rules.
 */
class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            ReconciliationWorker.enqueueStartupReconcile(context)
            ReconciliationWorker.schedulePeriodicCatchUp(context)
            if (action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                val pendingResult = goAsync()
                val appContext = context.applicationContext
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val db = (appContext as? SignalAnalyzerApp)?.container?.db
                            ?: AppDatabase.getInstance(appContext)
                        db.initializeDefaults()
                        SignalProcessingService.ensureRunningIfConfigured(appContext, db)
                    } catch (_: Exception) {
                    } finally {
                        pendingResult.finish()
                    }
                }
            }
        }
    }
}
