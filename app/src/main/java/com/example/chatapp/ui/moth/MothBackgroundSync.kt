package com.example.chatapp.ui.moth

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.chatapp.R
import com.google.firebase.FirebaseApp
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.tasks.await
import java.util.concurrent.TimeUnit

object MothBackgroundSync {
    private const val PREFS_NAME = "moth_session_prefs"
    private const val KEY_LOGGED_IN_USER = "logged_in_username"
    private const val KEY_MSG_NOTIF = "pref_msg_notifications"
    private const val KEY_CALL_NOTIF = "pref_call_notifications"
    private const val KEY_WISH_NOTIF_ENABLED = "pref_wish_notif_enabled"
    private const val KEY_LAST_NOTIFIED_CALL_ID = "bg_last_notified_call_id"
    private const val KEY_LAST_NOTIFIED_CALL_AT = "bg_last_notified_call_at"
    private const val UNIQUE_PERIODIC_WORK = "farlight_background_sync_periodic"

    private const val LEGACY_BG_NOTIF_ID = 44019

    internal data class BgConfig(
        val username: String,
        val msgNotifEnabled: Boolean,
        val callNotifEnabled: Boolean,
        val wishNotifEnabled: Boolean = false,
    ) {
        val shouldRun: Boolean
            get() = username.isNotBlank() && (msgNotifEnabled || callNotifEnabled || wishNotifEnabled)
    }

    internal fun readConfig(context: Context): BgConfig {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return BgConfig(
            username = prefs.getString(KEY_LOGGED_IN_USER, "")?.trim()?.lowercase().orEmpty(),
            msgNotifEnabled = prefs.getBoolean(KEY_MSG_NOTIF, true),
            callNotifEnabled = prefs.getBoolean(KEY_CALL_NOTIF, true),
            wishNotifEnabled = prefs.getBoolean(KEY_WISH_NOTIF_ENABLED, false),
        )
    }

    fun syncState(context: Context) {
        val appCtx = context.applicationContext
        cleanupLegacyForegroundService(appCtx)
        val cfg = readConfig(appCtx)
        if (!cfg.shouldRun) {
            cancelWorker(appCtx)
            return
        }
        schedulePeriodicWorker(appCtx)
    }

    fun onUiAttached(context: Context) {
        syncState(context)
    }

    fun onUiDetached(context: Context) {
        syncState(context)
    }

    fun scheduleWorkerIfNeeded(context: Context) {
        val appCtx = context.applicationContext
        cleanupLegacyForegroundService(appCtx)
        if (readConfig(appCtx).shouldRun) {
            schedulePeriodicWorker(appCtx)
        }
    }

    fun onBootOrPackageReplaced(context: Context) {
        val appCtx = context.applicationContext
        cleanupLegacyForegroundService(appCtx)
        if (!readConfig(appCtx).shouldRun) return
        schedulePeriodicWorker(appCtx)
    }

    private fun cleanupLegacyForegroundService(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.cancel(LEGACY_BG_NOTIF_ID)
        if (nm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { nm.deleteNotificationChannel("farlight_background_v1") }
            runCatching { nm.deleteNotificationChannel("farlight_background_v2") }
        }
    }

    internal fun schedulePeriodicWorker(context: Context) {
        try {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = PeriodicWorkRequestBuilder<MothSyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                UNIQUE_PERIODIC_WORK,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        } catch (_: Exception) {}
    }

    private fun cancelWorker(context: Context) {
        try {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(UNIQUE_PERIODIC_WORK)
        } catch (_: Exception) {}
    }

    internal fun wasCallNotifiedRecently(context: Context, callId: String): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastId = prefs.getString(KEY_LAST_NOTIFIED_CALL_ID, "") ?: ""
        val lastAt = prefs.getLong(KEY_LAST_NOTIFIED_CALL_AT, 0L)
        return lastId == callId && (System.currentTimeMillis() - lastAt) < 180_000L
    }

    internal fun markCallNotified(context: Context, callId: String) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_NOTIFIED_CALL_ID, callId)
            .putLong(KEY_LAST_NOTIFIED_CALL_AT, System.currentTimeMillis())
            .apply()
    }
}

class MothSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val cfg = MothBackgroundSync.readConfig(applicationContext)
        if (!cfg.shouldRun) return Result.success()
        if (MothState.isUiForegroundFor(cfg.username)) return Result.success()

        return try {
            try {
                FirebaseApp.initializeApp(applicationContext)
            } catch (_: Exception) {}
            val db = FirebaseFirestore.getInstance(
                applicationContext.getString(R.string.firestore_database_id)
            )

            val relaySnap = db.collection("relay_messages")
                .whereEqualTo("recipientUsername", cfg.username)
                .get()
                .await()
            if (relaySnap.documents.isNotEmpty()) {
                MothState.processIncomingRelayBatchAwait(applicationContext, relaySnap.documents)
            }

            if (cfg.callNotifEnabled && !MothState.isUiForegroundFor(cfg.username)) {
                val callSnap = db.collection("call_sessions")
                    .whereEqualTo("callee", cfg.username)
                    .get()
                    .await()
                val nowLocalMs = System.currentTimeMillis()
                val ringingDoc = callSnap.documents
                    .sortedByDescending { it.getLong("createdAt") ?: 0L }
                    .firstOrNull { d ->
                        val status = d.getString("status") ?: ""
                        if (status != "RINGING") return@firstOrNull false
                        val serverTs = d.getTimestamp("serverCreatedAt")?.toDate()?.time
                        if (serverTs != null) {
                            (nowLocalMs - serverTs) in -60_000L..120_000L
                        } else {
                            val created = d.getLong("createdAt") ?: nowLocalMs
                            kotlin.math.abs(nowLocalMs - created) < 120_000L
                        }
                    }
                if (ringingDoc != null) {
                    val caller = ringingDoc.getString("caller")?.removePrefix("@")?.lowercase().orEmpty()
                    val callTypeStr = ringingDoc.getString("callType") ?: CallType.VOICE.name
                    val callType = try { CallType.valueOf(callTypeStr) } catch (_: Exception) { CallType.VOICE }
                    if (caller.isNotBlank() &&
                        !MothBackgroundSync.wasCallNotifiedRecently(applicationContext, ringingDoc.id)
                    ) {
                        MothBackgroundSync.markCallNotified(applicationContext, ringingDoc.id)
                        MothState.postIncomingCallNotification(applicationContext, caller, callType)
                    }
                }
            }

            if (cfg.wishNotifEnabled && !MothState.isUiForegroundFor(cfg.username)) {
                MothState.refreshWishNotificationFromFirestore(applicationContext, cfg.username)
            }

            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }
}

class MothBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            MothBackgroundSync.onBootOrPackageReplaced(context.applicationContext)
        }
    }
}
