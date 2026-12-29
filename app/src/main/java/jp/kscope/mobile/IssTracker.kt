package jp.kscope.mobile

import android.location.Location
import android.os.Handler
import android.os.Looper
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlin.math.*

/** Lightweight TLE-based ISS pass tracker. Refreshes TLE from CelesTrak and estimates a near-term orbit. */
class IssTracker(
    private val onUpdate: (elevationDeg: Double, azimuthDeg: Double, rangeKm: Double, receiveHz: Double, visible: Boolean, message: String) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var observer: Location? = null
    @Volatile private var elements: Elements? = null
    @Volatile private var active = false
    private var lastFetch = 0L
    @Volatile private var fetching = false
    /** User-selected SSTV downlink frequency; changing it does not stop tracking. */
    @Volatile var baseFrequencyHz: Double = 437_550_000.0
    private val tick = object : Runnable {
        override fun run() {
            if (!active) return
            val loc = observer
            val el = elements
            if (loc == null) onUpdate(0.0, 0.0, 0.0, baseFrequencyHz, false, "位置情報を取得中")
            else if (el == null) onUpdate(0.0, 0.0, 0.0, baseFrequencyHz, false, "ISS軌道データ取得中")
            else {
                val now = System.currentTimeMillis()
                val p = el.look(loc.latitude, loc.longitude, loc.altitude, now)
                val before = el.look(loc.latitude, loc.longitude, loc.altitude, now - 1000L).rangeKm
                val after = el.look(loc.latitude, loc.longitude, loc.altitude, now + 1000L).rangeKm
                val radialKmS = (after - before) / 2.0
                val hz = baseFrequencyHz * (1.0 - radialKmS * 1000.0 / 299_792_458.0)
                val visible = p.elevation >= 8.0
                onUpdate(p.elevation, p.azimuth, p.rangeKm, hz, visible,
                    if (visible) "ISS受信可能・自動追尾中" else "ISS待機中（仰角8°以上で自動受信）")
                if (now - lastFetch > 6 * 60 * 60 * 1000L) fetchTle()
            }
            main.postDelayed(this, 2000)
        }
    }

    fun start(location: Location) {
        observer = Location(location)
        active = true
        if (elements == null || System.currentTimeMillis() - lastFetch > 6 * 60 * 60 * 1000L) fetchTle()
        main.removeCallbacks(tick); main.post(tick)
    }
    fun updateLocation(location: Location) { observer = Location(location) }
    fun stop() { active = false; main.removeCallbacks(tick) }

    private fun fetchTle() {
        if (fetching) return
        fetching = true
        Thread {
            try {
                val c = URL("https://celestrak.org/NORAD/elements/gp.php?CATNR=25544&FORMAT=TLE").openConnection() as HttpsURLConnection
                c.connectTimeout = 10000; c.readTimeout = 10000
                val lines = c.inputStream.bufferedReader().readLines(); c.disconnect()
                val one = lines.firstOrNull { it.startsWith("1 ") }
                val two = lines.firstOrNull { it.startsWith("2 ") }
                if (one != null && two != null) elements = Elements(one, two)
                lastFetch = System.currentTimeMillis()
            } catch (_: Exception) { /* retain the last valid TLE */ lastFetch = System.currentTimeMillis() }
            finally { fetching = false }
        }.apply { isDaemon = true; start() }
    }

    private data class Look(val elevation: Double, val azimuth: Double, val rangeKm: Double)
    private class Elements(l1: String, l2: String) {
        private val epochYear = l1.substring(18, 20).trim().toInt().let { if (it < 57) 2000 + it else 1900 + it }
        private val epochDay = l1.substring(20, 32).trim().toDouble()
        private val inc = Math.toRadians(l2.substring(8, 16).trim().toDouble())
        private val raan = Math.toRadians(l2.substring(17, 25).trim().toDouble())
        private val ecc = ("0." + l2.substring(26, 33).trim()).toDouble()
        private val argp = Math.toRadians(l2.substring(34, 42).trim().toDouble())
        private val mean0 = Math.toRadians(l2.substring(43, 51).trim().toDouble())
        private val n = l2.substring(52, 63).trim().toDouble() * 2.0 * PI / 86400.0
        private val a = Math.cbrt(398600.4418 / (n * n))
        private val p = a * (1.0 - ecc * ecc)
        private val cosI = cos(inc)
        private val j2 = 1.08262668e-3
        private val raanRate = -1.5 * j2 * (6378.137 * 6378.137) * n * cosI / (p * p)
        private val argRate = 0.75 * j2 * (6378.137 * 6378.137) * n * (5.0 * cosI * cosI - 1.0) / (p * p)
        private val epochMs = run {
            val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
            cal.clear(); cal.set(java.util.Calendar.YEAR, epochYear); cal.timeInMillis + ((epochDay - 1.0) * 86400000.0).toLong()
        }

        fun look(lat: Double, lon: Double, altM: Double, timeMs: Long): Look {
            val dt = (timeMs - epochMs) / 1000.0
            val M = mean0 + n * dt
            var E = M
            repeat(8) { E -= (E - ecc * sin(E) - M) / (1.0 - ecc * cos(E)) }
            val nu = 2.0 * atan2(sqrt(1 + ecc) * sin(E / 2), sqrt(1 - ecc) * cos(E / 2))
            val r = a * (1.0 - ecc * cos(E))
            val u = nu + argp + argRate * dt
            val O = raan + raanRate * dt
            val xo = r * cos(u); val yo = r * sin(u)
            val xeci = xo * cos(O) - yo * sin(O) * cos(inc)
            val yeci = xo * sin(O) + yo * cos(O) * cos(inc)
            val zeci = yo * sin(inc)
            val jd = timeMs / 86400000.0 + 2440587.5
            val T = (jd - 2451545.0) / 36525.0
            val gmst = Math.toRadians(((280.46061837 + 360.98564736629 * (jd - 2451545.0) + 0.000387933*T*T - T*T*T/38710000.0) % 360.0 + 360.0) % 360.0)
            val xe = xeci * cos(gmst) + yeci * sin(gmst)
            val ye = -xeci * sin(gmst) + yeci * cos(gmst)
            val ze = zeci
            val phi = Math.toRadians(lat); val lam = Math.toRadians(lon)
            val re = 6378.137 + altM / 1000.0
            val ox = re * cos(phi) * cos(lam); val oy = re * cos(phi) * sin(lam); val oz = re * sin(phi)
            val dx = xe-ox; val dy=ye-oy; val dz=ze-oz
            val east = -sin(lam)*dx + cos(lam)*dy
            val north = -sin(phi)*cos(lam)*dx - sin(phi)*sin(lam)*dy + cos(phi)*dz
            val up = cos(phi)*cos(lam)*dx + cos(phi)*sin(lam)*dy + sin(phi)*dz
            return Look(Math.toDegrees(atan2(up, sqrt(east*east+north*north))),
                (Math.toDegrees(atan2(east,north)) + 360.0) % 360.0, sqrt(dx*dx+dy*dy+dz*dz))
        }
    }
}
