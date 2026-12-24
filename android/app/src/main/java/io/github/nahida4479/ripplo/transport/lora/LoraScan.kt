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
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal class LoraScan(private val ctx: Context) {
    companion object {
        private const val WINDOW_MS = 30000L
        private const val MAX_STARTS = 3
        private const val LAN_MS = 5000L
        private const val PROBE_DELAY_MS = 2500L
        private const val PROBE_THREADS = 128
        private val scanLock = Any()
        private val lanLock = Any()
        private val starts = ArrayList<Long>()

        private fun awaitSlot(max: Int, stopped: () -> Boolean) {
            while (!stopped()) {
                val wait = synchronized(starts) {
                    val now = System.currentTimeMillis()
                    starts.removeAll { now - it >= WINDOW_MS }
                    if (starts.size < max) {
                        starts.add(now)
                        0L
                    } else {
                        WINDOW_MS - (now - starts[0]) + 50L
                    }
                }
                if (wait <= 0L) return
                Diag.i("lora scan waiting ${wait}ms for a free scan slot")
                nap(wait, stopped)
            }
        }

        private fun nap(ms: Long, stopped: () -> Boolean) {
            val end = System.currentTimeMillis() + ms
            while (!stopped()) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) return
                Thread.sleep(minOf(left, 100L))
            }
        }
    }

    @Volatile var onFound: ((LoraFound) -> Unit)? = null
    private val epoch = AtomicInteger()

    fun cancel() {
        epoch.incrementAndGet()
    }

    private fun stopper(): () -> Boolean {
        val e = epoch.get()
        return { epoch.get() != e }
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

    private fun sweep(
        scanner: android.bluetooth.le.BluetoothLeScanner,
        filters: List<ScanFilter>,
        ms: Long,
        max: Int,
        all: MutableSet<String>,
        found: MutableMap<String, LoraFound>,
        stopped: () -> Boolean
    ) {
        val add = { r: ScanResult ->
            val a = r.device.address
            val hit = r.scanRecord?.serviceUuids?.any { it.uuid == LoraBle.SERVICE } == true
            val fresh = synchronized(found) {
                all.add(a)
                if (hit || filters.isNotEmpty()) {
                    val n = r.scanRecord?.deviceName ?: try { r.device.name } catch (e: Exception) { null }
                    val was = found[a]
                    if (was == null || (n != null && n != was.name)) LoraFound("ble:$a", n ?: a, "ble").also { found[a] = it } else null
                } else {
                    null
                }
            }
            if (fresh != null) onFound?.invoke(fresh)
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
        awaitSlot(max, stopped)
        if (stopped()) return
        scanner.startScan(filters, settings, cb)
        try {
            nap(ms, stopped)
        } finally {
            try {
                scanner.stopScan(cb)
            } catch (ignored: Exception) {
            }
        }
    }

    fun ble(ms: Long, quick: Boolean = false): List<LoraFound> {
        val stopped = stopper()
        return synchronized(scanLock) { bleLocked(ms, quick, stopped) }
    }

    private fun bleLocked(ms: Long, quick: Boolean, stopped: () -> Boolean): List<LoraFound> {
        val found = LinkedHashMap<String, LoraFound>()
        val all = HashSet<String>()
        scanError = ""
        try {
            if (!permitted()) {
                scanError = "permission missing"
                return emptyList()
            }
            val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
            if (adapter == null || !adapter.isEnabled) {
                scanError = "bluetooth off"
                return emptyList()
            }
            val scanner = adapter.bluetoothLeScanner ?: return emptyList()
            if (quick) {
                sweep(scanner, emptyList(), ms, MAX_STARTS + 1, all, found, stopped)
            } else {
                val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(LoraBle.SERVICE)).build()
                sweep(scanner, listOf(filter), ms / 2, MAX_STARTS, all, found, stopped)
                if (found.isEmpty()) sweep(scanner, emptyList(), ms / 2, MAX_STARTS, all, found, stopped)
            }
        } catch (e: Exception) {
            Diag.w("lora ble scan error $e")
            scanError = "scan error ${e.message}"
        }
        seenBle = all.size
        val out = synchronized(found) { found.values.toList() }
        Diag.i("lora ble scan: ${all.size} devices, ${out.size} meshtastic" + out.joinToString("") { " [${it.name} ${it.id}]" })
        return out
    }

    private fun wifiNet(): android.net.Network? {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager? ?: return null
        val net = cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
        LoraTcp.net = net
        return net
    }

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

    fun lan(askKnown: Boolean = true): List<LoraFound> {
        val stopped = stopper()
        return synchronized(lanLock) { lanLocked(askKnown, stopped) }
    }

    private fun lanLocked(askKnown: Boolean, stopped: () -> Boolean): List<LoraFound> {
        if (stopped()) return emptyList()
        val net = wifiNet()
        val out = LinkedHashMap<String, LoraFound>()
        val add = { f: LoraFound, named: Boolean ->
            val fresh = synchronized(out) {
                val was = out[f.id]
                (was == null || (named && was.name != f.name)).also { if (it) out[f.id] = f }
            }
            if (fresh) onFound?.invoke(f)
        }
        val none = { synchronized(out) { out.isEmpty() } }
        val side = if (askKnown) {
            Thread({
                nap(PROBE_DELAY_MS) { stopped() || !none() }
                if (none() && !stopped()) remembered(net)?.let { add(it, false) }
                if (none() && !stopped()) probe(net, stopped) { add(it, false) }
            }, "ripplo-lora-probe").also {
                it.isDaemon = true
                it.start()
            }
        } else {
            null
        }
        mdns(LAN_MS, stopped) { add(it, true) }
        side?.join()
        val list = synchronized(out) { out.values.toList() }
        Diag.i("lora wi-fi look: ${list.size} radio(s)" + list.joinToString("") { " [${it.name} ${it.id}]" })
        return list
    }

    private fun probe(net: android.net.Network?, stopped: () -> Boolean, found: (LoraFound) -> Unit) {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager? ?: return
        if (net == null) return
        val addr = cm.getLinkProperties(net)?.linkAddresses?.firstOrNull { it.address is Inet4Address } ?: return
        val me = addr.address.address
        val bits = addr.prefixLength.coerceIn(22, 30)
        val mask = (-1 shl (32 - bits))
        val base = ((me[0].toInt() and 255) shl 24 or ((me[1].toInt() and 255) shl 16) or ((me[2].toInt() and 255) shl 8) or (me[3].toInt() and 255)) and mask
        val hits = AtomicInteger()
        val pool = Executors.newFixedThreadPool(PROBE_THREADS)
        for (i in 1 until (1 shl (32 - bits)) - 1) {
            val ip = base or i
            val host = "${ip ushr 24 and 255}.${ip ushr 16 and 255}.${ip ushr 8 and 255}.${ip and 255}"
            if (host == addr.address.hostAddress) continue
            pool.execute {
                if (stopped()) return@execute
                try {
                    val s = net.socketFactory.createSocket()
                    try {
                        s.connect(InetSocketAddress(host, 4403), 800)
                        hits.incrementAndGet()
                        found(LoraFound("tcp:$host:4403", host, "tcp"))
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
        Diag.i("lora wifi probe found ${hits.get()} radio(s) on the subnet")
    }

    private fun named(r: NsdServiceInfo): String {
        val base = r.serviceName ?: ""
        val id = try {
            r.attributes["id"]?.let { String(it, Charsets.UTF_8) }
        } catch (e: Exception) {
            null
        }
        val tail = id?.trim()?.trimStart('!')?.takeLast(4)?.lowercase()
        if (tail == null || tail.length < 4 || base.lowercase().contains(tail)) return base
        return "${base}_$tail"
    }

    private fun mdns(ms: Long, stopped: () -> Boolean, found: (LoraFound) -> Unit) {
        val n = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager? ?: return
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
            return
        }
        try {
            val end = System.currentTimeMillis() + ms
            while (!stopped()) {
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
                            if (r != null && h is Inet4Address) found(LoraFound("tcp:" + h.hostAddress + ":" + r.port, named(r), "tcp"))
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
    }
}
