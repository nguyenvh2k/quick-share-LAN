package me.meocoder.quickshare

import android.app.Application
import me.meocoder.quickshare.data.DiagnosticLog

class QuickShareApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        DiagnosticLog.initialize(this)
    }
}
