package com.example.heartratemonitor

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.example.heartratemonitor.databinding.ActivityMainBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity(), HeartRateManager.Listener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var heartRateManager: HeartRateManager
    private lateinit var healthConnectManager: HealthConnectManager

    private var isMeasuring = false
    private var lastFinishedUpdate: HeartRateManager.MeasurementUpdate? = null
    private var isLastResultSynced = false
    private var pendingSyncAfterPermission: HeartRateManager.MeasurementUpdate? = null
    private var pendingEnableAutoSync = false
    private var ignoreSwitchChange = false

    private val requestHealthPermissions by lazy {
        registerForActivityResult(healthConnectManager.createRequestPermissionContract()) { granted ->
            val allGranted = granted.containsAll(healthConnectManager.requiredPermissions)
            if (allGranted) {
                if (pendingEnableAutoSync) {
                    pendingEnableAutoSync = false
                    healthConnectManager.setAutoSyncEnabled(true)
                    setSwitchCheckedSilently(true)
                    binding.tvSyncStatus.setText(R.string.hc_mode_auto)
                }
                val pending = pendingSyncAfterPermission
                pendingSyncAfterPermission = null
                if (pending != null) {
                    syncMeasurement(pending)
                }
            } else {
                if (pendingEnableAutoSync) {
                    pendingEnableAutoSync = false
                    healthConnectManager.setAutoSyncEnabled(false)
                    setSwitchCheckedSilently(false)
                }
                pendingSyncAfterPermission = null
                binding.tvSyncStatus.text = "未授予 Health Connect 写入权限"
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        heartRateManager = HeartRateManager(this)
        heartRateManager.setListener(this)
        healthConnectManager = HealthConnectManager(this)

        // Initialize launcher registration during onCreate
        requestHealthPermissions

        setupHealthSyncUi()

        if (!heartRateManager.hasRequiredSensors()) {
            binding.tvStatus.text = "当前设备缺少加速度计或陀螺仪，无法测量"
            binding.btnAction.isEnabled = false
        }

        binding.btnAction.setOnClickListener {
            if (isMeasuring) {
                heartRateManager.stop()
            } else {
                heartRateManager.start()
            }
        }
    }

    private fun setupHealthSyncUi() {
        val autoEnabled = healthConnectManager.isAutoSyncEnabled()
        setSwitchCheckedSilently(autoEnabled)
        binding.tvSyncStatus.setText(
            if (autoEnabled) R.string.hc_mode_auto else R.string.hc_mode_manual
        )

        binding.switchAutoSync.setOnCheckedChangeListener { _, isChecked ->
            if (ignoreSwitchChange) return@setOnCheckedChangeListener

            if (!isChecked) {
                healthConnectManager.setAutoSyncEnabled(false)
                binding.tvSyncStatus.setText(R.string.hc_mode_manual)
                return@setOnCheckedChangeListener
            }

            when (healthConnectManager.getAvailability()) {
                HealthConnectManager.Availability.UNAVAILABLE -> {
                    setSwitchCheckedSilently(false)
                    binding.tvSyncStatus.text = "当前设备不支持 Health Connect"
                }

                HealthConnectManager.Availability.UPDATE_REQUIRED -> {
                    setSwitchCheckedSilently(false)
                    showInstallHealthConnectDialog()
                }

                HealthConnectManager.Availability.AVAILABLE -> {
                    lifecycleScope.launch {
                        if (healthConnectManager.hasWritePermission()) {
                            healthConnectManager.setAutoSyncEnabled(true)
                            binding.tvSyncStatus.setText(R.string.hc_mode_auto)
                        } else {
                            pendingEnableAutoSync = true
                            requestHealthPermissions.launch(healthConnectManager.requiredPermissions)
                        }
                    }
                }
            }
        }

        binding.btnSyncHealth.setOnClickListener {
            val update = lastFinishedUpdate ?: return@setOnClickListener
            if (!isLastResultSynced) {
                syncMeasurement(update)
            }
        }
    }

    private fun setSwitchCheckedSilently(checked: Boolean) {
        ignoreSwitchChange = true
        binding.switchAutoSync.isChecked = checked
        ignoreSwitchChange = false
    }

    private fun syncMeasurement(update: HeartRateManager.MeasurementUpdate) {
        when (healthConnectManager.getAvailability()) {
            HealthConnectManager.Availability.UNAVAILABLE -> {
                binding.tvSyncStatus.text = "当前设备不支持 Health Connect"
                return
            }

            HealthConnectManager.Availability.UPDATE_REQUIRED -> {
                showInstallHealthConnectDialog()
                return
            }

            HealthConnectManager.Availability.AVAILABLE -> Unit
        }

        lifecycleScope.launch {
            if (!healthConnectManager.hasWritePermission()) {
                pendingSyncAfterPermission = update
                requestHealthPermissions.launch(healthConnectManager.requiredPermissions)
                return@launch
            }

            binding.btnSyncHealth.isEnabled = false
            binding.tvSyncStatus.text = "正在同步到谷歌健康..."

            val result = healthConnectManager.writeHeartRate(
                startTimeMs = update.startTimeMs,
                endTimeMs = update.endTimeMs,
                samples = update.samples
            )
            result.onSuccess {
                isLastResultSynced = true
                binding.btnSyncHealth.isEnabled = false
                binding.btnSyncHealth.setText(R.string.btn_synced_health)
                binding.tvSyncStatus.text =
                    "已同步 ${update.averageHeartRate} 次/分钟 至谷歌健康"
            }.onFailure { error ->
                binding.btnSyncHealth.isEnabled = true
                binding.btnSyncHealth.setText(R.string.btn_sync_health)
                binding.tvSyncStatus.text = "同步失败: ${error.localizedMessage ?: "未知错误"}"
            }
        }
    }

    private fun showInstallHealthConnectDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle("需要安装 Health Connect")
            .setMessage("当前系统需要安装或更新 Google Health Connect 应用后才能同步心率数据。")
            .setPositiveButton("前往安装") { _, _ ->
                runCatching {
                    startActivity(healthConnectManager.createInstallIntent())
                }.onFailure {
                    binding.tvSyncStatus.text = "无法打开应用商店，请手动安装 Health Connect"
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onUpdate(update: HeartRateManager.MeasurementUpdate) {
        when (update.phase) {
            HeartRateManager.Phase.IDLE -> {
                isMeasuring = false
                binding.btnAction.setText(R.string.btn_start)
                binding.progressMeasure.isIndeterminate = false
                binding.progressMeasure.progress = 0
                binding.tvCountdown.text = "准备就绪"
                binding.tvStatus.text = update.message
            }

            HeartRateManager.Phase.PREPARING -> {
                isMeasuring = true
                lastFinishedUpdate = null
                isLastResultSynced = false
                binding.btnSyncHealth.isEnabled = false
                binding.btnSyncHealth.setText(R.string.btn_sync_health)
                binding.btnAction.setText(R.string.btn_stop)
                binding.tvBpm.setText(R.string.bpm_placeholder)
                binding.progressMeasure.isIndeterminate = true
                binding.tvCountdown.text = "正在信号校准..."
                binding.tvStatus.text = update.message
                updateDebugInfo(update)
            }

            HeartRateManager.Phase.MEASURING -> {
                isMeasuring = true
                binding.btnAction.setText(R.string.btn_stop)
                binding.progressMeasure.isIndeterminate = false
                binding.progressMeasure.progress = 25 - update.remainingSeconds
                binding.tvBpm.text = if (update.currentHeartRate > 0) {
                    update.currentHeartRate.toString()
                } else {
                    getString(R.string.bpm_placeholder)
                }
                binding.tvCountdown.text = "剩余 ${update.remainingSeconds} 秒"
                binding.tvStatus.text = update.message
                updateDebugInfo(update)
            }

            HeartRateManager.Phase.FINISHED -> {
                isMeasuring = false
                binding.btnAction.setText(R.string.btn_start)
                binding.progressMeasure.isIndeterminate = false
                binding.progressMeasure.progress = 25
                binding.tvBpm.text = if (update.averageHeartRate > 0) {
                    update.averageHeartRate.toString()
                } else {
                    getString(R.string.bpm_placeholder)
                }
                binding.tvCountdown.text = "测量完成"
                binding.tvStatus.text = if (update.averageHeartRate > 0) {
                    "平均心率: ${update.averageHeartRate} 次/分钟"
                } else {
                    update.message
                }
                vibrateOnce()

                if (update.averageHeartRate > 0 && update.samples.isNotEmpty()) {
                    lastFinishedUpdate = update
                    isLastResultSynced = false
                    binding.btnSyncHealth.isEnabled = true
                    binding.btnSyncHealth.setText(R.string.btn_sync_health)
                    if (healthConnectManager.isAutoSyncEnabled()) {
                        syncMeasurement(update)
                    }
                }
            }

            HeartRateManager.Phase.ERROR -> {
                isMeasuring = false
                binding.btnAction.setText(R.string.btn_start)
                binding.progressMeasure.isIndeterminate = false
                binding.progressMeasure.progress = 0
                binding.tvCountdown.text = "测量失败"
                binding.tvStatus.text = update.message
                updateDebugInfo(update)
            }
        }
    }

    private fun updateDebugInfo(update: HeartRateManager.MeasurementUpdate) {
        binding.tvDebugInfo.text =
            "置信度: ${update.confidence} | 运动状态: ${update.motionStatus} | 告警: ${update.warnStatus}"
    }

    private fun vibrateOnce() {
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            vm.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
        vibrator.vibrate(VibrationEffect.createOneShot(150L, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    override fun onPause() {
        super.onPause()
        if (isMeasuring) {
            heartRateManager.stop()
        }
    }

    override fun onDestroy() {
        heartRateManager.setListener(null)
        heartRateManager.stop()
        super.onDestroy()
    }
}
