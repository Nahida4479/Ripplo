package io.github.nahida4479.ripplo.transport.lora

import io.github.nahida4479.ripplo.platform.Diag
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

internal object LoraTcp {
    private const val START1 = 0x94
    private const val START2 = 0xC3
    private const val MAX = 512
    @Volatile var net: android.net.Network? = null

    fun connect(host: String, port: Int, listener: LoraRadioListener): LoraRadio {
        val s = Socket()
        try {
            try {
                net?.bindSocket(s)
            } catch (ignored: Exception) {
            }
            s.connect(InetSocketAddress(host, port), 5000)
            s.tcpNoDelay = true
        } catch (e: Exception) {
            try {
                s.close()
            } catch (ignored: Exception) {
            }
            Diag.w("lora tcp connect failed $host:$port $e")
            throw if (e is IOException) e else IOException(e)
        }
        Diag.i("lora tcp connected $host:$port")
        return Conn(s, host, port, listener)
    }

    private class Conn(
        private val s: Socket,
        host: String,
        port: Int,
        private val listener: LoraRadioListener
    ) : LoraRadio {
        override val id = "tcp:$host:$port"
        override val name = host
        override val link = "tcp"

        private val closed = AtomicBoolean(false)
        private val out = s.getOutputStream()

        init {
            Thread({ read() }, "ripplo-lora-tcp").apply {
                isDaemon = true
                start()
            }
        }

        private fun read() {
            try {
                val inp = DataInputStream(BufferedInputStream(s.getInputStream()))
                var prev = -1
                var frames = 0
                var bytes = 0L
                val t0 = System.currentTimeMillis()
                while (true) {
                    val b = inp.read()
                    if (b < 0) {
                        Diag.w("lora tcp closed by the radio (EOF) after ${System.currentTimeMillis() - t0} ms, $frames frames, $bytes bytes")
                        break
                    }
                    if (prev == START1 && b == START2) {
                        val h = inp.read()
                        val l = inp.read()
                        if (h < 0 || l < 0) break
                        val n = (h shl 8) or l
                        prev = -1
                        if (n == 0 || n > MAX) continue
                        val buf = ByteArray(n)
                        inp.readFully(buf)
                        frames++
                        bytes += n
                        listener.onFromRadio(buf)
                    } else {
                        prev = b
                    }
                }
            } catch (e: Exception) {
                Diag.w("lora tcp read ended after exception $e")
            }
            if (closed.compareAndSet(false, true)) {
                try {
                    s.close()
                } catch (ignored: Exception) {
                }
                Diag.i("lora tcp reader finished, closing session")
                listener.onClosed()
            }
        }

        override fun write(message: ByteArray) {
            Diag.i("lora tcp tx ${message.size}B")
            if (message.size > MAX) throw IOException("message too long")
            val f = ByteArray(message.size + 4)
            f[0] = START1.toByte()
            f[1] = START2.toByte()
            f[2] = (message.size shr 8).toByte()
            f[3] = message.size.toByte()
            System.arraycopy(message, 0, f, 4, message.size)
            synchronized(out) {
                out.write(f)
                out.flush()
            }
        }

        override fun close() {
            closed.set(true)
            try {
                s.close()
            } catch (ignored: Exception) {
            }
        }
    }
}
