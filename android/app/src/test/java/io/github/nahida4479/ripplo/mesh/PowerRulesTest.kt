package io.github.nahida4479.ripplo.mesh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerRulesTest {
    private val fast = listOf("wifi-aware", "nearby")
    private val base = listOf("ble", "lan", "lora")

    private fun rules(mode: String, screenOn: Boolean = false, foreground: Boolean = false, charging: Boolean = false, level: Int = 80) =
        PowerRules(mode, screenOn, foreground, charging, level)

    @Test
    fun balancedInBackgroundKeepsBleAndWifiDirect() {
        for (screen in listOf(false, true)) {
            val r = rules(PowerRules.BALANCED, screenOn = screen)
            for (n in base + "wifi-direct") assertTrue(n, r.radioAllowed(n, false))
            for (n in fast) assertFalse(n, r.radioAllowed(n, false))
            assertEquals(PowerRules.ADV_MEDIUM, r.advertiseLevel())
            assertFalse(r.full())
        }
    }

    @Test
    fun saverInBackgroundKeepsBleOnly() {
        val r = rules(PowerRules.SAVER)
        for (n in base) assertTrue(n, r.radioAllowed(n, false))
        for (n in fast + "wifi-direct") assertFalse(n, r.radioAllowed(n, false))
        assertEquals(PowerRules.ADV_SLOW, r.advertiseLevel())
        assertEquals(0, r.probeTicks(true, 0L))
        assertFalse(r.relayAllowed())
    }

    @Test
    fun everyRadioRunsWhenWantedOpenChargingOrAlways() {
        val open = rules(PowerRules.BALANCED, screenOn = true, foreground = true)
        val plugged = rules(PowerRules.SAVER, charging = true)
        val always = rules(PowerRules.ALWAYS, level = 5)
        for (n in base + fast + "wifi-direct") {
            for (r in listOf(open, plugged, always)) assertTrue(n, r.radioAllowed(n, false))
            assertTrue(n, rules(PowerRules.SAVER).radioAllowed(n, true))
        }
    }

    @Test
    fun lowBatteryTurnsBalancedIntoSaver() {
        assertEquals(PowerRules.SAVER, rules(PowerRules.BALANCED, level = 19).effective())
        assertEquals(PowerRules.BALANCED, rules(PowerRules.BALANCED, level = 19, charging = true).effective())
        assertEquals(PowerRules.BALANCED, rules(PowerRules.BALANCED, level = 20).effective())
    }

    @Test
    fun wifiDirectWindowsAreAlignedBetweenPhones() {
        val r = rules(PowerRules.BALANCED)
        val quarter = 1_800_000_000_000L / 900_000L * 900_000L
        assertEquals(quarter, r.directWindowStart(quarter + 39_999L, true))
        assertEquals(quarter, r.directWindowStart(quarter + 39_999L, false))
        assertNull(r.directWindowStart(quarter + 40_000L, false))
        assertNotNull(r.directWindowStart(quarter + 300_000L, false))
        assertNull(r.directWindowStart(quarter + 300_000L, true))
    }
}
