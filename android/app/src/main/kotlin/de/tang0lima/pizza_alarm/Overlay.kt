package de.tang0lima.pizza_alarm

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.provider.Settings as AndroidSettings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import kotlin.math.abs

/** Anzeigezustand für das schwebende Fenster. */
data class OverlayState(
    val gps: Boolean = false,
    val speed: Int = -1,          // km/h, -1 = unbekannt
    val limit: Int = 0,           // 0 = unbekannt, -2 = keine Begrenzung
    val limitEst: Boolean = false, // geschätzt
    val over: Boolean = false,
    val warnLevel: Int = 0,       // 0 nichts, 1 Hinweis, 2 Blitzer, 3 dringend, 4 Verkehr
    val warnTitle: String = "",
    val warnDist: Int = -1,
    val warnLimit: Int = 0,
    val muted: Boolean = false,   // Warnungen in diesem Land aus
)

object Overlay {
    private val main = Handler(Looper.getMainLooper())
    private var view: OverlayView? = null
    private var wm: WindowManager? = null
    private var params: WindowManager.LayoutParams? = null
    var onReport: (() -> Unit)? = null

    fun canShow(ctx: Context) = AndroidSettings.canDrawOverlays(ctx)

    fun isShown() = view != null

    fun show(ctx: Context) {
        val app = ctx.applicationContext
        if (!canShow(app)) return
        main.post {
            if (view != null) return@post
            val s = Settings.load(app)
            val w = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val v = OverlayView(app, s.overlayScale.toFloat().coerceIn(0.6f, 1.8f))
            val d = app.resources.displayMetrics.density
            val prefs = Settings.prefs(app)
            val p = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            )
            p.gravity = Gravity.TOP or Gravity.START
            p.x = prefs.getInt("ovX", (12 * d).toInt())
            p.y = prefs.getInt("ovY", (180 * d).toInt())
            v.attach(w, p)
            try {
                w.addView(v, p)
                view = v
                wm = w
                params = p
            } catch (_: Exception) {
            }
        }
    }

    fun hide() {
        main.post {
            val v = view ?: return@post
            try { wm?.removeView(v) } catch (_: Exception) {}
            view = null
        }
    }

    fun update(st: OverlayState) {
        main.post { view?.setState(st) }
    }

    @SuppressLint("ViewConstructor")
    private class OverlayView(ctx: Context, private val scale: Float) : View(ctx) {
        private val d = ctx.resources.displayMetrics.density * scale
        private var st = OverlayState()
        private var flashOn = true
        private val bg = Paint(Paint.ANTI_ALIAS_FLAG)
        private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val rect = RectF()
        private var wmRef: WindowManager? = null
        private var lp: WindowManager.LayoutParams? = null

        private val flasher = object : Runnable {
            override fun run() {
                flashOn = !flashOn
                invalidate()
                if (st.warnLevel in 2..3) postDelayed(this, if (st.warnLevel == 3) 250 else 500)
                else flashOn = true
            }
        }

        fun attach(w: WindowManager, p: WindowManager.LayoutParams) {
            wmRef = w; lp = p
        }

        fun setState(n: OverlayState) {
            val oldW = st.warnLevel != 0
            val wasFlash = st.warnLevel in 2..3
            st = n
            if (oldW != (n.warnLevel != 0)) requestLayout()
            if (n.warnLevel in 2..3 && !wasFlash) { removeCallbacks(flasher); post(flasher) }
            invalidate()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = (150 * d).toInt()
            val h = ((if (st.warnLevel != 0) 128 else 76) * d).toInt()
            setMeasuredDimension(w, h)
        }

        override fun onDraw(c: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val r = 16 * d
            // Hintergrund
            bg.color = Color.argb(225, 30, 30, 36)
            rect.set(2 * d, 2 * d, w - 2 * d, h - 2 * d)
            c.drawRoundRect(rect, r, r, bg)
            border.strokeWidth = 3 * d
            border.color = when {
                st.warnLevel in 2..3 && flashOn -> Color.rgb(229, 57, 53)
                st.warnLevel == 4 -> Color.rgb(142, 68, 173)
                st.warnLevel == 1 -> Color.rgb(255, 179, 0)
                st.gps -> Color.rgb(67, 160, 71)
                else -> Color.GRAY
            }
            c.drawRoundRect(rect, r, r, border)

            // Geschwindigkeit
            txt.typeface = Typeface.DEFAULT_BOLD
            txt.textAlign = Paint.Align.CENTER
            txt.color = if (st.over) Color.rgb(255, 82, 82) else Color.WHITE
            txt.textSize = 34 * d
            val sp = if (st.speed >= 0) st.speed.toString() else "–"
            c.drawText(sp, 48 * d, 46 * d, txt)
            txt.typeface = Typeface.DEFAULT
            txt.textSize = 11 * d
            txt.color = Color.LTGRAY
            c.drawText(if (st.gps) "km/h" else "kein GPS", 48 * d, 62 * d, txt)

            // Tempolimit-Schild
            drawSign(c, 116 * d, 38 * d, 24 * d, st.limit, st.limitEst)

            // Warnbereich
            if (st.warnLevel != 0) {
                val top = 76 * d
                bg.color = when (st.warnLevel) {
                    3 -> if (flashOn) Color.rgb(198, 40, 40) else Color.rgb(120, 20, 20)
                    2 -> if (flashOn) Color.rgb(211, 84, 0) else Color.rgb(140, 50, 0)
                    4 -> Color.rgb(106, 27, 154)
                    else -> Color.rgb(176, 120, 0)
                }
                rect.set(6 * d, top, w - 6 * d, h - 6 * d)
                c.drawRoundRect(rect, 10 * d, 10 * d, bg)
                txt.color = Color.WHITE
                txt.textAlign = Paint.Align.LEFT
                txt.typeface = Typeface.DEFAULT_BOLD
                txt.textSize = 13 * d
                var title = st.warnTitle
                if (st.muted) title += " (stumm)"
                c.drawText(ellipsize(title, w - 24 * d), 12 * d, top + 18 * d, txt)
                txt.textSize = 20 * d
                val dist = when {
                    st.warnDist < 0 -> ""
                    st.warnDist >= 1000 -> String.format(java.util.Locale.GERMANY, "%.1f km", st.warnDist / 1000.0)
                    else -> "${(st.warnDist / 10) * 10} m"
                }
                c.drawText(dist, 12 * d, top + 42 * d, txt)
                if (st.warnLimit > 0) drawSign(c, w - 28 * d, top + 26 * d, 16 * d, st.warnLimit)
            }
        }

        private fun ellipsize(s: String, max: Float): String {
            if (txt.measureText(s) <= max) return s
            var t = s
            while (t.length > 1 && txt.measureText("$t…") > max) t = t.dropLast(1)
            return "$t…"
        }

        private fun drawSign(c: Canvas, cx: Float, cy: Float, rad: Float, limit: Int, est: Boolean = false) {
            if (limit == 0) {
                border.strokeWidth = 2 * d
                border.color = Color.GRAY
                c.drawCircle(cx, cy, rad, border)
                txt.color = Color.GRAY
                txt.textAlign = Paint.Align.CENTER
                txt.typeface = Typeface.DEFAULT_BOLD
                txt.textSize = rad * 0.9f
                c.drawText("?", cx, cy + rad * 0.32f, txt)
                return
            }
            bg.color = Color.WHITE
            c.drawCircle(cx, cy, rad, bg)
            if (limit == -2) {
                // Ende aller Beschränkungen
                border.color = Color.DKGRAY
                border.strokeWidth = 3 * d
                c.drawLine(cx - rad * 0.6f, cy + rad * 0.6f, cx + rad * 0.6f, cy - rad * 0.6f, border)
                return
            }
            border.color = if (est) Color.rgb(150, 150, 150) else Color.rgb(211, 47, 47)
            border.strokeWidth = rad * 0.22f
            c.drawCircle(cx, cy, rad - border.strokeWidth / 2, border)
            txt.color = Color.BLACK
            txt.textAlign = Paint.Align.CENTER
            txt.typeface = Typeface.DEFAULT_BOLD
            val label = if (limit == 7) "Sch" else limit.toString()
            txt.textSize = if (label.length >= 3) rad * 0.72f else rad * 0.95f
            c.drawText(label, cx, cy + txt.textSize * 0.35f, txt)
        }

        // --------- Verschieben / Antippen / Lange drücken ---------
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        private var moved = false
        private var longDone = false
        private val longPress = Runnable {
            if (!moved) {
                longDone = true
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                Overlay.onReport?.invoke()
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            val p = lp ?: return false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY
                    startX = p.x; startY = p.y
                    moved = false; longDone = false
                    postDelayed(longPress, 800)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (abs(dx) > 12 * d || abs(dy) > 12 * d) {
                        moved = true
                        removeCallbacks(longPress)
                    }
                    if (moved) {
                        p.x = (startX + dx).toInt()
                        p.y = (startY + dy).toInt()
                        try { wmRef?.updateViewLayout(this, p) } catch (_: Exception) {}
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    removeCallbacks(longPress)
                    if (moved) {
                        Settings.prefs(context).edit().putInt("ovX", p.x).putInt("ovY", p.y).apply()
                    } else if (!longDone && e.actionMasked == MotionEvent.ACTION_UP) {
                        val i = Intent(context, MainActivity::class.java)
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        try { context.startActivity(i) } catch (_: Exception) {}
                    }
                }
            }
            return true
        }
    }
}
