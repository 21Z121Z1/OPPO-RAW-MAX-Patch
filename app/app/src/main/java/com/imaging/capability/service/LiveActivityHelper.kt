package com.imaging.capability.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.imaging.capability.MainActivity
import com.imaging.capability.R

/**
 * Standard Android Live Updates (promoted ongoing notification — the "live activity" ColorOS 17 adapts into Fluid Cloud).
 * Uses ONLY public AOSP APIs: Notification.ProgressStyle + ongoing + contentTitle + shortCriticalText
 * + extra "android.requestPromotedOngoing" (android.requestPromotedOngoing / setRequestPromotedOngoing on API 36.1+).
 */
object LiveActivityHelper {
    const val CHANNEL_PROGRESS = "rawjxl_live_progress"
    const val CHANNEL_STATUS = "rawjxl_status_done"
    const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"
    const val FLAG_PROMOTED_ONGOING = 262144
    const val PERM_POST_PROMOTED_NOTIFICATIONS = "android.permission.POST_PROMOTED_NOTIFICATIONS"

    private const val PREFS = "live_activity_prefs"
    private const val KEY_DISMISSED = "dismissed_for_current_batch"

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val progressChannel = NotificationChannel(
            CHANNEL_PROGRESS,
            context.getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT, // NEVER IMPORTANCE_MIN (blocks promotion)
        ).apply {
            description = context.getString(R.string.notification_channel_desc)
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null) // silent ongoing updates, still DEFAULT importance
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(progressChannel)

