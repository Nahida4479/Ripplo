package io.github.nahida4479.ripplo.transport.lora

import io.github.nahida4479.ripplo.platform.Diag
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

internal class LoraSession(
    private val own: Boolean,
    private val onReady: () -> Unit,
    private val onPacket: (ByteArray) -> Unit,
    private val onEnd: () -> Unit,
    private val onNodes: () -> Unit = {},
) : LoraRadioListener {
    companion object {
        const val PACE_MS = 1500L
        const val BEAT_MS = 5000L
        const val QUEUE_MAX = 16
        const val HEARD_MS = 2L * 60L * 60L * 1000L
        const val MIN_VALID_MS = 1577836800000L
    }

    private val nodes = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    @Volatile var nodesAt = 0L
        private set

    fun heard(now: Long): Int = nodes.values.count { it < MIN_VALID_MS || it > now || now - it <= HEARD_MS }

    private fun note(num: Long, ms: Long) {
        if (num == 0L || num == myNode) return
        nodes[num] = ms
        nodesAt = System.currentTimeMillis()
        if (done) onNodes()
    }

    private val rng = SecureRandom()
    private val reasm = LoraFragments.Reassembler()
    private val sender = Executors.newSingleThreadExecutor { r -> Thread(r, "ripplo-lora-tx").also { it.isDaemon = true } }
    private val beat = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ripplo-lora-beat").also { it.isDaemon = true } }
    private val queued = AtomicInteger()
    @Volatile private var radio: LoraRadio? = null
    @Volatile private var myNode = 0L
    @Volatile private var lora: ByteArray? = null
    @Volatile private var done = false
    @Volatile private var ended = false
    @Volatile private var fixing = false

    val ready: Boolean get() = done && !ended

    val node: Long get() = myNode

    fun attach(r: LoraRadio) {
        radio = r
        Diag.i("lora handshake: asking ${r.name} for its config")
        r.write(LoraProto.wantConfig(rng.nextInt().toLong()))
    }

    override fun onFromRadio(message: ByteArray) {
        if (radio == null || ended) return
        Diag.i("lora rx ${message.size}B from radio")
        val m = try {
            LoraProto.parse(message)
        } catch (e: IllegalArgumentException) {
            Diag.w("lora rx ${message.size}B could not be parsed: $e")
            return
        }
        when (m) {
            is LoraProto.InMyNode -> {
                myNode = m.num
                Diag.i("lora handshake: radio node ${java.lang.Long.toHexString(m.num)}")
            }
            is LoraProto.InLora -> {
                lora = m.raw
                Diag.i("lora handshake: lora config received, hop limit ${LoraProto.hopLimit(m.raw)}")
            }
            is LoraProto.InDone -> if (!done) {
                done = true
                Diag.i("lora handshake: complete, ${nodes.size} other nodes in the radio's node list")
                enforce()
                beat.scheduleWithFixedDelay({ if (!ended) write(LoraProto.heartbeat(rng.nextInt().toLong())) }, BEAT_MS, BEAT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
                onReady()
            }
            is LoraProto.InNode -> if (m.viaMqtt) nodes.remove(m.num) else note(m.num, m.lastHeard * 1000L)
            is LoraProto.InPacket -> packet(m)
            null -> Diag.i("lora rx ${message.size}B ignored (message type not used)")
        }
    }

    private fun enforce() {
        val l = lora ?: return
        if (!own || myNode == 0L || LoraProto.rangeMaxed(l)) return
        Diag.i("lora radio hop limit ${LoraProto.hopLimit(l)} is not at the maximum range settings, asking for admin session")
        fixing = true
        write(LoraProto.adminGetLora(myNode, rng.nextInt().toLong() and 0xFFFFFFFFL))
    }

    private fun packet(m: LoraProto.InPacket) {
        if (m.from != 0L && m.from != myNode) note(m.from, System.currentTimeMillis())
        when {
            m.port == LoraProto.PORT_APP && m.from != myNode -> {
                val whole = reasm.add(m.from, m.payload, System.currentTimeMillis())
                if (whole == null) {
                    Diag.i("lora rx fragment ${m.payload.size}B from ${java.lang.Long.toHexString(m.from)}")
                    return
                }
                Diag.i("lora rx packet ${whole.size}B from ${java.lang.Long.toHexString(m.from)}")
                onPacket(whole)
            }
            m.port == LoraProto.PORT_ADMIN && m.from == myNode && fixing -> {
                val key = try {
                    LoraProto.passkey(m.payload)
                } catch (e: IllegalArgumentException) {
                    null
                } ?: return
                val l = lora ?: return
                fixing = false
                Diag.i("lora writing maximum range settings (hop limit ${LoraProto.HOP_LIMIT}, tx on, rx boosted gain) to own radio")
                write(LoraProto.adminSetLora(myNode, rng.nextInt().toLong() and 0xFFFFFFFFL, LoraProto.withHopLimit(l), key))
            }
        }
    }

    private fun write(message: ByteArray) {
        val r = radio ?: return
        try {
            r.write(message)
        } catch (e: IOException) {
            Diag.w("lora write failed: $e")
            end()
        }
    }

    fun send(packet: ByteArray): Boolean {
        if (!ready) return false
        val frags = LoraFragments.split(packet, rng.nextInt()) ?: run {
            Diag.w("lora tx dropped: ${packet.size}B packet does not fit the LoRa fragment limit")
            return false
        }
        if (queued.incrementAndGet() > QUEUE_MAX) {
            queued.decrementAndGet()
            Diag.w("lora tx dropped: send queue full")
            return false
        }
        Diag.i("lora tx ${packet.size}B in ${frags.size} fragment(s)")
        sender.execute {
            try {
                for (f in frags) {
                    if (ended) return@execute
                    write(LoraProto.appPacket(f, rng.nextInt().toLong() and 0xFFFFFFFFL))
                    Thread.sleep(PACE_MS)
                }
            } catch (e: InterruptedException) {
            } finally {
                queued.decrementAndGet()
            }
        }
        return true
    }

    override fun onClosed() {
        Diag.i("lora radio link closed")
        end()
    }

    @Synchronized
    fun end() {
        if (ended) return
        ended = true
        Diag.i("lora session ended (handshake done=$done, own=$own, fixing=$fixing, ready=$done) from ${Thread.currentThread().name}")
        sender.shutdownNow()
        beat.shutdownNow()
        try {
            radio?.close()
        } catch (ignored: Exception) {
        }
        onEnd()
    }
}
