package de.tang0lima.pizza_alarm

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Vordergrund-Dienst: GPS, Warnlogik, Overlay, Benachrichtigung.
 */
class DriveService : Service(), LocationListener {

    companion object {
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val ACTION_RELOAD = "reload"
        const val EXTRA_BT = "bt"
        private const val CHANNEL = "drive"
        private const val NOTIF_ID = 42

        @Volatile var running = false
        @Volatile var startedByBt = false
        @Volatile var status: JSONObject = JSONObject().put("running", false)

        fun start(ctx: Context, byBt: Boolean = false) {
            val i = Intent(ctx, DriveService::class.java).setAction(ACTION_START).putExtra(EXTRA_BT, byBt)
            ctx.startForegroundService(i)
        }

        fun stop(ctx: Context) {
            if (!running) return
            ctx.startService(Intent(ctx, DriveService::class.java).setAction(ACTION_STOP))
        }

        fun reload(ctx: Context) {
            if (!running) return
            ctx.startService(Intent(ctx, DriveService::class.java).setAction(ACTION_RELOAD))
        }
    }

    private lateinit var s: Settings
    private val main = Handler(Looper.getMainLooper())
    private val bg = Executors.newSingleThreadExecutor()
    private val road by lazy { RoadInfo(filesDir) }
    private val traffic = Traffic()
    private var lm: LocationManager? = null

    // Fahrzustand
    private var lastLoc: Location? = null
    private var heading = Double.NaN
    private var speedKmh = -1
    private var limit = 0
    private var roadName = ""
    private var roadRef = ""
    private var country: String? = null
    private var lastCountryCheck = 0L
    private var lastFix = 0L
    private var lastNotif = 0L
    @Volatile private var geoName = ""
    private var limitEst = false
    private var gpsLostAnnounced = false

