package io.github.nahida4479.ripplo.transport.lora

import java.io.ByteArrayOutputStream

internal object LoraProto {
    const val PORT_APP = 256
    const val PORT_ADMIN = 6
    const val HOP_LIMIT = 7L
    const val BROADCAST = 0xFFFFFFFFL
    private const val LORA_FIELD = 6
    private const val HOP_FIELD = 8
    private const val TX_ENABLED_FIELD = 9
    private const val RX_BOOST_FIELD = 13
    private const val ADMIN_GET_CONFIG = 5
    private const val ADMIN_SET_CONFIG = 34
    private const val ADMIN_PASSKEY = 101
    private const val LORA_CONFIG_TYPE = 5L
    private val EMPTY = ByteArray(0)

    class Field(val num: Int, val wire: Int, val value: Long, val bytes: ByteArray)

    sealed class In
    class InPacket(val from: Long, val port: Int, val payload: ByteArray) : In()
    class InMyNode(val num: Long) : In()
    class InLora(val raw: ByteArray) : In()
    class InDone(val id: Long) : In()
    class InNode(val num: Long, val lastHeard: Long, val viaMqtt: Boolean) : In()

    private class Reader(val b: ByteArray) {
        var i = 0

        fun varint(): Long {
            var r = 0L
            var s = 0
            while (true) {
                if (i >= b.size || s > 63) throw IllegalArgumentException("varint")
                val x = b[i++].toInt() and 0xFF
                r = r or ((x and 0x7F).toLong() shl s)
                if (x < 0x80) return r
                s += 7
            }
        }

        fun take(n: Long): ByteArray {
            if (n < 0 || n > b.size - i) throw IllegalArgumentException("length")
            val o = b.copyOfRange(i, i + n.toInt())
            i += n.toInt()
            return o
        }
    }

    private class Writer {
        val o = ByteArrayOutputStream()

        fun varint(v: Long) {
            var x = v
            while ((x and 0x7FL.inv()) != 0L) {
                o.write(((x and 0x7F) or 0x80).toInt())
                x = x ushr 7
            }
            o.write(x.toInt())
        }

        fun key(num: Int, wire: Int) = varint(((num shl 3) or wire).toLong())

        fun v(num: Int, value: Long) {
            key(num, 0)
            varint(value)
        }

        fun f32(num: Int, value: Long) {
            key(num, 5)
            for (k in 0..3) o.write(((value ushr (8 * k)) and 0xFF).toInt())
        }

        fun b(num: Int, bytes: ByteArray) {
            key(num, 2)
            varint(bytes.size.toLong())
            o.write(bytes)
        }

        fun raw(f: Field) {
            when (f.wire) {
                0 -> v(f.num, f.value)
                2 -> b(f.num, f.bytes)
                else -> {
                    key(f.num, f.wire)
                    o.write(f.bytes)
                }
            }
        }

        fun out(): ByteArray = o.toByteArray()
    }

    fun fields(b: ByteArray): List<Field> {
        val r = Reader(b)
        val out = ArrayList<Field>()
        while (r.i < b.size) {
            val key = r.varint()
            val num = (key ushr 3).toInt()
            when ((key and 7).toInt()) {
                0 -> out.add(Field(num, 0, r.varint(), EMPTY))
                1 -> out.add(Field(num, 1, 0, r.take(8)))
                2 -> out.add(Field(num, 2, 0, r.take(r.varint())))
                5 -> {
                    val x = r.take(4)
                    var v = 0L
                    for (k in 3 downTo 0) v = (v shl 8) or (x[k].toLong() and 0xFF)
                    out.add(Field(num, 5, v, x))
                }
                else -> throw IllegalArgumentException("wire type")
            }
        }
        return out
    }

    private fun data(port: Int, payload: ByteArray, wantResponse: Boolean): ByteArray {
        val w = Writer()
        w.v(1, port.toLong())
        w.b(2, payload)
        if (wantResponse) w.v(3, 1)
        return w.out()
    }

    private fun toRadio(to: Long, id: Long, data: ByteArray): ByteArray {
        val p = Writer()
        p.f32(2, to)
        p.b(4, data)
        p.f32(6, id)
        p.v(9, HOP_LIMIT)
        val t = Writer()
        t.b(1, p.out())
        return t.out()
    }

