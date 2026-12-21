package de.testbench.wlan

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Boxes the user has measured before: WLAN key, box password and box details, keyed by SSID.
 * Stored in the app's private storage only (not readable by other apps, removed on uninstall).
 */
class Known(ctx: Context) {
    private val f = File(ctx.filesDir, "known_boxes.json")
    private val lock = Any()

    private fun load(): JSONObject = runCatching { JSONObject(f.readText()) }.getOrDefault(JSONObject())
    private fun store(o: JSONObject) { f.writeText(o.toString(2)); f.setReadable(false, false); f.setReadable(true, true) }

    fun get(ssid: String): JSONObject? = synchronized(lock) { load().optJSONObject(ssid) }

    fun save(e: JSONObject) = synchronized(lock) {
        val all = load()
        val old = all.optJSONObject(e.getString("ssid")) ?: JSONObject()
        e.keys().forEach { old.put(it, e.get(it)) }
        all.put(e.getString("ssid"), old); store(all)
    }

    fun forget(ssid: String) = synchronized(lock) { val all = load(); all.remove(ssid); store(all) }

    fun removeKey(ssid: String, key: String) = synchronized(lock) {
        val all = load(); all.optJSONObject(ssid)?.remove(key); store(all)
    }

    /** saved box with this serial number (to log in to the box the tablet is connected to) */
    fun bySerial(serial: String): JSONObject? = synchronized(lock) {
        val all = load(); all.keys().asSequence().map { all.getJSONObject(it) }.firstOrNull { it.optString("serial").equals(serial, true) }
    }

    /** WLAN key and box password of one saved box (for the edit form on the local page) */
    fun secrets(ssid: String): JSONObject? = synchronized(lock) {
        load().optJSONObject(ssid)?.let { JSONObject().put("ssid", ssid).put("psk", it.optString("psk")).put("password", it.optString("password")) }
    }

    /** for the page: everything except the secrets */
    fun publicList(): JSONArray = synchronized(lock) {
        val all = load(); val out = JSONArray()
        all.keys().asSequence().map { all.getJSONObject(it) }.sortedByDescending { it.optDouble("lastUsed", 0.0) }.forEach { e ->
            val p = JSONObject()
            for (k in listOf("ssid", "name", "model", "serial", "version", "bssid24", "bssid5", "lastUsed")) if (e.has(k)) p.put(k, e.get(k))
            out.put(p)
        }
        out
    }
}

/** Tablet Wi-Fi scan via `cmd wifi` (root). */
object Scan {
    private val row = Regex("^\\s*([0-9a-f:]{17})\\s+(\\d+)\\s+(-?\\d+)\\S*\\s+([\\d,.]+)\\s{2,}(.*?)\\s*(\\[.*\\])?\\s*$")

    fun results(): List<JSONObject> = Root.run("cmd wifi list-scan-results", 15).lines().mapNotNull { l ->
        row.find(l)?.groupValues?.let { g ->
            val f = g[2].toInt()
            JSONObject().put("bssid", g[1]).put("freq", f).put("signal", g[3].toInt()).put("ssid", g[5]).put("flags", g[6])
                .put("band", if (f < 3000) "2.4" else "5")
                .put("channel", if (f < 2484) (f - 2407) / 5 else if (f < 3000) 14 else (f - 5000) / 5)
        }
    }

    fun trigger() {
        if (Root.ensureCountry()) Thread.sleep(8000)      // Wi-Fi restarted to apply the country
        Root.run("cmd wifi start-scan", 10); Thread.sleep(4000)
    }
}
