package com.imaging.capability

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.imaging.capability.data.InputItem
import com.imaging.capability.data.PreviewMode
import com.imaging.capability.data.ProcessConfig
import com.imaging.capability.data.TaskItem
import com.imaging.capability.engine.UltraHdrJpeg
import com.imaging.capability.service.LiveActivityHelper
import com.imaging.capability.service.RawJxlProcessService
import io.rawjxl.RawJxl
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

@RunWith(AndroidJUnit4::class)
class FgsTaskRemovalTest {

    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
    private val repo: com.imaging.capability.data.JobRepository
        get() = (context as RawJxlApp).repo

    private fun findInput(name: String): File {
        val extDir = File(context.getExternalFilesDir(null), "test_inputs")
        val extF = File(extDir, name)
        if (extF.exists() && extF.canRead()) return extF
        val intF = File(File(context.filesDir, "test_inputs"), name)
        check(intF.exists()) { "Missing input $name in both $extDir and ${intF.parentFile}" }
        return intF
    }

    private fun testOutDir() = File(context.filesDir, "test_outputs").apply { mkdirs() }

    private fun launchMainActivity() {
        val intent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        InstrumentationRegistry.getInstrumentation().startActivitySync(intent)
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        Thread.sleep(1200)
    }

    private fun isServiceForeground(): Pair<Boolean, Boolean> {
        val am = context.getSystemService(ActivityManager::class.java)!!
        val list = am.getRunningServices(200) ?: emptyList()
        val me = list.firstOrNull { it.service.className == RawJxlProcessService::class.java.name && it.pid == android.os.Process.myPid() }
        return Pair(me != null, me?.foreground == true)
    }

    private fun writeRef(name: String, bytes: ByteArray) {
        FileOutputStream(File(testOutDir(), name)).use { it.write(bytes) }
    }

