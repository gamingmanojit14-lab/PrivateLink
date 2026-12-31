package com.example.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.PrivateLinkApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Deferred self-recovery worker scheduled via WorkManager with network constraints.
 * - Wakes Render when sleeping (/health) without touching or deleting local Room data.
 * - Updates device_sync_state status so the UI reflects genuine background recovery attempts.
 * - Automatically retries with exponential backoff if Render or PostgreSQL is temporarily down.
 */
class SyncRecoveryWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext as? PrivateLinkApp ?: return@withContext Result.success()
        val container = app.container
        val hasAccount = runCatching {
            container.repository.getSignalingAuthIdentity() != null
        }.getOrDefault(false)
        if (!hasAccount) return@withContext Result.success()

        val health = container.signalingClient.checkHealth()
        val deviceId = container.preferencesStore.getOrCreateDeviceId()

        if (!health.healthy) {
            container.repository.updateSyncState(
                deviceId = deviceId,
                lastRecoveryState = "WAITING_FOR_SERVER (HTTP ${health.httpCode})"
            )
            return@withContext Result.retry()
        }

        container.repository.updateSyncState(
            deviceId = deviceId,
            lastRecoveryState = "SERVER_READY_RECONNECTING"
        )

        // Ensure the single managed WebSocket reconnects and triggers authenticated sync_request.
        val authIdentity = container.repository.getSignalingAuthIdentity()
        if (authIdentity != null) {
            container.signalingClient.connect(
                userId = authIdentity.first,
                ed25519SpkiBase64 = authIdentity.second,
                challengeSigner = { bytes -> container.repository.signAuthChallenge(bytes) }
            )
        }
        Result.success()
    }

    companion object {
        private const val ONE_TIME_WORK_NAME = "privatelink_sync_recovery_now"
        private const val PERIODIC_WORK_NAME = "privatelink_sync_recovery_periodic"

        fun enqueueImmediate(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = OneTimeWorkRequestBuilder<SyncRecoveryWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                .build()
            runCatching {
                WorkManager.getInstance(context.applicationContext)
                    .enqueueUniqueWork(ONE_TIME_WORK_NAME, ExistingWorkPolicy.KEEP, req)
            }
        }

        fun schedulePeriodic(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = PeriodicWorkRequestBuilder<SyncRecoveryWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            runCatching {
                WorkManager.getInstance(context.applicationContext)
                    .enqueueUniquePeriodicWork(
                        PERIODIC_WORK_NAME,
                        ExistingPeriodicWorkPolicy.KEEP,
                        req
                    )
            }
        }
    }
}
