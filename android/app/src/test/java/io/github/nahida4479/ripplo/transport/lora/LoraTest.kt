package io.github.nahida4479.ripplo.transport.lora

import io.github.nahida4479.ripplo.mesh.Packet
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LoraTest {
    private fun bytes(n: Int) = ByteArray(n) { (it * 7).toByte() }

    @Test
    fun fragmentsRoundtripOutOfOrderWithDuplicates() {
        val packet = bytes(1000)
        val frags = LoraFragments.split(packet, 0x01020304)!!
        assertEquals(5, frags.size)
        assertTrue(frags.all { it.size <= LoraFragments.HEADER + LoraFragments.BODY })
        val r = LoraFragments.Reassembler()
        assertNull(r.add(9, frags[3], 0))
        assertNull(r.add(9, frags[3], 0))
        assertNull(r.add(9, frags[0], 0))
        assertNull(r.add(9, frags[4], 0))
        assertNull(r.add(9, frags[1], 0))
        assertArrayEquals(packet, r.add(9, frags[2], 0))
        assertNull(r.add(9, frags[2], 0))
    }

    @Test
    fun fragmentLimitsAndExpiry() {
        assertNull(LoraFragments.split(bytes(LoraFragments.MAX_FRAGMENTS * LoraFragments.BODY + 1), 1))
        assertNotNull(LoraFragments.split(bytes(LoraFragments.MAX_FRAGMENTS * LoraFragments.BODY), 1))
        val frags = LoraFragments.split(bytes(300), 5)!!
        val r = LoraFragments.Reassembler()
        assertNull(r.add(1, frags[0], 0))
        assertNull(r.add(1, frags[1], LoraFragments.TTL_MS + 1))
        val bad = frags[0].copyOf()
        bad[0] = 2
        assertNull(r.add(2, bad, 0))
        val badIndex = frags[0].copyOf()
        badIndex[5] = 9
        assertNull(r.add(2, badIndex, 0))
    }

    @Test
    fun fromRadioPacketIsParsed() {
        val payload = byteArrayOf(1, 2, 3)
        val data = byteArrayOf(0x08, 0x80.toByte(), 0x02, 0x12, 3) + payload
        val mesh = byteArrayOf(0x0D, 0x78, 0x56, 0x34, 0x12, 0x22, data.size.toByte()) + data
        val msg = byteArrayOf(0x12, mesh.size.toByte()) + mesh
        val m = LoraProto.parse(msg) as LoraProto.InPacket
        assertEquals(0x12345678L, m.from)
        assertEquals(LoraProto.PORT_APP, m.port)
        assertArrayEquals(payload, m.payload)
    }

    @Test
    fun nodeInfoIsParsedAndCounted() {
        val info = byteArrayOf(0x08, 0x05, 0x2D, 0x00, 0x00, 0x00, 0x7F) + byteArrayOf(0x40, 0x01)
        val msg = byteArrayOf(0x22, info.size.toByte()) + info
        val n = LoraProto.parse(msg) as LoraProto.InNode
        assertEquals(5L, n.num)
        assertEquals(0x7F000000L, n.lastHeard)
        assertTrue(n.viaMqtt)
    }

    @Test
    fun heardCountsRecentAndUnknownAgeNodesOnly() {
        val s = LoraSession(false, {}, {}, {})
        fun node(num: Int, heardSec: Long) {
            val info = byteArrayOf(0x08, num.toByte(), 0x2D) + ByteArray(4) { ((heardSec shr (8 * it)) and 0xFF).toByte() }
            s.onFromRadio(byteArrayOf(0x22, info.size.toByte()) + info)
        }
        s.attach(object : LoraRadio {
            override val id = "t"
            override val name = "t"
            override val link = "ble"
            override fun write(message: ByteArray) {}
            override fun close() {}
        })
        val now = 1_800_000_000_000L
        node(1, now / 1000 - 60)
        node(2, now / 1000 - 3 * 3600)
        node(3, 0)
        assertEquals(2, s.heard(now))
    }

    @Test
    fun rangeSettingsAreForcedToTheMaximum() {
        val lora = byteArrayOf(0x38, 0x07, 0x40, 0x03, 0x08, 0x01)
        assertEquals(3L, LoraProto.hopLimit(lora))
        val fixed = LoraProto.withHopLimit(lora)
        assertEquals(7L, LoraProto.hopLimit(fixed))
        assertEquals(true, LoraProto.rangeMaxed(fixed))
        assertEquals(false, LoraProto.rangeMaxed(lora))
        val f = LoraProto.fields(fixed)
        assertEquals(1L, f.first { it.num == 1 }.value)
        assertEquals(7L, f.first { it.num == 7 }.value)
        assertEquals(1, f.count { it.num == 8 })
        assertEquals(7L, LoraProto.hopLimit(LoraProto.withHopLimit(ByteArray(0))))
    }

    @Test
    fun outgoingPacketCarriesHopLimitFive() {
        val out = LoraProto.appPacket(bytes(10), 77L)
        val toRadio = LoraProto.fields(out)
        assertEquals(1, toRadio.size)
        val mesh = LoraProto.fields(toRadio[0].bytes)
        assertEquals(5L, mesh.first { it.num == 9 }.value)
        assertEquals(LoraProto.BROADCAST, mesh.first { it.num == 2 }.value)
        val data = LoraProto.fields(mesh.first { it.num == 4 }.bytes)
        assertEquals(256L, data.first { it.num == 1 }.value)
    }

    @Test
    fun gateAllowsOnlySealedDataAndAck() {
        fun p(type: Int, first: Int) = Packet.make(type, ByteArray(16), byteArrayOf(first.toByte(), 0))
        assertTrue(LoraLink.allows(p(Packet.DATA, 1)))
        assertTrue(LoraLink.allows(p(Packet.ACK, 0)))
        assertFalse(LoraLink.allows(p(Packet.DATA, 2)))
        assertFalse(LoraLink.allows(p(Packet.DISCOVER, 1)))
        assertFalse(LoraLink.allows(p(Packet.REPLY, 1)))
        assertFalse(LoraLink.allows(p(Packet.DEAD_END, 1)))
        assertFalse(LoraLink.allows(p(Packet.APP, 1)))
        assertFalse(LoraLink.allows(Packet.make(Packet.DATA, ByteArray(16), ByteArray(0))))
    }
}