    // Warnzustand
    private class WarnState(var stage: Int = 0, var lastPlay: Long = 0, var minDist: Double = Double.MAX_VALUE)
    private val warnStates = HashMap<String, WarnState>()
    private val passed = HashMap<String, Long>()
    private val hinted = HashMap<String, Long>()
    private var overSince = 0L
    private var lastOverWarn = 0L
    private var active: Poi? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        s = Settings.load(this)
        DataStore.ensure(this)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                shutdown()
                return START_NOT_STICKY
            }
            ACTION_RELOAD -> {
                s = Settings.load(this)
                if (s.overlay) Overlay.show(this) else Overlay.hide()
                return START_STICKY
            }
        }
        if (intent?.getBooleanExtra(EXTRA_BT, false) == true) startedByBt = true
        else if (!running) startedByBt = false
        goForeground()
        if (!running) begin()
        return START_STICKY
    }

    private fun goForeground() {
        val n = buildNotification("Startet …")
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    @SuppressLint("MissingPermission")
    private fun begin() {
        running = true
        s = Settings.load(this)
        if (s.overlay) Overlay.show(this)
        Overlay.onReport = { report() }
        lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        try {
            lm?.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper())
        } catch (e: Exception) {
            toast("Kein GPS-Zugriff: Standortberechtigung prüfen")
        }
        publish()
        main.postDelayed(watchdog, 3000)
        autoUpdateData()
    }

    private fun shutdown() {
        running = false
        startedByBt = false
        try { lm?.removeUpdates(this) } catch (_: Exception) {}
        main.removeCallbacks(watchdog)
        Overlay.hide()
        Overlay.onReport = null
        status = JSONObject().put("running", false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (running) {
            running = false
            try { lm?.removeUpdates(this) } catch (_: Exception) {}
            Overlay.hide()
            status = JSONObject().put("running", false)
        }
        super.onDestroy()
    }

    /** Erkennt GPS-Verlust. */
    private val watchdog = object : Runnable {
        override fun run() {
            if (!running) return
            val lost = System.currentTimeMillis() - lastFix
            if (lost > 5000) {
                speedKmh = -1
                publish()
            }
            if (lost > 8000 && lastFix > 0 && !gpsLostAnnounced) {
                gpsLostAnnounced = true
                if (s.gpsSound) Sound.play(this@DriveService, "gong", 1, "GPS-Signal verloren", s)
            }
            main.postDelayed(this, 3000)
        }
    }

    private fun autoUpdateData() {
        val p = Settings.prefs(this)
        val now = System.currentTimeMillis()
        val camAge = now - p.getLong("camUpdated", 0)
        val hotAge = now - p.getLong("hotUpdated", 0)
        val camOld = camAge > 14L * 86400000 || DataStore.cameras.size == 0
        val hotOld = hotAge > 3L * 86400000
        val what = when {
            camOld && hotOld -> "all"
            camOld -> "cameras"
            hotOld -> "hotspots"
            else -> return
        }
        // läuft im Dienst-Prozess, Fortschritt als eigene Benachrichtigung
        Updater.start(this, what)
    }

    // ---------------- Standort ----------------

    override fun onLocationChanged(loc: Location) {
        val prev = lastLoc
        lastLoc = loc
        lastFix = System.currentTimeMillis()
        if (gpsLostAnnounced) {
            gpsLostAnnounced = false
            if (s.gpsSound) Sound.play(this, "dreiklang", 1, "GPS wieder da", s)
        }
        var v = if (loc.hasSpeed()) loc.speed * 3.6 else -1.0
        if (v < 0 && prev != null) {
            val dt = (loc.time - prev.time) / 1000.0
            if (dt > 0) v = loc.distanceTo(prev) / dt * 3.6
        }
        speedKmh = if (v >= 0) v.roundToInt() else -1
        if (loc.hasBearing() && v > 8) heading = loc.bearing.toDouble()
        else if (prev != null && v > 8 && loc.distanceTo(prev) > 8) {
            heading = Geo.bearing(prev.latitude, prev.longitude, loc.latitude, loc.longitude)
        }

        checkCountry(loc)
        road.country = country
        road.update(loc.latitude, loc.longitude, heading)
        val m = road.match(loc.latitude, loc.longitude, heading, loc.accuracy)
        if (m != null) {
            limit = m.limit; limitEst = m.est; roadName = m.name; roadRef = m.ref
            if (roadName.isEmpty() && roadRef.isEmpty()) roadName = geoName
        } else {
            roadName = geoName
        }
        traffic.update(loc.latitude, loc.longitude, roadRef, country, s)
        evaluate(loc)
        publish()
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {
        toast("GPS ist ausgeschaltet")
    }

    /**
     * Land (alle 2 min) und – solange OSM noch keine Straße liefert – Straßenname
     * über den Android-Geocoder (alle 15 s, schnell).
     */
    private fun checkCountry(loc: Location) {
        val now = System.currentTimeMillis()
        val needName = !road.hasData || (roadName.isEmpty() && roadRef.isEmpty())
        val interval = if (needName) 15000 else 120000
        if (now - lastCountryCheck < interval) return
        lastCountryCheck = now
        bg.execute {
            try {
                if (!Geocoder.isPresent()) return@execute
                @Suppress("DEPRECATION")
                val r = Geocoder(this, Locale.GERMANY).getFromLocation(loc.latitude, loc.longitude, 1)
                val a = r?.firstOrNull()
                val cc = a?.countryCode
                if (!cc.isNullOrEmpty()) country = cc.uppercase()
                geoName = a?.thoroughfare ?: ""
            } catch (_: Exception) {
            }
        }
    }

    // ---------------- Warnlogik ----------------

    private fun warnDistance(): Double {
        val v = max(speedKmh, 0) / 3.6
        return if (s.warnMode == "distance") s.warnDistance
        else (v * s.warnSeconds).coerceIn(s.warnMinDistance, s.warnMaxDistance)
    }

    private fun typeEnabled(t: Int) = when (t) {
        Poi.FIXED -> s.warnFixed
        Poi.REDLIGHT -> s.warnRedlight
        Poi.SECTION -> s.warnSection
        Poi.REPORT -> s.warnReports
        else -> false
    }

    private fun norm(x: String) = x.lowercase(Locale.GERMANY)
        .replace("straße", "str").replace("strasse", "str").replace("str.", "str")
        .replace(" ", "").replace("-", "")

    private fun today() = SimpleDateFormat("yyyy-MM-dd", Locale.GERMANY).format(Date())

    private fun evaluate(loc: Location) {
        val now = System.currentTimeMillis()
        val lat = loc.latitude
        val lon = loc.longitude
        val moving = speedKmh >= 8 && !heading.isNaN()
        val allowed = s.cameraWarnAllowed(country)
        val wd = warnDistance()

        // alte Einträge aufräumen
        passed.entries.removeIf { now - it.value > 180000 }
        hinted.entries.removeIf { now - it.value > 1800000 }

        var best: Poi? = null
        var bestD = Double.MAX_VALUE
        if (moving && allowed) {
            val cands = ArrayList<Poi>()
            cands.addAll(DataStore.cameras.near(lat, lon, wd))
            if (s.warnReports) cands.addAll(DataStore.reports.near(lat, lon, wd))
            for (p in cands) {
                if (!typeEnabled(p.type)) continue
                if (passed.containsKey(p.id)) continue
                val d = Geo.dist(lat, lon, p.lat, p.lon)
                val diff = Geo.angleDiff(Geo.bearing(lat, lon, p.lat, p.lon), heading)
                val tol = when { d < 120 -> 75.0; d < 400 -> 40.0; else -> 25.0 }
                if (diff > tol) continue
                if (s.directionFilter && !p.dir.isNaN() && Geo.angleDiff(p.dir, heading) > 50) continue
                if (d < bestD) { bestD = d; best = p }
            }
        }

        // vorbeigefahren?
        val a = active
        if (a != null && a.id != best?.id) {
            val st = warnStates[a.id]
            if (st != null && st.minDist < 250) passed[a.id] = now
            warnStates.remove(a.id)
        }
        active = best

        if (best != null) {
            val st = warnStates.getOrPut(best.id) { WarnState() }
            st.minDist = min(st.minDist, bestD)
            val th = when (s.stages) {
                1 -> listOf(1.0)
                2 -> listOf(1.0, 0.4)
                else -> listOf(1.0, 0.5, 0.2)
            }
            var stage = 0
            for ((i, f) in th.withIndex()) {
                val lim = if (i == th.size - 1 && i > 0) max(wd * f, 120.0) else wd * f
                if (bestD <= lim) stage = i + 1
            }
            val refLimit = if (best.limit > 0) best.limit else if (limit > 0) limit else 0
            val tooFast = refLimit <= 0 || speedKmh > refLimit + s.tolerance
            val sound = !s.onlyIfTooFast || tooFast
            if (stage > st.stage) {
                st.stage = stage
                st.lastPlay = now
                if (sound) announce(best, bestD, stage, th.size)
            } else if (s.repeatEverySec > 0 && stage > 0 && now - st.lastPlay > s.repeatEverySec * 1000L) {
                st.lastPlay = now
                if (sound) announce(best, bestD, stage, th.size)
            }
        }

        // Bekannte / angekündigte Messstellen auf der aktuellen Straße
        if (allowed && moving && (s.warnHotspot || s.warnAnnounced) && (roadName.isNotEmpty() || roadRef.isNotEmpty())) {
            val td = today()
            for (h in DataStore.hotspots.near(lat, lon, 9000.0)) {
                if (hinted.containsKey(h.id)) continue
                if (!h.approx && Geo.dist(lat, lon, h.lat, h.lon) > 3500) continue
                if (h.type == Poi.ANNOUNCED && (!s.warnAnnounced || (h.until.isNotEmpty() && h.until < td))) continue
                if (h.type == Poi.HOTSPOT && !s.warnHotspot) continue
                val same = (h.ref.isNotEmpty() && roadRef.isNotEmpty() && norm(roadRef).contains(norm(h.ref))) ||
                    (h.name.isNotEmpty() && roadName.isNotEmpty() && norm(roadName) == norm(h.name))
                if (!same) continue
                hinted[h.id] = now
                val what = if (h.type == Poi.ANNOUNCED) "Angekündigte Kontrolle" else "Bekannte Messstelle"
                val where = if (h.name.isNotEmpty()) h.name else h.ref
                hintText = "$what: $where" + if (h.count > 1) " (${h.count}×)" else ""
                hintUntil = now + 20000
                Sound.play(this, s.toneHint, 1, "$what auf dieser Straße", s)
                break
            }
        }

        // Gefahrenstellen (Unfallhäufung)
        if (allowed && moving && s.warnDanger) {
            for (g in DataStore.dangers.near(lat, lon, min(wd, 600.0))) {
                if (hinted.containsKey(g.id)) continue
                val diff = Geo.angleDiff(Geo.bearing(lat, lon, g.lat, g.lon), heading)
                if (diff > 25) continue
                hinted[g.id] = now
                hintText = "Gefahrenstelle (${g.count} Unfälle)"
                hintUntil = now + 15000
                Sound.play(this, s.toneHint, 1, "Gefahrenstelle", s)
                break
            }
        }

        // Verkehr
        trafficText = ""
        trafficDist = -1
        if (moving && s.warnTraffic) {
            val maxM = s.trafficDistanceKm * 1000
            var bt: TrafficEvent? = null
            var bd = Double.MAX_VALUE
            for (e in traffic.events()) {
                val d = traffic.aheadDistance(e, lat, lon, heading, maxM) ?: continue
                if (d < bd) { bd = d; bt = e }
            }
            if (bt != null) {
                trafficText = bt.title
                trafficDist = bd.toInt()
                if (!hinted.containsKey(bt.id)) {
                    hinted[bt.id] = now
                    val km = if (bd >= 1000) String.format(Locale.GERMANY, "%.0f Kilometern", bd / 1000) else "${(bd / 100).toInt() * 100} Metern"
                    Sound.play(this, s.toneTraffic, 1, "Achtung, ${bt.kind} in $km", s)
                }
            }
        }

        // Tempo zu hoch
        over = false
        if (s.showLimit && limit > 0 && limit != 7 && !limitEst && speedKmh > limit + s.overspeedTolerance) {
            over = true
            if (overSince == 0L) overSince = now
            if (s.overspeedWarn && now - overSince > 3000 && now - lastOverWarn > 30000) {
                lastOverWarn = now
                Sound.play(this, "piep", 2, "Zu schnell, erlaubt sind $limit", s)
            }
        } else {
            overSince = 0L
        }
    }

    private var hintText = ""
    private var hintUntil = 0L
    private var trafficText = ""
    private var trafficDist = -1
    private var over = false

    private fun announce(p: Poi, d: Double, stage: Int, stages: Int) {
        val intensity = if (s.escalate) stage.coerceIn(1, 3) else 1
        val tone = if (p.type == Poi.REPORT) s.toneHint else s.tone
        val what = when (p.type) {
            Poi.REDLIGHT -> "Rotlichtblitzer"
            Poi.SECTION -> "Abschnittskontrolle"
            Poi.REPORT -> "Gemeldete Messstelle"
            else -> "Blitzer"
        }
        val speech = if (stage == stages && stages > 1) "$what!" else {
            val m = ((d / 50).roundToInt() * 50)
            "$what in $m Metern" + if (p.limit > 0) ", Tempo ${p.limit}" else ""
        }
        Sound.play(this, tone, intensity, speech, s)
    }

    // ---------------- Meldung ----------------

    private fun report() {
        val l = lastLoc
        if (l == null) {
            toast("Keine GPS-Position")
            return
        }
        val isNew = DataStore.addReport(this, l.latitude, l.longitude, heading)
        Sound.play(this, "dreiklang", 1, null, s)
        toast(if (isNew) "Messstelle gespeichert" else "Messstelle erneut gemeldet")
    }

    // ---------------- Anzeige ----------------

    private fun publish() {
        val now = System.currentTimeMillis()
        val gps = now - lastFix < 5000
        val a = active
        var level = 0
        var title = ""
        var dist = -1
        var wl = 0
        val l = lastLoc
        if (a != null && l != null) {
            dist = Geo.dist(l.latitude, l.longitude, a.lat, a.lon).toInt()
            val stg = warnStates[a.id]?.stage ?: 0
            level = if (stg >= 3 || dist < 150) 3 else 2
            if (a.type == Poi.REPORT) level = 1
            title = Poi.typeName(a.type)
            wl = a.limit
        } else if (hintUntil > now) {
            level = 1; title = hintText
        } else if (trafficText.isNotEmpty()) {
            level = 4; title = trafficText; dist = trafficDist
        }
        Overlay.update(
            OverlayState(
                gps = gps, speed = if (gps) speedKmh else -1,
                limit = if (s.showLimit) limit else 0, limitEst = limitEst, over = over,
                warnLevel = level, warnTitle = title, warnDist = dist, warnLimit = wl
            )
        )
        val o = JSONObject()
            .put("running", true).put("gps", gps)
            .put("speed", if (gps) speedKmh else -1).put("limit", limit)
            .put("road", roadName).put("ref", roadRef).put("country", country ?: "")
            .put("warnAllowed", s.cameraWarnAllowed(country))
            .put("warnLevel", level).put("warnTitle", title).put("warnDist", dist)
            .put("overlay", Overlay.isShown()).put("bt", startedByBt)
            .put("heading", if (heading.isNaN()) -1.0 else heading)
            .put("roadState", road.state).put("roadText", road.stateText)
            .put("matchInfo", road.matchInfo).put("limitEst", limitEst)
            .put("roadLog", road.logJson())
            .put("overlayHidden", !Overlay.isShown())
        if (l != null) o.put("lat", l.latitude).put("lon", l.longitude).put("acc", l.accuracy.toDouble())
        status = o
        if (now - lastNotif > 10000) {
            lastNotif = now
            val txt = buildString {
                append(if (gps) "${max(speedKmh, 0)} km/h" else "Warte auf GPS …")
                if (limit > 0) append(" · erlaubt ${if (limit == 7) "Schritt" else limit.toString()}")
                if (roadName.isNotEmpty() || roadRef.isNotEmpty()) append(" · ${if (roadRef.isNotEmpty()) roadRef else roadName}")
            }
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_ID, buildNotification(txt))
        }
    }

    private fun createChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(CHANNEL, "Fahrmodus", NotificationManager.IMPORTANCE_LOW)
        ch.setShowBadge(false)
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, DriveService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("Pizza-Alarm aktiv")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Beenden", stop).build())
            .build()
    }

    private fun toast(t: String) {
        main.post { Toast.makeText(applicationContext, t, Toast.LENGTH_SHORT).show() }
    }
}
