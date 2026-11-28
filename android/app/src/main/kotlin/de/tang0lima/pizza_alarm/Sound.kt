package de.tang0lima.pizza_alarm

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/**
 * Erzeugt die Warntöne synthetisch (keine Audiodateien nötig) und spielt sie
 * nacheinander ab. Optional mit Sprachansage.
 */
object Sound {
    private const val RATE = 44100
    private val exec = Executors.newSingleThreadExecutor()
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false

    /** Tonabschnitt: Frequenz von f1 nach f2, Länge, Pause danach, Klang. */
    private data class Seg(val f1: Double, val f2: Double, val ms: Int, val gap: Int, val shape: Int)

    private const val SINE = 0
    private const val BUZZ = 1   // Rechteck-ähnlich (Oberwellen)
    private const val BELL = 2   // abklingend

    val TONES = linkedMapOf(
        "piep" to "Piep",
        "doppelpiep" to "Doppelpiep",
        "dreiklang" to "Dreiklang",
        "radar" to "Radarwarner klassisch",
        "sonar" to "Sonar",
        "gong" to "Gong",
        "sirene" to "Sirene",
        "sanft" to "Sanft"
    )

    private fun pattern(name: String): List<Seg> = when (name) {
        "piep" -> listOf(Seg(1000.0, 1000.0, 150, 80, SINE))
        "dreiklang" -> listOf(
            Seg(784.0, 784.0, 120, 30, SINE), Seg(988.0, 988.0, 120, 30, SINE),
            Seg(1175.0, 1175.0, 200, 80, SINE)
        )
        "radar" -> listOf(
            Seg(2000.0, 2000.0, 60, 45, BUZZ), Seg(2000.0, 2000.0, 60, 45, BUZZ),
            Seg(2000.0, 2000.0, 60, 120, BUZZ)
        )
        "sonar" -> listOf(Seg(1400.0, 1400.0, 900, 100, BELL))
        "gong" -> listOf(Seg(880.0, 880.0, 450, 0, BELL), Seg(660.0, 660.0, 800, 100, BELL))
        "sirene" -> listOf(Seg(650.0, 1300.0, 380, 0, SINE), Seg(1300.0, 650.0, 380, 80, SINE))
        "sanft" -> listOf(Seg(523.0, 523.0, 200, 60, SINE), Seg(659.0, 659.0, 280, 80, SINE))
        else -> listOf(Seg(1250.0, 1250.0, 110, 70, SINE), Seg(1250.0, 1250.0, 110, 120, SINE))
    }

    /** Stufe 1 = normal, 2 = dringlicher, 3 = sehr dringlich. */
    private fun synth(name: String, stage: Int): ShortArray {
        val base = pattern(name)
        val pitch = when (stage) { 2 -> 1.12; 3 -> 1.26; else -> 1.0 }
        val reps = when (stage) { 2 -> 2; 3 -> 3; else -> 1 }
        val gapScale = when (stage) { 3 -> 0.5; else -> 1.0 }
        val segs = ArrayList<Seg>()
        repeat(reps) { segs.addAll(base) }
        var total = 0
        for (s in segs) total += s.ms * RATE / 1000 + (s.gap * gapScale).toInt() * RATE / 1000
        val buf = ShortArray(total)
        var pos = 0
        for (s in segs) {
            val n = s.ms * RATE / 1000
            var phase = 0.0
            val fade = min(n / 4, RATE * 6 / 1000)
            for (i in 0 until n) {
                val t = i.toDouble() / n
                val f = (s.f1 + (s.f2 - s.f1) * t) * pitch
                phase += 2 * PI * f / RATE
                var v = when (s.shape) {
                    BUZZ -> 0.75 * sin(phase) + 0.2 * sin(3 * phase) + 0.08 * sin(5 * phase)
                    BELL -> (0.8 * sin(phase) + 0.2 * sin(2.01 * phase)) * exp(-3.5 * t)
                    else -> sin(phase)
                }
                val env = when {
                    i < fade -> i.toDouble() / fade
                    i > n - fade && s.shape != BELL -> (n - i).toDouble() / fade
                    else -> 1.0
                }
                v *= env * 0.9
                buf[pos + i] = (v * Short.MAX_VALUE).toInt().toShort()
            }
            pos += n + (s.gap * gapScale).toInt() * RATE / 1000
        }
        return buf
    }

