package de.tang0lima.pizza_alarm

import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Ermittelt Straße und erlaubte Geschwindigkeit aus OpenStreetMap.
 * Lädt dazu einen Kartenausschnitt (ca. 3 × 3 km, in Fahrtrichtung versetzt)
 * und ordnet die Position dem passenden Straßenabschnitt zu.
 */
class RoadInfo {
    data class Way(
        val lat: DoubleArray, val lon: DoubleArray,
        val fwd: Int, val bwd: Int,        // Limit vorwärts/rückwärts (0 unbekannt, -2 frei, 7 Schritt)
        val name: String, val ref: String, val highway: String, val oneway: Int,
        val est: Boolean = false,          // Limit nur geschätzt (keine Angabe in OSM)
        val raw: String = ""               // Original-Angabe aus OSM (für Protokoll)
    )

    data class Match(
        val limit: Int, val name: String, val ref: String, val highway: String,
        val est: Boolean = false, val raw: String = ""
    )

    // ---------- Protokoll ----------
    private val logLines = ArrayList<String>()
    private val fmt = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.GERMANY)

    @Synchronized
    fun log(msg: String) {
        logLines.add(fmt.format(java.util.Date()) + "  " + msg)
        if (logLines.size > 150) logLines.removeAt(0)
    }

    @Synchronized
    fun logJson() = org.json.JSONArray(logLines)

    /** Kurzbeschreibung des letzten Abgleichs (für die Anzeige). */
    @Volatile var matchInfo = ""
    private var lastInfoLogged = ""

    private val exec = Executors.newSingleThreadExecutor()
    @Volatile private var ways: List<Way> = emptyList()
    @Volatile private var box: DoubleArray? = null // s, w, n, e
    @Volatile private var fetching = false
    private var lastFetch = 0L
    private var lastError = 0L
    var country: String? = null
    /** Zustand für die Anzeige: "", "loading", "ok", "error" */
    @Volatile var state = ""
    @Volatile var stateText = ""
    val hasData get() = ways.isNotEmpty()

    private var current: Match? = null
    private var candidate: Match? = null
    private var candidateHits = 0

    fun update(lat: Double, lon: Double, heading: Double) {
        val b = box
        val now = System.currentTimeMillis()
        val inside = b != null &&
            lat > b[0] + MARGIN && lat < b[2] - MARGIN &&
            lon > b[1] + MARGIN / cos(Math.toRadians(lat)) && lon < b[3] - MARGIN / cos(Math.toRadians(lat))
        if (inside || fetching) return
        if (now - lastFetch < 8000) return
        if (now - lastError < 20000) return
        fetching = true
        lastFetch = now
        // Ausschnitt in Fahrtrichtung versetzen; beim allerersten Mal klein und schnell
        val first = ways.isEmpty()
        val off = if (heading.isNaN() || first) 0.0 else 0.006
        val h = if (heading.isNaN()) 0.0 else heading
        val cLat = lat + off * cos(Math.toRadians(h))
        val cLon = lon + off * sin(Math.toRadians(h)) / cos(Math.toRadians(lat))
        val hLat = if (first) 0.005 else 0.011
        val hLon = hLat / cos(Math.toRadians(lat))
        val nb = doubleArrayOf(cLat - hLat, cLon - hLon, cLat + hLat, cLon + hLon)
        state = "loading"
        stateText = "Lade Straßendaten …"
        exec.execute {
            val t0 = System.currentTimeMillis()
            try {
                val q = """
                    [out:json][timeout:15];
                    way["highway"~"^(motorway|motorway_link|trunk|trunk_link|primary|primary_link|secondary|secondary_link|tertiary|tertiary_link|unclassified|residential|living_street)$"](${nb[0]},${nb[1]},${nb[2]},${nb[3]});
                    out tags geom;
                """.trimIndent()
                log("Lade Straßen " + (if (first) "(Start, 1 km)" else "(2,4 km)") + " …")
                val o = JSONObject(Http.overpass(q, 15000))
                val w = parse(o)
                val withLimit = w.count { it.fwd != 0 && !it.est }
                log("✓ ${w.size} Straßen, davon $withLimit mit Tempolimit (${(System.currentTimeMillis() - t0) / 1000} s)")
                ways = w
                // kleiner Startausschnitt: bald durch größeren ersetzen
                box = if (first) doubleArrayOf(nb[0] + 0.004, nb[1] + 0.004, nb[2] - 0.004, nb[3] - 0.004) else nb
                state = "ok"
                stateText = "${w.size} Straßen geladen (${(System.currentTimeMillis() - t0) / 1000} s)"
            } catch (e: Exception) {
                lastError = System.currentTimeMillis()
                log("✗ Straßendaten: ${e.message ?: e.javaClass.simpleName} nach ${(System.currentTimeMillis() - t0) / 1000} s")
                state = "error"
                stateText = "Straßendaten nicht erreichbar (${e.message ?: "Fehler"}) – neuer Versuch in 20 s"
            } finally {
                fetching = false
            }
        }
    }

    private fun parse(o: JSONObject): List<Way> {
        val out = ArrayList<Way>()
        val els = o.getJSONArray("elements")
        for (i in 0 until els.length()) {
            val e = els.getJSONObject(i)
            val g = e.optJSONArray("geometry") ?: continue
            val t = e.optJSONObject("tags") ?: JSONObject()
            val n = g.length()
            if (n < 2) continue
            val la = DoubleArray(n)
            val lo = DoubleArray(n)
            for (k in 0 until n) {
                val p = g.getJSONObject(k)
                la[k] = p.getDouble("lat"); lo[k] = p.getDouble("lon")
            }
            val hw = t.optString("highway")
            var base = limitOf(t, "maxspeed", hw)
            var est = false
            // keine Angabe in OSM: Wohnstraßen in DE/AT sind fast immer innerorts → 50 (geschätzt)
            if (base == 0 && !t.has("maxspeed:forward") && !t.has("maxspeed:backward") &&
                hw == "residential" && (country == null || country == "DE" || country == "AT")
            ) {
                base = 50; est = true
            }
            val f = limitOf(t, "maxspeed:forward", hw).let { if (it == 0) base else it }
            val b = limitOf(t, "maxspeed:backward", hw).let { if (it == 0) base else it }
            val raw = listOf("maxspeed", "maxspeed:forward", "maxspeed:backward", "zone:maxspeed", "maxspeed:type", "source:maxspeed")
                .filter { t.has(it) }.joinToString(", ") { "$it=${t.optString(it)}" }
            val ow = when (t.optString("oneway")) {
                "yes", "true", "1" -> 1
                "-1", "reverse" -> -1
                else -> if (hw == "motorway" || hw == "motorway_link" || t.optString("junction") == "roundabout") 1 else 0
            }
            out.add(Way(la, lo, f, b, t.optString("name"), t.optString("ref"), hw, ow, est, raw))
        }
        return out
    }

    private fun limitOf(t: JSONObject, key: String, hw: String): Int {
        val v = t.optString(key, "").trim().lowercase()
        if (v.isNotEmpty()) return parse(v)
        if (key != "maxspeed") return 0
        // Ersatz: implizite Angaben
        for (k in listOf("maxspeed:type", "source:maxspeed", "zone:maxspeed", "zone:traffic")) {
            val z = t.optString(k, "").trim().lowercase()
            if (z.isNotEmpty()) {
                val p = parse(z)
                if (p != 0) return p
            }
        }
        if (hw == "living_street") return 7
        if (hw == "motorway") return when (country) {
            "AT" -> 130; "CH" -> 120; "IT" -> 130
            else -> -2
        }
        return 0
    }

    private fun parse(v: String): Int {
        Regex("(\\d{1,3})").find(v)?.let {
            val n = it.groupValues[1].toInt()
            return if (v.contains("mph")) (n * 1.609).toInt() else n
        }
        return when {
            v == "none" -> -2
            v == "walk" || v.endsWith("walk") || v.endsWith("living_street") -> 7
            v.endsWith(":urban") -> 50
            v.endsWith(":rural") -> if (v.startsWith("ch")) 80 else 100
            v.endsWith(":motorway") -> when {
                v.startsWith("de") -> -2
                v.startsWith("ch") -> 120
                else -> 130
            }
            v.endsWith(":trunk") || v.endsWith(":expressway") -> 100
            else -> 0
        }
    }

    /** Ordnet die Position einem Straßenabschnitt zu (mit etwas Glättung). */
    fun match(lat: Double, lon: Double, heading: Double, accuracy: Float): Match? {
        val ws = ways
        if (ws.isEmpty()) {
            matchInfo = if (state == "error") stateText else "Noch keine Straßendaten geladen"
            return current
        }
        var best: Match? = null
        var bestScore = Double.MAX_VALUE
        val maxDist = 18.0 + min(accuracy.toDouble(), 30.0)
        for (w in ws) {
            for (k in 0 until w.lat.size - 1) {
                // grobe Vorauswahl (Segment liegt komplett nördlich/südlich bzw. östlich/westlich)
                val a1 = w.lat[k]; val a2 = w.lat[k + 1]
                if ((a1 > lat + 0.002 && a2 > lat + 0.002) || (a1 < lat - 0.002 && a2 < lat - 0.002)) continue
                val o1 = w.lon[k]; val o2 = w.lon[k + 1]
                if ((o1 > lon + 0.003 && o2 > lon + 0.003) || (o1 < lon - 0.003 && o2 < lon - 0.003)) continue
                val (dist, _) = Geo.distToSegment(lat, lon, w.lat[k], w.lon[k], w.lat[k + 1], w.lon[k + 1])
                if (dist > maxDist) continue
                var score = dist
                var limit = w.fwd
                if (!heading.isNaN()) {
                    val sb = Geo.bearing(w.lat[k], w.lon[k], w.lat[k + 1], w.lon[k + 1])
                    val diff = Geo.angleDiff(heading, sb)
                    val forward = diff < 90
                    if (w.oneway == 1 && !forward) score += 40
                    if (w.oneway == -1 && forward) score += 40
                    limit = if (forward) w.fwd else w.bwd
                    score += min(diff, 180 - diff) * 0.6
                }
                if (score < bestScore) {
                    bestScore = score
                    best = Match(limit, w.name, w.ref, w.highway, w.est, w.raw)
                }
            }
        }
        if (best == null) {
            matchInfo = "Kein Straßenabschnitt im Umkreis von ${maxDist.toInt()} m (${ws.size} Straßen geladen)"
            if (matchInfo != lastInfoLogged) { log(matchInfo); lastInfoLogged = matchInfo }
            return current
        }
        val bm: Match = best
        matchInfo = buildString {
            append(if (bm.name.isNotEmpty()) bm.name else bm.ref.ifEmpty { "Straße ohne Namen" })
            append(" (${bm.highway})")
            when {
                bm.est -> append(" · keine Angabe in OSM, geschätzt ${bm.limit}")
                bm.limit == 0 -> append(" · keine Tempo-Angabe in OSM")
                else -> append(" · ${bm.raw}")
            }
        }
        if (matchInfo != lastInfoLogged) { log(matchInfo); lastInfoLogged = matchInfo }
        // Glättung: Wechsel erst nach zwei gleichen Treffern
        if (current == null || best == current) {
            current = best; candidate = null; candidateHits = 0
        } else if (best == candidate) {
            candidateHits++
            if (candidateHits >= 2) { current = best; candidate = null; candidateHits = 0 }
        } else {
            candidate = best; candidateHits = 1
        }
        return current
    }

    companion object {
        private const val MARGIN = 0.0035 // ca. 400 m
    }
}
