package com.imaging.capability.service

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.imaging.capability.data.JobRepository
import com.imaging.capability.data.TaskItem
import com.imaging.capability.engine.DngPipeline
import io.rawjxl.RawJxlException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Foreground service (foregroundServiceType="mediaProcessing") driving the JXL compression & reverse-denoise queue.
 * Survives Activity exit, back press, and recents task-card removal (stopWithTask=false + onTaskRemoved keeps worker alive).
 * Updates standard Android Live Updates (promoted ongoing ProgressStyle) notifications in real time.
 */
class RawJxlProcessService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile
    private var workerRunning = false
    private var wakeLock: PowerManager.WakeLock? = null

    private lateinit var repo: JobRepository

    override fun onCreate() {
        super.onCreate()
        repo = (applicationContext as com.imaging.capability.RawJxlApp).repo
        LiveActivityHelper.ensureChannels(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                repo.requestCancel()
                cancelAllQueued("用户请求停止")
                return START_NOT_STICKY
            }
            ACTION_CANCEL_CURRENT -> {
                repo.requestCancel()
                return START_STICKY
            }
        }

        acquireWakeLock()
        startForegroundNow("准备处理 DNG", "等待处理", "DNG", 0, true, repo.config.value.enableLiveActivity)
        startWorkerIfNeeded()
        return START_STICKY
    }

    /** Swiping the app task card from Recents must NOT stop processing. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.i(TAG, "onTaskRemoved called (user swiped task card) — keeping mediaProcessing foreground service & worker alive")
        // Intentionally do NOT call stopSelf() here. Worker coroutine and FGS keep running.
        super.onTaskRemoved(rootIntent)
    }

    private fun startWorkerIfNeeded() {
        synchronized(this) {
            if (workerRunning) return
            workerRunning = true
        }
        serviceScope.launch {
            try {
                runQueueLoop()
            } finally {
                synchronized(this@RawJxlProcessService) {
                    workerRunning = false
                }
            }
        }
    }

    private suspend fun runQueueLoop() {
        val batchConfigLa = repo.tasks.value.firstOrNull { it.status == TaskItem.Status.QUEUED }?.config?.enableLiveActivity
            ?: repo.config.value.enableLiveActivity

        if (!repo.cancelRequested) {
            LiveActivityHelper.clearDismissedForNewBatch(this)
        }

        var lastNotifAt = 0L
        var lastPersistAt = 0L
        var failedCount = 0

        while (serviceScope.isActive) {
            if (repo.cancelRequested) {
                cancelAllQueued("已取消")
                break
            }
            val next = repo.tasks.value.firstOrNull { it.status == TaskItem.Status.QUEUED } ?: break
            val taskId = next.id
            repo.updateTask(taskId) {
                it.copy(status = TaskItem.Status.RUNNING, phase = "准备读取文件", overallPercent = 0, startedAt = System.currentTimeMillis(), error = null)
            }
            repo.persistHistory()
            updateLiveNotification(next, true, batchConfigLa)

            try {
                val result = withContext(Dispatchers.Default) {
                    DngPipeline.processOne(
                        this@RawJxlProcessService,
                        next,
                        DngPipeline.ProgressReporter { phase, overallPct, phasePct, speed ->
                            if (repo.cancelRequested) {
                                throw CancellationException("用户取消处理")
                            }
                            val now = SystemClock.elapsedRealtime()
                            // Update in-memory UI state up to 10 Hz, notification at most 3 Hz (avoid NotificationManager flood)
                            val doNotify = (now - lastNotifAt >= 330L) || overallPct >= 100
                            repo.updateTask(taskId) {
                                it.copy(
                                    phase = phase,
                                    overallPercent = overallPct.coerceIn(0, 100),
                                    phasePercent = phasePct.coerceIn(0f, 1f),
                                    speedText = speed,
                                )
                            }
                            if (doNotify) {
                                lastNotifAt = now
                                val cur = repo.getTask(taskId)
                                if (cur != null) updateLiveNotification(cur, false, cur.config.enableLiveActivity)
                            }
                            if (now - lastPersistAt > 3000L) {
                                lastPersistAt = now
                                repo.persistHistory()
                            }
                        },
                        isCancelled = { repo.cancelRequested },
                    )
                }
                repo.updateTask(taskId) { current ->
                    result.copy(thumbCachePath = result.thumbCachePath ?: current.thumbCachePath)
                }
            } catch (ce: CancellationException) {
                repo.updateTask(taskId) {
                    it.copy(status = TaskItem.Status.CANCELLED, phase = "已取消", finishedAt = System.currentTimeMillis())
                }
            } catch (t: Throwable) {
                failedCount++
                val code = (t as? RawJxlException)?.code
                val msg = com.imaging.capability.data.userFacingErrorMessage(t)
                Log.w(TAG, "Task $taskId failed (code=$code): $msg", t)
                repo.updateTask(taskId) {
                    it.copy(
                        status = TaskItem.Status.FAILED,
                        phase = "处理失败",
                        error = msg,
                        errorCode = code,
                        finishedAt = System.currentTimeMillis(),
                    )
                }
            }
            repo.persistHistory()
            val doneTask = repo.getTask(taskId)
            if (doneTask != null && doneTask.config.enableLiveActivity) {
                updateLiveNotification(doneTask, false, doneTask.config.enableLiveActivity)
            }
        }

        finishBatchNotification()
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun queuePositionText(currentId: String): String {
        val active = repo.tasks.value.filter { it.status == TaskItem.Status.RUNNING || it.status == TaskItem.Status.QUEUED }
        val total = active.size.coerceAtLeast(1)
        val idx = active.indexOfFirst { it.id == currentId }.let { if (it < 0) 1 else it + 1 }
        return "${idx.coerceAtMost(total)}/$total"
    }

    private fun updateLiveNotification(t: TaskItem, indeterminate: Boolean, enableLa: Boolean) {
        val title = when (t.status) {
            TaskItem.Status.DONE -> "已完成 ${t.input.displayName}"
            TaskItem.Status.FAILED -> "处理失败 ${t.input.displayName}"
            TaskItem.Status.CANCELLED -> "已取消 ${t.input.displayName}"
            else -> "${t.phase} ${t.overallPercent}%"
        }.take(48)

        val text = if (t.status == TaskItem.Status.DONE && t.outputBytes > 0) {
            "${DngPipeline.fmtBytes(t.originalBytes)} → ${DngPipeline.fmtBytes(t.outputBytes)}（${t.sizeChangeLabel}）"
        } else if (t.status == TaskItem.Status.FAILED) {
            (t.error ?: "未知错误").take(80)
        } else {
            "${t.input.displayName}（${queuePositionText(t.id)}）"
        }

        val shortChip = when (t.status) {
            TaskItem.Status.DONE -> "完成"
            TaskItem.Status.FAILED -> "失败"
            else -> "${t.overallPercent}%"
        }

        val reqPromoted = enableLa && t.status != TaskItem.Status.CANCELLED && !LiveActivityHelper.isDismissedForBatch(this)
        val notif = LiveActivityHelper.buildProgressNotification(
            this, title, text, shortChip,
            percent = if (t.status == TaskItem.Status.DONE) 100 else t.overallPercent,
            indeterminate = indeterminate && t.status == TaskItem.Status.RUNNING,
            requestPromoted = reqPromoted,
        )
        postSafely(NOTIF_ID, notif)
    }

    private fun startForegroundNow(
        title: String, text: String, shortChip: String, pct: Int, indeterminate: Boolean, enableLa: Boolean,
    ) {
        val notif = LiveActivityHelper.buildProgressNotification(this, title, text, shortChip, pct, indeterminate, enableLa)
        postSafely(NOTIF_ID, notif, isInitialStart = true)
    }

    private fun postSafely(id: Int, notif: android.app.Notification, isInitialStart: Boolean = false) {
        try {
            if (isInitialStart) {
                if (Build.VERSION.SDK_INT >= 34) {
                    startForeground(id, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)
                } else if (Build.VERSION.SDK_INT >= 29) {
                    startForeground(id, notif, 0)
                } else {
                    startForeground(id, notif)
                }
            } else {
                val nm = getSystemService(NotificationManager::class.java)
                nm?.notify(id, notif)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "notify/startForeground failed: ${e.message}")
            try {
                if (isInitialStart) startForeground(id, notif)
            } catch (_: Throwable) { }
        }
    }

    private fun finishBatchNotification() {
        val tasks = repo.tasks.value
        val done = tasks.count { it.status == TaskItem.Status.DONE }
        val failed = tasks.count { it.status == TaskItem.Status.FAILED }
        val cancelled = tasks.count { it.status == TaskItem.Status.CANCELLED }

        val title = if (failed == 0) "转换完成" else "转换结束（含失败项）"
        val body = "完成 $done 项" + (if (failed > 0) "，失败 $failed 项" else "") + (if (cancelled > 0) "，取消 $cancelled 项" else "")
        val doneNotif = LiveActivityHelper.buildDoneNotification(this, title, body, false)

        // First update ongoing id with non-promoted summary (no auto re-post of promoted ongoing after finish), then dismiss ongoing
        val nm = getSystemService(NotificationManager::class.java)
        try {
            nm?.cancel(NOTIF_ID)
            nm?.notify(NOTIF_ID + 1, doneNotif)
        } catch (e: Throwable) {
            Log.w(TAG, "finish notification failed: ${e.message}")
        }
    }

    private fun cancelAllQueued(reason: String) {
        for (t in repo.tasks.value) {
            if (t.status == TaskItem.Status.QUEUED) {
                repo.updateTask(t.id) { it.copy(status = TaskItem.Status.CANCELLED, phase = "已取消", error = reason, finishedAt = System.currentTimeMillis()) }
            }
        }
        repo.persistHistory()
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(PowerManager::class.java)
            if (wakeLock?.isHeld != true) {
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rawjxl:processing")?.apply {
                    setReferenceCounted(false)
                    acquire(60L * 60L * 1000L) // up to 60 min safety timeout
                }
            }
        } catch (_: Throwable) { }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
            wakeLock = null
        } catch (_: Throwable) { }
    }

    override fun onDestroy() {
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val TAG = "RawJxlProcessService"
        const val NOTIF_ID = 42001
        const val ACTION_START = "com.imaging.capability.action.START"
        const val ACTION_STOP = "com.imaging.capability.action.STOP"
        const val ACTION_CANCEL_CURRENT = "com.imaging.capability.action.CANCEL_CURRENT"
    }
}
