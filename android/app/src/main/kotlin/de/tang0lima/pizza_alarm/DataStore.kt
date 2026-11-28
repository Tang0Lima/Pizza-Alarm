package de.tang0lima.pizza_alarm

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.floor

/** Ein Warnpunkt (Blitzer, Hotspot, Gefahrenstelle, eigene Meldung). */
data class Poi(
    val id: String,
    val lat: Double,
    val lon: Double,
    val type: Int,
    val limit: Int = 0,          // 0 = unbekannt
    val dir: Double = Double.NaN, // überwachte Fahrtrichtung, NaN = unbekannt/beide
    val country: String = "",
    val name: String = "",       // Straßenname (Hotspots)
    val ref: String = "",        // Straßennummer (Hotspots)
    val town: String = "",
    val count: Int = 1,
    val last: String = "",
    val until: String = "",      // angekündigt bis (yyyy-MM-dd)
    val approx: Boolean = false, // Position nur Ortsmitte
) {
    companion object {
        const val FIXED = 0
        const val REDLIGHT = 1
        const val SECTION = 2
        const val HOTSPOT = 3
        const val ANNOUNCED = 4
        const val DANGER = 5
        const val REPORT = 6

        fun typeName(t: Int) = when (t) {
            FIXED -> "Blitzer"
            REDLIGHT -> "Rotlichtblitzer"
            SECTION -> "Abschnittskontrolle"
            HOTSPOT -> "Bekannte Messstelle"
            ANNOUNCED -> "Angekündigte Kontrolle"
            DANGER -> "Gefahrenstelle"
            REPORT -> "Eigene Meldung"
            else -> "Hinweis"
        }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("lat", lat).put("lon", lon).put("type", type)
        .put("limit", limit).put("dir", if (dir.isNaN()) -1.0 else dir)
        .put("country", country).put("name", name).put("ref", ref)
        .put("town", town).put("count", count).put("last", last).put("until", until)
        .put("approx", approx)
}

/** Räumlicher Index (Raster 0,05°). */
class Grid {
    private val cells = HashMap<Long, MutableList<Poi>>()
    var size = 0
        private set

    private fun key(la: Int, lo: Int) = (la.toLong() shl 32) or (lo.toLong() and 0xffffffffL)
    private fun cell(v: Double) = floor(v / 0.05).toInt()

    fun add(p: Poi) {
        cells.getOrPut(key(cell(p.lat), cell(p.lon))) { ArrayList() }.add(p)
        size++
    }

    fun near(lat: Double, lon: Double, radiusM: Double): List<Poi> {
        val r = (radiusM / 5000.0).toInt() + 1
        val cla = cell(lat)
        val clo = cell(lon)
        val out = ArrayList<Poi>()
        for (a in -r..r) for (b in -r..r) {
            val l = cells[key(cla + a, clo + b)] ?: continue
            for (p in l) if (Geo.dist(lat, lon, p.lat, p.lon) <= radiusM) out.add(p)
        }
        return out
    }

    fun inBox(s: Double, w: Double, n: Double, e: Double, max: Int): List<Poi> {
        val out = ArrayList<Poi>()
        for (la in cell(s)..cell(n)) for (lo in cell(w)..cell(e)) {
            val l = cells[key(la, lo)] ?: continue
            for (p in l) {
                if (p.lat in s..n && p.lon in w..e) {
                    out.add(p)
                    if (out.size >= max) return out
                }
            }
        }
        return out
    }
}

object DataStore {
    @Volatile private var loaded = false
    var cameras = Grid()
        private set
    var hotspots = Grid()
        private set
    var dangers = Grid()
        private set
    var reports = Grid()
        private set
    private val reportList = ArrayList<Poi>()

    private fun dir(ctx: Context) = ctx.filesDir
    private fun camFile(ctx: Context) = File(dir(ctx), "cameras.json")
    private fun hotFile(ctx: Context) = File(dir(ctx), "hotspots.json")
    private fun dangerFile(ctx: Context) = File(dir(ctx), "gefahrenstellen.json")
    private fun reportFile(ctx: Context) = File(dir(ctx), "reports.json")

    @Synchronized
    fun ensure(ctx: Context) {
        if (loaded) return
        reload(ctx)
    }

    @Synchronized
    fun reload(ctx: Context) {
        cameras = loadCameras(ctx)
        hotspots = loadHotspots(ctx)
        dangers = loadDangers(ctx)
        loadReports(ctx)
        loaded = true
    }

    // ---------------- Info ----------------

    fun info(ctx: Context): JSONObject {
        ensure(ctx)
        val p = Settings.prefs(ctx)
        return JSONObject()
            .put("cameras", cameras.size)
            .put("camerasUpdated", p.getLong("camUpdated", 0))
            .put("camerasCountries", p.getString("camCountries", ""))
            .put("hotspots", hotspots.size)
            .put("dangers", dangers.size)
            .put("hotspotsUpdated", p.getLong("hotUpdated", 0))
            .put("hotspotsGenerated", p.getString("hotGenerated", ""))
            .put("hotspotsError", p.getString("hotError", ""))
            .put("reports", reportList.size)
    }

    // ---------------- Blitzer aus OpenStreetMap ----------------

    /** Lädt alle Blitzer der gewählten Länder neu. Läuft im Hintergrund-Thread. */
    fun updateCameras(
        ctx: Context, countries: List<String>,
        onStep: (Int, String) -> Unit = { _, _ -> }, onBytes: Progress? = null,
        log: (String) -> Unit = {}
    ): Int {
        val s = Settings.load(ctx)
        val all = JSONArray()
        for ((idx, cc) in countries.withIndex()) {
            onStep(idx, cc)
            var got: JSONArray? = null
            // 1. vorbereitete Datei aus dem Repo (schnell, mit Fortschritt)
            try {
                log("Lade vorbereitete Datei cameras_$cc.json")
                val headers = HashMap<String, String>()
                if (s.githubToken.isNotEmpty()) headers["Authorization"] = "token " + s.githubToken
                val txt = Http.get(s.hotspotUrl + "/cameras_$cc.json", headers, 60000, onBytes)
                val a = JSONObject(txt).getJSONArray("items")
                log("Datei vom ${JSONObject(txt).optString("generated")}: ${a.length()} Einträge")
                if (a.length() > 0) got = a
            } catch (e: Http.AbortException) {
                throw e
            } catch (e: Exception) {
                log("Keine vorbereitete Datei (${e.message}) – frage OpenStreetMap direkt")
            }
            // 2. Ausweichweg: Overpass direkt
            if (got == null) {
                val q = """
                    [out:json][timeout:240];
                    area["ISO3166-1"="$cc"][admin_level=2]->.a;
                    node["highway"="speed_camera"](area.a);
                    out body;
                    rel["type"="enforcement"](area.a);
                    out body;
                    node(r);
                    out skel;
                """.trimIndent()
                log("Overpass-Abfrage für $cc (Server kann mehrere Minuten rechnen) …")
                val txt = Http.overpass(q, 300000, onBytes)
                log("Verarbeite Antwort …")
                val pois = parseOverpass(JSONObject(txt), cc)
                val a = JSONArray()
                for (p in pois) a.put(
                    JSONArray().put(p.id).put(p.lat).put(p.lon).put(p.type).put(p.limit)
                        .put(if (p.dir.isNaN()) -1.0 else p.dir).put(p.country)
                )
                got = a
            }
            val res: JSONArray = got ?: JSONArray()
            log("$cc: ${res.length()} Blitzer")
            for (i in 0 until res.length()) all.put(res.get(i))
        }
        if (all.length() == 0) throw Exception("Keine Blitzer erhalten")
        val o = JSONObject().put("items", all)
        camFile(ctx).writeText(o.toString())
        Settings.prefs(ctx).edit()
            .putLong("camUpdated", System.currentTimeMillis())
            .putString("camCountries", countries.joinToString(","))
            .apply()
        synchronized(this) { cameras = loadCameras(ctx) }
        log("Gespeichert: ${all.length()} Blitzer")
        return all.length()
    }

    private fun parseLimit(v: String?): Int {
        if (v == null) return 0
        val m = Regex("^\\s*(\\d{1,3})").find(v) ?: return when (v.lowercase()) {
            "de:urban", "at:urban", "ch:urban", "it:urban" -> 50
            "de:rural", "at:rural" -> 100
            else -> 0
        }
        val n = m.groupValues[1].toInt()
        return if (v.contains("mph")) (n * 1.609).toInt() else n
    }

    private fun parseOverpass(o: JSONObject, cc: String): List<Poi> {
        val els = o.getJSONArray("elements")
        val nodes = HashMap<Long, JSONObject>()
        val rels = ArrayList<JSONObject>()
        for (i in 0 until els.length()) {
            val e = els.getJSONObject(i)
            when (e.optString("type")) {
                "node" -> {
                    val id = e.getLong("id")
                    // Knoten können doppelt kommen (body + skel) – Tags behalten
                    val old = nodes[id]
                    if (old == null || (!old.has("tags") && e.has("tags"))) nodes[id] = e
                }
                "relation" -> rels.add(e)
            }
        }
        val out = ArrayList<Poi>()
        val usedNodes = HashSet<Long>()
        for (r in rels) {
            val tags = r.optJSONObject("tags") ?: continue
            val enf = tags.optString("enforcement")
            val type = when (enf) {
                "maxspeed" -> Poi.FIXED
                "traffic_signals" -> Poi.REDLIGHT
                "average_speed" -> Poi.SECTION
                else -> continue
            }
            var device: JSONObject? = null
            var from: JSONObject? = null
            var to: JSONObject? = null
            val mem = r.optJSONArray("members") ?: continue
            for (j in 0 until mem.length()) {
                val m = mem.getJSONObject(j)
                if (m.optString("type") != "node") continue
                val n = nodes[m.getLong("ref")] ?: continue
                when (m.optString("role")) {
                    "device" -> if (device == null) device = n
                    "from" -> if (from == null) from = n
                    "to" -> if (to == null) to = n
                }
            }
            // Bei Abschnittskontrolle wird am Beginn gewarnt
            val pos = (if (type == Poi.SECTION) from ?: device else device ?: from) ?: continue
            var dir = Double.NaN
            val a = from
            val b = to ?: device
            if (a != null && b != null && a.getLong("id") != b.getLong("id")) {
                dir = Geo.bearing(a.getDouble("lat"), a.getDouble("lon"), b.getDouble("lat"), b.getDouble("lon"))
            } else if (device != null && to != null && device.getLong("id") != to.getLong("id")) {
                dir = Geo.bearing(device.getDouble("lat"), device.getDouble("lon"), to.getDouble("lat"), to.getDouble("lon"))
            }
            var limit = parseLimit(tags.optString("maxspeed", null))
            if (limit == 0 && device != null) {
                limit = parseLimit(device.optJSONObject("tags")?.optString("maxspeed", null))
            }
            device?.let { usedNodes.add(it.getLong("id")) }
            out.add(
                Poi(
                    "r" + r.getLong("id"), pos.getDouble("lat"), pos.getDouble("lon"),
                    type, limit, dir, cc
                )
            )
        }
        for ((id, n) in nodes) {
            val t = n.optJSONObject("tags") ?: continue
            if (t.optString("highway") != "speed_camera") continue
            if (id in usedNodes) continue
            out.add(
                Poi(
                    "n$id", n.getDouble("lat"), n.getDouble("lon"),
                    Poi.FIXED, parseLimit(t.optString("maxspeed", null)), Double.NaN, cc
                )
            )
        }
        return out
    }

    private fun loadCameras(ctx: Context): Grid {
        val g = Grid()
        val f = camFile(ctx)
        if (!f.exists()) return g
        try {
            val a = JSONObject(f.readText()).getJSONArray("items")
            for (i in 0 until a.length()) {
                val x = a.getJSONArray(i)
                val d = x.optDouble(5, -1.0)
                g.add(
                    Poi(
                        x.getString(0), x.getDouble(1), x.getDouble(2), x.getInt(3), x.optInt(4),
                        if (d < 0) Double.NaN else d, x.optString(6)
                    )
                )
            }
        } catch (_: Exception) {
        }
        return g
    }

    // ---------------- Hotspots / Gefahrenstellen aus dem Repo ----------------

    fun updateHotspots(
        ctx: Context, s: Settings,
        onStep: (Int, String) -> Unit = { _, _ -> }, onBytes: Progress? = null
    ): String {
        val headers = HashMap<String, String>()
        if (s.githubToken.isNotEmpty()) headers["Authorization"] = "token " + s.githubToken
        val p = Settings.prefs(ctx).edit()
        return try {
            onStep(0, "hotspots")
            val h = Http.get(s.hotspotUrl + "/hotspots.json", headers, 60000, onBytes)
            JSONObject(h) // prüfen
            hotFile(ctx).writeText(h)
            try {
                onStep(1, "dangers")
                val d = Http.get(s.hotspotUrl + "/gefahrenstellen.json", headers, 90000, onBytes)
                JSONObject(d)
                dangerFile(ctx).writeText(d)
            } catch (_: Exception) {
            }
            p.putLong("hotUpdated", System.currentTimeMillis())
            p.putString("hotGenerated", JSONObject(h).optString("generated"))
            p.putString("hotError", "")
            p.apply()
            synchronized(this) {
                hotspots = loadHotspots(ctx)
                dangers = loadDangers(ctx)
            }
            ""
        } catch (e: Exception) {
            val msg = if (e is Http.HttpException && e.code == 404)
                "Hotspot-Daten nicht gefunden (Repo privat? Dann GitHub-Token eintragen)"
            else e.message ?: e.toString()
            p.putString("hotError", msg).apply()
            msg
        }
    }

    private fun loadHotspots(ctx: Context): Grid {
        val g = Grid()
        val f = hotFile(ctx)
        if (!f.exists()) return g
        try {
            val a = JSONObject(f.readText()).getJSONArray("items")
            for (i in 0 until a.length()) {
                val x = a.getJSONObject(i)
                val type = if (x.optString("type") == "angekuendigt") Poi.ANNOUNCED else Poi.HOTSPOT
                g.add(
                    Poi(
                        "h$i", x.getDouble("lat"), x.getDouble("lon"), type, x.optInt("limit"),
                        Double.NaN, "DE", x.optString("name"), x.optString("ref"),
                        x.optString("town"), x.optInt("count", 1), x.optString("last"),
                        x.optString("until"), x.optString("prec") == "town"
                    )
                )
            }
        } catch (_: Exception) {
        }
        return g
    }

    private fun loadDangers(ctx: Context): Grid {
        val g = Grid()
        val f = dangerFile(ctx)
        if (!f.exists()) return g
        try {
            val a = JSONObject(f.readText()).getJSONArray("items")
            for (i in 0 until a.length()) {
                val x = a.getJSONArray(i)
                g.add(Poi("d$i", x.getDouble(0), x.getDouble(1), Poi.DANGER, count = x.optInt(2, 1)))
            }
        } catch (_: Exception) {
        }
        return g
    }

    // ---------------- Eigene Meldungen ----------------

    private fun loadReports(ctx: Context) {
        reportList.clear()
        val g = Grid()
        val f = reportFile(ctx)
        if (f.exists()) try {
            val a = JSONArray(f.readText())
            for (i in 0 until a.length()) {
                val x = a.getJSONObject(i)
                val d = x.optDouble("dir", -1.0)
                val p = Poi(
                    x.getString("id"), x.getDouble("lat"), x.getDouble("lon"), Poi.REPORT,
                    0, if (d < 0) Double.NaN else d, last = x.optString("last"),
                    count = x.optInt("count", 1)
                )
                reportList.add(p)
                g.add(p)
            }
        } catch (_: Exception) {
        }
        reports = g
    }

    private fun saveReports(ctx: Context) {
        val a = JSONArray()
        for (p in reportList) a.put(
            JSONObject().put("id", p.id).put("lat", p.lat).put("lon", p.lon)
                .put("dir", if (p.dir.isNaN()) -1.0 else p.dir).put("last", p.last).put("count", p.count)
        )
        reportFile(ctx).writeText(a.toString())
        val g = Grid()
        reportList.forEach { g.add(it) }
        reports = g
    }

    @Synchronized
    fun addReport(ctx: Context, lat: Double, lon: Double, dir: Double): Boolean {
        ensure(ctx)
        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.GERMANY).format(java.util.Date())
        // gleiche Stelle (< 150 m) → Zähler erhöhen
        val idx = reportList.indexOfFirst { Geo.dist(lat, lon, it.lat, it.lon) < 150 }
        if (idx >= 0) {
            val o = reportList[idx]
            reportList[idx] = o.copy(count = o.count + 1, last = today)
        } else {
            reportList.add(Poi("u" + System.currentTimeMillis(), lat, lon, Poi.REPORT, 0, dir, last = today))
        }
        saveReports(ctx)
        return idx < 0
    }

    @Synchronized
    fun deleteReport(ctx: Context, id: String) {
        ensure(ctx)
        reportList.removeAll { it.id == id }
        saveReports(ctx)
    }

    fun reportsJson(ctx: Context): JSONArray {
        ensure(ctx)
        val a = JSONArray()
        reportList.forEach { a.put(it.toJson()) }
        return a
    }

    // ---------------- Abfragen für die Oberfläche ----------------

    fun inBox(ctx: Context, s: Double, w: Double, n: Double, e: Double, layers: Set<String>, max: Int): JSONArray {
        ensure(ctx)
        val a = JSONArray()
        var left = max
        fun add(g: Grid) {
            if (left <= 0) return
            val l = g.inBox(s, w, n, e, left)
            l.forEach { a.put(it.toJson()) }
            left -= l.size
        }
        if ("cameras" in layers) add(cameras)
        if ("reports" in layers) add(reports)
        if ("hotspots" in layers) add(hotspots)
        if ("dangers" in layers) add(dangers)
        return a
    }
}
