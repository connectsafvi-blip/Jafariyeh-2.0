package org.jafariyeh

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.*
import android.hardware.*
import android.location.*
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.widget.*
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.*

private val TEAL = Color.rgb(9, 31, 35)
private val PANEL = Color.rgb(17, 44, 46)
private val GOLD = Color.rgb(224, 181, 91)
private val CREAM = Color.rgb(235, 225, 200)
private val MUTED = Color.rgb(130, 157, 150)

// ---------- ASTRONOMY ----------

private data class Horizontal(val alt: Double, val az: Double)
private data class Sun(val pos: Horizontal, val dec: Double, val lon: Double)
private data class Moon(
    val pos: Horizontal, val phase: String,
    val illumination: Double, val separation: Double
)

private fun rad(d: Double) = Math.toRadians(d)
private fun deg(r: Double) = Math.toDegrees(r)
private fun norm(d: Double) = ((d % 360.0) + 360.0) % 360.0
private fun julian(ms: Long) = ms / 86400000.0 + 2440587.5

private fun horizontal(ra: Double, dec: Double, ms: Long, lat: Double, lon: Double): Horizontal {
    val jd = julian(ms)
    val t = (jd - 2451545.0) / 36525.0
    val gmst = 280.46061837 + 360.98564736629 * (jd - 2451545.0) +
        0.000387933 * t * t - t * t * t / 38710000.0
    val h = rad(norm(gmst + lon - ra))
    val p = rad(lat)
    val d = rad(dec)
    val alt = asin(sin(p) * sin(d) + cos(p) * cos(d) * cos(h))
    val az = atan2(sin(h), cos(h) * sin(p) - tan(d) * cos(p)) + PI
    return Horizontal(deg(alt), norm(deg(az)))
}

// Ecliptic longitude/latitude to right ascension/declination
private fun equatorial(lon: Double, lat: Double, obliquity: Double): Pair<Double, Double> {
    val l = rad(lon)
    val b = rad(lat)
    val e = rad(obliquity)
    val ra = atan2(sin(l) * cos(e) - tan(b) * sin(e), cos(l))
    val dec = asin(sin(b) * cos(e) + cos(b) * sin(e) * sin(l))
    return Pair(norm(deg(ra)), deg(dec))
}

private fun sun(ms: Long, lat: Double, lon: Double): Sun {
    val t = (julian(ms) - 2451545.0) / 36525.0
    val l0 = 280.46646 + t * (36000.76983 + t * 0.0003032)
    val m = rad(357.52911 + t * (35999.05029 - 0.0001537 * t))
    val c = (1.914602 - t * (0.004817 + 0.000014 * t)) * sin(m) +
        (0.019993 - 0.000101 * t) * sin(2 * m) + 0.000289 * sin(3 * m)
    val omega = rad(125.04 - 1934.136 * t)
    val apparent = norm(l0 + c - 0.00569 - 0.00478 * sin(omega))
    val mean = 23.0 + (26.0 + (21.448 - t * (46.815 +
        t * (0.00059 - t * 0.001813))) / 60.0) / 60.0
    val (ra, dec) = equatorial(apparent, 0.0, mean + 0.00256 * cos(omega))
    return Sun(horizontal(ra, dec, ms, lat, lon), dec, apparent)
}

