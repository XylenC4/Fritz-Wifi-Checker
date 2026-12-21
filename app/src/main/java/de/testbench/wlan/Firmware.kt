package de.testbench.wlan

import org.json.JSONObject

/** Box models / FRITZ!OS versions this app has been verified with, and what was verified. */
object Firmware {
    private const val FULL = "per-chain data and box settings (band steering, channel)"
    private val tested = linkedMapOf(
        ("FRITZ!Box 7590" to "154.08.51") to FULL,
        ("FRITZ!Box 7590" to "154.08.21") to FULL,
        ("FRITZ!Box 7582" to "156.07.18") to "per-chain data only – box settings (band steering, channel) NOT tested",
    )
    /** models whose support data the parsers understand */
    private val parsed = setOf("7590", "7582")

    /** "154.08.21" → "8.21" */
    fun short(v: String) = v.split('.').let { if (it.size >= 3) it.drop(1).joinToString(".").trimStart('0') else v }

    fun check(name: String, model: String, version: String): JSONObject {
        val list = tested.entries.joinToString("\n") { (k, what) -> "• ${k.first} with FRITZ!OS ${short(k.second)}: $what" }
        val what = tested[name to version]
        val fw = short(version)
        val (status, msg) = when {
            what == FULL -> "tested" to "$name with FRITZ!OS $fw is tested."
            what != null -> "partly" to "$name with FRITZ!OS $fw is only partly tested: $what.\n\nTested boxes:\n$list"
            model !in parsed -> "unsupported" to "$name is not supported: per-chain data can only be read from the FRITZ!Box 7590 and 7582. " +
                "The link measurement works, the box receive per chain and the box settings will most likely not.\n\nTested boxes:\n$list"
            else -> "untested" to "$name with FRITZ!OS $fw has not been tested with this app. The link measurement works; per-chain data " +
                "and box settings (band steering, channel) may fail or show wrong values – check the results.\n\nTested boxes:\n$list"
        }
        return JSONObject().put("status", status).put("msg", msg).put("fw", fw)
    }
}
