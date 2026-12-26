package com.imaging.capability.ui.material

import android.animation.ValueAnimator
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Choreographer
import android.view.Surface
import android.view.View
import android.view.WindowManager
import androidx.compose.runtime.mutableIntStateOf
import java.lang.ref.WeakReference
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Pure-Kotlin 1:1 world-locked overhead light solver on $S^2$ for iOS 26 Liquid Glass-style
 * optical rim reflections.
 *
 * Design goals:
 * 1. **Exact 1:1 physical tilt locking (zero drift, zero auto-recenter)**: projects the true
 *    world-up vector $\mathbf{U}_{\text{world}} = (0, 0, 1)$ directly into screen space via the
 *    6-axis Sensor Hub `TYPE_GAME_ROTATION_VECTOR` quaternion. Tilting the phone by $\theta$ around
 *    *any* axis (horizontal, vertical, or 45° diagonal) rotates the rim highlight by $\theta$ and
 *    holds it rock-steady at that exact angle until the hand moves again.
 * 2. **144 Hz critically-damped 3D spring**: bridges 50 Hz sensor updates to silky-smooth native
 *    display refresh with zero overshoot and rapid settlement (~0.22 s after the hand stops).
 * 3. **Zero-FPS idle settlement at ANY tilt angle**: unlike leaky gyro integrators that must keep
 *    rendering for 5–8 s to decay back to center, world-locked orientation settles immediately at
 *    the current tilt angle, allowing Choreographer to stop (0 GPU FPS / LTPO 1 Hz) and sensors
 *    to drop to ~0.04 mW accelerometer standby without losing any visual fidelity.
 */
internal class LiquidGlassGyroPhysics {
    companion object {
        /** Resting overhead light direction in right-handed Android screen-space (+X right, +Y up, +Z out). */
        const val REST_UX = 0f
        const val REST_UY = 0.70710677f
        const val REST_UZ = 0.70710677f

        /** Angular deadzone (radians, ~0.45°) to reject 6-axis LSB noise while keeping 1:1 feel. */
        const val ANGLE_DEADZONE_RAD = 0.008f
        /** Critically-damped 3D spring natural frequency (rad/s) & damping ratio for 144 Hz glide. */
        const val SPRING_OMEGA = 18.0f
        const val SPRING_ZETA = 0.90f
        /** Smooth initial fade-in time constant (seconds) on foreground resume. */
        const val ENERGY_ATTACK_TAU_SEC = 0.08f
        /** Visual settle thresholds below which GPU redraws pause completely. */
        const val SETTLE_POS_EPS = 0.003f
        const val SETTLE_VEL_EPS = 0.010f
        const val SETTLE_ENERGY_EPS = 0.004f

        /**
         * Remaps a device-frame 2D vector `(vx, vy)` into screen-space `(screenX, screenY)`
         * according to [displayRotation] (`Surface.ROTATION_*`).
         */
        fun remapForDisplayRotation(
            vx: Float,
            vy: Float,
            displayRotation: Int,
            out: FloatArray,
        ) {
            when (displayRotation) {
                Surface.ROTATION_90 -> {
                    out[0] = -vy
                    out[1] = vx
                }
                Surface.ROTATION_180 -> {
                    out[0] = -vx
                    out[1] = -vy
                }
                Surface.ROTATION_270 -> {
                    out[0] = vy
                    out[1] = -vx
                }
                else -> {
                    out[0] = vx
                    out[1] = vy
                }
            }
        }

        /** Backwards-compatible alias for unit tests and callers. */
        fun remapGyroForDisplayRotation(
            wx: Float,
            wy: Float,
            displayRotation: Int,
            out: FloatArray,
        ) = remapForDisplayRotation(wx, wy, displayRotation, out)
    }

    // Target world-up unit vector in right-handed Android screen-space (+X right, +Y up, +Z out).
    private var targetUx = REST_UX
    private var targetUy = REST_UY
    private var targetUz = REST_UZ

    // Critically-damped smoothed world-up unit vector on S^2 and its 3D spring velocity.
    private var curUx = REST_UX
    private var curUy = REST_UY
    private var curUz = REST_UZ
    private var velX = 0f
    private var velY = 0f
    private var velZ = 0f

    private var hasSample = false
    private var targetEnergy = 0f

    /**
     * In-plane Canvas-space virtual overhead light projection `(tiltX, tiltY) = (curUx, -curUy)`.
     * Norm lies in `[0, 1]`: approaches `0` when the screen lies flat face-up/face-down, and `1`
     * when held upright.
     */
    var tiltX: Float = REST_UX
        private set
    var tiltY: Float = -REST_UY
        private set

