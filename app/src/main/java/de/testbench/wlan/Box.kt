package de.testbench.wlan

import android.net.Network
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Root shell: every call runs `su -c <cmd>` (Magisk asks once for permission). */
object Root {
    fun run(cmd: String, timeoutS: Long = 60): String {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        val out = StringBuilder()
        val reader = Thread { runCatching { p.inputStream.bufferedReader().forEachLine { out.appendLine(it) } } }
        reader.start()
        if (!p.waitFor(timeoutS, TimeUnit.SECONDS)) p.destroyForcibly()
        reader.join(2000)
        return out.toString()
    }

    fun available(): Boolean = runCatching { run("id", 40).contains("uid=0") }.getOrDefault(false)

    /**
     * Without a SIM the tablet has no Wi-Fi country ("world" mode) and does not use channels 12–13 properly.
     * If none is set, force [cc] and restart Wi-Fi once so the driver applies it. Returns true if it changed something.
     */
    const val COUNTRY = "DE"
    fun ensureCountry(cc: String = COUNTRY): Boolean {
        val cur = Regex("Country Code = (\\S+)").find(run("cmd wifi get-country-code", 10))?.groupValues?.get(1)
        if (cur != null && cur.length == 2 && cur != "00") return false
        run("cmd wifi force-country-code enabled $cc; cmd wifi set-wifi-enabled disabled; sleep 2; cmd wifi set-wifi-enabled enabled", 40)
        return true
    }

    /**
     * Join [ssid] again after the box changed its channel: Android keeps an old scan list and a BSSID-pinned
     * profile, so forget the profile, scan fresh and connect without a BSSID (the box picks the band).
     */
    fun rejoin(ssid: String, psk: String) {
        forget(ssid)
        run("iw dev wlan0 scan >/dev/null 2>&1; cmd wifi start-scan; sleep 4", 40)
        run("cmd wifi connect-network ${q(ssid)} wpa2 ${q(psk)} -r none", 30)
    }

    /** remove every saved Android Wi-Fi profile with this SSID (the tablet leaves that network) */
    fun forget(ssid: String) {
        run("cmd wifi list-networks", 15).lines().mapNotNull { Regex("^(\\d+)\\s+(.*?)\\s{2,}\\S+\\s*$").find(it)?.groupValues }
            .filter { it[2] == ssid }.map { it[1] }.distinct().forEach { run("cmd wifi forget-network $it", 15) }
    }

    /** single-quote a value for the shell */
    fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"
}

/** FRITZ!Box HTTP access (always through the Wi-Fi network if one is set). */
object Box {
    const val IP = "192.168.178.1"
    @Volatile var net: Network? = null

    private fun open(url: String, timeoutMs: Int): HttpURLConnection {
        val u = URL(url)
        val c = (net?.openConnection(u) ?: u.openConnection()) as HttpURLConnection
        c.connectTimeout = minOf(timeoutMs, 8000); c.readTimeout = timeoutMs; c.useCaches = false
        return c
    }

