package hn.unitec.temiinspector

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import kotlin.math.PI
import kotlin.math.sqrt

/**
 * Monitors Temi's native Android IMU and ambient light sensors (no PRO SDK required).
 *
 * Provides:
 * - Fused heading (yaw in radians) with user-configurable zero reference.
 * - Motion vs. stillness detection for automatic 2.0 s stabilization capture after native waypoint arrivals.
 * - Reliability flag (e.g., excessive vibration/shock) for nav_status tagging.
 * - Live ambient illuminance (lux) from the built-in light sensor.
 */
class ImuMotionMonitor(
    context: Context,
    private val stabilizationMs: Long = 2000L,
    private val minMotionMsBeforeArrival: Long = 800L
) : SensorEventListener {

    interface Listener {
        fun onImuUpdated(snapshot: Snapshot)
        fun onStabilizedAfterMotion(snapshot: Snapshot)
    }

    data class Snapshot(
        val yawRad: Float,
        val linearAccelMag: Float,
        val gyroMag: Float,
        val ambientLux: Float?,
        val isMoving: Boolean,
        val stillDurationMs: Long,
        val hasMovedSinceLastTrigger: Boolean,
        val isVibrationExcessive: Boolean
    )

    companion object {
        private const val ACCEL_MOVING_THRESHOLD = 0.22f   // m/s^2
        private const val GYRO_MOVING_THRESHOLD = 0.09f    // rad/s
        private const val ACCEL_EXCESSIVE_THRESHOLD = 2.5f // m/s^2 shock/bump
        private const val GYRO_EXCESSIVE_THRESHOLD = 0.8f  // rad/s rapid turn
    }

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val linearAccelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
    private val gyroSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val rotationSensor =
        sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val lightSensor = sensorManager.getDefaultSensor(Sensor.TYPE_LIGHT)

    private val rotationMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)

    @Volatile private var rawYawRad: Float = 0f
    @Volatile private var yawZeroOffsetRad: Float = 0f
    @Volatile private var linearAccelMag: Float = 0f
    @Volatile private var gyroMag: Float = 0f
    @Volatile private var ambientLux: Float? = null

    @Volatile private var isMoving: Boolean = false
    @Volatile private var motionStartElapsedMs: Long = 0L
    @Volatile private var stillStartElapsedMs: Long = SystemClock.elapsedRealtime()
    @Volatile private var hasQualifiedMotion: Boolean = false
    @Volatile private var triggeredForCurrentStop: Boolean = false
    @Volatile private var lastNotifyElapsedMs: Long = 0L

    @Volatile var listener: Listener? = null

    fun start() {
        stillStartElapsedMs = SystemClock.elapsedRealtime()
        linearAccelSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        gyroSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        rotationSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        lightSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
    }

    fun stop() {
        sensorManager.unregisterListener(this)
    }

    fun zeroYawReference() {
        yawZeroOffsetRad = rawYawRad
    }

    fun resetArrivalArming() {
        hasQualifiedMotion = false
        triggeredForCurrentStop = false
        motionStartElapsedMs = 0L
        stillStartElapsedMs = SystemClock.elapsedRealtime()
    }

    fun currentSnapshot(): Snapshot {
        val now = SystemClock.elapsedRealtime()
        val stillMs = if (isMoving) 0L else (now - stillStartElapsedMs).coerceAtLeast(0L)
        val yaw = normalizeAngleRad(rawYawRad - yawZeroOffsetRad)
        val excessive = linearAccelMag > ACCEL_EXCESSIVE_THRESHOLD || gyroMag > GYRO_EXCESSIVE_THRESHOLD
        return Snapshot(
            yawRad = yaw,
            linearAccelMag = linearAccelMag,
            gyroMag = gyroMag,
            ambientLux = ambientLux,
            isMoving = isMoving,
            stillDurationMs = stillMs,
            hasMovedSinceLastTrigger = hasQualifiedMotion && !triggeredForCurrentStop,
            isVibrationExcessive = excessive
        )
    }

    override fun onSensorChanged(event: SensorEvent) {
        val now = SystemClock.elapsedRealtime()
        when (event.sensor.type) {
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                val x = event.values[0]
                val y = event.values[1]
                val z = event.values[2]
                linearAccelMag = sqrt(x * x + y * y + z * z)
                updateMotionState(now)
            }
            Sensor.TYPE_GYROSCOPE -> {
                val x = event.values[0]
                val y = event.values[1]
                val z = event.values[2]
                gyroMag = sqrt(x * x + y * y + z * z)
                updateMotionState(now)
            }
            Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                SensorManager.getOrientation(rotationMatrix, orientationAngles)
                // Android azimuth is clockwise positive around -Z; negate for standard CCW robotics yaw
                rawYawRad = -orientationAngles[0]
            }
            Sensor.TYPE_LIGHT -> {
                ambientLux = event.values[0]
            }
        }

        if (now - lastNotifyElapsedMs >= 200L) {
            lastNotifyElapsedMs = now
            listener?.onImuUpdated(currentSnapshot())
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun updateMotionState(nowMs: Long) {
        val movingNow =
            linearAccelMag >= ACCEL_MOVING_THRESHOLD || gyroMag >= GYRO_MOVING_THRESHOLD

        if (movingNow) {
            if (!isMoving) {
                isMoving = true
                motionStartElapsedMs = nowMs
            }
            stillStartElapsedMs = nowMs
            if (nowMs - motionStartElapsedMs >= minMotionMsBeforeArrival) {
                hasQualifiedMotion = true
                triggeredForCurrentStop = false
            }
        } else {
            if (isMoving) {
                isMoving = false
                stillStartElapsedMs = nowMs
            }
            val stillDuration = nowMs - stillStartElapsedMs
            if (hasQualifiedMotion && !triggeredForCurrentStop && stillDuration >= stabilizationMs) {
                triggeredForCurrentStop = true
                hasQualifiedMotion = false
                listener?.onStabilizedAfterMotion(currentSnapshot())
            }
        }
    }

    private fun normalizeAngleRad(angle: Float): Float {
        var a = angle
        val twoPi = (2.0 * PI).toFloat()
        while (a > PI) a -= twoPi
        while (a < -PI) a += twoPi
        return a
    }
}
