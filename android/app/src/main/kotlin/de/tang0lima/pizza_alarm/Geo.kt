package de.tang0lima.pizza_alarm

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

object Geo {
    private const val R = 6371000.0

    fun dist(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dp = p2 - p1
        val dl = Math.toRadians(lon2 - lon1)
        val a = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
        return 2 * R * atan2(sqrt(a), sqrt(1 - a))
    }

    /** Peilung in Grad 0..360 von Punkt 1 nach Punkt 2. */
    fun bearing(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dl = Math.toRadians(lon2 - lon1)
        val y = sin(dl) * cos(p2)
        val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    /** Kleinster Winkel zwischen zwei Richtungen (0..180). */
    fun angleDiff(a: Double, b: Double): Double {
        val d = abs(a - b) % 360.0
        return if (d > 180) 360 - d else d
    }

    /** Abstand Punkt P zur Strecke A-B in Metern (lokale Näherung). Liefert auch t (0..1). */
    fun distToSegment(
        plat: Double, plon: Double,
        alat: Double, alon: Double,
        blat: Double, blon: Double
    ): Pair<Double, Double> {
        val k = cos(Math.toRadians(plat))
        val ax = (alon - plon) * k * 111320.0
        val ay = (alat - plat) * 110540.0
        val bx = (blon - plon) * k * 111320.0
        val by = (blat - plat) * 110540.0
        val dx = bx - ax
        val dy = by - ay
        val len2 = dx * dx + dy * dy
        var t = if (len2 == 0.0) 0.0 else -(ax * dx + ay * dy) / len2
        if (t < 0) t = 0.0
        if (t > 1) t = 1.0
        val cx = ax + t * dx
        val cy = ay + t * dy
        return Pair(sqrt(cx * cx + cy * cy), t)
    }
}
