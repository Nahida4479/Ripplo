package io.github.nahida4479.ripplo.transport.lora

import android.Manifest
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.ParcelUuid
import io.github.nahida4479.ripplo.platform.Diag
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

internal class LoraScan(private val ctx: Context) {
    companion object {
        // Android silently downgrades an app that starts more than 5 scans in 30 s to an opportunistic scan that
        // returns nothing, and BleTransport already spends 2 of them, so LoRa gets a small budget of its own.
        private const val WINDOW_MS = 30000L
        private const val MAX_STARTS = 3
        private val scanLock = Any()
        // Wi-Fi looks may not overlap either: Android resolves one mDNS service at a time, so two looks running
        // together (the periodic survey and a connection attempt) make each other's resolve fail
        private val lanLock = Any()
        private val starts = ArrayList<Long>()

        private fun awaitSlot() {
            while (true) {
                val wait = synchronized(starts) {
                    val now = System.currentTimeMillis()
                    starts.removeAll { now - it >= WINDOW_MS }
                    if (starts.size < MAX_STARTS) {
                        starts.add(now)
                        0L
                    } else {
                        WINDOW_MS - (now - starts[0]) + 50L
                    }
                }
                if (wait <= 0L) return
                Diag.i("lora scan waiting ${wait}ms for a free scan slot")
                Thread.sleep(wait)
            }
        }
    }

