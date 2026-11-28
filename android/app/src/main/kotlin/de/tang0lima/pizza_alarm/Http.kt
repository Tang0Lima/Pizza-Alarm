package de.tang0lima.pizza_alarm

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Fortschritt: gelesene Bytes, Gesamtgröße (-1 = unbekannt). */
typealias Progress = (Long, Long) -> Unit

object Http {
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
            c.connectTimeout = 15000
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
        val code = c.responseCode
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
        return out.toString("UTF-8")
    }

    /** Overpass-Abfrage mit Ausweich-Servern. */
    fun overpass(query: String, timeoutMs: Int = 120000, onBytes: Progress? = null): String {
        val servers = listOf(
            "https://overpass-api.de/api/interpreter",
            "https://overpass.kumi.systems/api/interpreter",
            "https://overpass.private.coffee/api/interpreter"
        )
        var last: Exception? = null
        for (s in servers) {
            try {
                return postForm(s, mapOf("data" to query), timeoutMs, onBytes)
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: Exception("Overpass nicht erreichbar")
    }
}
