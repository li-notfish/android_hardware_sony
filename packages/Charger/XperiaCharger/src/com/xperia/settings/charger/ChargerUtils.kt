/*
 * Copyright (C) 2025 XperiaLabs Project
 * Copyright (C) 2026 PixelOS (Battery Care port)
 * SPDX-License-Identifier: Apache-2.0
 */
package com.xperia.settings.charger

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import java.io.File
import java.io.FileOutputStream

/**
 * Settings.Global backed configuration and low-level sysfs helpers.
 * All charging control writes go through BatteryMonitorService so there is a single writer.
 */
class ChargerUtils(private val context: Context) {

    var mainSwitch: Boolean
        get() = getInt(CHARGER_MAIN_ENABLE, 0) != 0
        set(value) {
            putInt(CHARGER_MAIN_ENABLE, if (value) 1 else 0)
            notifyService()
        }

    var isHSPCEnabled: Boolean
        get() = getInt(CHARGER_HS_ENABLE, 0) != 0
        set(value) {
            if (value) putInt(CHARGER_SESSION_FULL, 0)
            putInt(CHARGER_HS_ENABLE, if (value) 1 else 0)
            notifyService()
        }

    // Session-only override to charge to 100%. Cleared on unplug, reboot, or explicit HS/manual change.
    var sessionFullCharge: Boolean
        get() = getInt(CHARGER_SESSION_FULL, 0) != 0
        set(value) {
            if (value) putInt(CHARGER_HS_ENABLE, 0)
            putInt(CHARGER_SESSION_FULL, if (value) 1 else 0)
            notifyService()
        }

    var calibEnabled: Boolean
        get() = getInt(KEY_CALIB_ENABLED, 1) != 0
        set(value) {
            putInt(KEY_CALIB_ENABLED, if (value) 1 else 0)
            notifyService()
        }

    fun requestCalibrationNow() {
        Settings.Global.putLong(context.contentResolver, KEY_CALIB_SNOOZE_UNTIL, 0L)
        Settings.Global.putLong(context.contentResolver, KEY_CALIB_REQUEST_AT, System.currentTimeMillis())
        notifyService()
    }

    fun snoozeCalibration() {
        val now = System.currentTimeMillis()
        Settings.Global.putLong(context.contentResolver, KEY_CALIB_SNOOZE_UNTIL, now + CALIB_SNOOZE_MS)
        Settings.Global.putLong(context.contentResolver, KEY_CALIB_REQUEST_AT, 0L)
        notifyService()
    }

    var chargingLimit: Int
        get() {
            val v = getInt(CHARGER_LIMIT_ENABLE, DEFAULT_LIMIT)
            return if (v in MIN_LIMIT..MAX_LIMIT) v else DEFAULT_LIMIT
        }
        set(value) {
            putInt(CHARGER_LIMIT_ENABLE, value)
            notifyService()
        }

    var batteryCareMode: String
        get() {
            val raw = Settings.Global.getString(context.contentResolver, BATTERY_CARE_MODE)
            return when (raw) {
                MODE_ALWAYS, MODE_CUSTOM, MODE_AUTO -> raw
                else -> MODE_ALWAYS
            }
        }
        set(value) {
            Settings.Global.putString(context.contentResolver, BATTERY_CARE_MODE, value)
            notifyService()
        }

    var startMinutes: Int
        get() = getInt(BATTERY_CARE_START_MINUTES, DEFAULT_START_MINUTES).let { if (it in 0..1439) it else DEFAULT_START_MINUTES }
        set(value) {
            putInt(BATTERY_CARE_START_MINUTES, value.coerceIn(0, 1439))
            notifyService()
        }

    var targetMinutes: Int
        get() = getInt(BATTERY_CARE_TARGET_MINUTES, DEFAULT_TARGET_MINUTES).let { if (it in 0..1439) it else DEFAULT_TARGET_MINUTES }
        set(value) {
            putInt(BATTERY_CARE_TARGET_MINUTES, value.coerceIn(0, 1439))
            notifyService()
        }

    private fun getInt(key: String, def: Int): Int =
        Settings.Global.getInt(context.contentResolver, key, def)

    private fun putInt(key: String, value: Int) {
        Settings.Global.putInt(context.contentResolver, key, value)
        Log.i(TAG, "Setting updated: $key=$value")
    }

