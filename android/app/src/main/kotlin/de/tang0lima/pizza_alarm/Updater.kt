package de.tang0lima.pizza_alarm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Lädt die Datenbanken (Blitzer, Hotspots, Gefahrenstellen) mit Fortschritt
 * in Benachrichtigung und App.
 */
object Updater {
    private const val CHANNEL = "update"
    const val NOTIF_ID = 43
    private val exec = Executors.newSingleThreadExecutor()

    @Volatile var running = false
        private set
    @Volatile var progress: JSONObject = JSONObject().put("running", false)
        private set

    private var lastNotify = 0L
    private var startTime = 0L
    private val logLines = ArrayList<String>()

    @Synchronized
    fun log(msg: String) {
        val sec = (System.currentTimeMillis() - startTime) / 1000
        logLines.add(String.format(Locale.GERMANY, "%3d:%02d  %s", sec / 60, sec % 60, msg))
        if (logLines.size > 300) logLines.removeAt(0)
    }

    @Synchronized
    fun logJson(): org.json.JSONArray = org.json.JSONArray(logLines)

    fun cancel() {
        if (running) {
            Http.abort = true
            log("Abbruch angefordert …")
        }
    }

    private val names = mapOf(
        "DE" to "Deutschland", "AT" to "Österreich", "CH" to "Schweiz", "IT" to "Italien",
        "CZ" to "Tschechien", "PL" to "Polen", "NL" to "Niederlande", "BE" to "Belgien",
        "LU" to "Luxemburg", "DK" to "Dänemark", "FR" to "Frankreich"
    )

    private fun channel(ctx: Context) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Datenbank-Download", NotificationManager.IMPORTANCE_LOW))
    }

    fun notification(ctx: Context, title: String, text: String, max: Int, cur: Int, indet: Boolean, ongoing: Boolean): Notification {
        channel(ctx)
        val open = PendingIntent.getActivity(
            ctx, 2, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(if (ongoing) android.R.drawable.stat_sys_download else android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setContentIntent(open)
        if (ongoing) b.setProgress(max, cur, indet)
        return b.build()
    }

    /**
     * what: "all", "cameras" oder "hotspots". Läuft asynchron; doppelte Aufrufe werden ignoriert.
     * onDone wird im Hintergrund-Thread aufgerufen.
     */
    fun start(ctx: Context, what: String, onDone: (() -> Unit)? = null): Boolean {
        if (running) return false
        running = true
        Http.abort = false
        synchronized(this) { logLines.clear() }
        startTime = System.currentTimeMillis()
        progress = JSONObject().put("running", true).put("fraction", 0.0).put("text", "Startet …")
            .put("start", startTime).put("log", logJson())
        val app = ctx.applicationContext
        exec.execute {
            try {
                Http.logger = { log(it) }
                log("Download gestartet ($what)")
                run(app, what)
            } finally {
                Http.logger = null
                Http.abort = false
                running = false
                onDone?.invoke()
            }
        }
        return true
    }

    private fun run(ctx: Context, what: String) {
        val s = Settings.load(ctx)
        val countries = if (what == "hotspots") emptyList() else s.dataCountries()
        val withHot = what != "cameras"
        val steps = countries.size + (if (withHot) 2 else 0)
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        var step = 0
        var label = ""
        val summary = ArrayList<String>()
        var error = ""

        fun publish(bytes: Long, total: Long, force: Boolean = false) {
            val part = if (total > 0) (bytes.toDouble() / total).coerceIn(0.0, 1.0) else -1.0
            val frac = if (part >= 0) (step + part) / steps else step.toDouble() / steps
            val mb = String.format(Locale.GERMANY, "%.1f MB", bytes / 1_000_000.0)
            progress = JSONObject()
                .put("running", true).put("step", step + 1).put("steps", steps)
                .put("label", label).put("bytes", bytes).put("total", total)
                .put("fraction", frac).put("stepIndeterminate", part < 0)
                .put("text", if (bytes > 0) "$label · $mb" else label)
                .put("elapsed", (System.currentTimeMillis() - startTime) / 1000)
                .put("start", startTime)
                .put("log", logJson())
            val now = System.currentTimeMillis()
            if (force || now - lastNotify > 700) {
                lastNotify = now
                nm.notify(
                    NOTIF_ID,
                    notification(
                        ctx, "Datenbank wird geladen (${step + 1}/$steps)",
                        if (bytes > 0) "$label · $mb" else label,
                        1000, (frac * 1000).toInt(), false, true
                    )
                )
            }
        }

        try {
            if (countries.isNotEmpty()) {
                val n = DataStore.updateCameras(ctx, countries,
                    onStep = { i, cc ->
                        step = i
                        label = "Blitzer ${names[cc] ?: cc}"
                        log("— Schritt ${i + 1}/$steps: $label")
                        publish(0, -1, true)
                    },
                    onBytes = { b, t -> publish(b, t) },
                    log = { log(it); publish(0, -1) })
                summary.add("$n Blitzer")
            }
            if (withHot) {
                val base = countries.size
                val err = DataStore.updateHotspots(ctx, s,
                    onStep = { i, k ->
                        step = base + i
                        label = if (k == "hotspots") "Bekannte Messstellen" else "Gefahrenstellen"
                        log("— Schritt ${step + 1}/$steps: $label")
                        publish(0, -1, true)
                    },
                    onBytes = { b, t -> publish(b, t) })
                if (err.isNotEmpty()) { error = err; log("Fehler: $err") }
                summary.add("${DataStore.hotspots.size} Messstellen")
                summary.add("${DataStore.dangers.size} Gefahrenstellen")
            }
        } catch (e: Exception) {
            error = e.message ?: e.toString()
            log("Fehler: $error")
        }
        log(if (error.isEmpty()) "Fertig: ${summary.joinToString(", ")}" else "Beendet mit Fehler")

        val text = if (error.isEmpty()) summary.joinToString(" · ") else "Fehler: $error"
        progress = JSONObject().put("running", false).put("done", true)
            .put("error", error).put("text", text).put("time", System.currentTimeMillis())
            .put("elapsed", (System.currentTimeMillis() - startTime) / 1000)
            .put("log", logJson())
        nm.cancel(NOTIF_ID)
        nm.notify(
            NOTIF_ID + 1,
            notification(ctx, if (error.isEmpty()) "Datenbank aktuell" else "Download fehlgeschlagen", text, 0, 0, false, false)
        )
    }
}

/** Hält den Download als Vordergrunddienst am Leben, auch wenn die App geschlossen wird. */
class UpdateService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val what = intent?.getStringExtra("what") ?: "all"
        val n = Updater.notification(this, "Datenbank wird geladen", "Startet …", 1000, 0, true, true)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(Updater.NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(Updater.NOTIF_ID, n)
        }
        val started = Updater.start(this, what) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        if (!started) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    companion object {
        fun start(ctx: Context, what: String) {
            if (Updater.running) return
            ctx.startForegroundService(Intent(ctx, UpdateService::class.java).putExtra("what", what))
        }
    }
}
