/*
 * Copyright (C) 2025 XperiaLabs Project
 * SPDX-License-Identifier: Apache-2.0
 */
package com.xperia.settings.charger

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_LOCKED_BOOT_COMPLETED, Intent.ACTION_BOOT_COMPLETED -> {
                Log.i(TAG, "Boot completed: applying boot defaults and starting Battery Care service")
                ChargerUtils(context).applyOnBoot()
            }
            else -> {
                Log.i(TAG, "Schedule-affecting broadcast ${intent.action}")
            }
        }
        BatteryMonitorService.startService(context, BatteryMonitorService.ACTION_SETTINGS_CHANGED)
    }

    companion object {
        private const val TAG = "XperiaChargerBoot"
    }
}