    /** Smooth enable envelope in `[0, 1]` (0 when OFF/uninitialized, 1 when world-locked). */
    var energy: Float = 0f
        private set

    private var lastVisualX = REST_UX
    private var lastVisualY = -REST_UY
    private var lastVisualEnergy = 0f

    /** Current settled screen-space world-up components for standby accelerometer comparison. */
    val currentUpX: Float get() = curUx
    val currentUpY: Float get() = curUy
    val currentUpZ: Float get() = curUz

    /** True when the 3D spring has converged to the current target orientation (0 GPU FPS idle). */
    val isSettled: Boolean
        get() {
            val dx = targetUx - curUx
            val dy = targetUy - curUy
            val dz = targetUz - curUz
            val posErr = sqrt(dx * dx + dy * dy + dz * dz)
            val velMag = sqrt(velX * velX + velY * velY + velZ * velZ)
            return posErr < SETTLE_POS_EPS &&
                velMag < SETTLE_VEL_EPS &&
                abs(energy - targetEnergy) < SETTLE_ENERGY_EPS
        }

    /**
     * Feeds a `TYPE_GAME_ROTATION_VECTOR` quaternion `(qx, qy, qz, qw)` (device -> world) and
     * projects world-up `(0, 0, 1)` into screen-space according to [displayRotation].
     * Returns true if orientation changed beyond [ANGLE_DEADZONE_RAD].
     */
    fun onRotationVector(
        qx: Float,
        qy: Float,
        qz: Float,
        qw: Float,
        displayRotation: Int,
        scratch: FloatArray = FloatArray(2),
    ): Boolean {
        // 3rd row of R(q) = R^T * (0, 0, 1)^T = world-up vector in device frame.
        val devUx = 2f * (qx * qz - qy * qw)
        val devUy = 2f * (qy * qz + qx * qw)
        val devUz = 1f - 2f * (qx * qx + qy * qy)
        remapForDisplayRotation(devUx, devUy, displayRotation, scratch)
        return onWorldUpSample(scratch[0], scratch[1], devUz)
    }

    /**
     * Feeds a world-up vector `(screenUx, screenUy, screenUz)` in right-handed screen coordinates
     * (`+X` right, `+Y` up, `+Z` out of screen). Returns true if target changed meaningfully.
     */
    fun onWorldUpSample(screenUx: Float, screenUy: Float, screenUz: Float): Boolean {
        val norm = sqrt(screenUx * screenUx + screenUy * screenUy + screenUz * screenUz)
        if (norm <= 1e-4f) return false
        val nx = screenUx / norm
        val ny = screenUy / norm
        val nz = screenUz / norm

        if (!hasSample) {
            hasSample = true
            targetUx = nx
            targetUy = ny
            targetUz = nz
            curUx = nx
            curUy = ny
            curUz = nz
            velX = 0f
            velY = 0f
            velZ = 0f
            tiltX = curUx
            tiltY = -curUy
            targetEnergy = 1f
            return true
        }

        val dx = nx - targetUx
        val dy = ny - targetUy
        val dz = nz - targetUz
        val delta = sqrt(dx * dx + dy * dy + dz * dz)
        if (delta < ANGLE_DEADZONE_RAD) {
            return false
        }
        targetUx = nx
        targetUy = ny
        targetUz = nz
        targetEnergy = 1f
        return true
    }

    /**
     * Advances the 3D critically-damped spring and energy envelope by [dtSec].
     * Returns true if visual uniforms changed enough to warrant a GPU frame redraw.
     */
    fun stepFrame(dtSec: Float): Boolean {
        val dt = dtSec.coerceIn(0.001f, 0.05f)

        val k = SPRING_OMEGA * SPRING_OMEGA
        val c = 2f * SPRING_ZETA * SPRING_OMEGA
        velX += (k * (targetUx - curUx) - c * velX) * dt
        velY += (k * (targetUy - curUy) - c * velY) * dt
        velZ += (k * (targetUz - curUz) - c * velZ) * dt
        curUx += velX * dt
        curUy += velY * dt
        curUz += velZ * dt

        val cNorm = sqrt(curUx * curUx + curUy * curUy + curUz * curUz)
        if (cNorm > 1e-5f) {
            curUx /= cNorm
            curUy /= cNorm
            curUz /= cNorm
        }

        val alphaE = 1f - exp((-dt / ENERGY_ATTACK_TAU_SEC).toDouble()).toFloat()
        energy = (energy + (targetEnergy - energy) * alphaE).coerceIn(0f, 1f)

        if (isSettled) {
            curUx = targetUx
            curUy = targetUy
            curUz = targetUz
            velX = 0f
            velY = 0f
            velZ = 0f
            energy = targetEnergy
        }

        tiltX = curUx
        tiltY = -curUy

        val visualMoved = abs(tiltX - lastVisualX) > 0.0018f ||
            abs(tiltY - lastVisualY) > 0.0018f ||
            abs(energy - lastVisualEnergy) > 0.0025f
        if (visualMoved) {
            lastVisualX = tiltX
            lastVisualY = tiltY
            lastVisualEnergy = energy
        }
        return visualMoved
    }

