package com.example.heartratemonitor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import com.health.heartrate.nativelibrary.NativeLib
import com.health.heartrate.nativelibrary.paras.AlgoInputData
import com.health.heartrate.nativelibrary.paras.AlgoOutputData

/**
 * Manages inertial sensor sampling (accelerometer + gyroscope at ~200Hz)
 * and feeds data into libmeasure.so via [NativeLib] to compute SCG heart rate.
 */
class HeartRateManager(context: Context) {

    enum class Phase {
        IDLE,
        PREPARING,
        MEASURING,
        FINISHED,
        ERROR
    }

    data class HeartRateSample(
        val timestampMs: Long,
        val bpm: Int
    )

    data class MeasurementUpdate(
        val phase: Phase,
        val currentHeartRate: Int = 0,
        val averageHeartRate: Int = 0,
        val confidence: Int = 0,
        val warnStatus: Int = 0,
        val motionStatus: Int = 0,
        val remainingSeconds: Int = MEASURE_DURATION_SECONDS,
        val message: String = "",
        val startTimeMs: Long = 0L,
        val endTimeMs: Long = 0L,
        val samples: List<HeartRateSample> = emptyList()
    )

    interface Listener {
        fun onUpdate(update: MeasurementUpdate)
    }

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val accSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val gyroSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    private val nativeLib = NativeLib()
    private val algoLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var listener: Listener? = null
    private var isRunning = false
    private var phase = Phase.IDLE

    // Latest accelerometer sample (converted to g)
    @Volatile private var lastAccX = 0.0
    @Volatile private var lastAccY = 0.0
    @Volatile private var lastAccZ = 0.0
    @Volatile private var lastAccTimestampNs = 0L

    // Preparation stability tracking (3 seconds of warnStatus == 0 && motionStatus == 1)
    private var stableStartTimeMs = 0L
    private var measureStartTimeMs = 0L

    // Averaging valid heart rate readings during MEASURING phase
    private var hrSum = 0L
    private var hrCount = 0L
    private val hrSamples = mutableListOf<HeartRateSample>()
    private var lastSampleTimeMs = 0L