    fun wantConfig(id: Long): ByteArray {
        val w = Writer()
        w.v(3, id and 0xFFFFFFFFL)
        return w.out()
    }

    fun heartbeat(nonce: Long): ByteArray {
        val h = Writer()
        h.v(1, nonce and 0xFFFFFFFFL)
        val t = Writer()
        t.b(7, h.out())
        return t.out()
    }

    fun appPacket(payload: ByteArray, id: Long): ByteArray = toRadio(BROADCAST, id, data(PORT_APP, payload, false))

    fun adminGetLora(node: Long, id: Long): ByteArray {
        val a = Writer()
        a.v(ADMIN_GET_CONFIG, LORA_CONFIG_TYPE)
        return toRadio(node, id, data(PORT_ADMIN, a.out(), true))
    }

    fun adminSetLora(node: Long, id: Long, lora: ByteArray, passkey: ByteArray): ByteArray {
        val cfg = Writer()
        cfg.b(LORA_FIELD, lora)
        val a = Writer()
        a.b(ADMIN_SET_CONFIG, cfg.out())
        if (passkey.isNotEmpty()) a.b(ADMIN_PASSKEY, passkey)
        return toRadio(node, id, data(PORT_ADMIN, a.out(), false))
    }

    fun hopLimit(lora: ByteArray): Long = fields(lora).firstOrNull { it.num == HOP_FIELD && it.wire == 0 }?.value ?: 0L

    fun withHopLimit(lora: ByteArray): ByteArray {
        val w = Writer()
        for (f in fields(lora)) if (f.num != HOP_FIELD && f.num != TX_ENABLED_FIELD && f.num != RX_BOOST_FIELD) w.raw(f)
        w.v(HOP_FIELD, HOP_LIMIT)
        w.v(TX_ENABLED_FIELD, 1)
        w.v(RX_BOOST_FIELD, 1)
        return w.out()
    }

    fun rangeMaxed(lora: ByteArray): Boolean {
        val f = fields(lora)
        fun on(n: Int) = f.firstOrNull { it.num == n && it.wire == 0 }?.value == 1L
        return hopLimit(lora) == HOP_LIMIT && on(TX_ENABLED_FIELD) && on(RX_BOOST_FIELD)
    }

    fun passkey(admin: ByteArray): ByteArray? = fields(admin).firstOrNull { it.num == ADMIN_PASSKEY && it.wire == 2 }?.bytes

    fun parse(b: ByteArray): In? {
        for (f in fields(b)) {
            when {
                f.num == 2 && f.wire == 2 -> return packet(f.bytes)
                f.num == 3 && f.wire == 2 -> {
                    val n = fields(f.bytes).firstOrNull { it.num == 1 && it.wire == 0 } ?: return null
                    return InMyNode(n.value)
                }
                f.num == 5 && f.wire == 2 -> {
                    val l = fields(f.bytes).firstOrNull { it.num == LORA_FIELD && it.wire == 2 } ?: return null
                    return InLora(l.bytes)
                }
                f.num == 4 && f.wire == 2 -> {
                    val n = fields(f.bytes)
                    val num = n.firstOrNull { it.num == 1 && it.wire == 0 }?.value ?: return null
                    val heard = n.firstOrNull { it.num == 5 && it.wire == 5 }?.value ?: 0L
                    val mqtt = (n.firstOrNull { it.num == 8 && it.wire == 0 }?.value ?: 0L) != 0L
                    return InNode(num, heard, mqtt)
                }
                f.num == 7 && f.wire == 0 -> return InDone(f.value)
            }
        }
        return null
    }

    private fun packet(b: ByteArray): In? {
        val fs = fields(b)
        val from = fs.firstOrNull { it.num == 1 && it.wire == 5 }?.value ?: 0L
        val d = fs.firstOrNull { it.num == 4 && it.wire == 2 } ?: return null
        val ds = fields(d.bytes)
        val port = ds.firstOrNull { it.num == 1 && it.wire == 0 }?.value ?: return null
        val payload = ds.firstOrNull { it.num == 2 && it.wire == 2 }?.bytes ?: EMPTY
        return InPacket(from, port.toInt(), payload)
    }
}
