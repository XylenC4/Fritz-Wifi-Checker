package de.testbench.wlan

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Minimal HTTP server on 127.0.0.1:8090 with the same API as server.py, so the shared page works unchanged. */
class WebServer(private val ctx: Context, private val bench: Bench) {
    private var sock: ServerSocket? = null
    private val cfg = BoxCfg(bench)

    fun start() {
        val s = ServerSocket(PORT, 50, InetAddress.getByName("127.0.0.1")).also { sock = it }
        Thread({
            while (!s.isClosed) {
                val c = runCatching { s.accept() }.getOrNull() ?: continue
                Thread({ runCatching { handle(c) }; runCatching { c.close() } }, "http").start()
            }
        }, "http-accept").start()
    }

    fun stop() { runCatching { sock?.close() } }

    private fun handle(c: Socket) {
        val inp = BufferedInputStream(c.getInputStream())
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) { val b = inp.read(); if (b < 0) return; head.append(b.toChar()); if (head.length > 16384) return }
        val lines = head.split("\r\n")
        val (method, rawPath) = lines[0].split(" ").let { it[0] to it.getOrElse(1) { "/" } }
        val path = rawPath.substringBefore('?')
        val query = rawPath.substringAfter('?', "").split('&').filter { '=' in it }
            .associate { URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
        val len = lines.firstOrNull { it.lowercase().startsWith("content-length:") }?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
        val body = if (len > 0) ByteArray(len).also { var o = 0; while (o < len) { val n = inp.read(it, o, len - o); if (n < 0) break; o += n } }.toString(Charsets.UTF_8) else ""
        val out = c.getOutputStream()

        when {
            method == "GET" && (path == "/" || path == "/index.html") ->
                send(out, 200, "text/html; charset=utf-8", ctx.assets.open("index.html").readBytes())
            method == "GET" && path == "/api/config" -> json(out, JSONObject().put("mode", "tablet"))
            method == "GET" && path == "/api/networks" -> json(out, networks(query["band"] ?: "2.4", query["scan"] == "1"))
            method == "GET" && path == "/api/boxcfg" -> json(out, cfg.status())
            method == "POST" && path == "/api/boxcfg" -> json(out, cfg.change(runCatching { JSONObject(body) }.getOrDefault(JSONObject())))
            method == "POST" && path == "/api/forget" -> {
                val ssid = runCatching { JSONObject(body).getString("ssid") }.getOrDefault("")
                bench.known.forget(ssid)
                json(out, JSONObject().put("ok", true))
            }
            method == "GET" && path == "/api/conn" -> json(out, bench.connStatus())
            method == "POST" && path == "/api/connect" -> json(out, bench.connectBox(runCatching { JSONObject(body) }.getOrDefault(JSONObject())))
            method == "POST" && path == "/api/disconnect" -> json(out, bench.disconnectBox())
            method == "GET" && path == "/api/known" -> {
                val k = bench.known.secrets(query["ssid"] ?: "")
                if (k == null) json(out, JSONObject().put("ok", false).put("msg", "not saved"), 404) else json(out, k.put("ok", true))
            }
            method == "POST" && path == "/api/known" -> {
                val j = runCatching { JSONObject(body) }.getOrDefault(JSONObject())
                val ssid = j.optString("ssid"); val psk = j.optString("psk"); val pw = j.optString("password")
                when {
                    bench.known.get(ssid) == null -> json(out, JSONObject().put("ok", false).put("msg", "\"$ssid\" is not saved"), 404)
                    psk.length < 8 -> json(out, JSONObject().put("ok", false).put("msg", "the WLAN key needs at least 8 characters"), 400)
                    pw.isEmpty() -> json(out, JSONObject().put("ok", false).put("msg", "enter the box password"), 400)
                    else -> { bench.known.save(JSONObject().put("ssid", ssid).put("psk", psk).put("password", pw)); json(out, JSONObject().put("ok", true)) }
                }
            }
            method == "GET" && path == "/api/state" -> json(out, bench.state())
            method == "GET" && path == "/api/detect" -> json(out, JSONObject().put("box", Box.info() ?: JSONObject.NULL))
            method == "GET" && path == "/api/runs" -> json(out, JSONArray(
                (bench.runsDir.listFiles() ?: emptyArray()).map { it.name }.filter { it.endsWith(".jsonl") }.map { it.removeSuffix(".jsonl") }.sortedDescending()))
            method == "GET" && path.startsWith("/api/run/") -> {
                val id = File(URLDecoder.decode(path.removePrefix("/api/run/"), "UTF-8")).name
                val f = File(bench.runsDir, "$id.jsonl")
                if (!f.exists()) return json(out, JSONObject().put("error", "not found"), 404)
                send(out, 200, "application/json", ("[" + f.readLines().filter { it.isNotBlank() }.joinToString(",") + "]").toByteArray())
            }
            method == "GET" && path == "/api/events" -> sse(out)
            method == "POST" && (path == "/api/start" || path == "/api/stop") -> {
                val (ok, msg) = if (path == "/api/start") bench.start(runCatching { JSONObject(body) }.getOrDefault(JSONObject())) else bench.stop()
                json(out, JSONObject().put("ok", ok).put("msg", msg), if (ok) 200 else 409)
            }
            else -> send(out, 404, "text/plain", "not found".toByteArray())
        }
    }

