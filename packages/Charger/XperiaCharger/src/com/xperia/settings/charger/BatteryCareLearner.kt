/*
 * Copyright (C) 2026 PixelOS
 * SPDX-License-Identifier: Apache-2.0
 *
 * Local Battery Care learning and charge-time estimation.
 * Stored in app-private JSON storage (no Sony MiscTA dependency).
 */
package com.xperia.settings.charger

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Calendar

class BatteryCareLearner(private val context: Context) {

    private val dataFile = File(context.filesDir, "battery_care_learner.json")

    // Unplug epoch millis and plugged duration in minutes.
    private val unplugTimes = ArrayList<Long>()
    private val durationsMin = ArrayList<Long>()

    // Learned minutes per percent for levels 50..99, seeded with a CV-taper prior curve.
    private val rateMs = DoubleArray(RATE_LEVELS) { idx -> priorMsPerPercent(idx + RATE_BASE_LEVEL) }
    private var lastAnchorLevel = -1
    private var lastAnchorTimeMs = 0L
    private var dirty = false

    init {
        load()
    }

    val sampleCount: Int get() = unplugTimes.size

    /**
     * Track actual battery level progression to learn real charge speed (charger wattage + CV curve).
     * Only called with chargingActive=true when charger IC is actively charging (not suspended).
     */
    fun onChargeSample(level: Int, chargingActive: Boolean, nowMs: Long = System.currentTimeMillis()) {
        if (!chargingActive || level !in 0..100) {
            lastAnchorLevel = level
            lastAnchorTimeMs = nowMs
            return
        }
        if (lastAnchorLevel < 0) {
            lastAnchorLevel = level
            lastAnchorTimeMs = nowMs
            return
        }
        if (level > lastAnchorLevel) {
            val diff = level - lastAnchorLevel
            val dt = nowMs - lastAnchorTimeMs
            if (diff in 1..3 && dt in 10_000L..20 * 60_000L) {
                val perPct = (dt.toDouble() / diff).coerceIn(8_000.0, 600_000.0)
                for (l in lastAnchorLevel until level) {
                    if (l in RATE_BASE_LEVEL until RATE_BASE_LEVEL + RATE_LEVELS) {
                        val idx = l - RATE_BASE_LEVEL
                        rateMs[idx] = rateMs[idx] * (1.0 - ALPHA) + perPct * ALPHA
                    }
                }
                dirty = true
                if (level % 5 == 0) persist()
            }
            lastAnchorLevel = level
            lastAnchorTimeMs = nowMs
        } else if (level < lastAnchorLevel) {
            // Drop during charging (thermal policy or gauge jump): restart clean segment anchor.
            lastAnchorLevel = level
            lastAnchorTimeMs = nowMs
        }
    }

    /** Record completed long plugged sessions (habitual overnight charging) as unplug samples. */
    fun onUnplug(sessionStartMs: Long, unplugMs: Long = System.currentTimeMillis()) {
        lastAnchorLevel = -1
        if (sessionStartMs <= 0L || unplugMs <= sessionStartMs) {
            persist()
            return
        }
        val durationMin = (unplugMs - sessionStartMs) / 60_000L
        val cutoff = unplugMs - 45L * 24L * 3600_000L
        while (unplugTimes.isNotEmpty() && unplugTimes.first() < cutoff) {
            unplugTimes.removeAt(0)
            durationsMin.removeAt(0)
        }

        // Filter out brief daytime top-ups: keep sessions lasting at least 2 hours (up to 24h).
        if (durationMin in 120..1440) {
            val lastSample = unplugTimes.lastOrNull() ?: 0L
            if (unplugMs - lastSample > 30 * 60_000L) {
                unplugTimes.add(unplugMs)
                durationsMin.add(durationMin)
                while (unplugTimes.size > MAX_SAMPLES) {
                    unplugTimes.removeAt(0)
                    durationsMin.removeAt(0)
                }
                Log.i(TAG, "Recorded unplug sample: hourOfDay=${hourOfDay(unplugMs)}, durMin=$durationMin")
            }
        }
        persist()
    }

