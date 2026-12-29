package com.example.heartratemonitor

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContract
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.HeartRateRecord
import java.time.Instant
import java.time.ZoneId

/**
 * Encapsulates Health Connect availability checks, permission handling,
 * sync preference persistence, and writing [HeartRateRecord] entries.
 */
class HealthConnectManager(private val context: Context) {

    enum class Availability {
        AVAILABLE,
        UPDATE_REQUIRED,
        UNAVAILABLE
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    val requiredPermissions: Set<String> = setOf(
        HealthPermission.getWritePermission(HeartRateRecord::class)
    )

    fun getAvailability(): Availability {
        return when (HealthConnectClient.getSdkStatus(context, PROVIDER_PACKAGE_NAME)) {
            HealthConnectClient.SDK_AVAILABLE -> Availability.AVAILABLE
            HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> Availability.UPDATE_REQUIRED
            else -> Availability.UNAVAILABLE
        }
    }

    fun isAutoSyncEnabled(): Boolean = prefs.getBoolean(KEY_AUTO_SYNC, false)

    fun setAutoSyncEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_SYNC, enabled).apply()
    }

    fun createRequestPermissionContract(): ActivityResultContract<Set<String>, Set<String>> {
        return PermissionController.createRequestPermissionResultContract(PROVIDER_PACKAGE_NAME)
    }

    fun createInstallIntent(): Intent {
        val uri = Uri.parse(
            "market://details?id=$PROVIDER_PACKAGE_NAME&url=healthconnect%3A%2F%2Fonboarding"
        )
        return Intent(Intent.ACTION_VIEW, uri).apply {
            setPackage("com.android.vending")
            putExtra("overlay", true)
            putExtra("callerId", context.packageName)
        }
    }

    suspend fun hasWritePermission(): Boolean {
        if (getAvailability() != Availability.AVAILABLE) return false
        val client = HealthConnectClient.getOrCreate(context)
        val granted = client.permissionController.getGrantedPermissions()
        return granted.containsAll(requiredPermissions)
    }

    suspend fun writeHeartRate(
        startTimeMs: Long,
        endTimeMs: Long,
        samples: List<HeartRateManager.HeartRateSample>
    ): Result<Unit> {
        if (samples.isEmpty()) {
            return Result.failure(IllegalArgumentException("没有可写入的有效心率数据"))
        }
        if (getAvailability() != Availability.AVAILABLE) {
            return Result.failure(IllegalStateException("当前设备未安装或不支持 Health Connect"))
        }

        return runCatching {
            val client = HealthConnectClient.getOrCreate(context)
            val startInstant = Instant.ofEpochMilli(startTimeMs)
            val rawEndInstant = Instant.ofEpochMilli(endTimeMs)
            val endInstant = if (rawEndInstant.isAfter(startInstant)) {
                rawEndInstant
            } else {
                startInstant.plusMillis(1)
            }

            val zoneId = ZoneId.systemDefault()
            val startOffset = zoneId.rules.getOffset(startInstant)
            val endOffset = zoneId.rules.getOffset(endInstant)

            val hcSamples = samples.map { sample ->
                val sampleInstant = Instant.ofEpochMilli(sample.timestampMs)
                    .coerceIn(startInstant, endInstant)
                HeartRateRecord.Sample(
                    time = sampleInstant,
                    beatsPerMinute = sample.bpm.toLong()
                )
            }

            val record = HeartRateRecord(
                startTime = startInstant,
                startZoneOffset = startOffset,
                endTime = endInstant,
                endZoneOffset = endOffset,
                samples = hcSamples
            )
            client.insertRecords(listOf(record))
        }
    }

    companion object {
        private const val PROVIDER_PACKAGE_NAME = "com.google.android.apps.healthdata"
        private const val PREFS_NAME = "health_connect_prefs"
        private const val KEY_AUTO_SYNC = "auto_sync_enabled"
    }
}