    private fun read(c: HttpURLConnection): String = c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }

    fun get(url: String, timeoutMs: Int = 10000): String = read(open(url, timeoutMs))

    fun post(url: String, form: Map<String, String>, timeoutMs: Int = 20000): String {
        val c = open(url, timeoutMs)
        val body = form.entries.joinToString("&") { URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8") }
        c.doOutput = true; c.requestMethod = "POST"
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        c.outputStream.use { it.write(body.toByteArray()) }
        return read(c)
    }

    fun multipart(url: String, fields: Map<String, String>, timeoutMs: Int = 300000): String {
        val b = "----tb" + System.nanoTime()
        val c = open(url, timeoutMs)
        c.doOutput = true; c.requestMethod = "POST"
        c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$b")
        val body = fields.entries.joinToString("") { "--$b\r\nContent-Disposition: form-data; name=\"${it.key}\"\r\n\r\n${it.value}\r\n" } + "--$b--\r\n"
        c.outputStream.use { it.write(body.toByteArray()) }
        return read(c)
    }

    fun info(ip: String = IP): JSONObject? = runCatching {
        val x = get("http://$ip/jason_boxinfo.xml", 3000)
        fun g(t: String) = Regex("<j:$t>([^<]*)").find(x)?.groupValues?.get(1) ?: ""
        val name = g("Name")
        JSONObject().put("ip", ip).put("name", name).put("model", Regex("(\\d{4})").find(name)?.value ?: "?")
            .put("version", g("Version")).put("serial", g("Serial"))
    }.getOrNull()

    fun login(pw: String, ip: String = IP): String {
        val base = "http://$ip/login_sid.lua"
        var x = get(base)
        Regex("<BlockTime>(\\d+)").find(x)?.groupValues?.get(1)?.toInt()?.let { if (it > 0) { Thread.sleep((it + 1) * 1000L); x = get(base) } }
        val ch = Regex("<Challenge>(.*?)</Challenge>").find(x)!!.groupValues[1]
        val user = Regex("<User(?: [^>]*)?>(.*?)</User>").find(x)?.groupValues?.get(1) ?: ""
        val md5 = MessageDigest.getInstance("MD5").digest("$ch-$pw".toByteArray(Charsets.UTF_16LE)).joinToString("") { "%02x".format(it) }
        val out = post(base, mapOf("username" to user, "response" to "$ch-$md5"))
        val sid = Regex("<SID>(.*?)</SID>").find(out)!!.groupValues[1]
        if (sid == "0".repeat(16)) throw RuntimeException("box login rejected (wrong password?)")
        return sid
    }

    fun wlanSettings(sid: String, ip: String = IP): JSONObject {
        val j = JSONObject(post("http://$ip/data.lua", mapOf("xhr" to "1", "sid" to sid, "lang" to "de", "page" to "wSet", "xhrId" to "all")))
        val d = j.optJSONObject("data") ?: JSONObject()
        return d.optJSONObject("wlanSettings") ?: d
    }

    /** band steering switch of the box (data.lua page=chan); null if the firmware doesn't report it */
    fun bandSteering(sid: String, ip: String = IP): Boolean? {
        val j = JSONObject(post("http://$ip/data.lua", mapOf("xhr" to "1", "sid" to sid, "lang" to "de", "page" to "chan", "xhrId" to "all")))
        val bs = j.optJSONObject("data")?.optJSONObject("bandSteering") ?: return null
        return if (bs.has("on")) bs.optBoolean("on") else null
    }

    // ------------------------------------------------ WLAN channel page: read and write ONLY what we need
    /** current channel-page values, normalized; null if any field we would have to send back is missing */
    fun chanRead(sid: String, ip: String = IP): JSONObject? {
        val d = JSONObject(post("http://$ip/data.lua", mapOf("xhr" to "1", "sid" to sid, "lang" to "de", "page" to "chan", "xhrId" to "all")))
            .optJSONObject("data") ?: return null
        val b24 = d.optJSONObject("24ghz") ?: return null
        val b5 = d.optJSONObject("5ghz") ?: return null
        val pw = d.optJSONObject("powerLevel")?.opt("current") ?: return null
        val steer = d.optJSONObject("bandSteering")?.opt("on") ?: return null
        val coex = d.optJSONObject("coexist")?.opt("on") ?: return null
        if (!d.has("channelSelectMode") || !b24.has("currentWlanMode") || !b5.has("currentWlanMode")) return null
        return JSONObject().put("mode", d.getString("channelSelectMode"))
            .put("chan24", b24.optInt("currentChannel")).put("chan5", b5.optInt("currentChannel"))
            .put("steering", steer == true).put("coexist", coex == true).put("power", pw.toString())
            .put("mode24", b24.get("currentWlanMode").toString()).put("mode5", b5.get("currentWlanMode").toString())
            .put("active24", b24.optBoolean("active")).put("active5", b5.optBoolean("active"))
            .put("use24", b24.optBoolean("useable", true)).put("use5", b5.optBoolean("useable", true))
            // only on some firmwares (e.g. 8.21): the box's own page always sends them, and without them the box
            // answers "ok" but ignores the change
            .put("use1213", d.optJSONObject("auto1213")?.let { if (it.optBoolean("on")) "on" else "off" } ?: "")
            .put("airslot", b24.opt("airSlot")?.toString() ?: "")
    }

    /** send the complete channel form; c must be a (modified) result of chanRead */
    fun chanApply(sid: String, c: JSONObject, ip: String = IP): Boolean {
        val f = linkedMapOf("xhr" to "1", "sid" to sid, "lang" to "de", "page" to "chan", "apply" to "",
            "channelSelectMode" to c.getString("mode"),
            "chan24ghz" to c.getInt("chan24").toString(), "chan5ghz" to c.getInt("chan5").toString(),
            "wlanMode24ghz" to c.getString("mode24"), "wlanMode5ghz" to c.getString("mode5"),
            "autopowerlevel" to c.getString("power"))
        if (c.getBoolean("use24")) f["useable_24ghz"] = "1"
        if (c.getBoolean("use5")) f["useable_5ghz"] = "1"
        if (c.getBoolean("active24")) f["bandActive24ghz"] = "on"
        if (c.getBoolean("active5")) f["bandActive5ghz"] = "on"
        f["bandsteering"] = if (c.getBoolean("steering")) "on" else "off"     // the box ignores a missing field, "off" is needed
        if (c.getBoolean("coexist")) f["coexist"] = "on"
        c.optString("use1213").takeIf { it.isNotEmpty() }?.let { f["use1213"] = it }
        c.optString("airslot").takeIf { it.isNotEmpty() }?.let { f["airslot"] = it }
        return post("http://$ip/data.lua", f, 30000).contains("\"apply\":\"ok\"")
    }

    fun supportData(sid: String, ip: String = IP): String =
        multipart("http://$ip/cgi-bin/firmwarecfg", mapOf("sid" to sid, "SupportData" to ""))
}