private fun moon(ms: Long, lat: Double, lon: Double, sun: Sun): Moon {
    val d = julian(ms) - 2451543.5
    val node = rad(norm(125.1228 - 0.0529538083 * d))
    val peri = rad(norm(318.0634 + 0.1643573223 * d))
    val m = rad(norm(115.3654 + 13.0649929509 * d))
    val ecc = 0.0549
    val inc = rad(5.1454)
    var e = m + ecc * sin(m) * (1.0 + ecc * cos(m))
    repeat(5) { e -= (e - ecc * sin(e) - m) / (1.0 - ecc * cos(e)) }
    val xv = cos(e) - ecc
    val yv = sqrt(1.0 - ecc * ecc) * sin(e)
    val v = atan2(yv, xv) + peri
    val x = cos(node) * cos(v) - sin(node) * sin(v) * cos(inc)
    val y = sin(node) * cos(v) + cos(node) * sin(v) * cos(inc)
    val z = sin(v) * sin(inc)
    val mLon = norm(deg(atan2(y, x)))
    val mLat = deg(atan2(z, sqrt(x * x + y * y)))
    val (ra, dec) = equatorial(mLon, mLat, 23.4393 - 0.0000004 * d)
    val elongation = norm(mLon - sun.lon)
    val separation = deg(acos((cos(rad(mLat)) * cos(rad(elongation))).coerceIn(-1.0, 1.0)))
    val names = listOf(
        "NEW MOON", "WAXING CRESCENT", "FIRST QUARTER", "WAXING GIBBOUS",
        "FULL MOON", "WANING GIBBOUS", "LAST QUARTER", "WANING CRESCENT"
    )
    return Moon(
        horizontal(ra, dec, ms, lat, lon),
        names[((elongation + 22.5) / 45.0).toInt() % 8],
        (1.0 - cos(rad(separation))) * 50.0,
        separation
    )
}

private fun qibla(lat: Double, lon: Double): Double {
    val k = rad(21.4225)
    val p = rad(lat)
    val dl = rad(39.8262 - lon)
    return norm(deg(atan2(sin(dl), cos(p) * tan(k) - sin(p) * cos(dl))))
}

// ---------- ACTIVITY ----------

class MainActivity : Activity(), SensorEventListener {

    private lateinit var clockText: TextView
    private lateinit var dateText: TextView
    private lateinit var latText: TextView
    private lateinit var lonText: TextView
    private lateinit var altText: TextView
    private lateinit var dial: InstrumentDial
    private lateinit var mapView: MapView
    private lateinit var locationManager: LocationManager
    private lateinit var sensorManager: SensorManager

    // Observer (GPS or tapped on map)
    private var lat = 34.08
    private var lon = 74.83
    private var alt = 0.0
    private var hasAlt = false
    private var manual = false

    // Device position (GPS only)
    private var gpsLat = 34.08
    private var gpsLon = 74.83
    private var gpsAlt = 0.0
    private var gpsHasAlt = false
    private var hasFix = false

