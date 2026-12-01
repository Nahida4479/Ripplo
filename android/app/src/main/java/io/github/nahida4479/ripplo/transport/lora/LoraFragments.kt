package io.github.nahida4479.ripplo.transport.lora

internal object LoraFragments {
    const val VERSION = 1
    const val HEADER = 7
    const val BODY = 225
    const val MAX_FRAGMENTS = 16
    const val TTL_MS = 5L * 60L * 1000L
    private const val MAX_SETS = 64

    fun split(packet: ByteArray, msgId: Int): List<ByteArray>? {
        val total = (packet.size + BODY - 1) / BODY
        if (packet.isEmpty() || total > MAX_FRAGMENTS) return null
        val out = ArrayList<ByteArray>(total)
        for (i in 0 until total) {
            val from = i * BODY
            val to = minOf(packet.size, from + BODY)
            val f = ByteArray(HEADER + to - from)
            f[0] = VERSION.toByte()
            f[1] = (msgId ushr 24).toByte()
            f[2] = (msgId ushr 16).toByte()
            f[3] = (msgId ushr 8).toByte()
            f[4] = msgId.toByte()
            f[5] = i.toByte()
            f[6] = total.toByte()
            packet.copyInto(f, HEADER, from, to)
            out.add(f)
        }
        return out
    }

    class Reassembler {
        private class Set(val total: Int, val born: Long) {
            val parts = arrayOfNulls<ByteArray>(total)
            var have = 0
        }

        private val sets = LinkedHashMap<String, Set>()

        @Synchronized
        fun add(sender: Long, frag: ByteArray, nowMs: Long): ByteArray? {
            val it = sets.values.iterator()
            while (it.hasNext()) if (nowMs - it.next().born > TTL_MS) it.remove()
            if (frag.size <= HEADER || frag[0].toInt() != VERSION) return null
            val index = frag[5].toInt() and 0xFF
            val total = frag[6].toInt() and 0xFF
            if (total < 1 || total > MAX_FRAGMENTS || index >= total) return null
            val msgId = ((frag[1].toLong() and 0xFF) shl 24) or ((frag[2].toLong() and 0xFF) shl 16) or
                ((frag[3].toLong() and 0xFF) shl 8) or (frag[4].toLong() and 0xFF)
            val key = "$sender:$msgId"
            var s = sets[key]
            if (s == null) {
                if (sets.size >= MAX_SETS) sets.remove(sets.keys.first())
                s = Set(total, nowMs)
                sets[key] = s
            }
            if (s.total != total) return null
            if (s.parts[index] == null) {
                s.parts[index] = frag.copyOfRange(HEADER, frag.size)
                s.have++
            }
            if (s.have < s.total) return null
            sets.remove(key)
            val out = java.io.ByteArrayOutputStream()
            for (p in s.parts) out.write(p!!)
            return out.toByteArray()
        }
    }
}
