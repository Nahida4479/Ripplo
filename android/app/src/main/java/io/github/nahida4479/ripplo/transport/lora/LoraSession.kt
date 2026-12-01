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
) : LoraRadioListener {
    companion object {
        const val PACE_MS = 1500L
        const val QUEUE_MAX = 16
    }

    private val rng = SecureRandom()
    private val reasm = LoraFragments.Reassembler()
    private val sender = Executors.newSingleThreadExecutor { r -> Thread(r, "ripplo-lora-tx").also { it.isDaemon = true } }
    private val queued = AtomicInteger()
    @Volatile private var radio: LoraRadio? = null
    @Volatile private var myNode = 0L
    @Volatile private var lora: ByteArray? = null
    @Volatile private var done = false
    @Volatile private var ended = false
    @Volatile private var fixing = false

    val ready: Boolean get() = done && !ended

    fun attach(r: LoraRadio) {
        radio = r
        r.write(LoraProto.wantConfig(rng.nextInt().toLong()))
    }

    override fun onFromRadio(message: ByteArray) {
        if (radio == null || ended) return
        val m = try {
            LoraProto.parse(message)
        } catch (e: IllegalArgumentException) {
            return
        }
        when (m) {
            is LoraProto.InMyNode -> myNode = m.num
            is LoraProto.InLora -> lora = m.raw
            is LoraProto.InDone -> if (!done) {
                done = true
                enforce()
                onReady()
            }
            is LoraProto.InPacket -> packet(m)
            null -> {}
        }
    }

    private fun enforce() {
        val l = lora ?: return
        if (!own || myNode == 0L || LoraProto.hopLimit(l) == LoraProto.HOP_LIMIT) return
        Diag.i("lora radio hop limit ${LoraProto.hopLimit(l)}, asking for admin session")
        fixing = true
        write(LoraProto.adminGetLora(myNode, rng.nextInt().toLong() and 0xFFFFFFFFL))
    }

    private fun packet(m: LoraProto.InPacket) {
        when {
            m.port == LoraProto.PORT_APP && m.from != myNode -> {
                val whole = reasm.add(m.from, m.payload, System.currentTimeMillis()) ?: return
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
                Diag.i("lora writing hop limit ${LoraProto.HOP_LIMIT} to own radio")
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
        val frags = LoraFragments.split(packet, rng.nextInt()) ?: return false
        if (queued.incrementAndGet() > QUEUE_MAX) {
            queued.decrementAndGet()
            return false
        }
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
        end()
    }

    @Synchronized
    fun end() {
        if (ended) return
        ended = true
        sender.shutdownNow()
        try {
            radio?.close()
        } catch (ignored: Exception) {
        }
        onEnd()
    }
}