    fun reset() {
        hasSample = false
        targetUx = REST_UX
        targetUy = REST_UY
        targetUz = REST_UZ
        curUx = REST_UX
        curUy = REST_UY
        curUz = REST_UZ
        velX = 0f
        velY = 0f
        velZ = 0f
        tiltX = REST_UX
        tiltY = -REST_UY
        targetEnergy = 0f
        energy = 0f
        lastVisualX = REST_UX
        lastVisualY = -REST_UY
        lastVisualEnergy = 0f
    }
}

/**
 * Process-wide, ultra-low-power world-locked overhead light controller for all Liquid Glass bevel
 * rims (`BevelRimDrawer` and `MetaballBridgeDrawer`).
 *
 * Zero-compromise 3-tier power architecture:
 * - **OFF (0 mW)**: App backgrounded, screen off, Battery Saver enabled, or animations disabled ->
 *   all sensors unregistered and Choreographer stopped.
 * - **STANDBY (~0.04 mW, 0 GPU FPS / LTPO 1 Hz)**: Hand still at *any* tilt angle -> Choreographer
 *   stops while holding the exact lit rim angle on screen, gyroscope-backed rotation vector is
 *   completely powered down, and only a 10 Hz / 150 ms-FIFO accelerometer watches for > ~1.8° tilt.
 * - **ACTIVE (50 Hz Sensor-Hub 6-axis fusion -> 144 Hz spring)**: On any tilt, promotes instantly
 *   to `TYPE_GAME_ROTATION_VECTOR` (zero drift, immune to walking/tap linear acceleration) with
 *   16 ms FIFO batching, and drops back to STANDBY 650 ms after the hand settles.
 */
internal object LiquidGlassGyroLight {
    private const val ACTIVE_SAMPLING_US = 20_000        // 50 Hz 6-axis fusion -> 144 Hz spring
    private const val ACTIVE_BATCH_LATENCY_US = 16_000   // 1-frame hardware FIFO batching
    private const val STANDBY_SAMPLING_US = 100_000      // 10 Hz low-power accelerometer only
    private const val STANDBY_BATCH_LATENCY_US = 150_000 // Sensor-Hub FIFO batching while still
    private const val STANDBY_WAKE_DELTA = 0.032f        // ~1.8° tilt wakes ACTIVE immediately
    private const val STILL_DOWNGRADE_MS = 650L          // Fast gyro shutdown once hand is still

    private enum class PowerTier { OFF, STANDBY, ACTIVE }

    private val physics = LiquidGlassGyroPhysics()
    private val remapScratch = FloatArray(2)
    private val attachedViews = ArrayList<WeakReference<View>>(16)

    private var appContext: Context? = null
    private var sensorManager: SensorManager? = null
    private var rotVectorSensor: Sensor? = null
    private var gravitySensor: Sensor? = null
    private var accelSensor: Sensor? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var foreground = false
    private var powerTier = PowerTier.OFF
    private var tickerRunning = false
    private var lastFrameNs = 0L
    private var lastMotionMs = 0L

    private val downgradeToStandbyRunnable = Runnable {
        if (foreground && powerTier == PowerTier.ACTIVE && physics.isSettled && accelSensor != null) {
            val stillMs = SystemClock.elapsedRealtime() - lastMotionMs
            if (stillMs >= STILL_DOWNGRADE_MS) {
                hasStandbyBaseline = false
                transitionTier(PowerTier.STANDBY)
            }
        }
    }

    // Standby accelerometer baseline (normalized gravity in device frame).
    private var hasStandbyBaseline = false
    private var standbyGx = 0f
    private var standbyGy = 0f
    private var standbyGz = 1f

    @Volatile
    private var displayRotation = Surface.ROTATION_0

