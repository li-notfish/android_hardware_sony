/*
 * Copyright (C) 2025 XperiaLabs Project
 * Copyright (C) 2026 PixelOS
 * SPDX-License-Identifier: Apache-2.0
 */
package com.xperia.settings.charger

import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.format.DateFormat as AndroidDateFormat
import android.widget.Toast
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.TwoStatePreference
import com.android.settingslib.widget.SettingsBasePreferenceFragment
import java.text.DateFormat
import java.util.Calendar

class ChargerSettingsFragment : SettingsBasePreferenceFragment(),
    Preference.OnPreferenceChangeListener {

    private lateinit var chargerUtils: ChargerUtils

    private val globalObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            refreshAll()
        }

        override fun onChange(selfChange: Boolean, uri: android.net.Uri?) {
            refreshAll()
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResource(R.xml.charger_settings)
        chargerUtils = ChargerUtils(requireContext())

        findPreference<ListPreference>(ChargerUtils.BATTERY_CARE_MODE)?.apply {
            entries = arrayOf(
                getString(R.string.bc_mode_always),
                getString(R.string.bc_mode_custom),
                getString(R.string.bc_mode_auto)
            )
            entryValues = arrayOf(
                ChargerUtils.MODE_ALWAYS,
                ChargerUtils.MODE_CUSTOM,
                ChargerUtils.MODE_AUTO
            )
            onPreferenceChangeListener = this@ChargerSettingsFragment
        }

        findPreference<ListPreference>(ChargerUtils.CHARGER_LIMIT_ENABLE)?.apply {
            entries = arrayOf("80%", "90%")
            entryValues = arrayOf("80", "90")
            onPreferenceChangeListener = this@ChargerSettingsFragment
        }

        findPreference<TwoStatePreference>(ChargerUtils.CHARGER_MAIN_ENABLE)?.onPreferenceChangeListener = this
        findPreference<TwoStatePreference>(ChargerUtils.CHARGER_HS_ENABLE)?.onPreferenceChangeListener = this
        findPreference<TwoStatePreference>(KEY_SESSION_FULL_PREF)?.onPreferenceChangeListener = this
        findPreference<TwoStatePreference>(ChargerUtils.KEY_CALIB_ENABLED)?.onPreferenceChangeListener = this

        findPreference<Preference>(KEY_CALIB_ACTION)?.setOnPreferenceClickListener {
            onCalibActionClicked()
            true
        }

        findPreference<Preference>(KEY_START_TIME)?.setOnPreferenceClickListener {
            showTimePicker(isStart = true)
            true
        }
        findPreference<Preference>(KEY_TARGET_TIME)?.setOnPreferenceClickListener {
            showTimePicker(isStart = false)
            true
        }

        BatteryMonitorService.startService(requireContext(), BatteryMonitorService.ACTION_SETTINGS_CHANGED)
        refreshAll()
    }

    override fun onResume() {
        super.onResume()
        requireContext().contentResolver.registerContentObserver(
            Settings.Global.CONTENT_URI, true, globalObserver
        )
        refreshAll()
    }

    override fun onPause() {
        super.onPause()
        try {
            requireContext().contentResolver.unregisterContentObserver(globalObserver)
        } catch (_: Exception) {
        }
    }

    override fun onPreferenceChange(preference: Preference, newValue: Any): Boolean {
        when (preference.key) {
            ChargerUtils.CHARGER_MAIN_ENABLE -> {
                val on = newValue as Boolean
                chargerUtils.mainSwitch = on
                if (!on && chargerUtils.sessionFullCharge) chargerUtils.sessionFullCharge = false
            }
            ChargerUtils.CHARGER_HS_ENABLE -> chargerUtils.isHSPCEnabled = newValue as Boolean
            KEY_SESSION_FULL_PREF -> chargerUtils.sessionFullCharge = newValue as Boolean
            ChargerUtils.KEY_CALIB_ENABLED -> chargerUtils.calibEnabled = newValue as Boolean
            ChargerUtils.BATTERY_CARE_MODE -> chargerUtils.batteryCareMode = newValue as String
            ChargerUtils.CHARGER_LIMIT_ENABLE -> chargerUtils.chargingLimit = (newValue as String).toInt()
        }
        refreshAll()
        return true
    }

    private fun onCalibActionClicked() {
        val ctx = context ?: return
        val cr = ctx.contentResolver
        val pending = Settings.Global.getInt(cr, ChargerUtils.STATE_CALIB_STATUS, 0) != 0
        if (pending) {
            chargerUtils.snoozeCalibration()
            Toast.makeText(ctx, R.string.bc_calib_canceled_toast, Toast.LENGTH_SHORT).show()
        } else {
            chargerUtils.requestCalibrationNow()
            Toast.makeText(ctx, R.string.bc_calib_requested_toast, Toast.LENGTH_SHORT).show()
        }
        refreshAll()
    }

    private fun showTimePicker(isStart: Boolean) {
        val ctx = context ?: return
        val initialMinutes = if (isStart) chargerUtils.startMinutes else chargerUtils.targetMinutes
        val cal = Calendar.getInstance()
        cal.set(Calendar.HOUR_OF_DAY, initialMinutes / 60)
        cal.set(Calendar.MINUTE, initialMinutes % 60)

        TimePickerDialog(
            ctx,
            { _, hourOfDay, minute ->
                val v = (hourOfDay * 60 + minute).coerceIn(0, 1439)
                if (isStart) chargerUtils.startMinutes = v else chargerUtils.targetMinutes = v
                refreshAll()
            },
            cal.get(Calendar.HOUR_OF_DAY),
            cal.get(Calendar.MINUTE),
            AndroidDateFormat.is24HourFormat(ctx)
        ).show()
    }

    private fun refreshAll() {
        val ctx = context ?: return
        val mainOn = chargerUtils.mainSwitch
        val hsOn = chargerUtils.isHSPCEnabled
        val mode = chargerUtils.batteryCareMode
        val limit = chargerUtils.chargingLimit
        val plugged = isPlugged(ctx)

        findPreference<TwoStatePreference>(ChargerUtils.CHARGER_MAIN_ENABLE)?.let {
            it.isChecked = mainOn
            it.summary = getString(R.string.charger_settings_summary)
        }
        findPreference<TwoStatePreference>(ChargerUtils.CHARGER_HS_ENABLE)?.let {
            it.isChecked = hsOn
            it.isEnabled = plugged
            it.summary = if (hsOn) getString(R.string.bc_hs_summary_on) else getString(R.string.charger_hs_summary)
        }

        findPreference<ListPreference>(ChargerUtils.BATTERY_CARE_MODE)?.let { lp ->
            val idx = lp.entryValues?.indexOf(mode) ?: -1
            if (idx >= 0 && lp.value != mode) lp.value = mode
            lp.summary = if (idx >= 0) lp.entries[idx] else mode
        }

        findPreference<ListPreference>(ChargerUtils.CHARGER_LIMIT_ENABLE)?.let { lp ->
            val v = limit.toString()
            if (lp.value != v) lp.value = v
            // Never include '%' or format specifiers in ListPreference summary text:
            // ListPreference.getSummary() runs String.format() on the summary string.
            lp.summary = getString(R.string.bc_limit_summary)
        }

        val calibAllowed = mainOn && mode == ChargerUtils.MODE_ALWAYS
        findPreference<TwoStatePreference>(KEY_SESSION_FULL_PREF)?.let { s ->
            val on = chargerUtils.sessionFullCharge
            s.isChecked = on
            s.isEnabled = mainOn
            s.summary = if (on) getString(R.string.bc_session_full_summary_on) else getString(R.string.bc_session_full_summary)
        }

        findPreference<TwoStatePreference>(ChargerUtils.KEY_CALIB_ENABLED)?.let { s ->
            s.isChecked = chargerUtils.calibEnabled
            s.isEnabled = calibAllowed
            s.summary = if (mode != ChargerUtils.MODE_ALWAYS) {
                getString(R.string.bc_calib_summary_not_always)
            } else {
                buildCalibSummary()
            }
        }

        findPreference<Preference>(KEY_CALIB_ACTION)?.let { p ->
            val pending = Settings.Global.getInt(requireContext().contentResolver, ChargerUtils.STATE_CALIB_STATUS, 0) != 0
            p.isEnabled = calibAllowed
            if (pending) {
                p.setTitle(R.string.bc_calib_cancel_title)
                p.summary = getString(R.string.bc_calib_cancel_summary)
            } else {
                p.setTitle(R.string.bc_calib_now_title)
                p.summary = getString(
                    R.string.bc_calib_now_summary,
                    formatMinutes(chargerUtils.startMinutes),
                    formatMinutes(chargerUtils.targetMinutes)
                )
            }
        }

        findPreference<Preference>(KEY_START_TIME)?.let { p ->
            p.summary = if (mode == ChargerUtils.MODE_ALWAYS) {
                getString(R.string.bc_start_time_calib_summary, formatMinutes(chargerUtils.startMinutes))
            } else {
                formatMinutes(chargerUtils.startMinutes)
            }
        }

        findPreference<Preference>(KEY_TARGET_TIME)?.let { p ->
            if (mode == ChargerUtils.MODE_AUTO) {
                p.setTitle(R.string.bc_auto_target_time_title)
            } else {
                p.setTitle(R.string.bc_target_time_title)
            }
            p.summary = if (mode == ChargerUtils.MODE_ALWAYS) {
                getString(R.string.bc_target_time_calib_summary, formatMinutes(chargerUtils.targetMinutes))
            } else {
                formatMinutes(chargerUtils.targetMinutes)
            }
        }

        findPreference<Preference>(KEY_STATUS)?.summary = buildStatusSummary(mode, mainOn, hsOn, limit, plugged)
    }

    private fun buildStatusSummary(mode: String, mainOn: Boolean, hsOn: Boolean, limit: Int, plugged: Boolean): String {
        val ctx = requireContext()
        val cr = ctx.contentResolver
        val phase = Settings.Global.getString(cr, ChargerUtils.STATE_PHASE) ?: ChargerUtils.PHASE_IDLE
        val resumeAt = Settings.Global.getLong(cr, ChargerUtils.STATE_RESUME_AT, 0L)
        val targetAt = Settings.Global.getLong(cr, ChargerUtils.STATE_TARGET_AT, 0L)
        val sampleCount = Settings.Global.getInt(cr, ChargerUtils.STATE_SAMPLE_COUNT, 0)
        val learnedMinutes = Settings.Global.getInt(cr, ChargerUtils.STATE_LEARNED_MINUTES, -1)
        val kernelSuspended = Settings.Global.getInt(cr, ChargerUtils.STATE_KERNEL_SUSPENDED, 0)
        val windowStart = Settings.Global.getLong(cr, ChargerUtils.STATE_WINDOW_START, 0L)
        val calibStatus = Settings.Global.getInt(cr, ChargerUtils.STATE_CALIB_STATUS, 0)
        val sessionFullOn = chargerUtils.sessionFullCharge

        val lines = ArrayList<String>()

        val now = System.currentTimeMillis()
        val firstLine = when {
            sessionFullOn && plugged ->
                getString(R.string.bc_state_session_full)
            !mainOn ->
                getString(R.string.bc_state_off)
            !plugged ->
                getString(R.string.bc_state_unplugged)
            hsOn || phase == ChargerUtils.PHASE_MANUAL_PAUSE ->
                getString(R.string.bc_state_manual_pause)
            calibStatus == 3 ->
                getString(R.string.bc_state_calib_full_keep)
            calibStatus == 2 && phase == ChargerUtils.PHASE_HOLDING && resumeAt > now ->
                getString(R.string.bc_state_calib_holding, formatTime(resumeAt), formatTime(targetAt))
            calibStatus == 2 ->
                getString(R.string.bc_state_calib_charging, formatTime(resumeAt), formatTime(targetAt))
            calibStatus == 1 && windowStart > now && phase == ChargerUtils.PHASE_HOLDING ->
                getString(R.string.bc_state_calib_wait_paused, formatTime(windowStart), formatTime(targetAt))
            calibStatus == 1 && windowStart > now ->
                getString(R.string.bc_state_calib_wait_charging, formatTime(windowStart), formatTime(targetAt))
            phase == ChargerUtils.PHASE_HOLDING && resumeAt > now && targetAt > now ->
                getString(R.string.bc_state_holding, formatTime(resumeAt), formatTime(targetAt))
            phase == ChargerUtils.PHASE_TOPPING_UP ->
                if (targetAt > now) getString(R.string.bc_state_topping_up, formatTime(targetAt))
                else getString(R.string.bc_state_topping_up_no_time)
            phase == ChargerUtils.PHASE_CHARGING && mode == ChargerUtils.MODE_ALWAYS ->
                getString(R.string.bc_state_charging, "${limit}%")
            mode != ChargerUtils.MODE_ALWAYS -> {
                val targetMin = if (mode == ChargerUtils.MODE_AUTO && learnedMinutes >= 0) learnedMinutes else chargerUtils.targetMinutes
                getString(R.string.bc_state_outside_window, formatMinutes(chargerUtils.startMinutes), formatMinutes(targetMin))
            }
            else ->
                getString(R.string.bc_state_charging, "${limit}%")
        }
        lines.add(firstLine)

        if (!plugged && calibStatus == 1 && mainOn && mode == ChargerUtils.MODE_ALWAYS) {
            lines.add(
                getString(
                    R.string.bc_calib_unplugged_due_hint,
                    formatMinutes(chargerUtils.startMinutes),
                    formatMinutes(chargerUtils.targetMinutes)
                )
            )
        }

        if (mainOn && mode == ChargerUtils.MODE_AUTO) {
            if (learnedMinutes >= 0) {
                lines.add(getString(R.string.bc_auto_learn_info, sampleCount, formatMinutes(learnedMinutes)))
            } else {
                lines.add(
                    getString(
                        R.string.bc_auto_learning_info,
                        minOf(sampleCount, BatteryCareLearner.MIN_SAMPLES_FOR_LEARN),
                        formatMinutes(chargerUtils.targetMinutes)
                    )
                )
            }
        }

        if (plugged) {
            lines.add(
                if (kernelSuspended == 1) getString(R.string.bc_kernel_paused)
                else getString(R.string.bc_kernel_charging)
            )
        }
        return lines.joinToString("\n")
    }

    private fun isPlugged(ctx: Context): Boolean {
        val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        return (intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
    }

    private fun buildCalibSummary(): String {
        val cr = requireContext().contentResolver
        val now = System.currentTimeMillis()
        val lastFullAt = Settings.Global.getLong(cr, ChargerUtils.KEY_CALIB_LAST_FULL_AT, 0L)
        val snoozeUntil = Settings.Global.getLong(cr, ChargerUtils.KEY_CALIB_SNOOZE_UNTIL, 0L)
        val baseTime = if (lastFullAt > 0L) lastFullAt else now
        val tail = if (snoozeUntil > now) {
            getString(R.string.bc_calib_snoozed_until, formatDateTime(snoozeUntil))
        } else {
            getString(
                R.string.bc_calib_next_auto,
                formatDateTime(baseTime),
                formatDateTime(baseTime + ChargerUtils.CALIB_INTERVAL_MS)
            )
        }
        return getString(R.string.bc_calib_enable_summary_default) + "\n" + tail
    }

    private fun formatDateTime(epochMs: Long): String {
        val pattern = if (AndroidDateFormat.is24HourFormat(requireContext())) "M-d HH:mm" else "M-d h:mm a"
        return java.text.SimpleDateFormat(pattern, java.util.Locale.getDefault()).format(java.util.Date(epochMs))
    }

    private fun formatMinutes(minutes: Int): String {
        val m = minutes.coerceIn(0, 1439)
        return formatTimeOfDay(m / 60, m % 60)
    }

    private fun formatTime(epochMs: Long): String {
        return DateFormat.getTimeInstance(DateFormat.SHORT).format(java.util.Date(epochMs))
    }

    private fun formatTimeOfDay(hour: Int, minute: Int): String {
        val c = Calendar.getInstance()
        c.set(Calendar.HOUR_OF_DAY, hour)
        c.set(Calendar.MINUTE, minute)
        c.set(Calendar.SECOND, 0)
        return DateFormat.getTimeInstance(DateFormat.SHORT).format(c.time)
    }

    companion object {
        private const val KEY_STATUS = "battery_care_status"
        private const val KEY_START_TIME = "battery_care_start_time"
        private const val KEY_TARGET_TIME = "battery_care_target_time"
        private const val KEY_SESSION_FULL_PREF = "battery_care_session_full_pref"
        private const val KEY_CALIB_ACTION = "battery_care_calib_action"
    }
}