    private var heading = 0.0
    private var compassAvailable = false

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            update()
            handler.postDelayed(this, 1000)
        }
    }

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            gpsLat = location.latitude
            gpsLon = location.longitude
            gpsHasAlt = location.hasAltitude()
            gpsAlt = if (gpsHasAlt) location.altitude else 0.0
            hasFix = true
            if (!manual) useGps()
        }
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
        @Deprecated("Needed on older Android")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    private fun useGps() {
        manual = false
        lat = gpsLat
        lon = gpsLon
        alt = gpsAlt
        hasAlt = gpsHasAlt
        update()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = TEAL
        window.navigationBarColor = TEAL
        locationManager = getSystemService(LOCATION_SERVICE) as LocationManager
        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        MapLibre.getInstance(this)
        buildInterface(savedInstanceState)
        if (!hasPermission()) {
            requestPermissions(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                ), 1001
            )
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun label(value: String, size: Float, color: Int) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        gravity = Gravity.CENTER
    }

    private fun buildInterface(state: Bundle?) {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setBackgroundColor(TEAL)
        }
        root.addView(label("J A F A R I Y E H   2.0", 22f, GOLD), LinearLayout.LayoutParams(-1, dp(38)))
        root.addView(
            label("UNIVERSAL TEMPORAL • CELESTIAL • GEOGRAPHICAL INSTRUMENT", 8f, CREAM),
            LinearLayout.LayoutParams(-1, dp(24))
        )

        val timePanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(PANEL)
        }
        clockText = label("--:--:--", 28f, CREAM).apply { typeface = Typeface.MONOSPACE }
        dateText = label("LOCAL DATE", 11f, MUTED)
        timePanel.addView(label("Q U A D R A N S   V I", 11f, GOLD))
        timePanel.addView(clockText)
        timePanel.addView(dateText)
        root.addView(timePanel, LinearLayout.LayoutParams(-1, dp(92)))

        dial = InstrumentDial(this)
        root.addView(dial, LinearLayout.LayoutParams(-1, 0, 1f))

        mapView = MapView(this)
        mapView.onCreate(state)
        mapView.visibility = View.GONE
        root.addView(mapView, LinearLayout.LayoutParams(-1, 0, 1f))
        mapView.getMapAsync { map ->
            map.setStyle("https://tiles.openfreemap.org/styles/liberty") {
                map.cameraPosition = CameraPosition.Builder()
                    .target(LatLng(lat, lon)).zoom(5.0).build()
                map.addOnMapClickListener { point ->
                    manual = true
                    lat = point.latitude
                    lon = point.longitude
                    hasAlt = false
                    update()
                    true
                }
            }
        }

        // Tap this strip to return from a map point to GPS
        val strip = LinearLayout(this).apply {
            setBackgroundColor(PANEL)
            setOnClickListener { useGps() }
        }
        latText = label("", 10f, CREAM)
        lonText = label("", 10f, CREAM)
        altText = label("", 10f, CREAM)
        for (view in listOf(latText, lonText, altText)) {
            strip.addView(view, LinearLayout.LayoutParams(0, dp(49), 1f))
        }
        root.addView(strip, LinearLayout.LayoutParams(-1, dp(49)))

        val controls = LinearLayout(this)
        for (mode in listOf("TIME", "ASTROLABE", "SKY", "ATLAS", "NAV")) {
            val button = Button(this).apply {
                text = mode
                textSize = 9f
                setTextColor(GOLD)
                setPadding(dp(2), 0, dp(2), 0)
                setBackgroundColor(Color.rgb(20, 52, 55))
                setOnClickListener {
                    val atlas = mode == "ATLAS"
                    mapView.visibility = if (atlas) View.VISIBLE else View.GONE
                    dial.visibility = if (atlas) View.GONE else View.VISIBLE
                    if (!atlas) {
                        dial.mode = mode
                        dial.invalidate()
                    }
                }
            }
            controls.addView(button, LinearLayout.LayoutParams(0, dp(46), 1f).apply {
                setMargins(dp(2), dp(5), dp(2), dp(2))
            })
        }
        root.addView(controls)
        setContentView(root)
    }

    private fun persian(value: Int, length: Int = 1) = value.toString()
        .padStart(length, '0')
        .map { "۰۱۲۳۴۵۶۷۸۹"[it - '0'] }
        .joinToString("")

    private fun update() {
        val source = if (manual) " (MANUAL)" else if (hasFix) "" else " (FALLBACK)"
        latText.text = "LATITUDE\n%.4f° %s%s".format(Locale.US, abs(lat), if (lat >= 0) "N" else "S", source)
        lonText.text = "LONGITUDE\n%.4f° %s%s".format(Locale.US, abs(lon), if (lon >= 0) "E" else "W", source)
        altText.text = if (hasAlt) "ALTITUDE\n%.1f m".format(Locale.US, alt) else "ALTITUDE\n—"

        // Quadrans day begins at 18:00
        val now = Calendar.getInstance()
        val minute = now.get(Calendar.MINUTE)
        val second = now.get(Calendar.SECOND)
        val sinceStart = (now.get(Calendar.HOUR_OF_DAY) + 6) % 24
        val quarter = listOf("I", "II", "III", "IV")[sinceStart / 6]
        val hour = (sinceStart % 6).let { if (it == 0) 6 else it }
        clockText.text = "$quarter : ${persian(hour)} : ${persian(minute, 2)} : ${persian(second, 2)}"
        dateText.text = SimpleDateFormat("EEEE, dd MMMM yyyy", Locale.getDefault())
            .format(Date(now.timeInMillis + 6 * 3600_000L))

        val ms = now.timeInMillis
        dial.dayFraction = (sinceStart * 3600 + minute * 60 + second) / 86400f
        dial.yearFraction = seasonFraction(ms + 6 * 3600_000L)
        dial.time = ms
        dial.lat = lat
        dial.lon = lon
        dial.handHours = (sinceStart % 6) + minute / 60f + second / 3600f
        dial.minutes = minute + second / 60f
        dial.seconds = second
        dial.sun = sun(ms, lat, lon).also { dial.moon = moon(ms, lat, lon, it) }
        updateNavigation()
    }

    // Solar Hijri year from Nowruz, each season filling one quarter of the ring
    private fun seasonFraction(ms: Long): Float {
        val persian = android.icu.util.Calendar.getInstance(
            android.icu.util.ULocale("fa_IR@calendar=persian")
        )
        persian.timeInMillis = ms
        val month = persian.get(android.icu.util.Calendar.MONTH)
        var passed = persian.get(android.icu.util.Calendar.DAY_OF_MONTH) - 1
        var length = 0
        val first = month / 3 * 3
        for (m in first..first + 2) {
            persian.set(android.icu.util.Calendar.DAY_OF_MONTH, 1)
            persian.set(android.icu.util.Calendar.MONTH, m)
            val days = persian.getActualMaximum(android.icu.util.Calendar.DAY_OF_MONTH)
            length += days
            if (m < month) passed += days
        }
        return (month / 3 + passed.toFloat() / length) / 4f
    }

    private fun updateNavigation() {
        dial.heading = heading
        dial.qiblaBearing = qibla(gpsLat, gpsLon)
        dial.compass = compassAvailable
        dial.invalidate()
    }

    // ---------- SENSORS AND LOCATION ----------

    private fun granted(permission: String) =
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun hasPermission() =
        granted(Manifest.permission.ACCESS_FINE_LOCATION) ||
            granted(Manifest.permission.ACCESS_COARSE_LOCATION)

    private fun startLocationUpdates() {
        if (!hasPermission()) return
        val providers = mutableListOf(LocationManager.NETWORK_PROVIDER)
        if (granted(Manifest.permission.ACCESS_FINE_LOCATION)) providers.add(LocationManager.GPS_PROVIDER)
        try {
            for (provider in providers) {
                if (!locationManager.isProviderEnabled(provider)) continue
                locationManager.getLastKnownLocation(provider)?.let { locationListener.onLocationChanged(it) }
                locationManager.requestLocationUpdates(provider, 5000L, 5f, locationListener)
            }
        } catch (e: SecurityException) {
            e.printStackTrace()
        }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == 1001) startLocationUpdates()
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null || event.sensor.type != Sensor.TYPE_ROTATION_VECTOR) return
        val matrix = FloatArray(9)
        SensorManager.getRotationMatrixFromVector(matrix, event.values)
        val (x, y) = when (windowManager.defaultDisplay.rotation) {
            Surface.ROTATION_90 -> SensorManager.AXIS_Y to SensorManager.AXIS_MINUS_X
            Surface.ROTATION_180 -> SensorManager.AXIS_MINUS_X to SensorManager.AXIS_MINUS_Y
            Surface.ROTATION_270 -> SensorManager.AXIS_MINUS_Y to SensorManager.AXIS_X
            else -> SensorManager.AXIS_X to SensorManager.AXIS_Y
        }
        val remapped = FloatArray(9)
        if (!SensorManager.remapCoordinateSystem(matrix, x, y, remapped)) return
        val orientation = FloatArray(3)
        SensorManager.getOrientation(remapped, orientation)
        // Correct magnetic north to true north
        val declination = GeomagneticField(
            gpsLat.toFloat(), gpsLon.toFloat(), gpsAlt.toFloat(), System.currentTimeMillis()
        ).declination
        heading = norm(deg(orientation[0].toDouble()) + declination)
        updateNavigation()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    // ---------- LIFECYCLE ----------

    override fun onStart() {
        super.onStart()
        mapView.onStart()
    }

    override fun onResume() {
        super.onResume()
        mapView.onResume()
        val rotation = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        compassAvailable = rotation != null
        if (rotation != null) {
            sensorManager.registerListener(this, rotation, SensorManager.SENSOR_DELAY_UI)
        }
        startLocationUpdates()
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        sensorManager.unregisterListener(this)
        locationManager.removeUpdates(locationListener)
        mapView.onPause()
        super.onPause()
    }

    override fun onStop() {
        mapView.onStop()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        mapView.onSaveInstanceState(outState)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        mapView.onLowMemory()
    }

    override fun onDestroy() {
        mapView.onDestroy()
        super.onDestroy()
    }

    // ---------- INSTRUMENT DIAL ----------

    private class InstrumentDial(context: Context) : View(context) {
        var mode = "ASTROLABE"
        var time = System.currentTimeMillis()
        var lat = 34.08
        var lon = 74.83
        var handHours = 0f
        var dayFraction = 0f
        var yearFraction = 0f
        private val seasonColors = listOf("#30C08D", "#E3AE23", "#E26917", "#5898E7").map { Color.parseColor(it) }
        private val quarterColors = listOf("#954DDD", "#10A675", "#33A9DE", "#DA8E0E").map { Color.parseColor(it) }
        var minutes = 0f
        var seconds = 0
        var sun: Sun? = null
        var moon: Moon? = null
        var heading = 0.0
        var qiblaBearing = 0.0
        var compass = false

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var cx = 0f
        private var cy = 0f
        private var r = 0f

        // Name, right ascension, declination (J2000)
        private val stars = """
            Betelgeuse,88.793,7.407;Rigel,78.634,-8.202;Bellatrix,81.283,6.350;Saiph,86.939,-9.670
            Dubhe,165.932,61.751;Merak,165.460,56.382;Phecda,178.458,53.695;Megrez,183.857,57.033
            Alioth,193.507,55.960;Mizar,200.981,54.925;Alkaid,206.885,49.313;Schedar,10.127,56.537
            Caph,2.295,59.150;Gamma Cas,14.177,60.717;Ruchbah,21.454,60.235;Segin,28.599,63.670
            Sirius,101.287,-16.716;Polaris,37.955,89.264;Vega,279.234,38.784;Arcturus,213.915,19.182
            Capella,79.172,45.998;Aldebaran,68.980,16.509;Spica,201.298,-11.161;Altair,297.695,8.868
        """.trim().split(";", "\n").map { it.trim().split(",") }

        private val figures = listOf(
            "Betelgeuse,Bellatrix,Rigel,Saiph,Betelgeuse",
            "Dubhe,Merak,Phecda,Megrez,Alioth,Mizar,Alkaid",
            "Caph,Schedar,Gamma Cas,Ruchbah,Segin"
        ).map { it.split(",") }

        private val bright = setOf("Sirius", "Vega", "Arcturus", "Capella", "Rigel", "Betelgeuse", "Polaris")

        // Point at a compass-style angle (0 = top, clockwise)
        private fun at(angle: Double, distance: Float) = PointF(
            cx + distance * sin(rad(angle)).toFloat(),
            cy - distance * cos(rad(angle)).toFloat()
        )

        private fun line(c: Canvas, a: PointF, b: PointF, color: Int, width: Float) {
            paint.style = Paint.Style.STROKE
            paint.strokeCap = Paint.Cap.ROUND
            paint.color = color
            paint.strokeWidth = width
            c.drawLine(a.x, a.y, b.x, b.y, paint)
        }

        private fun ring(c: Canvas, radius: Float, color: Int, width: Float) {
            paint.style = Paint.Style.STROKE
            paint.color = color
            paint.strokeWidth = width
            c.drawCircle(cx, cy, radius, paint)
        }

        private fun dot(c: Canvas, p: PointF, radius: Float, color: Int) {
            paint.style = Paint.Style.FILL
            paint.color = color
            c.drawCircle(p.x, p.y, radius, paint)
        }

        private fun text(
            c: Canvas, value: String, x: Float, y: Float, size: Float, color: Int,
            align: Paint.Align = Paint.Align.CENTER
        ) {
            paint.style = Paint.Style.FILL
            paint.color = color
            paint.textSize = r * size
            paint.textAlign = align
            c.drawText(value, x, y, paint)
        }

        // Four coloured quarters with a moving marker
        private fun movingRing(c: Canvas, radius: Float, width: Float, colors: List<Int>, fraction: Float) {
            val box = RectF(cx - radius, cy - radius, cx + radius, cy + radius)
            paint.style = Paint.Style.STROKE
            paint.strokeCap = Paint.Cap.BUTT
            paint.strokeWidth = width
            colors.forEachIndexed { i, color ->
                paint.color = color
                c.drawArc(box, i * 90f - 89.5f, 89f, false, paint)
            }
            val p = at(fraction * 360.0, radius)
            dot(c, p, width * 0.95f, TEAL)
            dot(c, p, width * 0.65f, colors[(fraction * 4).toInt().coerceIn(0, 3)])
        }

        // Stereographic projection, zenith at centre; null below horizon
        private fun project(h: Horizontal) =
            if (h.alt < 0) null else at(h.az, r * 0.56f * tan(rad((90.0 - h.alt) / 2)).toFloat())

        private fun curve(c: Canvas, color: Int, coordinates: (Double) -> Pair<Double, Double>) {
            val path = Path()
            var drawing = false
            for (i in 0..360 step 2) {
                val (ra, dec) = coordinates(i.toDouble())
                val p = project(horizontal(ra, dec, time, lat, lon))
                if (p != null) {
                    if (drawing) path.lineTo(p.x, p.y) else path.moveTo(p.x, p.y)
                }
                drawing = p != null
            }
            paint.style = Paint.Style.STROKE
            paint.color = color
            paint.strokeWidth = 2f
            c.drawPath(path, paint)
        }

        private fun drawGrid(c: Canvas) {
            val sky = r * 0.56f
            ring(c, sky, GOLD, 1.3f)
            for (altitude in 15..75 step 15) {
                val d = sky * tan(rad((90.0 - altitude) / 2)).toFloat()
                ring(c, d, MUTED, 0.8f)
                text(c, "$altitude°", cx + d, cy, 0.045f, CREAM, Paint.Align.LEFT)
            }
            for (az in 0 until 360 step 15) {
                val major = az % 45 == 0
                line(c, PointF(cx, cy), at(az.toDouble(), sky), if (major) GOLD else MUTED, if (major) 1.3f else 0.6f)
            }
            listOf("N", "E", "S", "W").forEachIndexed { i, name ->
                val p = at(i * 90.0, sky + r * 0.035f)
                text(c, name, p.x, p.y + r * 0.022f, 0.065f, GOLD)
            }
            text(c, "ZENITH", cx, cy - r * 0.025f, 0.045f, GOLD)
            curve(c, CREAM) { Pair(it, 0.0) }
            curve(c, GOLD) { equatorial(it, 0.0, 23.4393) }
            text(c, "EQUATOR", cx - sky * 0.7f, cy + sky * 0.95f, 0.045f, CREAM)
            text(c, "ECLIPTIC", cx + sky * 0.7f, cy + sky * 0.95f, 0.045f, GOLD)
        }

        private fun drawStars(c: Canvas) {
            // Precess J2000 catalogue to the current date (approximate)
            val years = (julian(time) - 2451545.0) / 365.25
            val points = stars.mapNotNull { (name, raText, decText) ->
                val ra = raText.toDouble()
                val dec = decText.toDouble()
                val dRa = years * (0.012812 + 0.005567 * sin(rad(ra)) * tan(rad(dec.coerceAtMost(89.3))))
                val dDec = years * 0.005567 * cos(rad(ra))
                project(horizontal(ra + dRa, dec + dDec, time, lat, lon))?.let { name to it }
            }.toMap()
            for (figure in figures) {
                for ((a, b) in figure.zipWithNext()) {
                    val p = points[a]
                    val q = points[b]
                    if (p != null && q != null) line(c, p, q, MUTED, r * 0.0025f)
                }
            }
            for ((name, p) in points) {
                dot(c, p, r * if (name in bright) 0.018f else 0.01f, GOLD)
                if (name in bright) {
                    text(c, name, p.x + r * 0.02f, p.y - r * 0.02f, 0.035f, CREAM, Paint.Align.LEFT)
                }
            }
        }

        private fun drawNavigation(c: Canvas) {
            ring(c, r * 0.82f, GOLD, 2f)
            ring(c, r * 0.72f, GOLD, 2f)
            c.save()
            c.rotate(-heading.toFloat(), cx, cy)
            for (i in 0 until 360 step 5) {
                val major = i % 30 == 0
                line(c, at(i.toDouble(), r * if (major) 0.70f else 0.76f), at(i.toDouble(), r * 0.82f), GOLD, if (major) 3f else 1.2f)
            }
            listOf("N", "E", "S", "W").forEachIndexed { i, name ->
                val p = at(i * 90.0, r * 0.61f)
                text(c, name, p.x, p.y + r * 0.035f, 0.10f, GOLD)
            }
            line(c, PointF(cx, cy), at(qiblaBearing, r * 0.68f), GOLD, 5f)
            c.restore()
            dot(c, PointF(cx, cy), r * 0.035f, Color.WHITE)
            text(c, "HEADING: ${heading.toInt()}°", cx, cy + r * 1.02f, 0.10f, Color.WHITE)
            text(c, "QIBLA: ${qiblaBearing.toInt()}°", cx, cy + r * 1.16f, 0.10f, Color.WHITE)
            text(c, if (compass) "COMPASS ACTIVE" else "COMPASS UNAVAILABLE", cx, cy + r * 1.29f, 0.075f, Color.WHITE)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            cx = width / 2f
            cy = height / 2f
            r = minOf(width, height) * 0.43f
            canvas.drawColor(TEAL)

            if (mode == "NAV") {
                r *= 0.70f
                drawNavigation(canvas)
                return
            }

            if (mode == "TIME") {
                movingRing(canvas, r * 1.02f, r * 0.04f, seasonColors, yearFraction)
                movingRing(canvas, r * 0.77f, r * 0.028f, quarterColors, dayFraction)
            } else ring(canvas, r, GOLD, 2.5f)
            for (f in if (mode == "TIME") floatArrayOf(0.90f, 0.34f) else floatArrayOf(0.90f, 0.76f, 0.58f, 0.34f)) ring(canvas, r * f, MUTED, 1f)
            for (i in 0 until 72) {
                val major = i % 6 == 0
                line(canvas, at(i * 5.0, r * if (major && mode != "TIME") 0.77f else 0.84f), at(i * 5.0, r * 0.90f),
                    if (major) GOLD else MUTED, if (major) 2f else 0.8f)
            }
            listOf("۶", "۱", "۲", "۳", "۴", "۵").forEachIndexed { i, numeral ->
                val p = at(i * 60.0, r * if (mode == "TIME") 0.64f else 0.68f)
                text(canvas, numeral, p.x, p.y + r * 0.043f, 0.13f, GOLD)
            }

            if (mode == "TIME") {
                text(canvas, "SIX-HOUR TEMPORAL DIAL", cx, cy + r * 0.34f, 0.06f, CREAM)
                val centre = PointF(cx, cy)
                line(canvas, centre, at(handHours * 60.0, r * 0.38f), GOLD, 5f)
                line(canvas, centre, at(minutes * 6.0, r * 0.53f), CREAM, 3f)
                line(canvas, at(seconds * 6.0 + 180, r * 0.12f), at(seconds * 6.0, r * 0.62f), GOLD, 1.5f)
            } else {
                drawGrid(canvas)
                drawStars(canvas)
            }

            if (mode == "ASTROLABE") {
                val s = sun
                val m = moon
                if (s != null && m != null) {
                    project(s.pos)?.let { dot(canvas, it, r * 0.04f, GOLD) }
                    project(m.pos)?.let { dot(canvas, it, r * 0.032f, CREAM) }
                    val rows = listOf(
                        "SUN  ALT %.1f°  AZ %.1f°  DEC %.1f°".format(Locale.US, s.pos.alt, s.pos.az, s.dec),
                        "MOON  ALT %.1f°  AZ %.1f°".format(Locale.US, m.pos.alt, m.pos.az),
                        m.phase,
                        "ILLUM %.1f%%   SEP %.1f°".format(Locale.US, m.illumination, m.separation)
                    )
                    rows.forEachIndexed { i, row ->
                        text(canvas, row, cx, cy + r * (0.30f + i * 0.08f), 0.058f, if (i % 2 == 0) GOLD else CREAM)
                    }
                }
            }
            dot(canvas, PointF(cx, cy), r * 0.025f, GOLD)
        }
    }
}