    /** Predict habitual unplug minute-of-day; returns Pair(minuteOfDay, isLearned). */
    fun predictTargetMinute(fallbackMinute: Int): Pair<Int, Boolean> {
        if (unplugTimes.size < MIN_SAMPLES_FOR_LEARN) return fallbackMinute to false

        val morningMinutes = ArrayList<Int>()
        val allMinutes = ArrayList<Int>()
        for (ts in unplugTimes) {
            val m = minuteOfDay(ts)
            allMinutes.add(m)
            val h = m / 60
            if (h in 5..11) morningMinutes.add(m)
        }
        val chosen = when {
            morningMinutes.size >= MIN_SAMPLES_FOR_LEARN -> median(morningMinutes)
            allMinutes.size >= MIN_SAMPLES_FOR_LEARN -> {
                val spread = allMinutes.maxOrNull()!! - allMinutes.minOrNull()!!
                if (spread <= 180) median(allMinutes) else return fallbackMinute to false
            }
            else -> return fallbackMinute to false
        }
        return chosen to true
    }

    /** Estimated time to reach 100% from current level, using learned per-percent times + safety margin. */
    fun estimateRemainingToFullMs(level: Int, limit: Int): Long {
        val startLevel = level.coerceIn(0, 99)
        var total = 0.0
        for (l in startLevel until 100) {
            total += if (l >= RATE_BASE_LEVEL) {
                rateMs[l - RATE_BASE_LEVEL]
            } else {
                priorMsPerPercent(l)
            }
        }
        val estimate = (total * SAFETY_MARGIN).toLong()
        return estimate.coerceIn(5 * 60_000L, 6 * 3600_000L)
    }

    private fun priorMsPerPercent(level: Int): Double = when {
        level < 60 -> 35_000.0
        level < 80 -> 50_000.0
        level < 90 -> 70_000.0
        level < 95 -> 110_000.0
        else -> 160_000.0
    }

    private fun median(values: List<Int>): Int {
        val s = values.sorted()
        return s[s.size / 2]
    }

    private fun minuteOfDay(epochMs: Long): Int {
        val c = Calendar.getInstance()
        c.timeInMillis = epochMs
        return c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
    }

    private fun hourOfDay(epochMs: Long): Int = minuteOfDay(epochMs) / 60

    private fun load() {
        try {
            if (!dataFile.exists()) return
            val obj = JSONObject(dataFile.readText())
            val arr = obj.optJSONArray("unplug") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val row = arr.getJSONArray(i)
                val ts = row.getLong(0)
                if (ts > System.currentTimeMillis() - 60L * 24L * 3600_000L) {
                    unplugTimes.add(ts)
                    durationsMin.add(row.optLong(1, 0L))
                }
            }
            val rates = obj.optJSONArray("rates")
            if (rates != null) {
                for (i in 0 until minOf(rates.length(), RATE_LEVELS)) {
                    val v = rates.optDouble(i, Double.NaN)
                    if (!v.isNaN() && v in 5_000.0..600_000.0) rateMs[i] = v
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read learner data: ${e.message}")
            unplugTimes.clear()
            durationsMin.clear()
        }
    }

    fun persistIfNeeded() {
        if (dirty) persist()
    }

    fun persist() {
        dirty = false
        try {
            val obj = JSONObject()
            val arr = JSONArray()
            for (i in unplugTimes.indices) {
                val row = JSONArray()
                row.put(unplugTimes[i])
                row.put(durationsMin[i])
                arr.put(row)
            }
            obj.put("unplug", arr)
            val rates = JSONArray()
            for (v in rateMs) rates.put(v)
            obj.put("rates", rates)

            val tmp = File(context.filesDir, dataFile.name + ".tmp")
            tmp.writeText(obj.toString())
            if (!tmp.renameTo(dataFile)) {
                dataFile.writeText(obj.toString())
                tmp.delete()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to persist learner data: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "BatteryCareLearner"
        private const val RATE_BASE_LEVEL = 50
        private const val RATE_LEVELS = 50
        private const val ALPHA = 0.35
        private const val SAFETY_MARGIN = 1.15
        private const val MAX_SAMPLES = 60
        const val MIN_SAMPLES_FOR_LEARN = 3
    }
}