        val statusChannel = NotificationChannel(
            CHANNEL_STATUS,
            context.getString(R.string.notification_channel_summary),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "任务完成提醒"
            setShowBadge(true)
        }
        nm.createNotificationChannel(statusChannel)
    }

    fun clearDismissedForNewBatch(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_DISMISSED, false).apply()
    }

    fun markDismissedForBatch(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_DISMISSED, true).apply()
    }

    fun isDismissedForBatch(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_DISMISSED, false)

    data class LiveStatus(
        val postNotificationsGranted: Boolean,
        val promotedPermissionGranted: Boolean,
        val sampleHasPromotableCharacteristics: Boolean,
        val activeOngoingPosted: Boolean,
        val activeIsRequestingPromoted: Boolean,
        val activeHasFlagPromoted: Boolean,
        val usesRequestPromotedRule: Boolean = false,
        val sampleIsColorized: Boolean = false,
        val activeIsPromotedOngoingReflect: Boolean = false,
        val postPromotedRuntimePermGranted: Boolean = false,
    )

    /**
     * Detects whether the framework uses the modern requestPromotedOngoing rule
     * (ColorOS 17 and AOSP 16.1+) vs the legacy API 36.0 colorized rule.
     *
     * Verified from ColorOS 17 framework.jar (Notification.java:1497):
     *   hasPromotableCharacteristics() = isRequestPromotedOngoing() && isOngoingEvent() && hasTitle()
     *       && hasPromotableStyle() && !isGroupSummary() && !containsCustomViews() && !isColorizedRequested()
     * Verified from stock AOSP API 36.0 framework.jar:
     *   hasPromotableCharacteristics() = ... && isColorizedRequested() && hasPromotableStyle()
     */
    @Volatile
    private var cachedModernRule: Boolean? = null

    fun usesModernRequestPromotedRule(context: Context): Boolean {
        cachedModernRule?.let { return it }
        val res = if (Build.VERSION.SDK_INT < 36) {
            false
        } else {
            val hasMethod = try {
                Notification::class.java.getMethod("isRequestPromotedOngoing")
                true
            } catch (_: Throwable) { false }
            val hasPerm = try {
                context.packageManager.getPermissionInfo(PERM_POST_PROMOTED_NOTIFICATIONS, 0) != null
            } catch (_: Throwable) { false }
            hasMethod || hasPerm
        }
        cachedModernRule = res
        return res
    }

    /** Exact ColorOS 17 hasPromotableCharacteristics() predicate, computed with public fields/extras only. */
    fun matchesColorOs17PromotableCharacteristics(n: Notification): Boolean {
        val req = n.extras.getBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, false)
        val ongoing = (n.flags and Notification.FLAG_ONGOING_EVENT) != 0
        val hasTitle = !android.text.TextUtils.isEmpty(n.extras.getCharSequence(Notification.EXTRA_TITLE))
        val hasStyle = try { Notification::class.java.getMethod("hasPromotableStyle").invoke(n) as? Boolean ?: true } catch (_: Throwable) { true }
        val notSummary = (n.flags and Notification.FLAG_GROUP_SUMMARY) == 0
        val noCustom = n.contentView == null && n.bigContentView == null && n.headsUpContentView == null
        val notColorized = !n.extras.getBoolean(Notification.EXTRA_COLORIZED, false)
        return req && ongoing && hasTitle && hasStyle && notSummary && noCustom && notColorized
    }

    private fun reflectIsPromotedOngoing(n: Notification): Boolean {
        return try {
            val m = Notification::class.java.getMethod("isPromotedOngoing")
            (m.invoke(n) as? Boolean) ?: ((n.flags and FLAG_PROMOTED_ONGOING) != 0)
        } catch (_: Throwable) {
            (n.flags and FLAG_PROMOTED_ONGOING) != 0
        }
    }

    fun buildProgressNotification(
        context: Context,
        title: String,
        text: String,
        shortCriticalText: String,
        percent: Int,
        indeterminate: Boolean,
        requestPromoted: Boolean,
    ): Notification {
        ensureChannels(context)

        val openIntent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val contentPi = PendingIntent.getActivity(
            context, 4101, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val deleteIntent = Intent(context, LiveDismissReceiver::class.java).setAction(LiveDismissReceiver.ACTION_DISMISS)
        val deletePi = PendingIntent.getBroadcast(
            context, 4102, deleteIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val modernRule = usesModernRequestPromotedRule(context)
        val builder = Notification.Builder(context, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_rawjxl)
            .setContentTitle(if (title.isBlank()) "集团影像能力" else title) // non-null contentTitle mandatory
            .setContentText(text)
            .setOngoing(true) // ongoing mandatory for promoted ongoing
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(contentPi)
            .setDeleteIntent(deletePi)
            // ColorOS 17 explicitly REQUIRES !isColorizedRequested(); legacy AOSP 36.0 requires setColorized(true).
            .setColorized(!modernRule)

        if (Build.VERSION.SDK_INT >= 36) {
            // ProgressStyle is the official Android Live Updates progress template (no custom RemoteViews)
            val style = Notification.ProgressStyle()
                .setProgress(percent.coerceIn(0, 100))
                .setProgressIndeterminate(indeterminate)
                .setStyledByProgress(false)
            builder.setStyle(style)

            // Short critical text renders inside status bar chip / ColorOS Fluid Cloud capsule (width <= ~96dp)
            if (shortCriticalText.isNotBlank()) {
                builder.setShortCriticalText(shortCriticalText.take(8))
            }
        } else {
            // API 30-35 have no ProgressStyle / shortCriticalText; keep a standard progress notification.
            builder.setProgress(100, percent.coerceIn(0, 100), indeterminate)
            if (text.isNotBlank()) builder.setStyle(Notification.BigTextStyle().bigText(text))
        }

        if (Build.VERSION.SDK_INT >= 36 && requestPromoted) {
            // NEVER gate this extra on canPostPromotedNotifications(): ColorOS 17 checks isRequestPromotedOngoing()
            // first inside hasPromotableCharacteristics(). Equivalent to Builder.setRequestPromotedOngoing(true).
            builder.extras.putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
            if (!modernRule) {
                // Legacy AOSP 36.0 status bar chip uses colorized background accent.
                builder.setColor(0xFF0E7A5F.toInt())
            }
        }

        return builder.build()
    }

    fun buildDoneNotification(context: Context, title: String, text: String, requestPromoted: Boolean): Notification {
        ensureChannels(context)
        val openIntent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pi = PendingIntent.getActivity(
            context, 4103, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val b = Notification.Builder(context, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat_rawjxl)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .setContentIntent(pi)
        if (Build.VERSION.SDK_INT >= 36 && requestPromoted) {
            b.extras.putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, false)
        }
        return b.build()
    }

    data class LivePermissionState(
        val postNotificationsGranted: Boolean,
        val promotedPermissionGranted: Boolean,
    )

    /** Fast local permission check (zero NotificationManager IPC, safe on any thread). */
    fun isPostNotificationsGranted(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 33) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true

    /**
     * Lightweight permission-only query for Settings / About UI without building a throwaway
     * Notification.ProgressStyle or fetching all activeNotifications over Binder.
     */
    fun queryPermissionState(context: Context): LivePermissionState {
        val postGranted = isPostNotificationsGranted(context)
        val promotedGranted = if (Build.VERSION.SDK_INT >= 36) {
            runCatching {
                context.getSystemService(NotificationManager::class.java)?.canPostPromotedNotifications() == true
            }.getOrDefault(false)
        } else false
        return LivePermissionState(
            postNotificationsGranted = postGranted,
            promotedPermissionGranted = promotedGranted,
        )
    }

    fun queryLiveStatus(context: Context, ongoingNotifId: Int): LiveStatus {
        val nm = context.getSystemService(NotificationManager::class.java)
        val postGranted = if (Build.VERSION.SDK_INT >= 33) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true
        val modernRule = usesModernRequestPromotedRule(context)
        val hasPermDeclared = try {
            context.packageManager.getPermissionInfo(PERM_POST_PROMOTED_NOTIFICATIONS, 0) != null
        } catch (_: Throwable) { false }
        val runtimePermGranted = if (hasPermDeclared) {
            context.checkSelfPermission(PERM_POST_PROMOTED_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else false
        val promotedGranted = if (Build.VERSION.SDK_INT >= 36) {
            // Must reflect real NMS canPostPromotedNotifications() (AppOps 163 "流体云显示实时活动"),
            // NOT just normal runtime permission granted=true.
            nm?.canPostPromotedNotifications() == true
        } else false

        val sample = buildProgressNotification(
            context, "集团影像能力示例", "Live Updates 实时活动测试", "50%", 50, false, true,
        )
        val sampleOk = if (Build.VERSION.SDK_INT >= 36) sample.hasPromotableCharacteristics() else false

        var activeOngoing = false
        var activeReqPromoted = false
        var activeFlagPromoted = false
        var activePromotedReflect = false
        try {
            val active = nm?.activeNotifications ?: emptyArray()
            for (sbn in active) {
                if (sbn.id == ongoingNotifId) {
                    val n = sbn.notification
                    activeOngoing = (n.flags and Notification.FLAG_ONGOING_EVENT) != 0
                    activeFlagPromoted = (n.flags and FLAG_PROMOTED_ONGOING) != 0
                    activePromotedReflect = reflectIsPromotedOngoing(n)
                    activeReqPromoted = n.extras.getBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, false)
                }
            }
        } catch (_: Exception) { }

        return LiveStatus(
            postNotificationsGranted = postGranted,
            promotedPermissionGranted = promotedGranted,
            sampleHasPromotableCharacteristics = sampleOk,
            activeOngoingPosted = activeOngoing,
            activeIsRequestingPromoted = activeReqPromoted,
            activeHasFlagPromoted = activeFlagPromoted,
            usesRequestPromotedRule = modernRule,
            sampleIsColorized = sample.extras.getBoolean(Notification.EXTRA_COLORIZED, false),
            activeIsPromotedOngoingReflect = activePromotedReflect,
            postPromotedRuntimePermGranted = runtimePermGranted,
        )
    }

    fun openPromotedSettings(context: Context): Boolean {
        // On ColorOS 17 verified: ACTION_APP_NOTIFICATION_SETTINGS opens the page containing
        // the switch "流体云显示实时活动" right below "允许通知".
        val intents = listOf(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
                putExtra("android.provider.extra.APP_PACKAGE", context.packageName)
                putExtra(Intent.EXTRA_PACKAGE_NAME, context.packageName)
            },
            Intent("android.settings.APP_NOTIFICATION_PROMOTION_SETTINGS", Uri.parse("package:${context.packageName}")),
            Intent("android.settings.APP_NOTIFICATION_PROMOTION_SETTINGS"),
        )
        for (i in intents) {
            try {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(i)
                return true
            } catch (_: Throwable) { }
        }
        return false
    }

    fun openNotificationSettings(context: Context): Boolean {
        return try {
            val i = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS, Uri.parse("package:${context.packageName}"))
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(i)
            true
        } catch (_: Throwable) { false }
    }
}
