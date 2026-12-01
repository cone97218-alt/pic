package com.stvault.app

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import com.stvault.app.core.AsyncDiskWriter
import com.stvault.app.core.CloudBackupWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class STVaultApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val prefs = getSharedPreferences("st_vault_prefs", Context.MODE_PRIVATE)
        val savedMode = prefs.getInt("night_mode", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        AppCompatDelegate.setDefaultNightMode(savedMode)
        try {
            CloudBackupWorker.applySchedule(this)
        } catch (_: Exception) {
        }
        com.stvault.app.ui.StWebViewSandbox.warmupEngineOnIdle(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            AsyncDiskWriter.flushAllAsync()
        }
    }

    companion object {
        val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