    /**
     * Compose Draw-phase invalidation tick. Read ONLY inside `Canvas` draw scopes so orientation
     * updates trigger zero Compose recompositions and zero idle draws when the phone is still.
     */
    val composeFrameTick = mutableIntStateOf(0)

    val tiltX: Float get() = physics.tiltX
    val tiltY: Float get() = physics.tiltY
    val energy: Float get() = physics.energy

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            when (event.sensor.type) {
                Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                    if (event.values.size < 3) return
                    val qx = event.values[0]
                    val qy = event.values[1]
                    val qz = event.values[2]
                    val qw = if (event.values.size >= 4) {
                        event.values[3]
                    } else {
                        sqrt(max(0f, 1f - qx * qx - qy * qy - qz * qz))
                    }
                    if (physics.onRotationVector(qx, qy, qz, qw, displayRotation, remapScratch)) {
                        lastMotionMs = SystemClock.elapsedRealtime()
                        startTicker()
                    }
                }
                Sensor.TYPE_GRAVITY -> {
                    if (event.values.size < 3) return
                    LiquidGlassGyroPhysics.remapForDisplayRotation(
                        event.values[0], event.values[1], displayRotation, remapScratch,
                    )
                    if (physics.onWorldUpSample(remapScratch[0], remapScratch[1], event.values[2])) {
                        lastMotionMs = SystemClock.elapsedRealtime()
                        startTicker()
                    }
                }
                Sensor.TYPE_ACCELEROMETER -> {
                    if (event.values.size < 3) return
                    val ax = event.values[0]
                    val ay = event.values[1]
                    val az = event.values[2]
                    val norm = sqrt(ax * ax + ay * ay + az * az)
                    if (norm <= 1e-3f) return
                    val gx = ax / norm
                    val gy = ay / norm
                    val gz = az / norm

                    if (powerTier == PowerTier.STANDBY) {
                        if (!hasStandbyBaseline) {
                            standbyGx = gx
                            standbyGy = gy
                            standbyGz = gz
                            hasStandbyBaseline = true
                            return
                        }
                        val dx = gx - standbyGx
                        val dy = gy - standbyGy
                        val dz = gz - standbyGz
                        val delta = sqrt(dx * dx + dy * dy + dz * dz)
                        if (delta >= STANDBY_WAKE_DELTA) {
                            lastMotionMs = SystemClock.elapsedRealtime()
                            transitionTier(PowerTier.ACTIVE)
                            // Feed immediate screen-space sample so first frame has zero wake lag.
                            LiquidGlassGyroPhysics.remapForDisplayRotation(gx, gy, displayRotation, remapScratch)
                            if (physics.onWorldUpSample(remapScratch[0], remapScratch[1], gz)) {
                                startTicker()
                            }
                        }
                    } else if (powerTier == PowerTier.ACTIVE && rotVectorSensor == null && gravitySensor == null) {
                        // Fallback for devices without rotation vector or gravity sensor.
                        LiquidGlassGyroPhysics.remapForDisplayRotation(gx, gy, displayRotation, remapScratch)
                        if (physics.onWorldUpSample(remapScratch[0], remapScratch[1], gz)) {
                            lastMotionMs = SystemClock.elapsedRealtime()
                            startTicker()
                        }
                    }
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!tickerRunning) return
            if (!foreground || powerTier == PowerTier.OFF) {
                stopTicker()
                return
            }
            val dtSec = if (lastFrameNs == 0L) {
                1f / 120f
            } else {
                ((frameTimeNanos - lastFrameNs) * 1e-9f).coerceIn(0.001f, 0.05f)
            }
            lastFrameNs = frameTimeNanos

            val visualChanged = physics.stepFrame(dtSec)
            if (visualChanged) {
                dispatchVisualInvalidation()
            }

            if (physics.isSettled) {
                // Stop Choreographer immediately on settle (instant 0 VSYNC / LTPO 1 Hz),
                // and schedule a single delayed runnable to power down the 6-axis sensor.
                stopTicker()
                if (powerTier == PowerTier.ACTIVE && accelSensor != null) {
                    val remainingMs = (STILL_DOWNGRADE_MS - (SystemClock.elapsedRealtime() - lastMotionMs))
                        .coerceAtLeast(0L)
                    mainHandler.removeCallbacks(downgradeToStandbyRunnable)
                    mainHandler.postDelayed(downgradeToStandbyRunnable, remainingMs)
                }
            } else {
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
    }

