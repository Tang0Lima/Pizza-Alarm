package de.tang0lima.pizza_alarm

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Fortschritt: gelesene Bytes, Gesamtgröße (-1 = unbekannt). */
typealias Progress = (Long, Long) -> Unit

object Http {
    /** Protokoll für den Datenbank-Download (null = aus). */
    @Volatile var logger: ((String) -> Unit)? = null
    /** Abbruch des laufenden Downloads. */
    @Volatile var abort = false

    class AbortException : Exception("Abgebrochen")

    private fun log(s: String) { logger?.invoke(s) }

    const val UA = "Pizza-Alarm/1.0 (Android; github.com/Tang0Lima/Pizza-Alarm)"

    class HttpException(val code: Int, msg: String) : Exception(msg)

    fun get(
        url: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 20000,
        onBytes: Progress? = null
    ): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15000
            c.readTimeout = timeoutMs
            c.setRequestProperty("User-Agent", UA)
            c.setRequestProperty("Accept-Encoding", "gzip")
            for ((k, v) in headers) c.setRequestProperty(k, v)
            return read(c, onBytes)
        } finally {
            c.disconnect()
        }
    }

    fun postForm(url: String, form: Map<String, String>, timeoutMs: Int = 60000, onBytes: Progress? = null): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = minOf(15000, timeoutMs)
            c.readTimeout = timeoutMs
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("User-Agent", UA)
            c.setRequestProperty("Accept-Encoding", "gzip")
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            val body = form.entries.joinToString("&") {
                URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8")
            }
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            return read(c, onBytes)
        } finally {
            c.disconnect()
        }
    }

    private fun read(c: HttpURLConnection, onBytes: Progress? = null): String {
        val t0 = System.currentTimeMillis()
        log("→ ${c.requestMethod} ${c.url.host}${c.url.path}")
        val code = c.responseCode
        log("← HTTP $code nach ${(System.currentTimeMillis() - t0) / 1000} s" +
            (if (c.contentLengthLong > 0) ", ${c.contentLengthLong / 1000} kB" else ""))
        if (code !in 200..299) {
            throw HttpException(code, "HTTP $code bei ${c.url.host}")
        }
        var input = c.inputStream
        if ("gzip".equals(c.contentEncoding, ignoreCase = true)) {
            input = java.util.zip.GZIPInputStream(input)
        }
        val gz = "gzip".equals(c.contentEncoding, ignoreCase = true)
        val total = if (gz) -1L else c.contentLengthLong
        val out = ByteArrayOutputStream()
        val buf = ByteArray(65536)
        var sum = 0L
        var lastReport = 0L
        input.use { ins ->
            while (true) {
                if (abort) throw AbortException()
                val n = ins.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                sum += n
                if (onBytes != null && sum - lastReport > 100_000) {
                    lastReport = sum
                    onBytes(sum, total)
                }
            }
        }
        onBytes?.invoke(sum, total)
        log("✓ ${sum / 1000} kB empfangen in ${(System.currentTimeMillis() - t0) / 1000} s")
        return out.toString("UTF-8")
    }

    /** Overpass-Abfrage mit Ausweich-Servern. */
    /** Index des zuletzt funktionierenden Overpass-Servers (wird zuerst gefragt). */
    @Volatile private var goodServer = 0
    private val servers = listOf(
        "https://overpass-api.de/api/interpreter",
        "https://maps.mail.ru/osm/tools/overpass/api/interpreter",
        "https://overpass.private.coffee/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter"
    )

    fun overpass(
        query: String, timeoutMs: Int = 120000, onBytes: Progress? = null,
        logFn: ((String) -> Unit)? = null
    ): String {
        var last: Exception? = null
        val start = goodServer
        for (k in servers.indices) {
            val idx = (start + k) % servers.size
            val s = servers[idx]
            if (abort) throw AbortException()
            val host = java.net.URL(s).host
            val t0 = System.currentTimeMillis()
            try {
                logFn?.invoke("  → $host")
                val r = postForm(s, mapOf("data" to query), timeoutMs, onBytes)
                goodServer = idx
                logFn?.invoke("  ✓ $host: ${r.length / 1000} kB in ${(System.currentTimeMillis() - t0) / 1000} s")
                return r
            } catch (e: AbortException) {
                throw e
            } catch (e: Exception) {
                val msg = "✗ $host: ${e.message ?: e.javaClass.simpleName} (${(System.currentTimeMillis() - t0) / 1000} s)"
                log(msg)
                logFn?.invoke("  $msg")
                last = e
            }
        }
        throw last ?: Exception("Overpass nicht erreichbar")
    }
}
