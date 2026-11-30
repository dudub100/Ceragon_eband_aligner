package com.eband.aligner

import android.content.Context
import android.content.Intent
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.webkit.JavascriptInterface
import org.json.JSONObject
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.max

/**
 * Phone sensors for the web UI:
 *  - direction the BACK CAMERA points (azimuth from magnetic north, elevation above horizon),
 *    computed from the rotation-vector sensor so it works in any phone orientation
 *  - compass calibration status
 *  - magnetic declination for a location (Android's built-in World Magnetic Model)
 *  - real field of view of a camera lens
 */
class DeviceBridge(
    private val context: Context,
    private val onMaxBrightness: (Boolean) -> Unit = {}
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val rotationSensor: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    // Gyroscope + accelerometer only (no compass): immune to metal, but its north is arbitrary
    private val gameSensor: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
    private val magSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
    private val rot = FloatArray(9)
    private val gameRot = FloatArray(9)

    // Compass-based orientation
    @Volatile private var rotCopy = FloatArray(9)
    @Volatile private var haveRot = false
    @Volatile private var azimuth = Double.NaN
    @Volatile private var elevation = Double.NaN
    @Volatile private var magAccuracy = -1
    @Volatile private var headingAccuracyDeg = Double.NaN

    // Gyro-based orientation, and the heading lock that ties it to the compass
    @Volatile private var gameCopy = FloatArray(9)
    @Volatile private var haveGame = false
    @Volatile private var gameAz = Double.NaN
    @Volatile private var gameEl = Double.NaN
    @Volatile private var locked = false
    @Volatile private var lockOffsetDeg = 0.0
    @Volatile private var lockTimeMs = 0L

    fun start() {
        rotationSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        gameSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        magSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
    }

    fun stop() {
        sensorManager.unregisterListener(this)
        // The gyro reference restarts when the sensor restarts, so a lock cannot survive leaving the app
        locked = false
        haveGame = false
    }

    /** Back-camera direction (-Z axis) from a device->world rotation matrix: (azimuth, elevation). */
    private fun cameraAzEl(r: FloatArray): Pair<Double, Double> {
        val east = -r[2].toDouble()
        val north = -r[5].toDouble()
        val up = (-r[8].toDouble()).coerceIn(-1.0, 1.0)
        var az = Math.toDegrees(atan2(east, north))
        if (az < 0) az += 360.0
        return az to Math.toDegrees(asin(up))
    }

    private fun wrap360(a: Double): Double = ((a % 360.0) + 360.0) % 360.0

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rot, event.values)
                rotCopy = rot.copyOf(); haveRot = true
                val (az, el) = cameraAzEl(rot)
                azimuth = az
                elevation = el
                if (event.values.size > 4 && event.values[4] >= 0f) {
                    headingAccuracyDeg = Math.toDegrees(event.values[4].toDouble())
                }
            }
            Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(gameRot, event.values)
                gameCopy = gameRot.copyOf(); haveGame = true
                val (az, el) = cameraAzEl(gameRot)
                gameAz = az
                gameEl = el
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {
        if (sensor.type == Sensor.TYPE_MAGNETIC_FIELD) magAccuracy = accuracy
    }

    @JavascriptInterface
    fun canLockHeading(): Boolean = gameSensor != null

    /**
     * Lock heading: from now on the heading comes from the gyroscope, aligned once to the
     * current compass heading. Metal near the antenna can no longer disturb it.
     * Returns false if the sensors are not ready.
     */
    @JavascriptInterface
    fun lockHeading(on: Boolean): Boolean {
        if (!on) { locked = false; return true }
        if (!haveGame || azimuth.isNaN() || gameAz.isNaN()) return false
        lockOffsetDeg = wrap360(azimuth - gameAz)
        lockTimeMs = System.currentTimeMillis()
        locked = true
        return true
    }

    @JavascriptInterface
    fun getOrientation(): String {
        val o = JSONObject()
        if (locked && haveGame) {
            // Rotate the gyro's world frame about the vertical so its north matches the locked compass north
            val t = Math.toRadians(lockOffsetDeg)
            val c = kotlin.math.cos(t).toFloat()
            val sn = kotlin.math.sin(t).toFloat()
            val g = gameCopy
            val r = floatArrayOf(
                c * g[0] + sn * g[3], c * g[1] + sn * g[4], c * g[2] + sn * g[5],
                -sn * g[0] + c * g[3], -sn * g[1] + c * g[4], -sn * g[2] + c * g[5],
                g[6], g[7], g[8]
            )
            val (az, el) = cameraAzEl(r)
            o.put("az", az)
            o.put("el", el)
            o.put("R", org.json.JSONArray(r.map { it.toDouble() }))
            o.put("locked", true)
            o.put("lockAgeS", (System.currentTimeMillis() - lockTimeMs) / 1000.0)
        } else {
            o.put("az", if (azimuth.isNaN()) JSONObject.NULL else azimuth)
            o.put("el", if (elevation.isNaN()) JSONObject.NULL else elevation)
            // Full device->world rotation (row-major; world x = East, y = magnetic North, z = Up),
            // used to project the target into the camera image for any phone orientation.
            if (haveRot) o.put("R", org.json.JSONArray(rotCopy.map { it.toDouble() }))
            o.put("locked", false)
        }
        o.put("acc", magAccuracy)
        o.put("hacc", if (headingAccuracyDeg.isNaN()) JSONObject.NULL else headingAccuracyDeg)
        return o.toString()
    }

    @JavascriptInterface
    fun getDeclination(lat: Double, lon: Double, altM: Double): Double =
        GeomagneticField(lat.toFloat(), lon.toFloat(), altM.toFloat(), System.currentTimeMillis())
            .declination.toDouble()

    /** Long-edge field of view (degrees) of a camera2 id, or -1 if unknown. */
    @JavascriptInterface
    fun getCameraFov(cameraId: String): Double = try {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val ch = cm.getCameraCharacteristics(cameraId)
        val size = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val f = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        if (size == null || f == null || f <= 0f) -1.0
        else Math.toDegrees(2.0 * atan(max(size.width, size.height) / (2.0 * f)))
    } catch (e: Exception) {
        -1.0
    }

    /** Full screen brightness while the app is in front (the phone's own setting is not changed). */
    @JavascriptInterface
    fun setMaxBrightness(on: Boolean) = onMaxBrightness(on)

    @JavascriptInterface
    fun openExternal(url: String) {
        if (!url.startsWith("https://")) return
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try { context.startActivity(intent) } catch (e: Exception) { }
    }
}
