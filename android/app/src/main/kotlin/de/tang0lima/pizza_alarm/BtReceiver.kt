package de.tang0lima.pizza_alarm

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/** Startet/stoppt den Fahrmodus, wenn sich das gewählte Bluetooth-Gerät (z. B. das Auto) verbindet. */
class BtReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val s = Settings.load(ctx)
        if (!s.btAutostart || s.btAddress.isEmpty()) return
        val dev: BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
        val addr = (try { dev?.address } catch (_: SecurityException) { null }) ?: return
        if (!addr.equals(s.btAddress, ignoreCase = true)) return
        when (intent.action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                // Erst das Overlay zeigen: mit sichtbarem Overlay darf die App
                // den Dienst auch aus dem Hintergrund starten.
                if (DriveService.running) return
                if (s.overlay) Overlay.show(ctx)
                val pending = goAsync()
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    try {
                        DriveService.start(ctx.applicationContext, byBt = true)
                    } catch (e: Exception) {
                        Overlay.hide()
                    } finally {
                        pending.finish()
                    }
                }, 600)
            }
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                if (s.btAutostop && DriveService.startedByBt) DriveService.stop(ctx)
            }
        }
    }
}
