package com.obakepet.companion

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager
import android.provider.Settings

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }

        // Guard against Credential-Encrypted SharedPreferences access before user unlocks device
        val userManager = context.getSystemService(Context.USER_SERVICE) as? UserManager
        if (userManager != null && !userManager.isUserUnlocked) {
            return
        }

        val prefs = runCatching {
            context.getSharedPreferences("obake_prefs", Context.MODE_PRIVATE)
        }.getOrNull() ?: return

        val autoBoot = prefs.getBoolean("auto_boot", false)
        val wasRunning = prefs.getBoolean("service_active", false)

        if (autoBoot && wasRunning && Settings.canDrawOverlays(context)) {
            val svcIntent = Intent(context, ObakeOverlayService::class.java)
            runCatching {
                context.startForegroundService(svcIntent)
            }
        }
    }
}
