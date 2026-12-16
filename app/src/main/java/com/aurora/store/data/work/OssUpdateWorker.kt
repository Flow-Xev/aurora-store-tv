/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.data.work

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Parcelable
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.PendingIntentCompat
import androidx.core.content.getSystemService
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.aurora.Constants
import com.aurora.store.ComposeActivity
import com.aurora.store.R
import com.aurora.store.compose.navigation.Screen
import com.aurora.store.data.oss.OssRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.util.concurrent.TimeUnit

/**
 * Once a day, looks for new GitHub/GitLab releases of installed open-source apps and posts a
 * notification. It never downloads or installs anything by itself.
 */
@HiltWorker
class OssUpdateWorker @AssistedInject constructor(
    private val repository: OssRepository,
    @Assisted private val context: Context,
    @Assisted workerParams: WorkerParameters
) : CoroutineWorker(context, workerParams) {

    companion object {
        private const val TAG = "OssUpdateWorker"
        private const val WORK_NAME = "OSS_UPDATE_CHECK"
        private const val NOTIFICATION_ID = 0x0055

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<OssUpdateWorker>(1, TimeUnit.DAYS)
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                )
                .setInitialDelay(2, TimeUnit.HOURS)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }

    override suspend fun doWork(): Result {
        val updates = runCatching { repository.checkUpdates() }
            .onFailure { Log.w(TAG, "Open-source update check failed", it) }
            .getOrElse { return Result.success() }
        if (updates.isEmpty()) return Result.success()

        val names = updates.joinToString(", ") { it.ref.name }
        val intent = Intent(context, ComposeActivity::class.java).apply {
            putExtra(Screen.PARCEL_KEY, Screen.Main(2) as Parcelable)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        val contentIntent = PendingIntentCompat.getActivity(
            context,
            NOTIFICATION_ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT,
            false
        )
        val notification = NotificationCompat.Builder(context, Constants.NOTIFICATION_CHANNEL_UPDATES)
            .setSmallIcon(R.drawable.ic_updates)
            .setContentTitle(
                context.resources.getQuantityString(
                    R.plurals.oss_updates_notification,
                    updates.size,
                    updates.size
                )
            )
            .setContentText(names)
            .setStyle(NotificationCompat.BigTextStyle().bigText(names))
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .build()
        runCatching {
            context.getSystemService<NotificationManager>()?.notify(NOTIFICATION_ID, notification)
        }
        return Result.success()
    }
}
