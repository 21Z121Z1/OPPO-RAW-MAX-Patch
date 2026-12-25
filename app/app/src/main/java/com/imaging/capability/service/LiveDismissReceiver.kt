package com.imaging.capability.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Called via setDeleteIntent when the user manually dismisses a promoted/live notification. */
class LiveDismissReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        LiveActivityHelper.markDismissedForBatch(context)
    }

    companion object {
        const val ACTION_DISMISS = "com.imaging.capability.action.DISMISS_LIVE"
    }
}
