package com.dengerobotu.app

import android.app.Application
import android.util.Log
import org.opencv.android.OpenCVLoader

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // OpenCV's native library comes from the org.opencv Maven AAR
        if (!OpenCVLoader.initLocal()) Log.e("DengeRobotu", "OpenCV could not be loaded: no marker tracking")
    }
}
