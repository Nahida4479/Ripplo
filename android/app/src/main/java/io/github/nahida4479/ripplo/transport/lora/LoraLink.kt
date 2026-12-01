package io.github.nahida4479.ripplo.transport.lora

import io.github.nahida4479.ripplo.mesh.MeshEngine
import io.github.nahida4479.ripplo.mesh.Packet
import io.github.nahida4479.ripplo.transport.Link

internal class LoraLink(engine: MeshEngine, private val air: (ByteArray) -> Boolean) : Link(engine, "lora", false) {
    companion object {
        val TAG: ByteArray = ByteArray(16).also { "lora".toByteArray().copyInto(it) }

        fun allows(p: Packet): Boolean =
            (p.type == Packet.DATA && p.payload.isNotEmpty() && p.payload[0].toInt() == 1) || p.type == Packet.ACK

        fun frame(p: Packet): ByteArray {
            val b = p.encode()
            val f = ByteArray(b.size + 4)
            f[0] = (b.size ushr 24).toByte()
            f[1] = (b.size ushr 16).toByte()
            f[2] = (b.size ushr 8).toByte()
            f[3] = b.size.toByte()
            b.copyInto(f, 4)
            return f
        }
    }

    private fun feed(p: Packet) {
        val f = frame(p)
        onBytes(f, 0, f.size)
    }

    override fun writeFrame(frame: ByteArray) {
        val p = try {
            Packet.decode(frame.copyOfRange(4, frame.size))
        } catch (e: IllegalArgumentException) {
            return
        }
        when {
            p.type == Packet.LINK_HELLO -> feed(Packet.make(Packet.LINK_HELLO, ByteArray(16), TAG))
            p.type == Packet.PING -> feed(Packet.make(Packet.PONG, ByteArray(16), p.payload.copyOf(minOf(16, p.payload.size))))
            allows(p) -> if (!air(p.encode()) && p.type == Packet.DATA) deadEnd(p)
            p.type == Packet.DATA || p.type == Packet.DISCOVER -> deadEnd(p)
        }
    }

    private fun deadEnd(p: Packet) {
        feed(Packet.make(Packet.DEAD_END, p.id, ByteArray(0)))
    }

    fun fromAir(packet: ByteArray) {
        val p = try {
            Packet.decode(packet)
        } catch (e: IllegalArgumentException) {
            return
        }
        if (allows(p)) feed(p)
    }

    override fun closeImpl() {
    }
}
