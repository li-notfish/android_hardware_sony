/*
 * Copyright (C) 2025 XperiaLabs Project
 * Copyright (C) 2026 PixelOS (Sony Battery Care port, Plan A)
 * SPDX-License-Identifier: Apache-2.0
 */
package com.xperia.settings.charger

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.net.Uri
import android.os.BatteryManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import java.util.Calendar

/**
 * Single writer and state machine for Sony-style Battery Care.
 *
 * All configuration changes, battery broadcasts, ContentObserver callbacks and timer alarms
 * are serialized onto a dedicated HandlerThread so no synchronization races exist.
 */
class BatteryMonitorService : Service() {

    private lateinit var chargerUtils: ChargerUtils
    private lateinit var learner: BatteryCareLearner
    private lateinit var handlerThread: HandlerThread
    private lateinit var handler: Handler
    private lateinit var wakeLock: PowerManager.WakeLock
    private lateinit var alarmManager: AlarmManager

    // State confined to handler thread
    private var level = -1
    private var plugged = false
    private var batteryStatus = BatteryManager.BATTERY_STATUS_UNKNOWN
    private var wasPlugged = false
    private var sessionStartWallMs = 0L
    private var topUpDoneThisSession = false
    private var calibToppingUpThisSession = false
    private var lastEvalMode: String? = null
    private var phase = ChargerUtils.PHASE_IDLE
    private var lastWrittenSuspend: Boolean? = null
    private var lastSuspendWriteElapsedMs = 0L
    private var lastScheduledAlarmWallMs = 0L
    private val publishedState = HashMap<String, Any?>()

    private val tickRunnable = Runnable { evaluate() }

    private val configGlobalKeys = setOf(
        ChargerUtils.CHARGER_MAIN_ENABLE,
        ChargerUtils.CHARGER_HS_ENABLE,
        ChargerUtils.CHARGER_LIMIT_ENABLE,
        ChargerUtils.BATTERY_CARE_MODE,
        ChargerUtils.BATTERY_CARE_START_MINUTES,
        ChargerUtils.BATTERY_CARE_TARGET_MINUTES,
        ChargerUtils.CHARGER_SESSION_FULL,
        ChargerUtils.KEY_CALIB_ENABLED,
        ChargerUtils.KEY_CALIB_SNOOZE_UNTIL,
        ChargerUtils.KEY_CALIB_REQUEST_AT
    )

