package de.testbench.wlan

import org.json.JSONArray
import org.json.JSONObject

/**
 * Band steering and channel of the box the tablet is connected to.
 * Only channelSelectMode / chan24ghz / chan5ghz / bandsteering are ever changed; every other field of the
 * channel form is sent back exactly as read, and checked again afterwards.
 * In "automatic" mode (channelSelectMode=auto) the box ignores band steering (seen on FRITZ!OS 8.21: it answers
 * "ok" and changes nothing). Band steering is changed in "adjusted" mode (manual) with both channels on auto (0),
 * just like the box's own page; a reset to automatic mode first sets band steering in adjusted mode.
 * The original values are stored once (in the saved box) so "Reset" can restore them.
 */
class BoxCfg(private val bench: Bench) {
    private val lock = Any()
    private val known get() = bench.known
    private val ours = listOf("mode", "chan24", "chan5", "steering")
    private val others = listOf("power", "mode24", "mode5", "active24", "active5", "use24", "use5", "coexist", "use1213")

    private fun session(): Triple<JSONObject, JSONObject, String> {
        bench.bindWifi()
        val bi = Box.info() ?: throw RuntimeException("no FRITZ!Box reachable on the current WLAN")
        val k = known.bySerial(bi.getString("serial"))
            ?: throw RuntimeException("${bi.getString("name")} is not saved on this tablet yet – start one run on it first")
        return Triple(bi, k, Box.login(k.getString("password")))
    }

    fun status(): JSONObject = runCatching {
        val (bi, k, sid) = session()
        val c = Box.chanRead(sid) ?: throw RuntimeException("this firmware's channel page could not be read completely – nothing will be changed")
        JSONObject().put("ok", true).put("box", bi).put("ssid", k.getString("ssid")).put("cfg", c)
            .put("changed", k.has("origChan")).put("orig", k.optJSONObject("origChan") ?: JSONObject.NULL)
    }.getOrElse { JSONObject().put("ok", false).put("msg", it.message ?: it.toString()) }

    fun change(req: JSONObject): JSONObject = synchronized(lock) {
        runCatching {
            val (_, k, sid) = session()
            val ssid = k.getString("ssid")
            val cur = Box.chanRead(sid) ?: throw RuntimeException("channel page could not be read completely – nothing changed")
            val want = JSONObject(cur.toString())
            if (req.optBoolean("reset")) {
                val o = k.optJSONObject("origChan") ?: throw RuntimeException("nothing to reset – this app has not changed the box")
                ours.forEach { want.put(it, o.get(it)) }
            } else {
                if (req.has("steering")) {
                    want.put("steering", req.getBoolean("steering"))
                    if (want.getString("mode") == "auto") want.put("mode", "manual").put("chan24", 0).put("chan5", 0)
                }
                if (req.has("channel")) {
                    val ch = req.getInt("channel")
                    if (ch == 0) want.put("mode", "auto").put("chan24", 0).put("chan5", 0)      // the box has one auto switch for both bands
                    else { want.put("mode", "manual"); if (req.optString("band") == "5") want.put("chan5", ch) else want.put("chan24", ch) }
                }
                // remember the box's own values before the first change
                if (!k.has("origChan")) known.save(JSONObject().put("ssid", ssid)
                    .put("origChan", JSONObject().also { o -> ours.forEach { o.put(it, cur.get(it)) } }))
            }
            if (ours.all { want.get(it).toString() == cur.get(it).toString() }) {
                if (req.optBoolean("reset")) known.removeKey(ssid, "origChan")
                return@runCatching JSONObject().put("ok", true).put("cfg", cur).put("othersChanged", JSONArray()).put("msg", "already set")
            }
            // band steering can only be changed in adjusted mode: going back to automatic with a different band
            // steering value takes two steps (adjusted mode with the wanted value, then automatic)
            val steps = if (want.getString("mode") == "auto" && want.getBoolean("steering") != cur.getBoolean("steering"))
                listOf(JSONObject(want.toString()).put("mode", "manual").put("chan24", 0).put("chan5", 0), want) else listOf(want)
            var after: JSONObject? = null
            var s = sid
            for ((n, step) in steps.withIndex()) {
                if (n > 0) s = Box.login(k.getString("password"))
                after = applyAndWait(s, step, ssid, k)
                if (after == null) break
            }
            val diff = if (after == null) listOf("could not read the settings back") else others.filter { after.get(it).toString() != cur.get(it).toString() }
            // did the box really take it? (it may answer "ok" and keep the old values)
            val notTaken = if (after == null) emptyList() else ours.filter { after.get(it).toString() != want.get(it).toString() }
            if (notTaken.isNotEmpty()) return@runCatching JSONObject().put("ok", false).put("cfg", after)
                .put("msg", "the box accepted the change but did not apply it – still different: " + notTaken.joinToString(", ") { "$it=${after!!.get(it)} (wanted ${want.get(it)})" })
            if (req.optBoolean("reset")) known.removeKey(ssid, "origChan")
            JSONObject().put("ok", true).put("cfg", after ?: want).put("othersChanged", JSONArray(diff))
        }.getOrElse { JSONObject().put("ok", false).put("msg", it.message ?: it.toString()) }
    }

    /** send one channel form, wait for the box to restart its WLAN, read the settings back (null if not readable) */
    private fun applyAndWait(sid: String, want: JSONObject, ssid: String, k: JSONObject): JSONObject? {
        if (!Box.chanApply(sid, want)) throw RuntimeException("the box rejected the change – nothing changed")
        Thread.sleep(5000)
        var after: JSONObject? = null
        val start = System.currentTimeMillis(); var kicked = start
        while (after == null && System.currentTimeMillis() < start + 150_000) {
            after = runCatching { bench.bindWifi(); Box.chanRead(Box.login(k.getString("password"))) }.getOrNull()
            if (after == null) {
                // after a channel change the tablet often doesn't find the box by itself – scan fresh and join again
                if (System.currentTimeMillis() - kicked > 15_000) { kicked = System.currentTimeMillis(); runCatching { Root.rejoin(ssid, k.getString("psk")) } }
                Thread.sleep(3000)
            }
        }
        return after
    }
}
