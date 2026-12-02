package io.github.nahida4479.ripplo.transport.lora

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import io.github.nahida4479.ripplo.platform.Diag
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal object LoraBle {
    val SERVICE: UUID = UUID.fromString("6ba1b218-15a8-461f-9fa8-5dcae273eafd")
    private val TO_RADIO = UUID.fromString("f75c76d2-129e-4dad-a1dd-7866124401e7")
    private val FROM_RADIO = UUID.fromString("2c55e69e-4993-11ed-b878-0242ac120002")
    private val FROM_NUM = UUID.fromString("ed9da18c-a800-4f66-a670-aa7547e34453")
    private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    fun connect(ctx: Context, address: String, listener: LoraRadioListener): LoraRadio {
        if (Build.VERSION.SDK_INT >= 31 &&
            ctx.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) throw IOException("bluetooth permission missing")
        val c = Client(ctx, address, listener)
        try {
            c.open()
        } catch (e: Exception) {
            c.close()
            Diag.w("lora ble connect failed $e")
            throw if (e is IOException) e else IOException(e)
        }
        return c
    }

    private class Client(
        private val ctx: Context,
        private val address: String,
        private val listener: LoraRadioListener
    ) : BluetoothGattCallback(), LoraRadio {
        override val id = "ble:$address"
        override var name = address
            private set
        override val link = "ble"

        private val lock = Any()
        private val closed = AtomicBoolean(false)
        private val queued = AtomicBoolean(false)
        private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "ripplo-lora-ble").apply { isDaemon = true } }

        @Volatile private var latch: CountDownLatch? = null
        @Volatile private var status = -1
        @Volatile private var data = ByteArray(0)
        @Volatile private var ready = false
        @Volatile private var gatt: BluetoothGatt? = null
        private var toRadio: BluetoothGattCharacteristic? = null
        private var fromRadio: BluetoothGattCharacteristic? = null

        fun open() {
            val end = System.currentTimeMillis() + 20000L
            val mgr = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val dev = mgr.adapter?.getRemoteDevice(address) ?: throw IOException("bluetooth off")
            Diag.i("lora ble connecting $address bond=${dev.bondState}")
            try {
                name = dev.name ?: address
            } catch (ignored: Exception) {
            }
            run(end) {
                gatt = dev.connectGatt(ctx, false, this, BluetoothDevice.TRANSPORT_LE)
                gatt != null
            }
            val g = gatt!!
            Diag.i("lora ble gatt connected $address")
            run(end) { g.requestMtu(512) }
            Diag.i("lora ble mtu done, bond=${dev.bondState}")
            while (dev.bondState == BluetoothDevice.BOND_BONDING && System.currentTimeMillis() < end) Thread.sleep(200)
            run(end) { g.discoverServices() }
            Diag.i("lora ble services discovered: ${g.services.size}")
            if (g.getService(SERVICE) == null) {
                Diag.i("lora ble meshtastic service not in cache, refreshing")
                refreshCache(g)
                run(end) { g.discoverServices() }
            }
            val svc = g.getService(SERVICE) ?: throw IOException(
                "meshtastic service missing, device offers: " +
                    g.services.joinToString(",") { it.uuid.toString().substring(0, 8) }
            )
            toRadio = svc.getCharacteristic(TO_RADIO) ?: throw IOException("toRadio missing")
            val fr = svc.getCharacteristic(FROM_RADIO) ?: throw IOException("fromRadio missing")
            fromRadio = fr
            val fn = svc.getCharacteristic(FROM_NUM) ?: throw IOException("fromNum missing")
            val cccd = fn.getDescriptor(CCCD) ?: throw IOException("fromNum cccd missing")
            if (!g.setCharacteristicNotification(fn, true)) throw IOException("notify failed")
            run(end) {
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                g.writeDescriptor(cccd)
            }
            Diag.i("lora ble notifications enabled")
            ready = true
            Diag.i("lora ble ready $address")
            notified()
        }

        private fun refreshCache(g: BluetoothGatt) {
            try {
                g.javaClass.getMethod("refresh").invoke(g)
                Thread.sleep(500)
            } catch (e: Exception) {
                Diag.w("lora ble cache refresh unavailable $e")
            }
        }

        private fun run(end: Long, start: () -> Boolean) {
            synchronized(lock) {
                while (true) {
                    val l = CountDownLatch(1)
                    latch = l
                    status = -1
                    if (!start()) throw IOException("gatt busy")
                    val left = end - System.currentTimeMillis()
                    if (left <= 0 || !l.await(left, TimeUnit.MILLISECONDS)) throw IOException("gatt timeout")
                    val s = status
                    if (s == BluetoothGatt.GATT_SUCCESS) return@synchronized
                    if ((s == 5 || s == 15) && end - System.currentTimeMillis() > 500) {
                        Diag.i("lora ble gatt status $s (pairing in progress?), retrying")
                        Thread.sleep(500)
                        continue
                    }
                    throw IOException("gatt status $s")
                }
            }
        }

        private fun finish(s: Int) {
            status = s
            latch?.countDown()
        }

        private fun notified() {
            if (closed.get() || !queued.compareAndSet(false, true)) return
            try {
                worker.execute {
                    queued.set(false)
                    drain()
                }
            } catch (ignored: Exception) {
            }
        }

        private fun drain() {
            try {
                while (!closed.get()) {
                    val fr = fromRadio ?: return
                    val g = gatt ?: return
                    data = ByteArray(0)
                    run(System.currentTimeMillis() + 5000L) { g.readCharacteristic(fr) }
                    val d = data
                    if (d.isEmpty()) return
                    listener.onFromRadio(d)
                }
            } catch (e: Exception) {
                Diag.w("lora ble drain failed $e")
            }
        }

        override fun write(message: ByteArray) {
            val c = toRadio
            val g = gatt
            if (closed.get() || c == null || g == null) throw IOException("closed")
            run(System.currentTimeMillis() + 5000L) {
                c.value = message
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                g.writeCharacteristic(c)
            }
        }

        override fun close() {
            closed.set(true)
            release()
        }

        private fun release() {
            try {
                gatt?.disconnect()
            } catch (ignored: Exception) {
            }
            try {
                gatt?.close()
            } catch (ignored: Exception) {
            }
            worker.shutdownNow()
        }

        override fun onConnectionStateChange(g: BluetoothGatt, st: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && st == BluetoothGatt.GATT_SUCCESS) {
                finish(0)
                return
            }
            finish(-1)
            Diag.i("lora ble connection state $newState status=$st")
            if (ready && closed.compareAndSet(false, true)) {
                Diag.i("lora ble closed $address status=$st")
                release()
                listener.onClosed()
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, st: Int) = finish(st)

        override fun onServicesDiscovered(g: BluetoothGatt, st: Int) = finish(st)

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, st: Int) = finish(st)

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, st: Int) = finish(st)

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, st: Int) {
            data = c.value ?: ByteArray(0)
            finish(st)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (c.uuid == FROM_NUM) notified()
        }
    }
}
