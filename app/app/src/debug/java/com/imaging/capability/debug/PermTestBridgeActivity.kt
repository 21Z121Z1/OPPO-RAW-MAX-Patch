package com.imaging.capability.debug

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * Debug-only permission bridge for instrumented permission-gate tests on ROMs where shell/UiAutomation
 * lack REVOKE_RUNTIME_PERMISSIONS. Runs in :permtest process with a transparent foreground window so
 * revokeSelfPermissionOnKill executes while the process is foreground-priority, then finishes.
 */
class PermTestBridgeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mode = intent.getStringExtra("mode") ?: "revoke"
        Log.i("PermTestBridge", "onCreate mode=$mode pid=${android.os.Process.myPid()} pkg=$packageName")
        if (mode == "revoke") {
            runCatching { revokeSelfPermissionOnKill(Manifest.permission.READ_MEDIA_IMAGES) }
                .onFailure { Log.e("PermTestBridge", "revoke IMAGES failed", it) }
            runCatching { revokeSelfPermissionOnKill(Manifest.permission.READ_MEDIA_VIDEO) }
                .onFailure { Log.e("PermTestBridge", "revoke VIDEO failed", it) }
            window.decorView.postDelayed({
                val still = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
                Log.i("PermTestBridge", "post-revoke (2.5s) checkSelfPermission granted=$still")
                finish()
            }, 2500L)
        } else if (mode == "request") {
            val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
            Log.i("PermTestBridge", "mode=request alreadyGranted=$granted")
            if (granted) {
                window.decorView.postDelayed({ finish() }, 400L)
            } else {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.READ_MEDIA_IMAGES), 7001)
            }
        } else if (mode == "request_notifications") {
            if (android.os.Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
                window.decorView.postDelayed({ finish() }, 300L)
            } else {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7002)
            }
        } else {
            finish()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        Log.i("PermTestBridge", "onRequestPermissionsResult req=$requestCode grants=${grantResults.joinToString()}")
        if (requestCode == 7001 || requestCode == 7002) {
            window.decorView.postDelayed({ finish() }, 500L)
        }
    }
}