    private fun attrs() = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    private fun speaker(ctx: Context): AudioDeviceInfo? {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
    }

    private fun <T> withFocus(ctx: Context, block: () -> T): T {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attrs()).build()
        am.requestAudioFocus(req)
        try {
            return block()
        } finally {
            am.abandonAudioFocusRequest(req)
        }
    }

    /** Ton (und optional Sprache) in die Warteschlange stellen. */
    fun play(ctx: Context, tone: String, stage: Int, speech: String?, s: Settings) {
        val app = ctx.applicationContext
        val volume = s.volume.toFloat().coerceIn(0f, 1f)
        val phone = s.output == "phone"
        val vibrate = s.vibrate
        if (speech != null && s.tts) initTts(app)
        exec.execute {
            try {
                withFocus(app) {
                    if (tone != "none") playPcm(app, synth(tone, stage), volume, phone)
                    if (speech != null && s.tts) speak(app, speech, volume, phone)
                }
                if (vibrate) vibrate(app, stage)
            } catch (_: Exception) {
            }
        }
    }

    private fun playPcm(ctx: Context, pcm: ShortArray, volume: Float, phone: Boolean) {
        val fmt = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val track = AudioTrack.Builder()
            .setAudioAttributes(attrs())
            .setAudioFormat(fmt)
            .setBufferSizeInBytes(pcm.size * 2)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        try {
            if (phone) speaker(ctx)?.let { track.setPreferredDevice(it) }
            track.write(pcm, 0, pcm.size)
            track.setVolume(volume)
            track.play()
            Thread.sleep(pcm.size * 1000L / RATE + 60)
            track.stop()
        } finally {
            track.release()
        }
    }

    private fun vibrate(ctx: Context, stage: Int) {
        val v = ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
        val ms = when (stage) { 3 -> 500L; 2 -> 300L; else -> 150L }
        v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    // ---------------- Sprachansage ----------------

    fun initTts(ctx: Context) {
        if (tts != null) return
        tts = TextToSpeech(ctx.applicationContext) { st ->
            if (st == TextToSpeech.SUCCESS) {
                tts?.language = Locale.GERMANY
                tts?.setAudioAttributes(attrs())
                ttsReady = true
            }
        }
    }

    private fun speak(ctx: Context, text: String, volume: Float, phone: Boolean) {
        // kurz auf Initialisierung warten
        var wait = 0
        while (!ttsReady && wait < 30) { Thread.sleep(100); wait++ }
        val t = tts ?: return
        if (!ttsReady) return
        val latch = CountDownLatch(1)
        val id = "u" + System.nanoTime()
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { latch.countDown() }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { latch.countDown() }
        })
        if (!phone) {
            val p = android.os.Bundle()
            p.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume)
            t.speak(text, TextToSpeech.QUEUE_FLUSH, p, id)
            latch.await(8, TimeUnit.SECONDS)
            return
        }
        // Für Ausgabe über den Handy-Lautsprecher: erst in Datei, dann gezielt abspielen
        val f = File(ctx.cacheDir, "tts.wav")
        t.synthesizeToFile(text, android.os.Bundle(), f, id)
        latch.await(8, TimeUnit.SECONDS)
        if (!f.exists()) return
        val mp = MediaPlayer()
        try {
            mp.setAudioAttributes(attrs())
            mp.setDataSource(f.absolutePath)
            mp.prepare()
            if (Build.VERSION.SDK_INT >= 28) speaker(ctx)?.let { mp.setPreferredDevice(it) }
            mp.setVolume(volume, volume)
            val done = CountDownLatch(1)
            mp.setOnCompletionListener { done.countDown() }
            mp.start()
            done.await(10, TimeUnit.SECONDS)
        } finally {
            mp.release()
        }
    }
}
