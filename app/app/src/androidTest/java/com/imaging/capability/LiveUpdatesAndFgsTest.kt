package com.imaging.capability

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.imaging.capability.service.LiveActivityHelper
import com.imaging.capability.service.RawJxlProcessService
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class LiveUpdatesAndFgsTest {

    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test(timeout = 60_000)
    fun liveUpdatesNotificationHasPromotableCharacteristicsAndPostsOngoing() {
        LiveActivityHelper.ensureChannels(context)
        LiveActivityHelper.clearDismissedForNewBatch(context)
        val modernRule = LiveActivityHelper.usesModernRequestPromotedRule(context)

        val notif = LiveActivityHelper.buildProgressNotification(
            context,
            "JPEG XL 编码中 · 42%",
            "FindX9Ultra.dng · OPPO 可逆去噪 · 队列 1/3",
            "42%",
            42,
            false,
            requestPromoted = true,
        )

        assertTrue("contentTitle must be non-null", notif.extras.getCharSequence(Notification.EXTRA_TITLE) != null)
        assertTrue("ongoing flag must be set", (notif.flags and Notification.FLAG_ONGOING_EVENT) != 0)
        assertTrue("must NOT be colorized when on ColorOS modern rule", !modernRule || !notif.extras.getBoolean(Notification.EXTRA_COLORIZED, false))
        if (Build.VERSION.SDK_INT >= 36) {
            assertTrue("Notification must always write requestPromotedOngoing extra", notif.extras.getBoolean("android.requestPromotedOngoing", false))
            assertTrue(
                "Notification must satisfy runtime framework hasPromotableCharacteristics(): colorized=" +
                    notif.extras.getBoolean(Notification.EXTRA_COLORIZED, false),
                notif.hasPromotableCharacteristics(),
            )
        }

        val nm = context.getSystemService(NotificationManager::class.java)!!
        nm.notify(RawJxlProcessService.NOTIF_ID, notif)
        Thread.sleep(1200)

        var foundActive = false
        var activeOngoing = false
        var activeReqPromoted = false
        var activeFlagPromoted = false
        var isPromotedOngoingMethod: Boolean? = null
        for (sbn in nm.activeNotifications) {
            if (sbn.id == RawJxlProcessService.NOTIF_ID) {
                foundActive = true
                activeOngoing = (sbn.notification.flags and Notification.FLAG_ONGOING_EVENT) != 0
                activeReqPromoted = sbn.notification.extras.getBoolean("android.requestPromotedOngoing", false)
                activeFlagPromoted = (sbn.notification.flags and Notification.FLAG_PROMOTED_ONGOING) != 0
                isPromotedOngoingMethod = try {
                    Notification::class.java.getMethod("isPromotedOngoing").invoke(sbn.notification) as Boolean
                } catch (_: Throwable) { null }
            }
        }
        nm.cancel(RawJxlProcessService.NOTIF_ID)

        val report = JSONObject().apply {
            put("sdk_int", Build.VERSION.SDK_INT)
            put("uses_modern_request_promoted_rule", modernRule)
            put("can_post_promoted_notifications", if (Build.VERSION.SDK_INT >= 36) try { nm.canPostPromotedNotifications() } catch (_: Throwable) { false } else false)
            put("has_promotable_characteristics", if (Build.VERSION.SDK_INT >= 36) notif.hasPromotableCharacteristics() else false)
            put("matches_coloros17_predicate", LiveActivityHelper.matchesColorOs17PromotableCharacteristics(notif))
            put("colorized", notif.extras.getBoolean(Notification.EXTRA_COLORIZED, false))
            put("request_promoted_extra", notif.extras.getBoolean("android.requestPromotedOngoing", false))
            put("short_critical_text", notif.extras.getCharSequence("android.shortCriticalText")?.toString())
            put("active_found_after_post", foundActive)
            put("active_ongoing", activeOngoing)
            put("active_request_promoted", activeReqPromoted)
            put("active_flag_promoted_ongoing_0x40000", activeFlagPromoted)
            if (isPromotedOngoingMethod != null) put("active_isPromotedOngoing_method", isPromotedOngoingMethod) else put("active_isPromotedOngoing_method", JSONObject.NULL)
        }
        File(context.filesDir, "test_outputs/live_updates_result.json").apply {
            parentFile?.mkdirs()
            writeText(report.toString(2))
        }
        assertTrue("Notification must actually post to NotificationManager", foundActive)
        assertTrue("Posted notification must be ongoing", activeOngoing)
        // On AOSP 36.0 emulator we grant canBePromoted via shell before running tests; NMS must then set 0x40000.
        assertTrue("NMS must set FLAG_PROMOTED_ONGOING (0x40000) once channel importance>1 & permission/canBePromoted satisfied", activeFlagPromoted)
    }

    @Test(timeout = 30_000)
    fun colorOs17DecompiledFormulaEachClauseVerified() {
        fun buildCos(colorized: Boolean, ongoing: Boolean, title: String?, reqPromoted: Boolean, progressStyle: Boolean): Notification {
            val b = Notification.Builder(context, LiveActivityHelper.CHANNEL_PROGRESS)
                .setSmallIcon(com.imaging.capability.R.drawable.ic_stat_rawjxl)
                .setContentTitle(title)
                .setOngoing(ongoing)
                .setColorized(colorized)
            if (progressStyle) b.setStyle(Notification.ProgressStyle().setProgress(50))
            if (reqPromoted) b.extras.putBoolean("android.requestPromotedOngoing", true)
            return b.build()
        }
        // Positive: exact ColorOS 17 green path
        assertTrue(LiveActivityHelper.matchesColorOs17PromotableCharacteristics(buildCos(false, true, "RAW", true, true)))
        // Negative 1: colorized=true (ColorOS 17 forbids it -> false)
        assertFalse(LiveActivityHelper.matchesColorOs17PromotableCharacteristics(buildCos(true, true, "RAW", true, true)))
        // Negative 2: requestPromoted missing -> false
        assertFalse(LiveActivityHelper.matchesColorOs17PromotableCharacteristics(buildCos(false, true, "RAW", false, true)))
        // Negative 3: not ongoing -> false
        assertFalse(LiveActivityHelper.matchesColorOs17PromotableCharacteristics(buildCos(false, false, "RAW", true, true)))
        // Negative 4: missing title -> false
        assertFalse(LiveActivityHelper.matchesColorOs17PromotableCharacteristics(buildCos(false, true, null, true, true)))
    }

    @Test(timeout = 60_000)
    fun foregroundServiceManifestStopWithTaskFalse() {
        val serviceInfo = context.packageManager.getServiceInfo(
            android.content.ComponentName(context, RawJxlProcessService::class.java),
            0,
        )
        val stopWithTask = (serviceInfo.flags and ServiceInfo.FLAG_STOP_WITH_TASK) != 0
        assertEquals(false, stopWithTask)
        assertTrue(
            "Foreground service type must include mediaProcessing",
            (serviceInfo.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING) != 0,
        )
        File(context.filesDir, "test_outputs/fgs_manifest_result.json").apply { parentFile?.mkdirs() }.writeText(
            JSONObject().apply {
                put("stopWithTask_flag", stopWithTask)
                put("foregroundServiceType", serviceInfo.foregroundServiceType)
            }.toString(2),
        )
    }
}