/** Support-data parsers – same logic as server.py. */
object Parsers {
    private fun num(s: String?): Double? = s?.toDoubleOrNull()
    private fun arr(vals: List<Double?>) = JSONArray().also { a -> vals.forEach { a.put(it ?: JSONObject.NULL) } }

    /** QCA (7590): athstats, wifi1 = 2.4 GHz, wifi0 = 5 GHz; chains in dB above noise. */
    fun p7590(s: String, band: String): JSONObject {
        val r = if (band == "5") "wifi0" else "wifi1"
        val a = s.indexOf("athstats\n--------")
        val blk = if (a >= 0) s.substring(a, minOf(s.length, a + 60000)) else ""
        val i = blk.indexOf("'$r':")
        var w = if (i >= 0) blk.substring(i) else ""
        val ends = listOf(w.indexOf("'wifi", 5), w.indexOf("Thermal config")).filter { it > 0 }
        w = if (ends.isNotEmpty()) w.substring(0, ends.min()) else w.take(8000)
        fun g(k: String) = Regex("^" + Regex.escape(k) + "\\s*:\\s*(\\S+)", RegexOption.MULTILINE).find(w)?.groupValues?.get(1)
        val chains = (0..3).map { c -> num(g("ast_rx_rssi_chain$c"))?.takeIf { it < 128 } }
        val t = Regex("Thermal stats for $r\\s+sensor temperature: (\\d+)").find(s)?.groupValues?.get(1)
        return JSONObject().put("unit", "dB above noise").put("chains", arr(chains)).put("noise", arr(listOf(num(g("noise floor")))))
            .put("tx", num(g("ast_tx_packets"))).put("fail", num(g("ast_tx_xretries"))).put("temp", num(t))
    }

