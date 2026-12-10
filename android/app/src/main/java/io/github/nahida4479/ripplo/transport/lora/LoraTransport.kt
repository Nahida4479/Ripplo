package io.github.nahida4479.ripplo.transport.lora

import android.content.Context
import io.github.nahida4479.ripplo.mesh.MeshEngine
import io.github.nahida4479.ripplo.platform.Diag
import io.github.nahida4479.ripplo.transport.Transport
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

internal class LoraTransport(ctx: Context, engine: MeshEngine) : Transport(ctx, engine) {
    companion object {
        const val RETRY_MS = 60000L
        const val FAIL_MS = 10L * 60L * 1000L
        const val HELLO_MS = 30000L
        const val SURVEY_MS = 5L * 60L * 1000L
        const val AUTO_MS = 5L * 60L * 1000L
        const val PEER_TTL_MS = 3L * 60L * 1000L
        const val ANNOUNCE_MS = 60000L
        const val QUICK_TRIES = 3
        const val QUICK_MS = 20000L
        const val DROP_MS = 60000L
        const val DROP_RETRY_MS = 15000L
    }

    private val prefs = ctx.getSharedPreferences("ripplo_lora", Context.MODE_PRIVATE)
    private val scan = LoraScan(ctx)
    private val failed = ConcurrentHashMap<String, Long>()
    @Volatile private var state = "off"
    @Volatile private var session: LoraSession? = null
    @Volatile private var link: LoraLink? = null
    @Volatile private var radio: LoraRadio? = null
    @Volatile private var sessionOwn = false
    @Volatile private var sessionAt = 0L
    @Volatile private var busy = false
    @Volatile private var retryAt = 0L
    @Volatile private var seenRadios: List<LoraFound> = emptyList()
    @Volatile private var scannedAt = 0L
    @Volatile private var lastError = ""
    @Volatile private var scanNote = ""
    @Volatile private var surveyRadios: List<LoraFound> = emptyList()
    @Volatile private var surveyAt = 0L
    @Volatile private var surveyBle: List<LoraFound> = emptyList()
    @Volatile private var surveyBleAt = 0L
    @Volatile private var autoAt = 0L
    @Volatile private var autoNow = true
    @Volatile private var quickTries = 0
    @Volatile private var surveying = false
    @Volatile private var surveyNow = false
    private val peers = ConcurrentHashMap<String, Pair<Int, Long>>()
    @Volatile private var announcedAt = 0L
    @Volatile private var skippedBusy = false
    private val tx = AtomicLong()
    private val rx = AtomicLong()

    override fun name(): String = "lora"

    private fun own(): String? = prefs.getString("own", null)

    fun state(): String = state

    fun linked(): Boolean = state == "connected" && link?.alive?.get() == true

    fun radioName(): String = radio?.name ?: ""

    fun info(): JSONObject {
        val seen = JSONArray()
        for (f in seenRadios) seen.put(JSONObject().put("id", f.id).put("name", f.name).put("link", f.link))
        return JSONObject().put("state", state).put("permitted", scan.permitted()).put("scannedAt", scannedAt)
            .put("seen", seen).put("error", if (lastError.isNotEmpty()) lastError else scanNote).put("tx", tx.get()).put("rx", rx.get())
    }

    fun auto(): Boolean = prefs.getBoolean("auto", false)

    private fun hashOf(id: String): Int = id.hashCode().let { if (it == 0) 1 else it }

    fun peerRadio(node: String, hash: Int) {
        if (hash == 0) peers.remove(node) else peers[node] = Pair(hash, System.currentTimeMillis())
    }

    private fun busyElsewhere(id: String): Boolean {
        val now = System.currentTimeMillis()
        peers.entries.removeIf { now - it.value.second > PEER_TTL_MS }
        val h = hashOf(id)
        return peers.values.any { it.first == h }
    }

    private fun announce(hash: Int) {
        announcedAt = System.currentTimeMillis()
        engine.announceRadio(hash)
    }

    fun wake() {
        autoNow = true
        quickTries = QUICK_TRIES
    }

    override fun startImpl() {
        autoNow = true
        quickTries = QUICK_TRIES
        state = if (auto() || own() != null) "scanning" else "off"
    }

    override fun stopImpl() {
        session?.end()
        state = "off"
    }

