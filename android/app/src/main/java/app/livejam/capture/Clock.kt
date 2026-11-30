package app.livejam.capture

import java.net.HttpURLConnection
import java.net.URL

/** Measures how far this phone's clock is from the LiveJam server's clock, the same way the web page does. */
class Clock(private val base: String) {
    @Volatile private var offset = 0.0

    fun now(): Double = System.currentTimeMillis().toDouble() + offset

    private fun pingOnce(): DoubleArray? {
        val t0 = System.currentTimeMillis().toDouble()
        val c = URL(base + "/ping?x=" + Math.random()).openConnection() as HttpURLConnection
        c.connectTimeout = 4000
        c.readTimeout = 4000
        c.useCaches = false
        c.setRequestProperty("Accept-Encoding", "identity")
        if (c.responseCode != 200) return null
        val s = c.inputStream.bufferedReader().use { it.readText() }.trim().toDouble()
        val t1 = System.currentTimeMillis().toDouble()
        return doubleArrayOf(t1 - t0, s - (t0 + t1) / 2)
    }

    /** Takes n measurements and keeps the one with the shortest round trip. */
    fun sync(n: Int, first: Boolean) {
        var bestRtt = Double.MAX_VALUE
        var bestOff = 0.0
        var ok = false
        for (i in 0 until n) {
            try {
                val p = pingOnce()
                if (p != null && p[0] < bestRtt) {
                    bestRtt = p[0]
                    bestOff = p[1]
                    ok = true
                }
            } catch (e: Exception) {
            }
            Thread.sleep(40)
        }
        if (!ok) {
            if (first) throw IllegalStateException("no ping")
            return
        }
        offset = if (first) bestOff else offset + (bestOff - offset) * 0.4
    }
}