    /** Broadcom (7582): node table dump; per-antenna RSSI (dBm) of our client by MAC. */
    fun p7582(s: String, band: String, mac: String): JSONObject {
        val a = s.indexOf("node table dump")
        val blk = if (a >= 0) s.substring(a, minOf(s.length, a + 40000)) else ""
        val m = Regex("STA " + Regex.escape(mac.uppercase()) + ":(.*?)(?:\\n\\[VER|\\ninterface:|\\z)", RegexOption.DOT_MATCHES_ALL).find(blk)
            ?: return JSONObject().put("unit", "dBm").put("chains", JSONArray()).put("noise", JSONArray())
                .put("note", "$band GHz: tablet ($mac) not in the box node table")
        val st = m.groupValues[1]
        // which radio the tablet is on: wl0 = 2.4 GHz, wl1 = 5 GHz (matters when the box steers it)
        val iface = Regex("interface: (wl\\d)").findAll(blk.substring(0, m.range.first)).lastOrNull()?.groupValues?.get(1)
        val found = when (iface) { "wl0" -> "2.4"; "wl1" -> "5"; else -> "" }
        fun list(k: String): List<Double?> {
            val v = Regex(Regex.escape(k) + ":\\s*([-\\d ]+)").find(st)?.groupValues?.get(1)?.trim()?.split(Regex("\\s+"))?.map { num(it) }?.toMutableList() ?: mutableListOf()
            while (v.isNotEmpty() && (v.last() == null || v.last() == 0.0)) v.removeAt(v.size - 1)
            return v.map { if (it == 0.0) null else it }
        }
        fun g(k: String) = num(Regex(Regex.escape(k) + ":\\s*(\\d+)").find(st)?.groupValues?.get(1))
        val ch = list("per antenna average rssi of rx data frames")
        return JSONObject().put("unit", "dBm").put("chains", arr(ch)).put("noise", arr(list("per antenna noise floor").take(ch.size)))
            .put("tx", g("tx total pkts sent")).put("fail", g("tx pkts retry exhausted")).put("retries", g("tx pkts retries"))
            .put("band_found", found)
    }

    fun parse(model: String, s: String, band: String, mac: String) =
        if (model == "7582") p7582(s, band, mac) else p7590(s, band)

    /** tablet side: ping summary + `iw dev wlan0 link` + `iw dev wlan0 station dump` */
    fun link(out: String): JSONObject {
        val d = JSONObject().put("connected", out.contains("Connected to"))
        Regex("(\\d+) packets transmitted, (\\d+) (?:packets )?received").find(out)?.let {
            d.put("ping_sent", it.groupValues[1].toInt()).put("ping_recv", it.groupValues[2].toInt())
        }
        Regex("min/avg/max(?:/mdev)? = ([\\d.]+)/([\\d.]+)/([\\d.]+)").find(out)?.let {
            d.put("rtt_avg", it.groupValues[2].toDouble()).put("rtt_max", it.groupValues[3].toDouble())
        }
        for (line in out.lines().map { it.trim() }) {
            Regex("^signal:\\s*(-?\\d+) dBm").find(line)?.let { if (!d.has("signal")) d.put("signal", it.groupValues[1].toInt()) }
            Regex("^freq:\\s*([\\d.]+)").find(line)?.let {
                val f = it.groupValues[1].toDouble().toInt(); d.put("freq", f)
                d.put("channel", if (f < 2484) (f - 2407) / 5 else if (f < 3000) 14 else (f - 5000) / 5)
            }
            for (k in listOf("tx", "rx")) if (line.startsWith("$k bitrate:") && !d.has("${k}_rate")) {
                Regex("([\\d.]+) MBit/s").find(line)?.let { d.put("${k}_rate", it.groupValues[1].toDouble()) }
                Regex("(?:VHT-|HE-)?MCS (\\d+)").find(line)?.let { d.put("${k}_mcs", it.groupValues[1].toInt()) }
                Regex("(?:VHT|HE)-NSS (\\d+)").find(line)?.let { d.put("${k}_nss", it.groupValues[1].toInt()) }
                Regex("(\\d+)MHz").find(line)?.let { d.put("${k}_bw", it.groupValues[1].toInt()) }
            }
            Regex("^tx retries:\\s*(\\d+)").find(line)?.let { d.put("tx_retries", it.groupValues[1].toLong()) }
            Regex("^tx failed:\\s*(\\d+)").find(line)?.let { d.put("tx_failed", it.groupValues[1].toLong()) }
            Regex("^Connected to ([0-9a-f:]{17})").find(line)?.let { d.put("bssid", it.groupValues[1]) }
            Regex("^SSID: (.*)$").find(line)?.let { d.put("ssid", it.groupValues[1]) }
        }
        return d
    }
}