    private val globalObserver = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            val key = uri?.lastPathSegment
            if (key != null && (key in configGlobalKeys || key.startsWith("device_charging_"))) {
                postEvaluate()
            }
        }
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_BATTERY_CHANGED -> {
                    val l = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    if (l >= 0) level = l
                    val p = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
                    plugged = p != 0
                    batteryStatus = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
                    postEvaluate()
                }
                Intent.ACTION_POWER_CONNECTED -> {
                    plugged = true
                    postEvaluate()
                }
                Intent.ACTION_POWER_DISCONNECTED -> {
                    plugged = false
                    postEvaluate()
                }
            }
        }
    }

    private val timeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            Log.i(TAG, "Time changed broadcast: ${intent.action}, re-evaluating schedule")
            postEvaluate()
        }
    }

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "BatteryMonitorService onCreate")
        chargerUtils = ChargerUtils(applicationContext)
        learner = BatteryCareLearner(applicationContext)

        handlerThread = HandlerThread(TAG)
        handlerThread.start()
        handler = Handler(handlerThread.looper)

        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SonyBatteryCare:Eval")
        alarmManager = getSystemService(Context.ALARM_SERVICE) as AlarmManager

        val batteryFilter = IntentFilter(Intent.ACTION_BATTERY_CHANGED).apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        val sticky = registerReceiver(batteryReceiver, batteryFilter, null, handler)
        if (sticky != null) {
            val l = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            if (l >= 0) level = l
            plugged = sticky.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
            batteryStatus = sticky.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        }
        wasPlugged = plugged
        if (plugged) sessionStartWallMs = System.currentTimeMillis()

        val timeFilter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_DATE_CHANGED)
        }
        registerReceiver(timeReceiver, timeFilter, null, handler)

        contentResolver.registerContentObserver(Settings.Global.CONTENT_URI, true, globalObserver)

        postEvaluate()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        postEvaluate(withWakeLock = true)
        return START_STICKY
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(batteryReceiver)
            unregisterReceiver(timeReceiver)
            contentResolver.unregisterContentObserver(globalObserver)
        } catch (e: Exception) {
            Log.w(TAG, "Error unregistering observers: ${e.message}")
        }
        handler.removeCallbacks(tickRunnable)
        try {
            alarmManager.cancel(alarmPendingIntent())
        } catch (_: Exception) {
        }
        handlerThread.quitSafely()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun postEvaluate(withWakeLock: Boolean = false) {
        handler.post {
            if (withWakeLock) {
                try {
                    synchronized(wakeLock) {
                        if (!wakeLock.isHeld) wakeLock.acquire(WAKELOCK_TIMEOUT_MS)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "WakeLock acquire failed: ${e.message}")
                }
            }
            try {
                evaluate()
            } catch (e: Exception) {
                Log.e(TAG, "evaluate() failed", e)
            } finally {
                synchronized(wakeLock) {
                    if (wakeLock.isHeld) {
                        try {
                            wakeLock.release()
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }
    }

    private fun evaluate() {
        val nowWall = System.currentTimeMillis()
        val nowElapsed = SystemClock.elapsedRealtime()

        if (level < 0) {
            val sticky = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (sticky != null) {
                level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, 50)
                plugged = sticky.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
                batteryStatus = sticky.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
            } else {
                level = 50
            }
        }

        // Session tracking for learning and per-session state resets.
        if (plugged && !wasPlugged) {
            sessionStartWallMs = nowWall
            topUpDoneThisSession = false
            calibToppingUpThisSession = false
            phase = ChargerUtils.PHASE_IDLE
            Log.i(TAG, "Plug session started at level $level%")
        } else if (!plugged && wasPlugged) {
            if (sessionStartWallMs > 0L) {
                learner.onUnplug(sessionStartWallMs, nowWall)
            }
            // Unplug clears manual HS control so next plug-in never unexpectedly stops charging.
            if (chargerUtils.isHSPCEnabled) {
                Settings.Global.putInt(contentResolver, ChargerUtils.CHARGER_HS_ENABLE, 0)
            }
            sessionStartWallMs = 0L
            topUpDoneThisSession = false
            calibToppingUpThisSession = false
            phase = ChargerUtils.PHASE_IDLE
            Log.i(TAG, "Plug session ended")
        }
        wasPlugged = plugged

        // Session-full override never survives disconnect, even if the service restarted while unplugged.
        if (!plugged && chargerUtils.sessionFullCharge) {
            Settings.Global.putInt(contentResolver, ChargerUtils.CHARGER_SESSION_FULL, 0)
            Log.i(TAG, "Session full override cleared because charger is disconnected")
        }

        val manualPause = chargerUtils.isHSPCEnabled
        val bcEnabled = chargerUtils.mainSwitch
        val mode = chargerUtils.batteryCareMode
        val limit = chargerUtils.chargingLimit

        val kernelSuspendedAtStart = ChargerUtils.readKernelSuspended()
        val chargingActive = plugged && kernelSuspendedAtStart != 1 &&
            batteryStatus == BatteryManager.BATTERY_STATUS_CHARGING
        learner.onChargeSample(level, chargingActive, nowWall)

        var wantSuspend = false
        var resumeAtForUi = 0L
        var targetAtForUi = 0L
        var inScheduledWindow = false
        var windowStartMs = 0L
        var windowEndMs = 0L
        var latestResumeMs = 0L
        var autoLearned = false
        var autoMinute = chargerUtils.targetMinutes
        var windowStartForUi = 0L
        var nextWindowStartForSchedule = 0L
        var windowNeedsResumeAlarm = false

        // Periodic full-charge calibration clock: any real charge to 100% resets it.
        var lastFullAt = Settings.Global.getLong(contentResolver, ChargerUtils.KEY_CALIB_LAST_FULL_AT, 0L)
        if (lastFullAt <= 0L) {
            lastFullAt = nowWall
            Settings.Global.putLong(contentResolver, ChargerUtils.KEY_CALIB_LAST_FULL_AT, lastFullAt)
        }
        if (plugged && level >= 100) {
            lastFullAt = nowWall
            Settings.Global.putLong(contentResolver, ChargerUtils.KEY_CALIB_LAST_FULL_AT, nowWall)
            Settings.Global.putLong(contentResolver, ChargerUtils.KEY_CALIB_SNOOZE_UNTIL, 0L)
        }
        val snoozeUntil = Settings.Global.getLong(contentResolver, ChargerUtils.KEY_CALIB_SNOOZE_UNTIL, 0L)
        val requestAt = Settings.Global.getLong(contentResolver, ChargerUtils.KEY_CALIB_REQUEST_AT, 0L)
        val calibEligible = chargerUtils.calibEnabled && bcEnabled && mode == ChargerUtils.MODE_ALWAYS
        val intervalDue = lastFullAt > 0L && nowWall - lastFullAt >= ChargerUtils.CALIB_INTERVAL_MS
        val manualDue = requestAt > lastFullAt
        val calibDue = calibEligible && nowWall >= snoozeUntil && (intervalDue || manualDue)
        if (!calibEligible || snoozeUntil > nowWall) {
            calibToppingUpThisSession = false
        }
        var calibStatusForUi = if (calibDue) 1 else 0
        if (lastEvalMode != mode) {
            topUpDoneThisSession = false
            calibToppingUpThisSession = false
            lastEvalMode = mode
        }
        val sessionFull = chargerUtils.sessionFullCharge && plugged

        when {
            sessionFull -> {
                phase = ChargerUtils.PHASE_SESSION_FULL
                wantSuspend = false
            }
            manualPause -> {
                phase = ChargerUtils.PHASE_MANUAL_PAUSE
                wantSuspend = true
            }
            !bcEnabled -> {
                phase = ChargerUtils.PHASE_IDLE
                wantSuspend = false
            }
            !plugged -> {
                phase = ChargerUtils.PHASE_IDLE
                wantSuspend = false
            }
            mode == ChargerUtils.MODE_ALWAYS -> {
                if (calibDue || calibToppingUpThisSession) {
                    val w = computeWindow(nowWall, chargerUtils.startMinutes, chargerUtils.targetMinutes)
                    windowStartForUi = w.first
                    targetAtForUi = w.second
                }
                when {
                    calibToppingUpThisSession -> {
                        // Calibration release is sticky until unplug/cancel so it actually reaches and stays at 100%.
                        calibStatusForUi = 3
                        wantSuspend = false
                        phase = if (level >= 100) ChargerUtils.PHASE_HOLDING else ChargerUtils.PHASE_TOPPING_UP
                        latestResumeMs = nowWall
                    }
                    calibDue -> {
                        val inWindow = nowWall >= windowStartForUi && nowWall < targetAtForUi
                        if (inWindow) {
                            calibStatusForUi = 2
                            inScheduledWindow = true
                            val etaMs = learner.estimateRemainingToFullMs(level, limit)
                            latestResumeMs = targetAtForUi - etaMs
                            resumeAtForUi = latestResumeMs
                            val release = level >= 100 || nowWall >= latestResumeMs
                            windowNeedsResumeAlarm = !release
                            if (release) {
                                calibToppingUpThisSession = true
                                calibStatusForUi = 3
                            }
                            wantSuspend = !release && when {
                                phase == ChargerUtils.PHASE_HOLDING && level > limit - 2 -> true
                                level >= limit -> true
                                else -> false
                            }
                            phase = when {
                                release -> ChargerUtils.PHASE_TOPPING_UP
                                wantSuspend -> ChargerUtils.PHASE_HOLDING
                                else -> ChargerUtils.PHASE_CHARGING
                            }
                        } else {
                            // Due outside window: hold normal Always limit until window starts.
                            nextWindowStartForSchedule = windowStartForUi
                            wantSuspend = when {
                                phase == ChargerUtils.PHASE_HOLDING && level > limit - 2 -> true
                                level >= limit -> true
                                else -> false
                            }
                            phase = if (wantSuspend) ChargerUtils.PHASE_HOLDING else ChargerUtils.PHASE_CHARGING
                        }
                    }
                    else -> {
                        wantSuspend = when {
                            phase == ChargerUtils.PHASE_HOLDING && level > limit - 2 -> true
                            level >= limit -> true
                            else -> false
                        }
                        phase = if (wantSuspend) ChargerUtils.PHASE_HOLDING else ChargerUtils.PHASE_CHARGING
                    }
                }
            }
            mode == ChargerUtils.MODE_CUSTOM || mode == ChargerUtils.MODE_AUTO -> {
                val startMin = chargerUtils.startMinutes
                val targetMinSetting = chargerUtils.targetMinutes
                val effectiveTargetMin = if (mode == ChargerUtils.MODE_AUTO) {
                    val pred = learner.predictTargetMinute(targetMinSetting)
                    autoLearned = pred.second
                    autoMinute = pred.first
                    pred.first
                } else {
                    targetMinSetting
                }

                val w = computeWindow(nowWall, startMin, effectiveTargetMin)
                windowStartMs = w.first
                windowEndMs = w.second
                inScheduledWindow = nowWall >= windowStartMs && nowWall < windowEndMs

                if (inScheduledWindow) {
                    val etaMs = learner.estimateRemainingToFullMs(level, limit)
                    latestResumeMs = windowEndMs - etaMs
                    targetAtForUi = windowEndMs

                    when {
                        topUpDoneThisSession || nowWall >= latestResumeMs -> {
                            topUpDoneThisSession = true
                            phase = ChargerUtils.PHASE_TOPPING_UP
                            wantSuspend = false
                            resumeAtForUi = 0L
                        }
                        phase == ChargerUtils.PHASE_HOLDING && level <= limit - 2 -> {
                            phase = ChargerUtils.PHASE_CHARGING
                            wantSuspend = false
                            resumeAtForUi = latestResumeMs
                        }
                        level >= limit -> {
                            phase = ChargerUtils.PHASE_HOLDING
                            wantSuspend = true
                            resumeAtForUi = latestResumeMs
                        }
                        else -> {
                            phase = ChargerUtils.PHASE_CHARGING
                            wantSuspend = false
                            resumeAtForUi = latestResumeMs
                        }
                    }
                } else {
                    // Outside scheduled window: normal charging, reset phase for next window entry.
                    phase = ChargerUtils.PHASE_IDLE
                    wantSuspend = false
                    topUpDoneThisSession = false
                }
                windowNeedsResumeAlarm = inScheduledWindow && !topUpDoneThisSession
            }
        }

        applyChargingDecision(wantSuspend, nowElapsed)

        val kernelSuspendedNow = ChargerUtils.readKernelSuspended()
        publishState(
            phase = phase,
            resumeAt = resumeAtForUi,
            targetAt = targetAtForUi,
            sampleCount = learner.sampleCount,
            learnedMinutes = if (mode == ChargerUtils.MODE_AUTO && bcEnabled && autoLearned) autoMinute else -1,
            kernelSuspended = if (kernelSuspendedNow == 1) 1 else 0,
            windowStart = windowStartForUi,
            calibStatus = calibStatusForUi
        )
        learner.persistIfNeeded()

        scheduleNext(
            nowWall, nowElapsed, wantSuspend,
            windowNeedsResumeAlarm, latestResumeMs, nextWindowStartForSchedule
        )
    }

    private fun applyChargingDecision(wantSuspend: Boolean, nowElapsed: Long) {
        val kernelSuspended = ChargerUtils.readKernelSuspended()
        val lastWrite = lastWrittenSuspend

        val needWrite = if (wantSuspend) {
            // Re-write periodically to re-arm the kernel's 30-minute SMART_EN_VOTER watchdog.
            lastWrite != true || kernelSuspended != 1 ||
                (nowElapsed - lastSuspendWriteElapsedMs) >= SUSPEND_REFRESH_INTERVAL_MS
        } else {
            // Avoid redundant "0" writes: stop_fake_charging restarts a 1s delayed voter release.
            lastWrite == true || (lastWrite == null && kernelSuspended == 1)
        }

        if (!needWrite) return

        val ok = ChargerUtils.writeInterruption(wantSuspend)
        if (ok) {
            lastWrittenSuspend = wantSuspend
            lastSuspendWriteElapsedMs = SystemClock.elapsedRealtime()
            Log.i(TAG, "Sysfs interruption <- ${if (wantSuspend) 1 else 0} (level=$level%, plugged=$plugged, phase=$phase)")
        } else {
            Log.e(TAG, "Failed to apply suspend=$wantSuspend")
        }
    }

    private fun computeWindow(nowMs: Long, startMin: Int, targetMin: Int): Pair<Long, Long> {
        val cal = Calendar.getInstance()
        cal.timeInMillis = nowMs
        val nowMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)

        if (startMin == targetMin) {
            val s = timeAtOffset(nowMs, 0, startMin)
            return s to (s + 8 * 3600_000L)
        }
        return if (startMin > targetMin) {
            when {
                nowMin >= startMin -> timeAtOffset(nowMs, 0, startMin) to timeAtOffset(nowMs, 1, targetMin)
                nowMin < targetMin -> timeAtOffset(nowMs, -1, startMin) to timeAtOffset(nowMs, 0, targetMin)
                else -> timeAtOffset(nowMs, 0, startMin) to timeAtOffset(nowMs, 1, targetMin)
            }
        } else {
            when {
                nowMin in startMin until targetMin -> timeAtOffset(nowMs, 0, startMin) to timeAtOffset(nowMs, 0, targetMin)
                nowMin < startMin -> timeAtOffset(nowMs, 0, startMin) to timeAtOffset(nowMs, 0, targetMin)
                else -> timeAtOffset(nowMs, 1, startMin) to timeAtOffset(nowMs, 1, targetMin)
            }
        }
    }

    private fun timeAtOffset(baseMs: Long, dayOffset: Int, minuteOfDay: Int): Long {
        val c = Calendar.getInstance()
        c.timeInMillis = baseMs
        if (dayOffset != 0) c.add(Calendar.DAY_OF_YEAR, dayOffset)
        c.set(Calendar.HOUR_OF_DAY, minuteOfDay / 60)
        c.set(Calendar.MINUTE, minuteOfDay % 60)
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }

    private fun scheduleNext(
        nowWall: Long,
        nowElapsed: Long,
        wantSuspend: Boolean,
        activeWindowPending: Boolean,
        latestResumeMs: Long,
        nextWindowStartMs: Long = 0L
    ) {
        var nextDelayMs = IDLE_TICK_MS

        if (wantSuspend) {
            val keepaliveIn = SUSPEND_REFRESH_INTERVAL_MS - (nowElapsed - lastSuspendWriteElapsedMs)
            nextDelayMs = minOf(nextDelayMs, keepaliveIn.coerceAtLeast(20_000L))
        }
        if (activeWindowPending && latestResumeMs > 0L) {
            val untilResume = latestResumeMs - nowWall
            if (untilResume > 0L) {
                nextDelayMs = minOf(nextDelayMs, untilResume)
                if (untilResume <= 5 * 60_000L) {
                    nextDelayMs = minOf(nextDelayMs, NEAR_RESUME_TICK_MS)
                }
            } else {
                nextDelayMs = minOf(nextDelayMs, NEAR_RESUME_TICK_MS)
            }
        }
        if (nextWindowStartMs > nowWall) {
            val untilStart = nextWindowStartMs - nowWall
            nextDelayMs = minOf(nextDelayMs, untilStart.coerceAtLeast(MIN_TICK_MS))
            if (untilStart <= 30 * 60_000L) nextDelayMs = minOf(nextDelayMs, NEAR_RESUME_TICK_MS)
        }

        nextDelayMs = nextDelayMs.coerceIn(MIN_TICK_MS, MAX_TICK_MS)
        handler.removeCallbacks(tickRunnable)
        handler.postDelayed(tickRunnable, nextDelayMs)

        val triggerAtWall = nowWall + nextDelayMs
        if (lastScheduledAlarmWallMs == 0L || kotlin.math.abs(triggerAtWall - lastScheduledAlarmWallMs) > 20_000L) {
            scheduleWakeupAlarm(triggerAtWall)
            lastScheduledAlarmWallMs = triggerAtWall
        }
    }

    private fun scheduleWakeupAlarm(triggerAtWallMs: Long) {
        val pi = alarmPendingIntent()
        try {
            alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtWallMs, pi)
        } catch (se: SecurityException) {
            try {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtWallMs, pi)
            } catch (e: Exception) {
                Log.w(TAG, "Failed fallback alarm: ${e.message}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed exact alarm: ${e.message}")
        }
    }

    private fun alarmPendingIntent(): PendingIntent {
        val i = Intent(this, BatteryMonitorService::class.java).setAction(ACTION_ALARM_TICK)
        return PendingIntent.getService(
            this, 0, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun publishState(
        phase: String,
        resumeAt: Long,
        targetAt: Long,
        sampleCount: Int,
        learnedMinutes: Int,
        kernelSuspended: Int,
        windowStart: Long,
        calibStatus: Int
    ) {
        val cr = contentResolver
        putStringIfChanged(ChargerUtils.STATE_PHASE, phase)
        putLongIfChanged(ChargerUtils.STATE_RESUME_AT, resumeAt)
        putLongIfChanged(ChargerUtils.STATE_TARGET_AT, targetAt)
        putIntIfChanged(ChargerUtils.STATE_SAMPLE_COUNT, sampleCount)
        putIntIfChanged(ChargerUtils.STATE_LEARNED_MINUTES, learnedMinutes)
        putIntIfChanged(ChargerUtils.STATE_KERNEL_SUSPENDED, kernelSuspended)
        putLongIfChanged(ChargerUtils.STATE_WINDOW_START, windowStart)
        putIntIfChanged(ChargerUtils.STATE_CALIB_STATUS, calibStatus)
    }

    private fun putStringIfChanged(key: String, value: String) {
        if (publishedState[key] != value) {
            publishedState[key] = value
            Settings.Global.putString(contentResolver, key, value)
        }
    }

    private fun putLongIfChanged(key: String, value: Long) {
        if (publishedState[key] != value) {
            publishedState[key] = value
            Settings.Global.putLong(contentResolver, key, value)
        }
    }

    private fun putIntIfChanged(key: String, value: Int) {
        if (publishedState[key] != value) {
            publishedState[key] = value
            Settings.Global.putInt(contentResolver, key, value)
        }
    }

    companion object {
        private const val TAG = "BatteryMonitorService"
        const val ACTION_SETTINGS_CHANGED = "com.xperia.settings.charger.action.SETTINGS_CHANGED"
        const val ACTION_ALARM_TICK = "com.xperia.settings.charger.action.ALARM_TICK"

        // Kernel watchdog is 30 minutes; refresh well inside that window (8 min).
        private const val SUSPEND_REFRESH_INTERVAL_MS = 8 * 60_000L
        private const val IDLE_TICK_MS = 10 * 60_000L
        private const val NEAR_RESUME_TICK_MS = 15_000L
        private const val MIN_TICK_MS = 10_000L
        private const val MAX_TICK_MS = 15 * 60_000L
        private const val WAKELOCK_TIMEOUT_MS = 20_000L

        fun startService(context: Context, action: String? = null) {
            try {
                val serviceIntent = Intent(context, BatteryMonitorService::class.java)
                if (action != null) serviceIntent.action = action
                context.startServiceAsUser(serviceIntent, android.os.UserHandle.SYSTEM)
            } catch (e: Exception) {
                Log.w(TAG, "startService failed: ${e.message}")
            }
        }
    }
}
