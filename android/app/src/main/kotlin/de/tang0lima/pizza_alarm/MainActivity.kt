package de.tang0lima.pizza_alarm

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

class MainActivity : FlutterActivity() {
    private val bg = Executors.newCachedThreadPool()
    private val main = Handler(Looper.getMainLooper())

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "pizza/native").setMethodCallHandler { call, result ->
            try {
                when (call.method) {
                    "getSettings" -> result.success(Settings.load(this).json().toString())
                    "setSettings" -> {
                        Settings.save(this, call.arguments as String)
                        DriveService.reload(this)
                        result.success(true)
                    }
                    "start" -> {
                        if (!has(Manifest.permission.ACCESS_FINE_LOCATION)) {
                            result.error("perm", "Standortberechtigung fehlt", null)
                        } else {
                            DriveService.start(this)
                            result.success(true)
                        }
                    }
                    "stop" -> { DriveService.stop(this); result.success(true) }
                    "status" -> {
                        val st = if (DriveService.running) DriveService.status else idleStatus()
                        result.success(st.toString())
                    }
                    "dataInfo" -> result.success(DataStore.info(this).toString())
                    "updateCameras" -> runBg(result) {
                        val n = DataStore.updateCameras(this, Settings.load(this).dataCountries())
                        n
                    }
                    "updateHotspots" -> runBg(result) {
                        DataStore.updateHotspots(this, Settings.load(this))
                    }
                    "query" -> {
                        val a = call.arguments as Map<*, *>
                        @Suppress("UNCHECKED_CAST")
                        val layers = (a["layers"] as List<String>).toSet()
                        runBg(result) {
                            DataStore.inBox(
                                this,
                                (a["s"] as Number).toDouble(), (a["w"] as Number).toDouble(),
                                (a["n"] as Number).toDouble(), (a["e"] as Number).toDouble(),
                                layers, (a["max"] as Number).toInt()
                            ).toString()
                        }
                    }
                    "reports" -> result.success(DataStore.reportsJson(this).toString())
                    "deleteReport" -> {
                        DataStore.deleteReport(this, call.arguments as String)
                        result.success(true)
                    }
                    "addReport" -> {
                        val a = call.arguments as Map<*, *>
                        DataStore.addReport(this, (a["lat"] as Number).toDouble(), (a["lon"] as Number).toDouble(), Double.NaN)
                        result.success(true)
                    }
                    "bondedDevices" -> result.success(bonded().toString())
                    "tones" -> {
                        val o = JSONObject()
                        for ((k, v) in Sound.TONES) o.put(k, v)
                        result.success(o.toString())
                    }
                    "testTone" -> {
                        val a = call.arguments as Map<*, *>
                        val s = Settings.load(this)
                        val speech = a["speech"] as String?
                        Sound.play(this, a["tone"] as String, (a["stage"] as Number).toInt(), speech, s)
                        result.success(true)
                    }
                    "perms" -> result.success(perms().toString())
                    "requestPerm" -> { requestPerm(call.arguments as String); result.success(true) }
                    else -> result.notImplemented()
                }
            } catch (e: Exception) {
                result.error("err", e.message ?: e.toString(), null)
            }
        }
    }

    private fun runBg(result: MethodChannel.Result, block: () -> Any?) {
        bg.execute {
            try {
                val r = block()
                main.post { result.success(r) }
            } catch (e: Exception) {
                main.post { result.error("err", e.message ?: e.toString(), null) }
            }
        }
    }

    private fun has(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun idleStatus(): JSONObject {
        val o = JSONObject().put("running", false)
        if (!has(Manifest.permission.ACCESS_FINE_LOCATION) && !has(Manifest.permission.ACCESS_COARSE_LOCATION)) return o
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        var best: android.location.Location? = null
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
            try {
                val l = lm.getLastKnownLocation(p) ?: continue
                if (best == null || l.time > best.time) best = l
            } catch (_: Exception) {
            }
        }
        best?.let { o.put("lat", it.latitude).put("lon", it.longitude).put("acc", it.accuracy.toDouble()) }
        return o
    }

    @SuppressLint("MissingPermission")
    private fun bonded(): JSONArray {
        val a = JSONArray()
        if (Build.VERSION.SDK_INT >= 31 && !has(Manifest.permission.BLUETOOTH_CONNECT)) return a
        val bm = getSystemService(BLUETOOTH_SERVICE) as BluetoothManager
        val ad = bm.adapter ?: return a
        try {
            for (d in ad.bondedDevices) a.put(JSONObject().put("name", d.name ?: d.address).put("address", d.address))
        } catch (_: SecurityException) {
        }
        return a
    }

    private fun perms(): JSONObject {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        return JSONObject()
            .put("location", has(Manifest.permission.ACCESS_FINE_LOCATION))
            .put("background", Build.VERSION.SDK_INT < 29 || has(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
            .put("notifications", Build.VERSION.SDK_INT < 33 || has(Manifest.permission.POST_NOTIFICATIONS))
            .put("overlay", AndroidSettings.canDrawOverlays(this))
            .put("bluetooth", Build.VERSION.SDK_INT < 31 || has(Manifest.permission.BLUETOOTH_CONNECT))
            .put("battery", pm.isIgnoringBatteryOptimizations(packageName))
    }

    @SuppressLint("BatteryLife")
    private fun requestPerm(kind: String) {
        when (kind) {
            "location" -> requestPermissions(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 1
            )
            "background" -> if (Build.VERSION.SDK_INT >= 29) {
                requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 2)
            }
            "notifications" -> if (Build.VERSION.SDK_INT >= 33) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 3)
            }
            "bluetooth" -> if (Build.VERSION.SDK_INT >= 31) {
                requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 4)
            }
            "overlay" -> startActivity(
                Intent(AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            "battery" -> startActivity(
                Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
            )
            "app" -> startActivity(
                Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
        }
    }
}
