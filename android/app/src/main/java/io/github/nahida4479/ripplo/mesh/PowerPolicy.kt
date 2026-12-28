package io.github.nahida4479.ripplo.mesh

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager

internal class PowerPolicy(private val ctx: Context, private val onChange: () -> Unit) {
    companion object {
        private const val ALWAYS = PowerRules.ALWAYS
        private const val BALANCED = PowerRules.BALANCED
        private const val SAVER = PowerRules.SAVER
    }

    private val prefs = ctx.getSharedPreferences("ripplo_power", Context.MODE_PRIVATE)
    private var receiver: BroadcastReceiver? = null

    @Volatile var screenOn = true
        private set
    @Volatile private var foreground = false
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

    fun setForeground(on: Boolean) {
        if (foreground == on) return
        foreground = on
        onChange()
    }

    fun rules(): PowerRules = PowerRules(mode, screenOn, foreground, charging, level)

    fun effective(): String = rules().effective()

    fun relayAllowed(): Boolean = rules().relayAllowed()

    fun loraRetryMs(misses: Int): Long = rules().loraRetryMs(misses)
}