    private fun buildRgbPpm(bmp: Bitmap): ByteArray {
        val w = bmp.width; val h = bmp.height
        val header = "P6\n$w $h\n255\n".toByteArray()
        val out = ByteArray(header.size + w * h * 3)
        System.arraycopy(header, 0, out, 0, header.size)
        val row = IntArray(w)
        var pos = header.size
        for (y in 0 until h) {
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val v = row[x]
                out[pos++] = (v shr 16).toByte()
                out[pos++] = (v shr 8).toByte()
                out[pos++] = v.toByte()
            }
        }
        return out
    }

    private fun buildGrayPgm(bmp: Bitmap): ByteArray {
        val w = bmp.width; val h = bmp.height
        val header = "P5\n$w $h\n255\n".toByteArray()
        val out = ByteArray(header.size + w * h)
        System.arraycopy(header, 0, out, 0, header.size)
        val row = IntArray(w)
        var pos = header.size
        for (y in 0 until h) {
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val c = row[x]
                val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
                out[pos++] = ((299 * r + 587 * g + 114 * b + 500) / 1000).toByte()
            }
        }
        return out
    }

    /**
     * Full 4-in-1 pipeline (reverse denoise restore + JPEG XL lossless RAW + JPEG XL lossless sRGB preview
     * + JPEG XL lossless HDR GainMap + Live Updates) while user removes task card from Recents.
     */
    @Test(timeout = 420_000)
    fun taskRemovalDuringFullCombinedPipelineKeepsFgsAndFinishesDone() {
        LiveActivityHelper.ensureChannels(context)
        LiveActivityHelper.clearDismissedForNewBatch(context)
        val nm = context.getSystemService(NotificationManager::class.java)!!

        launchMainActivity()
        val am = context.getSystemService(ActivityManager::class.java)!!
        val preTasks = am.appTasks?.size ?: 0
        assertTrue("MainActivity task should be present in Recents before removal (preTasks=$preTasks)", preTasks > 0)

        val inFile = findInput("IMG20261218224215_inverse.dng")
        val input = InputItem(Uri.fromFile(inFile).toString(), inFile.name, inFile.length())
        val cfg = ProcessConfig(
            enableRestore = true,
            previewMode = PreviewMode.JXL_LOSSLESS,
            encodeGainMapToJxl = true,
            keepPrivateData = true,
            effort = 1,
            useRifCif2 = true,
            enableLiveActivity = true,
            skipIfMissingPayload = false,
        )
        val created = repo.enqueueNewBatch(listOf(input), cfg)
        val taskId = created.first().id

        // Wait until actively RUNNING with progress >= 10%
        var waitMs = 0L
        while (waitMs < 30_000) {
            val t = repo.getTask(taskId)
            if (t != null && t.status == TaskItem.Status.RUNNING && t.overallPercent >= 10) break
            Thread.sleep(150); waitMs += 150
        }
        val beforeTask = repo.getTask(taskId)!!
        val (fgsRunningBefore, fgsFgBefore) = isServiceForeground()
        val pidBefore = android.os.Process.myPid()

        // Framework entry point invoked by SystemUI when user swipes away task card
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            am.appTasks?.forEach { it.finishAndRemoveTask() }
        }
        Thread.sleep(2500)

        val appTasksAfter = am.appTasks?.size ?: 0
        val pidAfter = android.os.Process.myPid()
        val (fgsRunningAfter, fgsFgAfter) = isServiceForeground()
        val midTaskAfterRemoval = repo.getTask(taskId)

        // Poll for active ongoing notification: NMS promoted-notification posting on ColorOS can lag several seconds.
        var activeSbn = nm.activeNotifications.firstOrNull { it.id == RawJxlProcessService.NOTIF_ID }
        var notifPollMs = 0L
        while (activeSbn == null && notifPollMs < 12_000) {
            Thread.sleep(200); notifPollMs += 200
            activeSbn = nm.activeNotifications.firstOrNull { it.id == RawJxlProcessService.NOTIF_ID }
        }
        val notifFlagsAfter = activeSbn?.notification?.flags ?: 0
        val promotedAfter = (notifFlagsAfter and 0x40000) != 0

        // Export sRGB reference of source inverse primary/GM for external djxl verification
        val pfd = ParcelFileDescriptor.open(inFile, ParcelFileDescriptor.MODE_READ_ONLY)
        val fd = pfd.detachFd()
        try {
            val previews = RawJxl.extractPreviewsFd(fd)
            val pv = previews.first { it.sourceKind == 0 && it.compression == 7 }
            val sp = UltraHdrJpeg.splitStrip(pv.bytes)
            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inPreferredColorSpace = android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB)
                inScaled = false
            }
            val pb = BitmapFactory.decodeByteArray(sp.primaryJpeg, 0, sp.primaryJpeg.size, opts)!!
            writeRef("ref_combo_primary_ref.ppm", buildRgbPpm(pb))
            pb.recycle()
            if (sp.gainMapJpeg != null) {
                val gb = BitmapFactory.decodeByteArray(sp.gainMapJpeg, 0, sp.gainMapJpeg!!.size, opts)!!
                writeRef("ref_combo_gm_ref.pgm", buildGrayPgm(gb))
                gb.recycle()
            }
        } finally {
            RawJxl.closeFd(fd); pfd.close()
        }

        // Wait for final DONE (completely after Activity task was removed)
        var doneTask: TaskItem? = midTaskAfterRemoval
        var tWait = 0L
        while (tWait < 300_000) {
            val cur = repo.getTask(taskId)
            if (cur != null && cur.isTerminal) { doneTask = cur; break }
            Thread.sleep(200); tWait += 200
        }
        val ft = doneTask ?: error("task disappeared")

        File(testOutDir(), "fgs_task_removal_result.json").writeText(JSONObject().apply {
            put("pre_tasks_in_recents", preTasks)
            put("status_at_removal", beforeTask.status.name)
            put("percent_at_removal", beforeTask.overallPercent)
            put("phase_at_removal", beforeTask.phase)
            put("fgs_running_before", fgsRunningBefore)
            put("fgs_foreground_before", fgsFgBefore)
            put("app_tasks_in_recents_after_removal", appTasksAfter)
            put("pid_before", pidBefore)
            put("pid_after", pidAfter)
            put("fgs_running_after_removal", fgsRunningAfter)
            put("fgs_foreground_after_removal", fgsFgAfter)
            put("notification_42001_still_active_after_removal", activeSbn != null)
            put("notif_flags_after_removal_hex", "0x" + Integer.toHexString(notifFlagsAfter))
            put("notif_flag_foreground_service_set", (notifFlagsAfter and Notification.FLAG_FOREGROUND_SERVICE) != 0)
            put("notif_flag_promoted_ongoing_0x40000_after_removal", promotedAfter)
            put("task_still_running_shortly_after_removal", midTaskAfterRemoval?.status == TaskItem.Status.RUNNING)
            put("final_status", ft.status.name)
            put("final_phase", ft.phase)
            put("final_error", ft.error)
            put("output_path", ft.outputPath)
            put("output_bytes", ft.outputBytes)
            put("original_bytes", ft.originalBytes)
            put("ratio_text", ft.ratioText)
            put("restore_done", ft.restoreDone)
            put("restore_sha256", ft.restoreSha256)
            put("preview_mode_used", ft.previewModeUsed)
            put("hdr_summary", ft.hdrSummary)
            put("detail_report", ft.detailReport)
        }.toString(2))

        assertTrue("FGS must be foreground before removal", fgsRunningBefore && fgsFgBefore)
        assertEquals("Task card must be removed from Recents", 0, appTasksAfter)
        assertEquals("Process must stay alive (same pid)", pidBefore, pidAfter)
        assertTrue("FGS must stay foreground after task removal", fgsRunningAfter && fgsFgAfter)
        assertTrue("FGS notification must remain active", activeSbn != null)
        assertEquals("Full combined pipeline should finish DONE after task removal: ${ft.error}", TaskItem.Status.DONE, ft.status)
        assertTrue(ft.restoreDone)
        assertEquals("b3c3496a6b092e8e9e8dfc7bd44eee9e678de4a933767b609d6ee0447a9963ca", ft.restoreSha256)
    }

    /**
     * Batch job window for Mac shell to swipe card off real SystemUI Recents via input gestures.
     */
    @Test(timeout = 420_000)
    fun recentsSwipeWindowBatch() {
        LiveActivityHelper.ensureChannels(context)
        LiveActivityHelper.clearDismissedForNewBatch(context)
        launchMainActivity()
        val inFile = findInput("IMG20261218224215.dng")
        val input = InputItem(Uri.fromFile(inFile).toString(), inFile.name, inFile.length())
        val cfg = ProcessConfig(
            enableRestore = false,
            previewMode = PreviewMode.JXL_LOSSLESS,
            encodeGainMapToJxl = true,
            keepPrivateData = true,
            effort = 2,
            useRifCif2 = true,
            enableLiveActivity = true,
            skipIfMissingPayload = true,
        )
        val created = repo.enqueueNewBatch(listOf(input, input, input, input), cfg)
        val ids = created.map { it.id }
        val startPid = android.os.Process.myPid()
        android.util.Log.i("RawJxlSwipe", "WINDOW_OPEN pid=$startPid count=${ids.size} startMs=${System.currentTimeMillis()}")

        // Keep test thread alive while Mac shell opens Recents & swipes card, until all batch tasks reach terminal
        var tWait = 0L
        while (tWait < 300_000) {
            val allDone = ids.all { repo.getTask(it)?.isTerminal == true }
            if (allDone) break
            Thread.sleep(300); tWait += 300
        }
        Thread.sleep(1500) // allow Mac shell to record post-DONE state if still inspecting
        val am = context.getSystemService(ActivityManager::class.java)!!
        val appTasksEnd = am.appTasks?.size ?: 0
        val pidEnd = android.os.Process.myPid()
        val statuses = ids.map { repo.getTask(it)?.status?.name }
        val firstDone = repo.getTask(ids.first())!!
        File(testOutDir(), "recents_swipe_inprocess.json").writeText(JSONObject().apply {
            put("start_pid", startPid)
            put("end_pid", pidEnd)
            put("app_tasks_in_recents_at_end", appTasksEnd)
            put("statuses", statuses.joinToString(","))
            put("all_done", statuses.all { it == "DONE" })
            put("first_output_path", firstDone.outputPath)
            put("window_millis_observed", tWait)
        }.toString(2))
        assertEquals(startPid, pidEnd)
        assertEquals("Real Recents swipe should have removed task from system AppTasks", 0, appTasksEnd)
        assertTrue("All queued batch tasks must complete DONE: $statuses", statuses.all { it == "DONE" })
    }
}
