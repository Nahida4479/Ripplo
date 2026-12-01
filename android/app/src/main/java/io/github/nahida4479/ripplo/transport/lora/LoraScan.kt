package io.github.nahida4479.ripplo.transport.lora

import android.Manifest
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.ParcelUuid
import io.github.nahida4479.ripplo.platform.Diag
import java.net.Inet4Address
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

internal class LoraScan(private val ctx: Context) {

    private fun has(p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    fun permitted(): Boolean = if (Build.VERSION.SDK_INT >= 31) {
        has(Manifest.permission.BLUETOOTH_SCAN) && has(Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        has(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    fun ble(ms: Long): List<LoraFound> {
        val found = LinkedHashMap<String, LoraFound>()
        try {
            if (!permitted()) return emptyList()
            val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
            if (adapter == null || !adapter.isEnabled) return emptyList()
            val scanner = adapter.bluetoothLeScanner ?: return emptyList()
            val add = { r: ScanResult ->
                val a = r.device.address
                val n = r.scanRecord?.deviceName ?: try { r.device.name } catch (e: Exception) { null }
                synchronized(found) { found[a] = LoraFound("ble:$a", n ?: a, "ble") }
            }
            val cb = object : ScanCallback() {
                override fun onScanResult(type: Int, r: ScanResult) {
                    add(r)
                }

                override fun onBatchScanResults(l: MutableList<ScanResult>) {
                    l.forEach { add(it) }
                }

                override fun onScanFailed(code: Int) {
                    Diag.w("lora ble scan failed $code")
                }
            }
            val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(LoraBle.SERVICE)).build()
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
            scanner.startScan(listOf(filter), settings, cb)
            try {
                Thread.sleep(ms)
            } finally {
                try {
                    scanner.stopScan(cb)
                } catch (ignored: Exception) {
                }
            }
        } catch (e: Exception) {
            Diag.w("lora ble scan error $e")
        }
        return synchronized(found) { found.values.toList() }
    }

    fun lan(ms: Long): List<LoraFound> {
        val out = ArrayList<LoraFound>()
        val n = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager? ?: return out
        val queue = LinkedBlockingQueue<NsdServiceInfo>()
        val seen = HashSet<String>()
        val disc = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(s: String?, e: Int) {
                Diag.w("lora lan discovery failed $e")
            }

            override fun onStopDiscoveryFailed(s: String?, e: Int) {}
            override fun onDiscoveryStarted(s: String?) {}
            override fun onDiscoveryStopped(s: String?) {}
            override fun onServiceLost(i: NsdServiceInfo?) {}

            override fun onServiceFound(i: NsdServiceInfo?) {
                if (i != null && synchronized(seen) { seen.add(i.serviceName) }) queue.add(i)
            }
        }
        try {
            n.discoverServices("_meshtastic._tcp.", NsdManager.PROTOCOL_DNS_SD, disc)
        } catch (e: Exception) {
            Diag.w("lora lan scan error $e")
            return out
        }
        try {
            val end = System.currentTimeMillis() + ms
            while (true) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) break
                val i = queue.poll(minOf(left, 200L), TimeUnit.MILLISECONDS) ?: continue
                val done = CountDownLatch(1)
                n.resolveService(i, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(s: NsdServiceInfo?, e: Int) {
                        done.countDown()
                    }

                    override fun onServiceResolved(r: NsdServiceInfo?) {
                        val h = r?.host
                        if (r != null && h is Inet4Address) out.add(LoraFound("tcp:" + h.hostAddress + ":" + r.port, r.serviceName, "tcp"))
                        done.countDown()
                    }
                })
                done.await(3000, TimeUnit.MILLISECONDS)
            }
        } catch (e: Exception) {
            Diag.w("lora lan scan error $e")
        } finally {
            try {
                n.stopServiceDiscovery(disc)
            } catch (ignored: Exception) {
            }
        }
        return out
    }
}
