package com.romit.doubtbubble

import android.app.Application
import com.romit.doubtbubble.data.SessionPrefs

class DoubtBubbleApp : Application() {
    override fun onCreate() {
        super.onCreate()
        SessionPrefs.getInstance(this).applyNightMode()
    }
}