    private fun has(p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    fun permitted(): Boolean = if (Build.VERSION.SDK_INT >= 31) {
        has(Manifest.permission.BLUETOOTH_SCAN) && has(Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        has(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    @Volatile var seenBle = 0
        private set
    @Volatile var scanError = ""
        private set

    fun bonded(): List<LoraFound> {
        val out = ArrayList<LoraFound>()
        if (!permitted()) return out
        try {
            val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter ?: return out
            for (d in adapter.bondedDevices) {
                if (d.type == android.bluetooth.BluetoothDevice.DEVICE_TYPE_CLASSIC) continue
                out.add(LoraFound("ble:${d.address}", d.name ?: d.address, "ble"))
            }
        } catch (e: Exception) {
            Diag.w("lora bonded list error $e")
        }
        return out
    }

    private fun sweep(scanner: android.bluetooth.le.BluetoothLeScanner, filters: List<ScanFilter>, ms: Long, all: MutableSet<String>, found: MutableMap<String, LoraFound>) {
        val add = { r: ScanResult ->
            val a = r.device.address
            val hit = r.scanRecord?.serviceUuids?.any { it.uuid == LoraBle.SERVICE } == true
            synchronized(found) {
                all.add(a)
                if (hit || filters.isNotEmpty()) {
                    val n = r.scanRecord?.deviceName ?: try { r.device.name } catch (e: Exception) { null }
                    found[a] = LoraFound("ble:$a", n ?: a, "ble")
                }
            }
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
                scanError = "scan failed $code"
                Diag.stage("lora", "", "failed", "ble scan errorCode=$code")
            }
        }
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        awaitSlot()
        scanner.startScan(filters, settings, cb)
        try {
            Thread.sleep(ms)
        } finally {
            try {
                scanner.stopScan(cb)
            } catch (ignored: Exception) {
            }
        }
    }

    fun ble(ms: Long): List<LoraFound> = synchronized(scanLock) {
        val found = LinkedHashMap<String, LoraFound>()
        val all = HashSet<String>()
        scanError = ""
        try {
            if (!permitted()) {
                scanError = "permission missing"
                return@synchronized emptyList()
            }
            val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
            if (adapter == null || !adapter.isEnabled) {
                scanError = "bluetooth off"
                return@synchronized emptyList()
            }
            val scanner = adapter.bluetoothLeScanner ?: return@synchronized emptyList()
            val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(LoraBle.SERVICE)).build()
            sweep(scanner, listOf(filter), ms / 2, all, found)
            if (found.isEmpty()) sweep(scanner, emptyList(), ms / 2, all, found)
        } catch (e: Exception) {
            Diag.w("lora ble scan error $e")
            scanError = "scan error ${e.message}"
        }
        seenBle = all.size
        val out = synchronized(found) { found.values.toList() }
        Diag.i("lora ble scan: ${all.size} devices, ${out.size} meshtastic" + out.joinToString("") { " [${it.name} ${it.id}]" })
        out
    }

    // The Wi-Fi network, remembered for every TCP connection to a radio. Without it Android sends the connection over
    // the default network, which is mobile data whenever the Wi-Fi has no internet (a radio's own access point, a
    // router with no uplink), and the radio can never be reached.
    private fun wifiNet(): android.net.Network? {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager? ?: return null
        val net = cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
        LoraTcp.net = net
        return net
    }

    // the radio this phone talked to last time over Wi-Fi: asking it directly beats waiting for mDNS
    private fun remembered(net: android.net.Network?): LoraFound? {
        val prefs = ctx.getSharedPreferences("ripplo_lora", Context.MODE_PRIVATE)
        val id = prefs.getString("lastTcp", null) ?: return null
        val hostPort = id.removePrefix("tcp:")
        val host = hostPort.substringBeforeLast(":")
        val port = hostPort.substringAfterLast(":").toIntOrNull() ?: return null
        return try {
            val sock = net?.socketFactory?.createSocket() ?: java.net.Socket()
            try {
                sock.connect(InetSocketAddress(host, port), 1500)
            } finally {
                sock.close()
            }
            Diag.i("lora remembered radio $host answers")
            LoraFound(id, prefs.getString("lastTcpName", null) ?: host, "tcp")
        } catch (e: Exception) {
            null
        }
    }

    // askKnown false while a radio is connected: a radio serves one TCP client at a time, and a second connection
    // from this app could push the first one out
    fun lan(ms: Long, askKnown: Boolean = true): List<LoraFound> = synchronized(lanLock) {
        val net = wifiNet()
        val out = LinkedHashMap<String, LoraFound>()
        if (askKnown) remembered(net)?.let { out[it.id] = it }
        for (f in mdns(maxOf(ms, 5000L))) out.putIfAbsent(f.id, f)
        if (out.isEmpty() && askKnown) for (f in probe(net)) out.putIfAbsent(f.id, f)
        Diag.i("lora wi-fi look: ${out.size} radio(s)" + out.values.joinToString("") { " [${it.name} ${it.id}]" })
        out.values.toList()
    }

    private fun probe(net: android.net.Network?): List<LoraFound> {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager? ?: return emptyList()
        if (net == null) return emptyList()
        val addr = cm.getLinkProperties(net)?.linkAddresses?.firstOrNull { it.address is Inet4Address } ?: return emptyList()
        val me = addr.address.address
        // a /22 (1022 hosts) is the widest net worth sweeping; a wider one still gets the 1022 hosts around the phone
        val bits = addr.prefixLength.coerceIn(22, 30)
        val mask = (-1 shl (32 - bits))
        val base = ((me[0].toInt() and 255) shl 24 or ((me[1].toInt() and 255) shl 16) or ((me[2].toInt() and 255) shl 8) or (me[3].toInt() and 255)) and mask
        val hits = ConcurrentLinkedQueue<LoraFound>()
        val pool = Executors.newFixedThreadPool(64)
        for (i in 1 until (1 shl (32 - bits)) - 1) {
            val ip = base or i
            val host = "${ip ushr 24 and 255}.${ip ushr 16 and 255}.${ip ushr 8 and 255}.${ip and 255}"
            if (host == addr.address.hostAddress) continue
            pool.execute {
                try {
                    val s = net.socketFactory.createSocket()
                    try {
                        s.connect(InetSocketAddress(host, 4403), 800)
                        hits.add(LoraFound("tcp:$host:4403", host, "tcp"))
                    } finally {
                        s.close()
                    }
                } catch (ignored: Exception) {
                }
            }
        }
        pool.shutdown()
        pool.awaitTermination(18, TimeUnit.SECONDS)
        pool.shutdownNow()
        Diag.i("lora wifi probe found ${hits.size} radio(s) on the subnet")
        return hits.toList()
    }

    private fun mdns(ms: Long): List<LoraFound> {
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
                for (attempt in 0 until 3) {
                    val done = CountDownLatch(1)
                    var busy = false
                    n.resolveService(i, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(s: NsdServiceInfo?, e: Int) {
                            Diag.w("lora mdns resolve failed ${i.serviceName} code $e")
                            busy = e == NsdManager.FAILURE_ALREADY_ACTIVE
                            done.countDown()
                        }

                        override fun onServiceResolved(r: NsdServiceInfo?) {
                            val h = r?.host
                            if (r != null && h is Inet4Address) out.add(LoraFound("tcp:" + h.hostAddress + ":" + r.port, r.serviceName, "tcp"))
                            done.countDown()
                        }
                    })
                    done.await(3000, TimeUnit.MILLISECONDS)
                    if (!busy) break
                    Thread.sleep(400)
                }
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
