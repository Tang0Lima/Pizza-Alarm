package de.tang0lima.pizza_alarm

import android.content.Context
import org.json.JSONObject

/**
 * Alle Einstellungen als ein JSON-Objekt. Die Flutter-Oberfläche liest/schreibt
 * dasselbe JSON, der Dienst liest es bei jeder Änderung neu.
 */
class Settings(private val o: JSONObject) {

    fun json(): JSONObject = o

    private fun b(k: String) = o.optBoolean(k, DEFAULTS.optBoolean(k))
    private fun d(k: String) = o.optDouble(k, DEFAULTS.optDouble(k))
    private fun i(k: String) = o.optInt(k, DEFAULTS.optInt(k))
    private fun s(k: String) = o.optString(k, DEFAULTS.optString(k))

    // Warnzeitpunkt
    val warnMode get() = s("warnMode")              // "time" | "distance"
    val warnSeconds get() = d("warnSeconds")
    val warnDistance get() = d("warnDistance")
    val warnMinDistance get() = d("warnMinDistance")
    val warnMaxDistance get() = d("warnMaxDistance")
    val stages get() = i("stages")                  // 1..3
    val escalate get() = b("escalate")
    val repeatEverySec get() = i("repeatEverySec")  // 0 = aus
    val onlyIfTooFast get() = b("onlyIfTooFast")
    val tolerance get() = d("tolerance")
    val directionFilter get() = b("directionFilter")

    // Ton
    val tone get() = s("tone")
    val toneHint get() = s("toneHint")
    val toneTraffic get() = s("toneTraffic")
    val volume get() = d("volume")
    val output get() = s("output")                  // "auto" | "phone"
    val tts get() = b("tts")
    val vibrate get() = b("vibrate")
    val gpsSound get() = b("gpsSound")

    // Tempo
    val overspeedWarn get() = b("overspeedWarn")
    val overspeedTolerance get() = d("overspeedTolerance")
    val showLimit get() = b("showLimit")

    // Arten
    val warnFixed get() = b("warnFixed")
    val warnRedlight get() = b("warnRedlight")
    val warnSection get() = b("warnSection")
    val warnHotspot get() = b("warnHotspot")
    val warnAnnounced get() = b("warnAnnounced")
    val warnDanger get() = b("warnDanger")
    val warnReports get() = b("warnReports")
    val warnTraffic get() = b("warnTraffic")
    val trafficDistanceKm get() = d("trafficDistanceKm")
    val tomtomKey get() = s("tomtomKey").trim()

    // Länder
    fun cameraWarnAllowed(country: String?): Boolean {
        val c = o.optJSONObject("countries") ?: DEFAULTS.getJSONObject("countries")
        val key = when (country) {
            null, "" -> "DE" // unbekannt → streng behandeln
            "DE", "AT", "CH", "IT" -> country
            else -> "OTHER"
        }
        return c.optBoolean(key, DEFAULTS.getJSONObject("countries").optBoolean(key))
    }

    fun dataCountries(): List<String> {
        val a = o.optJSONArray("dataCountries") ?: DEFAULTS.getJSONArray("dataCountries")
        return (0 until a.length()).map { a.getString(it) }
    }

    // Bluetooth / Overlay
    val btAutostart get() = b("btAutostart")
    val btAddress get() = s("btAddress")
    val btAutostop get() = b("btAutostop")
    val overlay get() = b("overlay")
    val overlayScale get() = d("overlayScale")

    // Hotspot-Daten aus dem Repo
    val hotspotUrl get() = s("hotspotUrl").trimEnd('/')
    val githubToken get() = s("githubToken").trim()

    companion object {
        private const val PREFS = "pizza"
        private const val KEY = "settings"

        val DEFAULTS: JSONObject = JSONObject(
            """
            {
              "warnMode": "time", "warnSeconds": 25, "warnDistance": 600,
              "warnMinDistance": 300, "warnMaxDistance": 1500,
              "stages": 3, "escalate": true, "repeatEverySec": 0,
              "onlyIfTooFast": false, "tolerance": 3, "directionFilter": true,
              "tone": "doppelpiep", "toneHint": "sanft", "toneTraffic": "gong",
              "volume": 0.8, "output": "auto", "tts": false, "vibrate": false, "gpsSound": false,
              "overspeedWarn": true, "overspeedTolerance": 5, "showLimit": true,
              "warnFixed": true, "warnRedlight": true, "warnSection": true,
              "warnHotspot": true, "warnAnnounced": true, "warnDanger": false,
              "warnReports": true, "warnTraffic": true, "trafficDistanceKm": 3,
              "tomtomKey": "",
              "countries": {"DE": false, "AT": true, "CH": false, "IT": true, "OTHER": true},
              "dataCountries": ["DE", "AT"],
              "btAutostart": false, "btAddress": "", "btName": "", "btAutostop": true,
              "startMinimized": true,
              "overlay": true, "overlayScale": 1.0,
              "hotspotUrl": "https://raw.githubusercontent.com/Tang0Lima/Pizza-Alarm/main/data",
              "githubToken": ""
            }
            """.trimIndent()
        )

        fun load(ctx: Context): Settings {
            val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
            val o = try {
                if (raw != null) JSONObject(raw) else JSONObject()
            } catch (e: Exception) {
                JSONObject()
            }
            // fehlende Schlüssel mit Standardwerten auffüllen
            val it = DEFAULTS.keys()
            while (it.hasNext()) {
                val k = it.next()
                if (!o.has(k)) o.put(k, DEFAULTS.get(k))
            }
            return Settings(o)
        }

        fun save(ctx: Context, json: String) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, json).apply()
        }

        fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }
}
