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
class RoadInfo(private val cacheDir: java.io.File) {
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

    // ---------- Kacheln (ca. 2,2 × 2,1 km), werden 30 Tage auf dem Handy gespeichert ----------
    private val tiles = LinkedHashMap<Long, List<Way>>(16, 0.75f, true)
    private val failedAt = HashMap<Long, Long>()

    private fun key(la: Int, lo: Int) = (la.toLong() shl 32) or (lo.toLong() and 0xffffffffL)
    private fun tla(lat: Double) = Math.floor(lat / TILE_LAT).toInt()
    private fun tlo(lon: Double) = Math.floor(lon / TILE_LON).toInt()
    private fun file(la: Int, lo: Int) = java.io.File(cacheDir, "roads/${la}_$lo.json")

    /** Benötigte Kacheln: aktuelle, die in Fahrtrichtung voraus und Nachbarn am Rand. */
    private fun needed(lat: Double, lon: Double, heading: Double): List<Pair<Int, Int>> {
        val out = LinkedHashSet<Pair<Int, Int>>()
        out.add(Pair(tla(lat), tlo(lon)))
        if (!heading.isNaN()) {
            for (dist in listOf(0.006, 0.012)) {
                val la = lat + dist * cos(Math.toRadians(heading))
                val lo = lon + dist * sin(Math.toRadians(heading)) / cos(Math.toRadians(lat))
                out.add(Pair(tla(la), tlo(lo)))
            }
        }
        val m = 0.004
        for (dla in listOf(-m, 0.0, m)) for (dlo in listOf(-m, 0.0, m)) {
            out.add(Pair(tla(lat + dla), tlo(lon + dlo / cos(Math.toRadians(lat)))))
        }
        return out.toList()
    }

    fun update(lat: Double, lon: Double, heading: Double) {
        if (fetching) return
        val now = System.currentTimeMillis()
        val need = needed(lat, lon, heading)
        val missing = need.filter { !tiles.containsKey(key(it.first, it.second)) }
            .filter { now - (failedAt[key(it.first, it.second)] ?: 0L) > 20000 }
        if (missing.isEmpty()) return
        val (la, lo) = missing.first()
        val k = key(la, lo)
        fetching = true
        if (ways.isEmpty()) { state = "loading"; stateText = "Lade Straßendaten …" }
        exec.execute {
            val t0 = System.currentTimeMillis()
            try {
                val f = file(la, lo)
                var w: List<Way>? = null
                if (f.exists() && now - f.lastModified() < 30L * 86400000) {
                    try {
                        w = fromCache(f.readText())
                        log("Kachel $la/$lo aus Speicher: ${w.size} Straßen")
                    } catch (_: Exception) {
                    }
                }
                if (w == null) {
                    val s = la * TILE_LAT
                    val wq = lo * TILE_LON
                    val q = """
                        [out:json][timeout:25];
                        way["highway"~"^(motorway|motorway_link|trunk|trunk_link|primary|primary_link|secondary|secondary_link|tertiary|tertiary_link|unclassified|residential|living_street)$"]($s,$wq,${s + TILE_LAT},${wq + TILE_LON});
                        out tags geom;
                    """.trimIndent()
                    log("Lade Kachel $la/$lo …")
                    val o = JSONObject(Http.overpass(q, 25000, logFn = { log(it) }))
                    w = parse(o)
                    try {
                        f.parentFile?.mkdirs()
                        f.writeText(toCache(w))
                    } catch (_: Exception) {
                    }
                    val withLimit = w.count { it.fwd != 0 && !it.est }
                    log("✓ ${w.size} Straßen, $withLimit mit Tempolimit (${(System.currentTimeMillis() - t0) / 1000} s)")
                }
                synchronized(tiles) {
                    tiles[k] = w
                    while (tiles.size > 16) tiles.remove(tiles.keys.first())
                    ways = tiles.values.flatten()
                }
                failedAt.remove(k)
                state = "ok"
                stateText = "${ways.size} Straßen geladen"
            } catch (e: Exception) {
                failedAt[k] = System.currentTimeMillis()
                log("✗ Kachel $la/$lo: ${e.message ?: e.javaClass.simpleName} – neuer Versuch in 20 s")
                if (ways.isEmpty()) {
                    state = "error"
                    stateText = "Straßendaten nicht erreichbar – neuer Versuch in 20 s"
                }
            } finally {
                fetching = false
            }
        }
    }

    private fun toCache(ws: List<Way>): String {
        val a = org.json.JSONArray()
        for (w in ws) {
            val la = org.json.JSONArray(); val lo = org.json.JSONArray()
            for (i in w.lat.indices) { la.put(w.lat[i]); lo.put(w.lon[i]) }
            a.put(org.json.JSONArray().put(la).put(lo).put(w.fwd).put(w.bwd).put(w.name).put(w.ref)
                .put(w.highway).put(w.oneway).put(w.est).put(w.raw))
        }
        return a.toString()
    }

    private fun fromCache(t: String): List<Way> {
        val a = org.json.JSONArray(t)
        val out = ArrayList<Way>(a.length())
        for (i in 0 until a.length()) {
            val x = a.getJSONArray(i)
            val la = x.getJSONArray(0); val lo = x.getJSONArray(1)
            out.add(Way(
                DoubleArray(la.length()) { la.getDouble(it) }, DoubleArray(lo.length()) { lo.getDouble(it) },
                x.getInt(2), x.getInt(3), x.getString(4), x.getString(5), x.getString(6), x.getInt(7),
                x.getBoolean(8), x.getString(9)
            ))
        }
        return out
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
        private const val TILE_LAT = 0.02
        private const val TILE_LON = 0.03
    }
}