    override fun tickImpl() {
        if (!busy && !surveying && (surveyNow || System.currentTimeMillis() - surveyAt >= SURVEY_MS)) {
            surveying = true
            surveyNow = false
            Thread({
                try {
                    survey(false)
                } finally {
                    surveying = false
                }
            }, "ripplo-lora-survey").also { it.isDaemon = true }.start()
        }
        val s = session
        val r = radio
        if (r != null && s != null && s.ready && System.currentTimeMillis() - announcedAt >= ANNOUNCE_MS) announce(hashOf(r.id))
        if (s != null) {
            if (!s.ready && System.currentTimeMillis() - sessionAt > HELLO_MS) {
                Diag.w("lora radio did not finish its handshake")
                radio?.let { failed[it.id] = System.currentTimeMillis() + FAIL_MS }
                lastError = "radio_handshake_timeout"
                s.end()
            }
            return
        }
        if (busy || System.currentTimeMillis() < retryAt) return
        if (own() == null) {
            if (!auto()) {
                state = "off"
                return
            }
            val due = autoNow || System.currentTimeMillis() - autoAt >= AUTO_MS
            if (!due) return
            autoNow = false
            autoAt = System.currentTimeMillis()
        }
        busy = true
        Thread({
            try {
                attempt()
            } finally {
                busy = false
            }
        }, "ripplo-lora").also { it.isDaemon = true }.start()
    }

    private fun attempt() {
        state = "scanning"
        skippedBusy = false
        changed()
        val found = pick()
        Diag.i("lora pick -> ${found?.let { "${it.link} ${it.name} ${it.id}" } ?: "none"} (own=${own() ?: "none"}, seen=${seenRadios.joinToString { it.id }})")
        if (found == null) {
            Diag.i("lora no radio found (own=${own() ?: "none"} auto=${auto()} ${if (own() == null) "wi-fi only" else scanNote}); if the Meshtastic app is connected to the radio, close it: a radio talks to one phone at a time")
            retryAt = System.currentTimeMillis() + RETRY_MS
            if (own() != null) {
                lastError = "radio_not_found"
                changed()
            } else if (skippedBusy) {
                quickTries = 0
                retryAt = 0L
            } else if (quickTries > 0) {
                quickTries--
                retryAt = System.currentTimeMillis() + QUICK_MS
                autoNow = true
            }
            return
        }
        state = "connecting"
        Diag.stage("lora", "", "started", "connecting ${found.link} ${found.name} ${found.id}")
        changed()
        val isOwn = found.id == own()
        val s = LoraSession(isOwn, { ready(isOwn) }, { p ->
            rx.incrementAndGet()
            link?.fromAir(p)
        }, { ended() }, { changed() })
        session = s
        sessionAt = System.currentTimeMillis()
        try {
            val r = try {
                open(found, s)
            } catch (e: IOException) {
                fallback(found, s) ?: throw e
            }
            radio = r
            Diag.i("lora radio opened ${r.link} ${r.name}, sending handshake")
            s.attach(r)
        } catch (e: IOException) {
            Diag.w("lora connect ${found.link} failed: $e")
            lastError = "${found.link} ${found.name}: ${e.message}"
            failed[found.id] = System.currentTimeMillis() + FAIL_MS
            s.end()
            retryAt = System.currentTimeMillis() + RETRY_MS
        }
    }

    private fun pick(): LoraFound? {
        val own = own()
        if (own == null) {
            if (!auto()) return null
            val now = System.currentTimeMillis()
            val wifi = scan.lan(3000)
            failed.entries.removeIf { it.value < now }
            seenRadios = wifi
            scannedAt = now
            val hit = wifi.firstOrNull { !failed.containsKey(it.id) }
            if (hit != null && busyElsewhere(hit.id)) {
                Diag.i("lora radio ${hit.name} ${hit.id} is already used by another Ripplo phone, not connecting; checking again in ${AUTO_MS / 60000} min")
                skippedBusy = true
                return null
            }
            if (hit != null) Diag.i("lora radio found over wi-fi: ${hit.name} ${hit.id}")
            return hit
        }
        val ble = if (System.currentTimeMillis() - surveyBleAt < 20000L) surveyBle else scan.ble(6000)
        noteScan()
        val now = System.currentTimeMillis()
        scannedAt = now
        seenRadios = ble
        failed.entries.removeIf { it.value < now }
        ble.firstOrNull { it.id == own }?.let { return it }
        scan.bonded().firstOrNull { it.id == own }?.let { return it }
        val tail = prefs.getString("ownName", null)?.takeLast(4)?.lowercase()
        val lan = scan.lan(3000)
        seenRadios = ble + lan
        lan.firstOrNull { it.id == own }?.let { return it }
        if (own.startsWith("tcp:")) {
            val ownHost = own.removePrefix("tcp:").substringBeforeLast(":")
            lan.firstOrNull { it.id.removePrefix("tcp:").substringBeforeLast(":") == ownHost }?.let { return it }
            val lastName = prefs.getString("lastTcpName", null)
            if (prefs.getString("lastTcp", null) == own && lastName != null) {
                lan.firstOrNull { it.name == lastName }?.let { return it }
            }
        }
        return lan.firstOrNull { tail != null && it.name.lowercase().contains(tail) }
    }

    private fun noteScan() {
        scanNote = if (scan.scanError.isNotEmpty()) scan.scanError else "ble devices in range: ${scan.seenBle}"
    }

