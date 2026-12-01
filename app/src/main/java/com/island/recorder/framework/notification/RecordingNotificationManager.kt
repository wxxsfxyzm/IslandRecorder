package com.island.recorder.framework.notification

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import com.island.recorder.R
import com.island.recorder.domain.recording.model.TileStyle
import com.island.recorder.framework.privileged.provider.PrivilegedOperationProvider
import com.island.recorder.framework.service.RecorderService
import com.island.recorder.ui.activity.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds

class RecordingNotificationManager(
    private val context: Context,
    private val privilegedOperations: PrivilegedOperationProvider
) {

    private val notificationManager =
        context.getSystemService(NotificationManager::class.java)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val superIslandMutex = Mutex()

    @Volatile
    private var isXmsfNetworkBlocked = false

    private val xmsfUid: Int? by lazy {
        runCatching {
            context.packageManager.getPackageUid(
                XMSF_PACKAGE,
                PackageManager.PackageInfoFlags.of(0)
            )
        }.getOrNull()
    }

    companion object {
        const val CHANNEL_ID = "recording_channel"
        const val NOTIFICATION_ID = 1001
        private const val XMSF_PACKAGE = "com.xiaomi.xmsf"
        private const val SUPER_ISLAND_HIGHLIGHT_COLOR = "#FB382F"
        private const val SUPER_ISLAND_BLOCKING_INTERVAL_MS = 500
        private const val SUPER_ISLAND_LOG_TAG = "IR-Island"
        private const val EXPANDED_ICON_KEY = "miui.focus.pic_recording_profile"
        private const val ACTION_PAUSE_RESUME_REQUEST_CODE = 1
        private const val ACTION_STOP_REQUEST_CODE = 2
        private const val CONTENT_REQUEST_CODE = 3
    }

    init {
        createNotificationChannel()
    }

    fun createRecordingNotification(
        durationMs: Long,
        tileStyle: TileStyle,
        isPaused: Boolean = false,
        bypass: Boolean = false,
        countdownEndsAtMs: Long? = null
    ): Notification {
        val formattedDuration = formatDuration(durationMs)
        val countdownText = countdownEndsAtMs?.let {
            context.getString(R.string.notification_recording_countdown)
        }
        val payload = RecordingNotificationPayload(
            durationMs = durationMs,
            isPaused = isPaused,
            tileStyle = tileStyle,
            title = countdownText ?: context.getString(
                if (isPaused) R.string.notification_paused_title else R.string.notification_recording_title,
                formattedDuration
            ),
            contentText = countdownText ?: context.getString(
                if (isPaused) R.string.notification_paused_message else R.string.notification_recording_message
            ),
            bypassSuperIslandRestriction = bypass,
            countdownEndsAtMs = countdownEndsAtMs
        )
        val actions = createActions(payload)
        return buildNotification(payload, actions)
    }

    fun updateNotification(notification: Notification, bypass: Boolean = false) {
        scope.launch {
            try {
                runWithSuperIslandBypass(bypass) {
                    notificationManager.notify(NOTIFICATION_ID, notification)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Failed to update recording notification")
            }
        }
    }

    suspend fun runWithSuperIslandBypass(
        bypass: Boolean = false,
        block: suspend () -> Unit
    ) = withContext(Dispatchers.IO) {
        superIslandMutex.withLock {
            if (!bypass) {
                block()
                return@withLock
            }

            val preparationStartedAt = SystemClock.elapsedRealtime()
            check(privilegedOperations.refreshSelectedAuthorizerStatus()) {
                "Selected authorizer is unavailable for Super Island notification"
            }
            val targetUid = checkNotNull(xmsfUid) { "XMSF package UID is unavailable" }
            val wasEnabled = checkNotNull(privilegedOperations.isPackageNetworkingEnabled(targetUid)) {
                "Unable to read XMSF firewall state"
            }

            try {
                if (wasEnabled) {
                    // Track restoration before mutating the rule, including partial failures.
                    isXmsfNetworkBlocked = true
                    check(privilegedOperations.setPackageNetworkingEnabled(targetUid, false)) {
                        "Unable to block XMSF networking"
                    }
                }
                check(privilegedOperations.isPackageNetworkingEnabled(targetUid) == false) {
                    "XMSF networking is still enabled"
                }
                Log.i(
                    SUPER_ISLAND_LOG_TAG,
                    "XMSF uid=$targetUid blocked, preparationMs=" +
                        (SystemClock.elapsedRealtime() - preparationStartedAt)
                )
                block()
                Log.i(SUPER_ISLAND_LOG_TAG, "Notification submitted while XMSF is blocked")
                // HyperOS authenticates the foreground notification asynchronously.
                delay(SUPER_ISLAND_BLOCKING_INTERVAL_MS.milliseconds)
            } finally {
                withContext(NonCancellable) {
                    restoreXmsfNetworkIfNeeded()
                }
            }
        }
    }

    suspend fun release() {
        scope.coroutineContext[Job]?.cancelAndJoin()
        superIslandMutex.withLock {
            restoreXmsfNetworkIfNeeded()
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = context.getString(R.string.notification_channel_desc)
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun buildNotification(
        payload: RecordingNotificationPayload,
        actions: RecordingNotificationActions
    ): Notification {
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(payload.title)
            .setSmallIcon(R.drawable.ic_record)
            .setContentIntent(actions.content)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setWhen(payload.timerWhen)
            .setShowWhen(true)
            .setUsesChronometer(!payload.isPaused)
            .setChronometerCountDown(payload.isCountingDown)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
        if (payload.isCountingDown) {
            builder.setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        } else {
            builder.addAction(
                actions.pauseResumeIconRes,
                actions.pauseResumeTitle,
                actions.pauseResume
            )
        }
        builder.addAction(R.drawable.ic_stop, actions.stopTitle, actions.stop)

        return builder.build().apply {
            extras.putAll(buildSuperIslandExtras(payload, actions))
        }
    }

    private fun createActions(payload: RecordingNotificationPayload): RecordingNotificationActions {
        val contentIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            CONTENT_REQUEST_CODE,
            contentIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val pauseResumeAction = if (payload.isPaused) {
            RecorderService.ACTION_RESUME_RECORDING
        } else {
            RecorderService.ACTION_PAUSE_RECORDING
        }
        val pauseResumePendingIntent = PendingIntent.getService(
            context,
            ACTION_PAUSE_RESUME_REQUEST_CODE,
            Intent(context, RecorderService::class.java).apply { action = pauseResumeAction },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopPendingIntent = PendingIntent.getService(
            context,
            ACTION_STOP_REQUEST_CODE,
            Intent(context, RecorderService::class.java).apply {
                action = RecorderService.ACTION_STOP_RECORDING
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return RecordingNotificationActions(
            content = contentPendingIntent,
            pauseResume = pauseResumePendingIntent,
            stop = stopPendingIntent,
            stopTitle = context.getString(
                if (payload.isCountingDown) R.string.cancel else R.string.action_stop
            ),
            pauseResumeTitle = context.getString(
                if (payload.isPaused) R.string.action_resume else R.string.action_pause
            ),
            pauseResumeIconRes = if (payload.isPaused) R.drawable.ic_resume else R.drawable.ic_pause
        )
    }

    private fun buildSuperIslandExtras(
        payload: RecordingNotificationPayload,
        actions: RecordingNotificationActions
    ): Bundle {
        val timerInfo = JSONObject().apply {
            put("timerWhen", payload.timerWhen)
            put(
                "timerType",
                when {
                    payload.isCountingDown -> -1
                    payload.isPaused -> 2
                    else -> 1
                }
            )
            put("timerSystemCurrent", payload.now)
        }
        val tickerIconKey = "miui.focus.pic_ticker"
        val expandedStatus = context.getString(
            when {
                payload.isCountingDown -> R.string.notification_recording_countdown_status
                payload.isPaused -> R.string.notification_paused_status
                else -> R.string.notification_recording_status
            }
        )
        val islandTitle = if (payload.isCountingDown) {
            context.getString(R.string.notification_recording_countdown_island)
        } else {
            null
        }
        val stopIconKey = "miui.focus.pic_stop"
        val pauseResumeIconKey = "miui.focus.pic_pause_resume"
        val pauseResumeIconDarkKey = "miui.focus.pic_pause_resume_dark"

        val focusParam = JSONObject().apply {
            put(
                "param_v2",
                JSONObject().apply {
                    put("protocol", 1)
                    put("updatable", true)
                    put("enableFloat", false)
                    put("business", "screen_recording")
                    put("scene", "recorder")
                    put("content", payload.contentText)
                    put("notifyId", "${context.packageName}$NOTIFICATION_ID")
                    put("islandFirstFloat", false)
                    put("ticker", payload.contentText)
                    put("tickerPic", tickerIconKey)
                    put("tickerPicDark", tickerIconKey)
                    put("param_island", buildSuperIslandArea(timerInfo, tickerIconKey, islandTitle))
                    // Xiaomi template 12: stacked text and timer with a round action button.
                    put(
                        "chatInfo",
                        JSONObject().apply {
                            put("picProfile", EXPANDED_ICON_KEY)
                            // An omitted package uses the sender's launcher icon.
                            // An empty package makes the template hide the badge when lookup fails.
                            put("appIconPkg", "")
                            put("title", expandedStatus)
                            put("timerInfo", timerInfo)
                        }
                    )
                    put(
                        "actions",
                        JSONArray().apply {
                            if (!payload.isCountingDown) {
                                put(
                                    JSONObject().apply {
                                        put("actionIntentType", 0)
                                        put("action", "miui.focus.action_1")
                                        put("type", 0)
                                        put("actionIcon", pauseResumeIconKey)
                                        put("actionIconDark", pauseResumeIconDarkKey)
                                    }
                                )
                            }
                            put(
                                JSONObject().apply {
                                    put("actionIntentType", 0)
                                    put("action", "miui.focus.action_2")
                                    put("type", 0)
                                    put("actionIcon", stopIconKey)
                                    put("actionIconDark", stopIconKey)
                                }
                            )
                        }
                    )
                }
            )
        }

        return Bundle().apply {
            putString("miui.focus.param", focusParam.toString())
            putBundle("miui.focus.actions", buildSuperIslandActions(actions, payload.isCountingDown))
            putBundle("miui.focus.pics", buildSuperIslandPictures(payload))
        }
    }

    private fun buildSuperIslandArea(
        timerInfo: JSONObject,
        tickerIconKey: String,
        title: String?
    ): JSONObject =
        JSONObject().apply {
            put("islandPriority", 1)
            put("islandTimeout", 43200)
            put("islandProperty", 2)
            put("highlightColor", SUPER_ISLAND_HIGHLIGHT_COLOR)
            put(
                "bigIslandArea",
                JSONObject().apply {
                    put(
                        "imageTextInfoLeft",
                        JSONObject().apply {
                            put("type", 1)
                            put(
                                "picInfo",
                                JSONObject().apply {
                                    put("type", 1)
                                    put("pic", tickerIconKey)
                                }
                            )
                            if (title != null) {
                                put("textInfo", JSONObject().put("title", title))
                            }
                        }
                    )
                    put(
                        "sameWidthDigitInfo",
                        JSONObject().apply {
                            put("timerInfo", timerInfo)
                        }
                    )
                }
            )
            put(
                "smallIslandArea",
                JSONObject().apply {
                    put(
                        "picInfo",
                        JSONObject().apply {
                            put("type", 1)
                            put("pic", tickerIconKey)
                        }
                    )
                }
            )
        }

    private fun buildSuperIslandActions(
        actions: RecordingNotificationActions,
        isCountingDown: Boolean
    ): Bundle = Bundle().apply {
        if (!isCountingDown) {
            val pauseResumeAction = Notification.Action.Builder(
                null,
                actions.pauseResumeTitle,
                actions.pauseResume
            ).build()
            putParcelable("miui.focus.action_1", pauseResumeAction)
        }
        val stopAction = Notification.Action.Builder(null, actions.stopTitle, actions.stop).build()
        putParcelable("miui.focus.action_2", stopAction)
    }

    private fun buildSuperIslandPictures(payload: RecordingNotificationPayload): Bundle =
        Bundle().apply {
            val tickerIconRes = if (payload.tileStyle == TileStyle.APP_ICON) {
                R.drawable.ic_focus_ticker
            } else {
                R.drawable.ic_focus_ticker_recorder
            }
            putParcelable(
                "miui.focus.pic_ticker",
                Icon.createWithResource(context, tickerIconRes)
            )
            putParcelable(EXPANDED_ICON_KEY, createExpandedIslandIcon(tickerIconRes))
            if (!payload.isCountingDown) {
                val lightIcon = if (payload.isPaused) {
                    R.drawable.ic_focus_resume_light
                } else {
                    R.drawable.ic_focus_pause_light
                }
                val darkIcon = if (payload.isPaused) {
                    R.drawable.ic_focus_resume
                } else {
                    R.drawable.ic_focus_pause
                }
                putParcelable("miui.focus.pic_pause_resume", Icon.createWithResource(context, lightIcon))
                putParcelable("miui.focus.pic_pause_resume_dark", Icon.createWithResource(context, darkIcon))
            }
            putParcelable(
                "miui.focus.pic_stop",
                Icon.createWithResource(context, R.drawable.ic_focus_stop)
            )
        }

    private fun createExpandedIslandIcon(iconRes: Int): Icon {
        val size = 224
        val inset = 36
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        checkNotNull(context.getDrawable(iconRes)).apply {
            setBounds(inset, inset, size - inset, size - inset)
            draw(Canvas(bitmap))
        }
        return Icon.createWithBitmap(bitmap)
    }

    private fun restoreXmsfNetworkIfNeeded() {
        val targetUid = xmsfUid ?: return
        if (!isXmsfNetworkBlocked) return

        try {
            if (privilegedOperations.setPackageNetworkingEnabled(targetUid, true)) {
                isXmsfNetworkBlocked = false
                Log.i(SUPER_ISLAND_LOG_TAG, "XMSF uid=$targetUid networking restored")
                Timber.d("Restored XMSF network after Super Island bypass")
            } else {
                Timber.e(
                    "Failed to restore XMSF network after Super Island bypass; " +
                        "keeping blocked state for retry"
                )
            }
        } catch (e: Exception) {
            Timber.e(
                e,
                "Failed to restore XMSF network after Super Island bypass; " +
                    "keeping blocked state for retry"
            )
        }
    }

    private fun formatDuration(ms: Long): String {
        val totalSeconds = ms / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            String.format(Locale.ROOT, "%02d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.ROOT, "%02d:%02d", minutes, seconds)
        }
    }

    private data class RecordingNotificationPayload(
        val durationMs: Long,
        val isPaused: Boolean,
        val tileStyle: TileStyle,
        val title: String,
        val contentText: String,
        val bypassSuperIslandRestriction: Boolean,
        val countdownEndsAtMs: Long?
    ) {
        val now: Long = System.currentTimeMillis()
        val isCountingDown: Boolean = countdownEndsAtMs != null
        val timerWhen: Long = countdownEndsAtMs ?: (now - durationMs)
    }

    private data class RecordingNotificationActions(
        val content: PendingIntent,
        val pauseResume: PendingIntent,
        val stop: PendingIntent,
        val stopTitle: String,
        val pauseResumeTitle: String,
        val pauseResumeIconRes: Int
    )
}
