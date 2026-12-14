package io.github.nahida4479.ripplo.mesh

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager

internal class PowerPolicy(private val ctx: Context, private val onChange: () -> Unit) {
    companion object {
        const val ALWAYS = "always"
        const val BALANCED = "balanced"
        const val SAVER = "saver"
        const val LOW_BATTERY = 20
        private const val LONELY_STEP_MS = 10L * 60L * 1000L
    }

    private val prefs = ctx.getSharedPreferences("ripplo_power", Context.MODE_PRIVATE)
    private var receiver: BroadcastReceiver? = null

    @Volatile var screenOn = true
        private set
    @Volatile var charging = false
        private set
    @Volatile var level = 100
        private set
    @Volatile var mode: String = prefs.getString("mode", BALANCED).let { if (it == ALWAYS || it == SAVER) it!! else BALANCED }
        private set

    fun setMode(m: String) {
        if (m != ALWAYS && m != BALANCED && m != SAVER) return
        mode = m
        prefs.edit().putString("mode", m).apply()
        onChange()
    }

    fun start() {
        if (receiver != null) return
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        screenOn = pm.isInteractive
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (i.action) {
                    Intent.ACTION_SCREEN_ON -> screenOn = true
                    Intent.ACTION_SCREEN_OFF -> screenOn = false
                    Intent.ACTION_BATTERY_CHANGED -> readBattery(i)
                }
                onChange()
            }
        }
        val f = IntentFilter()
        f.addAction(Intent.ACTION_SCREEN_ON)
        f.addAction(Intent.ACTION_SCREEN_OFF)
        f.addAction(Intent.ACTION_BATTERY_CHANGED)
        val sticky = ctx.registerReceiver(r, f)
        receiver = r
        if (sticky != null) readBattery(sticky)
    }

    fun stop() {
        val r = receiver ?: return
        receiver = null
        try {
            ctx.unregisterReceiver(r)
        } catch (ignored: IllegalArgumentException) {
        }
    }

    private fun readBattery(i: Intent) {
        val status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val l = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val s = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        if (l >= 0 && s > 0) level = l * 100 / s
    }

    fun effective(): String = when {
        mode == ALWAYS -> ALWAYS
        !charging && level < LOW_BATTERY -> SAVER
        else -> mode
    }

    private fun active(): Boolean = screenOn || charging

    fun fullLocks(): Boolean = effective() == ALWAYS || active()

    fun lowPowerScan(): Boolean = effective() != ALWAYS && !screenOn

    fun relayAllowed(): Boolean = effective() != SAVER || active()

    fun probeTicks(hasNeighbors: Boolean, lonelyMs: Long): Int {
        val base = when (effective()) {
            ALWAYS -> return 3
            BALANCED -> if (active()) (if (hasNeighbors) 12 else 6) else (if (hasNeighbors) 36 else 24)
            else -> if (active()) (if (hasNeighbors) 24 else 12) else return 0
        }
        val steps = if (hasNeighbors || lonelyMs <= 0L) 0 else minOf(2, (lonelyMs / LONELY_STEP_MS).toInt())
        return base shl steps
    }

    fun loraRetryMs(misses: Int): Long {
        val (base, cap) = when (effective()) {
            ALWAYS -> Pair(20000L, 2L * 60L * 1000L)
            BALANCED -> if (active()) Pair(45000L, 10L * 60L * 1000L) else Pair(2L * 60L * 1000L, 15L * 60L * 1000L)
            else -> if (active()) Pair(2L * 60L * 1000L, 15L * 60L * 1000L) else Pair(10L * 60L * 1000L, 30L * 60L * 1000L)
        }
        val steps = minOf(maxOf(misses - 1, 0), 5)
        return minOf(base shl steps, cap)
    }

    fun lonelyTicks(): Int = when {
        effective() == ALWAYS -> 6
        active() -> 12
        else -> 0
    }
}