    private fun open(f: LoraFound, s: LoraSession): LoraRadio {
        if (f.link == "ble") return LoraBle.connect(ctx, f.id.removePrefix("ble:"), s)
        val hostPort = f.id.removePrefix("tcp:")
        return LoraTcp.connect(hostPort.substringBeforeLast(":"), hostPort.substringAfterLast(":").toInt(), s)
    }

    private fun fallback(f: LoraFound, s: LoraSession): LoraRadio? {
        if (f.link != "ble") return null
        val tail = f.name.takeLast(4).lowercase()
        val lan = scan.lan(3000)
        val match = lan.firstOrNull { it.name.lowercase().contains(tail) } ?: return null
        Diag.i("lora radio busy over ble, trying wi-fi")
        return try {
            open(match, s)
        } catch (e: IOException) {
            null
        }
    }

    private fun ready(isOwn: Boolean) {
        val r = radio ?: return
        sessionOwn = isOwn
        lastError = ""
        if (isOwn) prefs.edit().putString("ownName", r.name).apply()
        val l = LoraLink(engine) { p ->
            val ok = session?.send(p) ?: false
            if (ok) tx.incrementAndGet()
            ok
        }
        link = l
        if (r.link == "tcp") prefs.edit().putString("lastTcp", r.id).putString("lastTcpName", r.name).apply()
        state = "connected"
        announce(hashOf(r.id))
        Diag.stage("lora", "", "linked", "radio ${r.name} ready over ${r.link}")
        surveyNow = true
        engine.addLink(l)
        changed()
    }

    private fun ended() {
        if (link != null) announce(0)
        val lived = System.currentTimeMillis() - sessionAt
        val dropped = link != null && lived < DROP_MS
        val wait = if (dropped) DROP_RETRY_MS else 15000L
        Diag.i("lora ended: state=$state own=${own() ?: "none"} lastError=$lastError lived=${lived}ms, searching again in ${wait / 1000} s" + if (dropped) " (the radio dropped us soon after the handshake)" else "")
        link?.close()
        link = null
        radio = null
        session = null
        sessionOwn = false
        retryAt = System.currentTimeMillis() + wait
        autoNow = true
        surveyNow = true
        state = if (running && (auto() || own() != null)) "scanning" else "off"
        changed()
    }

    private fun changed() {
        engine.loraChanged()
    }

    fun connectOwn(id: String) {
        prefs.edit().putString("own", id).remove("ownName").apply()
        failed.remove(id)
        lastError = ""
        retryAt = 0L
        session?.end()
    }

    fun disconnect() {
        val r = radio
        prefs.edit().remove("own").remove("ownName").apply()
        if (r != null) failed[r.id] = System.currentTimeMillis() + FAIL_MS
        session?.end()
    }

    fun setAuto(on: Boolean) {
        prefs.edit().putBoolean("auto", on).apply()
        if (!on && !sessionOwn) session?.end()
        retryAt = 0L
        if (on) autoNow = true
    }

    private fun survey(withBle: Boolean): List<LoraFound> {
        val ble = if (withBle) scan.ble(6000) else emptyList()
        if (withBle) noteScan()
        val all = LinkedHashMap<String, LoraFound>()
        for (f in ble + scan.lan(3000, session == null)) all.putIfAbsent(f.id, f)
        val list = all.values.toList()
        if (withBle) {
            surveyBle = ble
            surveyBleAt = System.currentTimeMillis()
        }
        surveyRadios = list
        seenRadios = list
        surveyAt = System.currentTimeMillis()
        scannedAt = surveyAt
        changed()
        return list
    }

    fun scanRadios(): JSONArray {
        val out = JSONArray()
        val list = survey(true)
        val ids = HashSet<String>()
        for (f in list + scan.bonded()) {
            if (ids.add(f.id)) out.put(JSONObject().put("id", f.id).put("name", f.name).put("link", f.link))
        }
        return out
    }

    private fun nearbyCount(): Int {
        val s = session
        if (radio != null && state == "connected" && s != null && s.ready) return 1 + s.heard(System.currentTimeMillis())
        return surveyRadios.size
    }

    private fun nearbyAt(): Long {
        val s = session
        if (radio != null && state == "connected" && s != null && s.ready) return if (s.nodesAt > 0L) s.nodesAt else sessionAt
        return surveyAt
    }

    fun status(): JSONObject {
        val o = JSONObject().put("state", state).put("auto", auto()).put("hopLimit", LoraProto.HOP_LIMIT).put("error", lastError)
            .put("nearby", nearbyCount()).put("surveyAt", nearbyAt())
        val r = radio
        if (r != null && state == "connected") {
            o.put("radio", JSONObject().put("id", r.id).put("name", r.name))
            o.put("link", r.link)
            o.put("own", sessionOwn)
        } else {
            o.put("own", false)
        }
        return o
    }
}
