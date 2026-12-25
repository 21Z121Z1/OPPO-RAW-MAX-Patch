package com.imaging.capability

import android.app.Application
import com.imaging.capability.data.JobRepository
import com.imaging.capability.service.LiveActivityHelper
import com.imaging.capability.ui.components.ProgressiveBlurEngine
import com.imaging.capability.ui.coui.CouiBridge
import com.imaging.capability.ui.theme.CouiFonts

class RawJxlApp : Application() {
    lateinit var repo: JobRepository
        private set

    override fun onCreate() {
        super.onCreate()
        LiveActivityHelper.ensureChannels(this)
        ProgressiveBlurEngine.preload()
        CouiBridge.preload(this)
        CouiFonts.initializeSystemFontWeight(this)
        repo = JobRepository(this)
    }
}