    /** saved boxes first, then every other network the tablet sees on this band (strongest BSSID per SSID) */
    private fun networks(band: String, scan: Boolean): JSONObject {
        // a scan takes the radio off-channel, so never during a measurement
        if (scan && !bench.running) runCatching { Scan.trigger() }
        val seen = runCatching { Scan.results() }.getOrDefault(emptyList()).filter { it.getString("band") == band }
        val best = seen.filter { it.getString("ssid").isNotEmpty() }.groupBy { it.getString("ssid") }
            .mapValues { (_, v) -> v.maxBy { it.getInt("signal") } }
        val known = bench.known.publicList()
        val knownSsids = HashSet<String>()
        for (i in 0 until known.length()) {
            val k = known.getJSONObject(i); knownSsids.add(k.getString("ssid"))
            val bssids = setOf(k.optString("bssid24"), k.optString("bssid5")).filter { it.isNotEmpty() }
            val hit = seen.filter { it.getString("bssid") in bssids }.maxByOrNull { it.getInt("signal") } ?: best[k.getString("ssid")]
            k.put("inRange", hit != null)
            hit?.let { k.put("signal", it.getInt("signal")).put("channel", it.getInt("channel")) }
        }
        val others = JSONArray()
        best.values.filter { it.getString("ssid") !in knownSsids }.sortedByDescending { it.getInt("signal") }.forEach { others.put(it) }
        return JSONObject().put("band", band).put("scanning", scan && !bench.running).put("known", known).put("networks", others)
    }

    private fun sse(out: OutputStream) {
        out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-cache\r\nConnection: keep-alive\r\n\r\n".toByteArray())
        val q = LinkedBlockingQueue<String>()
        bench.clients.add(q)
        try {
            out.write("data: ${bench.state().put("type", "state")}\n\n".toByteArray())
            bench.history().forEach { out.write("data: $it\n\n".toByteArray()) }
            out.flush()
            while (true) {
                val ev = q.poll(15, TimeUnit.SECONDS)
                out.write((if (ev != null) "data: $ev\n\n" else ": ping\n\n").toByteArray())
                out.flush()
            }
        } catch (_: Exception) {
        } finally { bench.clients.remove(q) }
    }

    private fun json(out: OutputStream, o: Any, code: Int = 200) = send(out, code, "application/json", o.toString().toByteArray())

    private fun send(out: OutputStream, code: Int, type: String, b: ByteArray) {
        val reason = mapOf(200 to "OK", 404 to "Not Found", 409 to "Conflict")[code] ?: "OK"
        out.write("HTTP/1.1 $code $reason\r\nContent-Type: $type\r\nContent-Length: ${b.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray())
        out.write(b); out.flush()
    }

    companion object { const val PORT = 8090 }
}