    private val timerRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            if (phase == Phase.MEASURING) {
                val elapsedSec = ((System.currentTimeMillis() - measureStartTimeMs) / 1000L).toInt()
                val remaining = (MEASURE_DURATION_SECONDS - elapsedSec).coerceAtLeast(0)
                if (remaining == 0) {
                    finishMeasurement()
                    return
                }
            }
            mainHandler.postDelayed(this, 500L)
        }
    }

    private val accListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            if (!isRunning || event == null) return
            lastAccX = (event.values[0] / GRAVITY).toDouble()
            lastAccY = (event.values[1] / GRAVITY).toDouble()
            lastAccZ = (event.values[2] / GRAVITY).toDouble()
            lastAccTimestampNs = event.timestamp
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    private val gyroListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            if (!isRunning || event == null) return

            val input = AlgoInputData().apply {
                xGyro = event.values[0].toDouble()
                yGyro = event.values[1].toDouble()
                zGyro = event.values[2].toDouble()
                gyroTimeStampMs = event.timestamp
                xAcc = lastAccX
                yAcc = lastAccY
                zAcc = lastAccZ
                accTimeStampMs = lastAccTimestampNs
            }

            val output = AlgoOutputData()
            synchronized(algoLock) {
                if (!isRunning) return
                nativeLib.heartRateCalculate(input, output)
            }

            handleAlgoOutput(output)
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    fun hasRequiredSensors(): Boolean = accSensor != null && gyroSensor != null

    fun setListener(listener: Listener?) {
        this.listener = listener
    }

    fun start() {
        if (isRunning) return
        if (!hasRequiredSensors()) {
            notifyUpdate(
                MeasurementUpdate(
                    phase = Phase.ERROR,
                    message = "设备缺少加速度计或陀螺仪传感器，无法进行测量"
                )
            )
            return
        }

        isRunning = true
        phase = Phase.PREPARING
        stableStartTimeMs = 0L
        measureStartTimeMs = 0L
        hrSum = 0L
        hrCount = 0L
        hrSamples.clear()
        lastSampleTimeMs = 0L

        sensorManager.registerListener(accListener, accSensor, SAMPLING_PERIOD_US)
        sensorManager.registerListener(gyroListener, gyroSensor, SAMPLING_PERIOD_US)
        mainHandler.post(timerRunnable)

        notifyUpdate(
            MeasurementUpdate(
                phase = Phase.PREPARING,
                message = "请平躺或静坐，将手机紧贴左侧前胸保持静止"
            )
        )
    }

    fun stop() {
        if (!isRunning) return
        cleanupSensorsAndAlgo()
        phase = Phase.IDLE
        notifyUpdate(MeasurementUpdate(phase = Phase.IDLE, message = "已停止测量"))
    }

    private fun handleAlgoOutput(output: AlgoOutputData) {
        val now = System.currentTimeMillis()
        when (phase) {
            Phase.PREPARING -> {
                if (output.warnStatus == 0 && output.motionStatus == 1) {
                    if (stableStartTimeMs == 0L) {
                        stableStartTimeMs = now
                    } else if (now - stableStartTimeMs >= PREPARE_STABLE_MS) {
                        phase = Phase.MEASURING
                        measureStartTimeMs = now
                    }
                } else {
                    stableStartTimeMs = 0L
                }

                val hint = if (output.warnStatus != 0) {
                    "信号不稳定，请将手机紧贴左侧前胸并保持静止"
                } else {
                    "正在校准信号，请保持静止..."
                }
                notifyUpdate(
                    MeasurementUpdate(
                        phase = phase,
                        currentHeartRate = output.heartRate,
                        confidence = output.hrConfidence,
                        warnStatus = output.warnStatus,
                        motionStatus = output.motionStatus,
                        remainingSeconds = MEASURE_DURATION_SECONDS,
                        message = hint
                    )
                )
            }

            Phase.MEASURING -> {
                // warnStatus 2, 3, 4 indicate severe interruption / out-of-range in OPPO Health
                if (output.warnStatus in 2..4) {
                    finishMeasurement(earlyWarning = true, lastOutput = output)
                    return
                }

                if (output.warnStatus == 0 && output.heartRate > 0) {
                    hrSum += output.heartRate
                    hrCount++
                    if (now - lastSampleTimeMs >= 1000L) {
                        hrSamples.add(HeartRateSample(timestampMs = now, bpm = output.heartRate))
                        lastSampleTimeMs = now
                    }
                }

                val elapsedSec = ((now - measureStartTimeMs) / 1000L).toInt()
                val remaining = (MEASURE_DURATION_SECONDS - elapsedSec).coerceAtLeast(0)
                val avg = if (hrCount > 0) (hrSum / hrCount).toInt() else output.heartRate

                val hint = if (output.warnStatus == 0) {
                    "正在测量心率，请继续保持静止..."
                } else {
                    "检测到晃动，请贴紧前胸保持稳定"
                }

                notifyUpdate(
                    MeasurementUpdate(
                        phase = Phase.MEASURING,
                        currentHeartRate = output.heartRate,
                        averageHeartRate = avg,
                        confidence = output.hrConfidence,
                        warnStatus = output.warnStatus,
                        motionStatus = output.motionStatus,
                        remainingSeconds = remaining,
                        message = hint
                    )
                )
            }

            else -> Unit
        }
    }

    private fun finishMeasurement(
        earlyWarning: Boolean = false,
        lastOutput: AlgoOutputData? = null
    ) {
        val avgHr = if (hrCount > 0) (hrSum / hrCount).toInt() else (lastOutput?.heartRate ?: 0)
        val endTimeMs = System.currentTimeMillis()
        val startTimeMs = if (measureStartTimeMs > 0L) measureStartTimeMs else (endTimeMs - 1000L)
        val collectedSamples = if (hrSamples.isNotEmpty()) {
            hrSamples.toList()
        } else if (avgHr > 0) {
            listOf(HeartRateSample(timestampMs = endTimeMs, bpm = avgHr))
        } else {
            emptyList()
        }
        cleanupSensorsAndAlgo()

        if (earlyWarning && avgHr == 0) {
            phase = Phase.ERROR
            notifyUpdate(
                MeasurementUpdate(
                    phase = Phase.ERROR,
                    warnStatus = lastOutput?.warnStatus ?: 0,
                    message = "测量中断（信号异常或晃动过大），请重试"
                )
            )
        } else {
            phase = Phase.FINISHED
            notifyUpdate(
                MeasurementUpdate(
                    phase = Phase.FINISHED,
                    currentHeartRate = avgHr,
                    averageHeartRate = avgHr,
                    remainingSeconds = 0,
                    message = if (avgHr > 0) "测量完成" else "未能测出有效心率，请贴紧左胸重试",
                    startTimeMs = startTimeMs,
                    endTimeMs = endTimeMs,
                    samples = collectedSamples
                )
            )
        }
    }

    private fun cleanupSensorsAndAlgo() {
        isRunning = false
        mainHandler.removeCallbacks(timerRunnable)
        sensorManager.unregisterListener(accListener)
        sensorManager.unregisterListener(gyroListener)
        synchronized(algoLock) {
            nativeLib.heartRateReset()
        }
    }

    private fun notifyUpdate(update: MeasurementUpdate) {
        mainHandler.post {
            listener?.onUpdate(update)
        }
    }

    companion object {
        private const val GRAVITY = 9.8f
        private const val SAMPLING_PERIOD_US = 5000 // ~200 Hz
        private const val PREPARE_STABLE_MS = 3000L
        private const val MEASURE_DURATION_SECONDS = 25
    }
}
