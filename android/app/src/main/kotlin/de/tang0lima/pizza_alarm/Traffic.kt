package de.tang0lima.pizza_alarm

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.cos

/** Verkehrsmeldung mit Linie oder Punkt (Koordinaten in Fahrtrichtung). */
data class TrafficEvent(
    val id: String,
    val title: String,
    val kind: String,          // "Stau", "Unfall", "Sperrung", "Baustelle", "Gefahr"
    val lat: DoubleArray,
    val lon: DoubleArray,
    val directed: Boolean,     // Koordinatenfolge entspricht der Fahrtrichtung
)

/**
 * Holt Verkehrsmeldungen:
 *  - Autobahn GmbH (kostenlos, nur deutsche Autobahnen)
 *  - optional TomTom (eigener kostenloser API-Schlüssel, alle Straßen, auch Österreich)
 */
class Traffic {
    private val exec = Executors.newSingleThreadExecutor()
    private val autobahn = ConcurrentHashMap<String, Pair<Long, List<TrafficEvent>>>()
    @Volatile private var tomtom: List<TrafficEvent> = emptyList()
    private var tomtomTime = 0L
    private var tomtomLat = 0.0
    private var tomtomLon = 0.0
    @Volatile private var busy = false

    fun events(): List<TrafficEvent> {
        val l = ArrayList<TrafficEvent>()
        for ((_, v) in autobahn) l.addAll(v.second)
        l.addAll(tomtom)
        return l
    }

    /** Autobahn-Nummer aus OSM-ref, z. B. "A 8" → "A8". */
    private fun autobahnId(ref: String): String? {
        val m = Regex("\\bA\\s?(\\d{1,3})\\b").find(ref) ?: return null
        return "A" + m.groupValues[1]
    }

    fun update(lat: Double, lon: Double, ref: String, country: String?, s: Settings) {
        if (!s.warnTraffic || busy) return
        val now = System.currentTimeMillis()
        val aid = if (country == null || country == "DE") autobahnId(ref) else null
        val needA = aid != null && (autobahn[aid]?.first ?: 0L) < now - 180000
        val key = s.tomtomKey
        val needT = key.isNotEmpty() && (now - tomtomTime > 180000 ||
            Geo.dist(lat, lon, tomtomLat, tomtomLon) > 8000)
        if (!needA && !needT) return
        busy = true
        exec.execute {
            try {
                if (needA && aid != null) {
                    val l = ArrayList<TrafficEvent>()
                    for (svc in listOf("warning", "closure")) {
                        try {
                            val o = JSONObject(Http.get("https://verkehr.autobahn.de/o/autobahn/$aid/services/$svc"))
                            val arr = o.optJSONArray(svc) ?: continue
                            for (i in 0 until arr.length()) parseAutobahn(arr.getJSONObject(i), svc)?.let { l.add(it) }
                        } catch (_: Exception) {
                        }
                    }
                    autobahn[aid] = Pair(System.currentTimeMillis(), l)
                    // alte Autobahnen vergessen
                    autobahn.entries.removeIf { it.value.first < System.currentTimeMillis() - 1800000 }
                }
                if (needT) {
                    tomtomTime = System.currentTimeMillis()
                    tomtomLat = lat; tomtomLon = lon
                    tomtom = fetchTomTom(lat, lon, key)
                }
            } catch (_: Exception) {
            } finally {
                busy = false
            }
        }
    }

    private fun parseAutobahn(o: JSONObject, svc: String): TrafficEvent? {
        val id = o.optString("identifier", o.optString("title") + o.optString("subtitle"))
        val la = ArrayList<Double>()
        val lo = ArrayList<Double>()
        val geom = o.optJSONObject("geometry")
        val coords = geom?.optJSONArray("coordinates")
        if (coords != null && geom.optString("type") == "LineString") {
            for (i in 0 until coords.length()) {
                val c = coords.getJSONArray(i)
                lo.add(c.getDouble(0)); la.add(c.getDouble(1))
            }
        }
        if (la.isEmpty()) {
            val c = o.optJSONObject("coordinate") ?: return null
            val lat = c.optString("lat").toDoubleOrNull() ?: return null
            val lon = c.optString("long").toDoubleOrNull() ?: return null
            la.add(lat); lo.add(lon)
        }
        val type = o.optString("abnormalTrafficType")
        val kind = when {
            svc == "closure" -> "Sperrung"
            type.contains("STATIONARY") || type.contains("QUEUING") || type.contains("SLOW") -> "Stau"
            o.optString("title").contains("Unfall", true) -> "Unfall"
            else -> "Verkehrsmeldung"
        }
        val sub = o.optString("subtitle")
        val delay = o.optString("delayTimeValue")
        var title = if (sub.isNotEmpty()) sub else o.optString("title")
        if (delay.isNotEmpty() && delay != "0") title += " (+$delay min)"
        return TrafficEvent("ab:$id", "$kind: $title", kind, la.toDoubleArray(), lo.toDoubleArray(), la.size > 1)
    }

