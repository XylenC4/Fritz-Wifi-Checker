package de.testbench.wlan

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue

/**
 * One measurement run with the tablet as the WLAN client:
 * connect to the box (pinned to the chosen band by BSSID), ping load + `iw` link data every ~2.5 s,
 * box support data (per-chain RSSI) every ~35 s. Events have the same JSON format as server.py.
 */
class Bench(private val ctx: Context) {
    val clients = CopyOnWriteArrayList<LinkedBlockingQueue<String>>()
    private val lock = Any()
    @Volatile var running = false; private set
    @Volatile private var phase = "idle"
    // every run has its own generation; threads of an older run see stopFlag = true and end by themselves
    @Volatile private var gen = 0
    @Volatile private var stopGen = -1
    private val myGen = InheritableThreadLocal<Int>()
    @Volatile private var curBand = "2.4"      // band the tablet is actually on (changes under band steering)
    private val stopFlag: Boolean get() { val g = myGen.get() ?: gen; return g != gen || stopGen == g }
    private var run: JSONObject? = null
    private val events = ArrayList<String>()
    val runsDir = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "runs").apply { mkdirs() }
    val known = Known(ctx)
    var onStateChange: ((Boolean) -> Unit)? = null

    // ---------------------------------------------------------------- events
    fun emit(ev: JSONObject) {
        if (!ev.has("t")) ev.put("t", System.currentTimeMillis() / 1000.0)
        val s = ev.toString()
        synchronized(lock) {
            val r = run
            if (r != null && ev.optString("type") in setOf("link", "box", "log", "steer", "boxerr")) {
                events.add(s)
                runCatching { File(r.getString("file")).appendText(s + "\n") }
            }
        }
        clients.forEach { it.offer(s) }
    }

    fun history(): List<String> = synchronized(lock) { ArrayList(events) }
    private fun log(msg: String, level: String = "info") = emit(JSONObject().put("type", "log").put("msg", msg).put("level", level))
    private fun setPhase(p: String) { phase = p; emit(state().put("type", "state")) }

    fun state(): JSONObject = JSONObject().put("running", running).put("phase", phase).put("run", synchronized(lock) {
        run?.let { r -> JSONObject().also { o -> for (k in listOf("id", "started", "stopped", "box", "opts", "ssid", "bands", "steering", "file")) o.put(k, r.opt(k)) } }
            ?: JSONObject.NULL
    })

    // ---------------------------------------------------------------- control
    fun start(opts: JSONObject): Pair<Boolean, String> {
        // only on a verified connection: tablet on the box WLAN and box login checked (Connect)
        val c = conn
        if (c == null || c.optString("ssid") != opts.optString("ssid")) return false to "connect to \"${opts.optString("ssid")}\" first (Connect)"
        if (runCatching { linkInfo().optString("ssid") }.getOrDefault("") != c.optString("ssid")) {
            conn = null; return false to "the tablet is no longer on \"${c.optString("ssid")}\" – press Connect again"
        }
        synchronized(lock) { if (running) return false to "already running"; running = true }
        val g = ++gen
        onStateChange?.invoke(true)
        Thread({ myGen.set(g); main(opts) }, "bench").start()
        return true to "started"
    }

    fun stop(): Pair<Boolean, String> {
        if (!running) return false to "not running"
        stopGen = gen
        setPhase("stopping")
        Thread { runCatching { Root.run("pkill -f 'ping -A -q -s 1200' ; pkill -f 'ping -q -c 2 -W 1'", 10) } }.start()
        return true to "stopping"
    }

    private fun main(opts: JSONObject) {
        try { measure(opts) } catch (e: Exception) { log("error: ${e.message ?: e}", "error") }
        finally {
            stopGen = myGen.get() ?: gen
            synchronized(lock) { running = false; run?.put("stopped", System.currentTimeMillis() / 1000.0) }
            setPhase("idle"); log("run finished")
            onStateChange?.invoke(false)
        }
    }

    // ---------------------------------------------------------------- wifi helpers
    private fun wifiNetwork(): Network? {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        return cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
    }

    private fun linkInfo() = Parsers.link(Root.run("iw dev wlan0 link", 15))

    private fun waitFor(what: String, seconds: Int, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + seconds * 1000L
        while (System.currentTimeMillis() < end) {
            if (stopFlag) return false
            if (runCatching(cond).getOrDefault(false)) return true
            Thread.sleep(2000)
        }
        log("timeout: $what", "warn"); return false
    }

    private fun connect(ssid: String, psk: String, bssid: String?) {
        val b = if (bssid != null) " -b ${Root.q(bssid.lowercase())}" else ""
        if (bssid != null) {
            // Android keeps using its saved profile for the same SSID (other band) – forget it so the BSSID pin takes effect
            Root.run("cmd wifi list-networks", 15).lines().mapNotNull { Regex("^(\\d+)\\s+(.*?)\\s{2,}\\S+\\s*$").find(it)?.groupValues }
                .filter { it[2] == ssid }.map { it[1] }.distinct()
                .forEach { Root.run("cmd wifi forget-network $it", 15) }
            Thread.sleep(1500)
        }
        Root.run("cmd wifi connect-network ${Root.q(ssid)} wpa2 ${Root.q(psk)}$b -r none", 30)
    }

    private fun boxReachable(): Boolean { Box.net = wifiNetwork(); return Box.info() != null }
    fun bindWifi() { Box.net = wifiNetwork() }

    // ---------------------------------------------------------------- connect / disconnect (before a run)
    @Volatile private var conn: JSONObject? = null      // verified: ssid, box, firmware check
    private val connLock = Any()

    private fun until(sec: Int, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + sec * 1000L
        while (System.currentTimeMillis() < end) { if (runCatching(cond).getOrDefault(false)) return true; Thread.sleep(2000) }
        return false
    }

    fun connStatus(): JSONObject {
        val c = conn ?: return JSONObject().put("connected", false)
        if (!running && runCatching { linkInfo().optString("ssid") }.getOrDefault("") != c.getString("ssid")) {
            conn = null
            return JSONObject().put("connected", false).put("msg", "the tablet left \"${c.getString("ssid")}\"")
        }
        return JSONObject(c.toString()).put("connected", true)
    }

    /** write the WLAN key into the tablet's Wi-Fi profile (replacing any old one), join, log in to the box, check the firmware */
    fun connectBox(opts: JSONObject): JSONObject = synchronized(connLock) {
        if (running) return JSONObject().put("ok", false).put("connected", false).put("msg", "stop the run first")
        runCatching {
            if (!Root.available()) throw RuntimeException("no root – allow 'WLAN Test Bench' in Magisk")
            if (Root.ensureCountry()) Thread.sleep(8000)
            val ssid = opts.optString("ssid"); if (ssid.isEmpty()) throw RuntimeException("select a network first")
            val saved = known.get(ssid)
            val psk = opts.optString("psk").ifEmpty { saved?.optString("psk") ?: "" }
            val pw = opts.optString("password").ifEmpty { saved?.optString("password") ?: "" }
            if (psk.length < 8) throw RuntimeException("enter the WLAN key for \"$ssid\" (at least 8 characters)")
            if (pw.isEmpty()) throw RuntimeException("enter the box password for \"$ssid\"")
            conn = null
            Root.rejoin(ssid, psk)
            if (!until(60) { linkInfo().optString("ssid") == ssid })
                throw RuntimeException("the tablet did not join \"$ssid\" – wrong WLAN key, or the box is out of range")
            if (!until(60) { boxReachable() }) throw RuntimeException("joined \"$ssid\", but no FRITZ!Box answers at ${Box.IP}")
            val bi = Box.info() ?: throw RuntimeException("box not reachable")
            val sid = try { Box.login(pw) } catch (e: Exception) { throw RuntimeException("box login failed: ${e.message}") }
            val ws = Box.wlanSettings(sid)
            known.save(JSONObject().put("ssid", ssid).put("psk", psk).put("password", pw)
                .put("name", bi.getString("name")).put("model", bi.getString("model")).put("serial", bi.getString("serial")).put("version", bi.getString("version"))
                .put("bssid24", ws.optString("mac").lowercase()).put("bssid5", ws.optString("macScnd").lowercase())
                .put("lastUsed", System.currentTimeMillis() / 1000.0))
            val c = JSONObject().put("ssid", ssid).put("box", bi).put("t", System.currentTimeMillis() / 1000.0)
                .put("fw", Firmware.check(bi.getString("name"), bi.getString("model"), bi.getString("version")))
            conn = c
            JSONObject(c.toString()).put("ok", true).put("connected", true)
        }.getOrElse { JSONObject().put("ok", false).put("connected", false).put("msg", it.message ?: it.toString()) }
    }

    /** leave the box WLAN: forget the tablet's Wi-Fi profile for it */
    fun disconnectBox(): JSONObject = synchronized(connLock) {
        if (running) return JSONObject().put("ok", false).put("msg", "stop the run first")
        val ssid = conn?.optString("ssid") ?: runCatching { linkInfo().optString("ssid") }.getOrDefault("")
        conn = null
        if (ssid.isNotEmpty()) runCatching { Root.forget(ssid) }
        JSONObject().put("ok", true).put("ssid", ssid)
    }

    // ---------------------------------------------------------------- the run
    private fun measure(opts: JSONObject) {
        if (!Root.available()) throw RuntimeException("no root – allow 'WLAN Test Bench' in Magisk and press Start again")
        if (Root.ensureCountry()) {
            log("the tablet had no Wi-Fi country – set to ${Root.COUNTRY} (allows channels 1–13) and restarted Wi-Fi")
            Thread.sleep(8000)
        }
        val ssid = opts.optString("ssid")
        if (ssid.isEmpty()) throw RuntimeException("select a network first")
        val saved = known.get(ssid)
        var psk = opts.optString("psk").ifEmpty { saved?.optString("psk") ?: "" }
        val pw = opts.optString("password").ifEmpty { saved?.optString("password") ?: "" }
        val band = if (opts.optString("band") == "5") "5" else "2.4"
        if (psk.isEmpty()) throw RuntimeException("enter the WLAN key for \"$ssid\"")
        if (pw.isEmpty()) throw RuntimeException("enter the box password for \"$ssid\"")

        // 1) onto the box WLAN (any band) so the box can be reached
        setPhase("connecting to box WLAN")
        if (linkInfo().optString("ssid") != ssid || !boxReachable()) {
            log("connecting tablet to \"$ssid\"")
            connect(ssid, psk, null)
            if (!waitFor("tablet joins \"$ssid\"", 60) { linkInfo().optString("ssid") == ssid }) throw RuntimeException("tablet did not join \"$ssid\"")
            if (!waitFor("box reachable at ${Box.IP}", 60) { boxReachable() }) throw RuntimeException("box not reachable at ${Box.IP}")
        }
        val bi = Box.info() ?: throw RuntimeException("box not reachable")
        val model = bi.getString("model")
        val rid = SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.US).format(Date()) + "_" + model + "_" + band.replace(".", "") + "GHz"
        synchronized(lock) {
            events.clear()
            run = JSONObject().put("id", rid).put("started", System.currentTimeMillis() / 1000.0).put("stopped", JSONObject.NULL)
                .put("box", bi).put("ssid", ssid).put("bands", org.json.JSONArray().put(band))
                .put("opts", JSONObject().put("band", band).put("load", opts.optBoolean("load", true)))
                .put("file", File(runsDir, "$rid.jsonl").path)
        }
        emit(state().put("type", "state"))
        log("found ${bi.getString("name")} (FRITZ!OS ${bi.getString("version")}, serial ${bi.getString("serial")})")

        // 2) login, read the band BSSIDs, pin the tablet to the chosen band
        setPhase("logging in")
        var sid = try { Box.login(pw) } catch (e: Exception) {
            throw RuntimeException((e.message ?: "login failed") + if (saved != null) " – remove the saved box (×) and enter the password again" else "")
        }
        val ws = Box.wlanSettings(sid)
        if (ws.optString("psk").isNotEmpty()) psk = ws.optString("psk")
        // login worked: remember this box with its credentials and details
        known.save(JSONObject().put("ssid", ssid).put("psk", psk).put("password", pw)
            .put("name", bi.getString("name")).put("model", model).put("serial", bi.getString("serial")).put("version", bi.getString("version"))
            .put("bssid24", ws.optString("mac").lowercase()).put("bssid5", ws.optString("macScnd").lowercase())
            .put("lastUsed", System.currentTimeMillis() / 1000.0))
        if (saved == null) log("saved \"$ssid\" (${bi.getString("name")}) on this tablet")
        val active = if (band == "5") ws.optString("apActiveScnd") else ws.optString("apActive")
        if (active == "0") throw RuntimeException("$band GHz is switched off on the box")
        val bssid = (if (band == "5") ws.optString("macScnd") else ws.optString("mac")).ifEmpty { null }
        val bandSsid = if (band == "5" && ws.optString("differentSSIDs") == "1") ws.optString("ssidScnd", ssid) else ssid
        val cur = linkInfo()
        if (bssid != null && !cur.optString("bssid").equals(bssid, true)) {
            setPhase("switching to $band GHz")
            // the box may just have restarted its WLAN (e.g. after a settings change): rescan for up to a minute
            var vis: JSONObject? = null
            val until = System.currentTimeMillis() + 60_000
            while (vis == null && !stopFlag && System.currentTimeMillis() < until) {
                runCatching { Scan.trigger() }
                vis = runCatching { Scan.results() }.getOrDefault(emptyList()).firstOrNull { it.getString("bssid").equals(bssid, true) }
                if (vis == null) { setPhase("waiting for the box's $band GHz network"); Thread.sleep(3000) }
            }
            if (vis == null) throw RuntimeException("the box's $band GHz network ($bssid) is not visible to the tablet – " +
                "is $band GHz switched on and sending? (after a reboot or radar event 5 GHz can take minutes)")
            log("pinning tablet to the $band GHz BSSID $bssid (${vis.getInt("signal")} dBm, channel ${vis.getInt("channel")})")
            connect(bandSsid, psk, bssid)
            if (!waitFor("tablet on $band GHz", 90) { linkInfo().optString("bssid").equals(bssid, true) }) {
                connect(ssid, psk, null)      // don't leave the tablet on some other network
                throw RuntimeException("tablet did not connect to the $band GHz BSSID $bssid")
            }
            if (!waitFor("box reachable", 60) { boxReachable() }) throw RuntimeException("box not reachable after band switch")
            sid = Box.login(pw)
        }
        val mac = Root.run("cat /sys/class/net/wlan0/address", 10).trim()
        val l0 = linkInfo()
        val pin = (bssid ?: l0.optString("bssid")).lowercase()
        var steered = 0
        log("$band GHz: tablet connected (MAC $mac, channel ${l0.optInt("channel")}, ${l0.optInt("signal")} dBm)")
        curBand = band
        // band steering: if the box uses it, don't fight it – follow the tablet and file every sample under its real band
        val steerCfg: Boolean? = runCatching { Box.bandSteering(sid) }.getOrNull()
        var follow = steerCfg == true
        fun bothBands() {
            synchronized(lock) { run?.put("bands", org.json.JSONArray().put("2.4").put("5")); run?.put("steering", true) }
            emit(state().put("type", "state"))
        }
        when (steerCfg) {
            true -> { log("band steering is ON in the box – the box decides the band; samples are filed under the band they were measured on", "warn"); bothBands() }
            false -> log("band steering is off in the box – the tablet stays pinned to $band GHz")
            null -> log("the box does not report its band steering setting – pinning to $band GHz; if the box moves the tablet, the app follows")
        }

        // 3) loops
        setPhase("running")
        val load = opts.optBoolean("load", true)
        val ping = if (load) "ping -A -q -s 1200 -w 2 ${Box.IP}" else "ping -q -c 2 -W 1 ${Box.IP}"
        val pw0 = pw; val sid0 = sid
        Thread({ boxLoop(pw0, sid0, model, band, mac) }, "box").start()
        var prev: JSONObject? = null
        while (!stopFlag) {
            val d = Parsers.link(Root.run("$ping 2>&1; iw dev wlan0 link; iw dev wlan0 station dump", 20))
            if (stopFlag) break
            // the box's band steering (or the tablet's own roaming) can move the tablet to the other band:
            // never record such samples for this band – drop them and pin the tablet again
            val now = d.optString("bssid")
            val fq = d.optInt("freq", 0)
            val actual = if (fq in 1..2999) "2.4" else if (fq >= 4900) "5" else curBand
            if (!follow && steerCfg == null && d.optBoolean("connected") && actual != band) {
                follow = true
                log("the box moved the tablet to $actual GHz although it was pinned – that is band steering: following the box from now on", "warn")
                bothBands()
            }
            if (follow && d.optBoolean("connected") && actual != curBand) {
                emit(JSONObject().put("type", "steer").put("from", curBand).put("to", actual).put("freq", fq).put("bssid", now))
                log("box steered the tablet $curBand → $actual GHz (channel ${d.optInt("channel")}, ${d.optInt("signal")} dBm)", "warn")
                curBand = actual; prev = null
            }
            if (!follow && d.optBoolean("connected") && now.isNotEmpty() && pin.isNotEmpty() && !now.equals(pin, true)) {
                steered++
                log("tablet left the $band GHz BSSID – now on $now (${d.optInt("freq")} MHz), probably band steering by the box; " +
                    "sample dropped, pinning again (${steered}×)", "warn")
                connect(bandSsid, psk, pin)
                waitFor("tablet back on $band GHz", 45) { linkInfo().optString("bssid").equals(pin, true) }
                runCatching { if (!boxReachable()) waitFor("box reachable", 30) { boxReachable() } }
                prev = null
                continue
            }
            d.put("type", "link").put("band", curBand)
            val sent = d.optInt("ping_sent", 0)
            if (sent > 0) d.put("loss", Math.round(1000.0 * (1 - d.optInt("ping_recv") / sent.toDouble())) / 10.0)
            // the qcacld packet counters are unreliable, so retries/failures are given per ping sent (≈ per frame)
            val p = prev
            if (p != null && sent > 0 && d.has("tx_retries") && p.has("tx_retries")) {
                d.put("retry_pct", Math.round(1000.0 * (d.getLong("tx_retries") - p.getLong("tx_retries")) / sent) / 10.0)
                d.put("fail_pct", Math.round(10000.0 * (d.getLong("tx_failed") - p.getLong("tx_failed")) / sent) / 100.0)
            }
            if (p != null && p.optBoolean("connected") != d.optBoolean("connected"))
                log("$curBand GHz: link " + if (d.optBoolean("connected")) "up" else "LOST", if (d.optBoolean("connected")) "info" else "error")
            if (!d.optBoolean("connected")) Thread.sleep(1500)
            prev = d
            emit(d)
        }
    }

    private fun boxLoop(pw: String, sid0: String, model: String, band: String, mac: String) {
        var sid = sid0
        val prevBy = HashMap<String, JSONObject>()
        var fails = 0
        // wait in small steps so Stop is not delayed
        fun pause(sec: Int) { val end = System.currentTimeMillis() + sec * 1000L; while (!stopFlag && System.currentTimeMillis() < end) Thread.sleep(500) }
        while (!stopFlag) {
            val t0 = System.currentTimeMillis()
            val s = try {
                Box.net = wifiNetwork()
                Box.supportData(sid)
            } catch (e: Exception) {
                if (stopFlag) break
                // A support dump that was cut off (timeout, link lost) can keep the box busy for minutes, and a
                // new request right away only queues behind it – back off: 15, 30, 60, 120, 240, 300 s.
                fails++
                val wait = minOf(300, 15 shl minOf(fails - 1, 5))
                val msg = e.message ?: e.javaClass.simpleName
                log("support data failed ($fails× in a row): $msg – next try in $wait s", "warn")
                emit(JSONObject().put("type", "boxerr").put("band", curBand).put("fails", fails).put("msg", msg)
                    .put("after_s", Math.round((System.currentTimeMillis() - t0) / 100.0) / 10.0).put("retry_s", wait))
                pause(wait)
                if (stopFlag) break
                runCatching { sid = Box.login(pw) }
                continue
            }
            if (stopFlag) break
            if (s.length < 20000) {     // session expired → login page instead of support data
                runCatching { sid = Box.login(pw) }
                pause(2)
                continue
            }
            if (fails > 0) log("support data works again after $fails failed attempt(s)")
            fails = 0
            val b0 = curBand
            val d = Parsers.parse(model, s, b0, mac)
            val bnd = d.optString("band_found").ifEmpty { b0 }; d.remove("band_found")
            val p = prevBy[bnd]
            if (p != null && d.optDouble("tx", 0.0) > p.optDouble("tx", 0.0) && p.optDouble("tx", 0.0) > 0) {
                val dt = d.getDouble("tx") - p.getDouble("tx")
                if (d.has("fail") && p.has("fail")) d.put("fail_pct", Math.round(10000.0 * (d.getDouble("fail") - p.getDouble("fail")) / dt) / 100.0)
                if (d.has("retries") && p.has("retries")) d.put("retry_pct", Math.round(1000.0 * (d.getDouble("retries") - p.getDouble("retries")) / dt) / 10.0)
            }
            prevBy[bnd] = d
            d.put("type", "box").put("band", bnd).put("model", model).put("fetch_s", Math.round((System.currentTimeMillis() - t0) / 100.0) / 10.0)
            d.optString("note").takeIf { it.isNotEmpty() }?.let { log(it, "warn"); d.remove("note") }
            emit(d)
        }
    }
}
