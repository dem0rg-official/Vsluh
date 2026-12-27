package com.vsluh.app

import android.app.Application
import com.vsluh.app.data.AppStore
import com.vsluh.app.tts.TtsController

class VsluhApplication : Application() {
    lateinit var store: AppStore
        private set
    lateinit var rustCore: RustCore
        private set
    lateinit var ttsController: TtsController
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        store = AppStore(applicationContext)
        rustCore = RustCore(applicationContext)
        val initialSettings = store.loadAppSettings()
        val initialRules = store.loadPronunciationRules()
        ttsController = TtsController(applicationContext, rustCore).apply {
            initialize(initialSettings, initialRules)
        }
    }

    companion object {
        @Volatile
        lateinit var instance: VsluhApplication
            private set
    }
}
