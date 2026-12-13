package com.example.bleaudioviz

import android.app.Application

class BleVizApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AudioCaptureHub.ensureSessionReceiverRegistered(this)
    }
}