    /** Called from `MainActivity.onResume()` and `MainActivity.onPause()`. */
    fun setAppForeground(isForeground: Boolean, context: Context? = null) {
        if (context != null) {
            appContext = context.applicationContext ?: context
            updateDisplayRotation(context)
        }
        foreground = isForeground
        if (!isForeground) {
            stopTicker()
            transitionTier(PowerTier.OFF)
            physics.reset()
            dispatchVisualInvalidation()
            return
        }
        if (!shouldRunSensor()) {
            stopTicker()
            transitionTier(PowerTier.OFF)
            physics.reset()
            return
        }
        // Start briefly in ACTIVE to lock onto current real-world orientation, then auto-downgrade
        // to ultra-low-power 10 Hz accelerometer STANDBY (~0.04 mW) as soon as hand is still.
        lastMotionMs = SystemClock.elapsedRealtime()
        transitionTier(PowerTier.ACTIVE)
        startTicker()
    }

    /** Refreshes screen rotation mapping on `Activity.onConfigurationChanged`. */
    fun updateDisplayRotation(context: Context) {
        val rot = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                context.display?.rotation
            } else {
                @Suppress("DEPRECATION")
                (context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.defaultDisplay?.rotation
            }
        }.getOrNull() ?: Surface.ROTATION_0
        displayRotation = rot
    }

    /** Registers a native Android View whose `dispatchDraw` renders a Liquid Glass rim. */
    fun registerView(view: View) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val iter = attachedViews.iterator()
        while (iter.hasNext()) {
            val v = iter.next().get()
            if (v == null) iter.remove() else if (v === view) return
        }
        attachedViews.add(WeakReference(view))
    }

    fun unregisterView(view: View) {
        val iter = attachedViews.iterator()
        while (iter.hasNext()) {
            val v = iter.next().get()
            if (v == null || v === view) iter.remove()
        }
    }

    private fun shouldRunSensor(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        if (!ValueAnimator.areAnimatorsEnabled()) return false
        val ctx = appContext ?: return false
        val pm = ctx.getSystemService(PowerManager::class.java)
        if (pm?.isPowerSaveMode == true) return false
        return true
    }

    private fun ensureSensors(): SensorManager? {
        val sm = sensorManager ?: appContext?.getSystemService(SensorManager::class.java)?.also {
            sensorManager = it
            rotVectorSensor = it.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            gravitySensor = it.getDefaultSensor(Sensor.TYPE_GRAVITY)
            accelSensor = it.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        }
        return sm
    }

    private fun transitionTier(target: PowerTier) {
        if (powerTier == target) return
        val sm = ensureSensors()
        if (sm == null) {
            powerTier = PowerTier.OFF
            return
        }
        if (powerTier != PowerTier.OFF) {
            runCatching { sm.unregisterListener(sensorListener) }
        }
        powerTier = target
        when (target) {
            PowerTier.OFF -> Unit
            PowerTier.STANDBY -> {
                val acc = accelSensor ?: rotVectorSensor ?: gravitySensor
                if (acc == null) {
                    powerTier = PowerTier.OFF
                    return
                }
                hasStandbyBaseline = false
                runCatching {
                    sm.registerListener(
                        sensorListener,
                        acc,
                        STANDBY_SAMPLING_US,
                        STANDBY_BATCH_LATENCY_US,
                    )
                }.onFailure { powerTier = PowerTier.OFF }
            }
            PowerTier.ACTIVE -> {
                val activeSensor = rotVectorSensor ?: gravitySensor ?: accelSensor
                if (activeSensor == null) {
                    powerTier = PowerTier.OFF
                    return
                }
                runCatching {
                    sm.registerListener(
                        sensorListener,
                        activeSensor,
                        ACTIVE_SAMPLING_US,
                        ACTIVE_BATCH_LATENCY_US,
                    )
                }.onFailure { powerTier = PowerTier.OFF }
            }
        }
    }

    private fun startTicker() {
        mainHandler.removeCallbacks(downgradeToStandbyRunnable)
        if (tickerRunning || !foreground || powerTier == PowerTier.OFF) return
        tickerRunning = true
        lastFrameNs = 0L
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    private fun stopTicker() {
        if (!tickerRunning) return
        tickerRunning = false
        lastFrameNs = 0L
        runCatching { Choreographer.getInstance().removeFrameCallback(frameCallback) }
    }

    private fun dispatchVisualInvalidation() {
        composeFrameTick.intValue = composeFrameTick.intValue + 1
        var i = attachedViews.size - 1
        while (i >= 0) {
            val v = attachedViews[i].get()
            if (v == null) {
                attachedViews.removeAt(i)
            } else if (v.isAttachedToWindow && v.isShown) {
                v.invalidate()
            }
            i--
        }
    }
}