    private fun notifyService() {
        BatteryMonitorService.startService(context, BatteryMonitorService.ACTION_SETTINGS_CHANGED)
    }

    fun applyOnBoot() {
        // Never keep manual HS power control or session-full override suspended across reboots.
        Settings.Global.putInt(context.contentResolver, CHARGER_HS_ENABLE, 0)
        Settings.Global.putInt(context.contentResolver, CHARGER_SESSION_FULL, 0)
        Log.i(TAG, "Boot restore: cleared manual HS pause and session full override")
    }

    companion object {
        private const val TAG = "ChargerUtils"

        const val CHARGER_MAIN_ENABLE = "device_charging_main_enable"
        const val CHARGER_LIMIT_ENABLE = "device_charging_limit_enable"
        const val CHARGER_HS_ENABLE = "device_charging_enable"
        const val CHARGER_SESSION_FULL = "sony_battery_care_session_full"

        const val KEY_CALIB_ENABLED = "sony_battery_care_calib_enabled"
        const val KEY_CALIB_LAST_FULL_AT = "sony_bc_calib_last_full_at"
        const val KEY_CALIB_SNOOZE_UNTIL = "sony_bc_calib_snooze_until"
        const val KEY_CALIB_REQUEST_AT = "sony_bc_calib_request_at"
        const val CALIB_INTERVAL_MS = 30L * 24L * 60L * 60L * 1000L
        const val CALIB_SNOOZE_MS = 7L * 24L * 60L * 60L * 1000L

        const val BATTERY_CARE_MODE = "sony_battery_care_mode"
        const val BATTERY_CARE_START_MINUTES = "sony_battery_care_start_minutes"
        const val BATTERY_CARE_TARGET_MINUTES = "sony_battery_care_target_minutes"

        const val MODE_ALWAYS = "always"
        const val MODE_CUSTOM = "custom"
        const val MODE_AUTO = "auto"

        const val DEFAULT_LIMIT = 80
        const val MIN_LIMIT = 50
        const val MAX_LIMIT = 95
        const val DEFAULT_START_MINUTES = 23 * 60
        const val DEFAULT_TARGET_MINUTES = 7 * 60

        // Structured state published by BatteryMonitorService for UI observers.
        const val STATE_PHASE = "sony_bc_state_phase"
        const val STATE_RESUME_AT = "sony_bc_state_resume_at"
        const val STATE_TARGET_AT = "sony_bc_state_target_at"
        const val STATE_SAMPLE_COUNT = "sony_bc_state_sample_count"
        const val STATE_LEARNED_MINUTES = "sony_bc_state_learned_minutes"
        const val STATE_KERNEL_SUSPENDED = "sony_bc_state_kernel_suspended"
        const val STATE_CALIB_STATUS = "sony_bc_state_calib_status"
        const val STATE_WINDOW_START = "sony_bc_state_window_start"

        const val PHASE_IDLE = "idle"
        const val PHASE_CHARGING = "charging"
        const val PHASE_HOLDING = "holding"
        const val PHASE_TOPPING_UP = "topping_up"
        const val PHASE_MANUAL_PAUSE = "manual_pause"
        const val PHASE_SESSION_FULL = "session_full"

        private const val INTERRUPTION_NODE = "/sys/class/battchg_ext/smart_charging_interruption"
        private const val STATUS_NODE = "/sys/class/battchg_ext/smart_charging_status"

        fun writeInterruption(suspend: Boolean): Boolean {
            return try {
                val node = File(INTERRUPTION_NODE)
                if (!node.exists()) {
                    Log.e(TAG, "Interruption node missing: $INTERRUPTION_NODE")
                    return false
                }
                FileOutputStream(node).use { fos ->
                    fos.write(if (suspend) "1".toByteArray() else "0".toByteArray())
                    fos.flush()
                }
                true
            } catch (e: Exception) {
                Log.e(TAG, "Failed to write interruption suspend=$suspend: ${e.message}")
                false
            }
        }

        /** Returns 1 if kernel SMART_EN_VOTER is suspended, 0 if charging allowed, -1 on error. */
        fun readKernelSuspended(): Int {
            return try {
                val raw = File(STATUS_NODE).readText().trim()
                raw.toIntOrNull() ?: -1
            } catch (e: Exception) {
                Log.w(TAG, "Failed to read status node: ${e.message}")
                -1
            }
        }
    }
}