    private fun fetchTomTom(lat: Double, lon: Double, key: String): List<TrafficEvent> {
        val dLat = 0.09
        val dLon = 0.09 / cos(Math.toRadians(lat))
        val bbox = "${lon - dLon},${lat - dLat},${lon + dLon},${lat + dLat}"
        val fields = "{incidents{type,geometry{type,coordinates},properties{id,iconCategory,magnitudeOfDelay,events{description},from,to,delay}}}"
        val url = "https://api.tomtom.com/traffic/services/5/incidentDetails?key=" +
            URLEncoder.encode(key, "UTF-8") + "&bbox=" + bbox +
            "&fields=" + URLEncoder.encode(fields, "UTF-8") +
            "&language=de-DE&timeValidityFilter=present"
        val o = JSONObject(Http.get(url))
        val arr = o.optJSONArray("incidents") ?: JSONArray()
        val out = ArrayList<TrafficEvent>()
        for (i in 0 until arr.length()) {
            val inc = arr.getJSONObject(i)
            val p = inc.optJSONObject("properties") ?: continue
            val cat = p.optInt("iconCategory")
            val kind = when (cat) {
                6 -> "Stau"
                1 -> "Unfall"
                7, 8 -> "Sperrung"
                9 -> "Baustelle"
                2, 3, 4, 5, 10, 11, 14 -> "Gefahr"
                else -> continue
            }
            // kleine Verzögerungen bei Stau ignorieren
            if (cat == 6 && p.optInt("magnitudeOfDelay") < 2) continue
            val g = inc.optJSONObject("geometry") ?: continue
            val c = g.optJSONArray("coordinates") ?: continue
            val la = ArrayList<Double>()
            val lo = ArrayList<Double>()
            if (g.optString("type") == "Point") {
                lo.add(c.getDouble(0)); la.add(c.getDouble(1))
            } else {
                for (k in 0 until c.length()) {
                    val pt = c.getJSONArray(k)
                    lo.add(pt.getDouble(0)); la.add(pt.getDouble(1))
                }
            }
            if (la.isEmpty()) continue
            val ev = p.optJSONArray("events")
            val desc = if (ev != null && ev.length() > 0) ev.getJSONObject(0).optString("description") else kind
            val from = p.optString("from")
            val title = if (from.isNotEmpty()) "$desc – $from" else desc
            out.add(TrafficEvent("tt:" + p.optString("id", i.toString()), "$kind: $title", kind,
                la.toDoubleArray(), lo.toDoubleArray(), la.size > 1))
        }
        return out
    }

    /**
     * Nächste Meldung voraus: Entfernung in m, sonst null.
     * Bei Linien wird geprüft, ob die Meldung in unserer Fahrtrichtung liegt.
     */
    fun aheadDistance(e: TrafficEvent, lat: Double, lon: Double, heading: Double, maxM: Double): Double? {
        var best: Double? = null
        for (k in e.lat.indices) {
            val d = Geo.dist(lat, lon, e.lat[k], e.lon[k])
            if (d > maxM) continue
            val brg = Geo.bearing(lat, lon, e.lat[k], e.lon[k])
            val tol = if (d < 500) 50.0 else 30.0
            if (Geo.angleDiff(brg, heading) > tol) continue
            if (e.directed) {
                val k2 = if (k < e.lat.size - 1) k + 1 else k - 1
                var sb = Geo.bearing(e.lat[k], e.lon[k], e.lat[k2], e.lon[k2])
                if (k2 < k) sb = (sb + 180) % 360
                if (Geo.angleDiff(sb, heading) > 70) continue
            }
            if (best == null || d < best) best = d
        }
        return best
    }
}
