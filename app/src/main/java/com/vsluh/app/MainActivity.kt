package com.vsluh.app

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.*
import com.vsluh.app.data.AppStore
import com.vsluh.app.tts.PlaybackState
import com.vsluh.app.tts.TtsController
import com.vsluh.app.ui.VsluhApp
import com.vsluh.app.ui.theme.VsluhTheme

class MainActivity : ComponentActivity() {
    private lateinit var ttsController: TtsController
    private var pausedByLifecycle = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        val store = AppStore(this)
        val initialSettings = store.loadAppSettings()
        val initialRules = store.loadPronunciationRules()
        ttsController = TtsController(applicationContext).apply {
            initialize(initialSettings, initialRules)
        }

        setContent {
            var appSettings by remember { mutableStateOf(initialSettings) }
            var isPrompterActive by remember { mutableStateOf(false) }

            LaunchedEffect(appSettings.keepScreenOn, isPrompterActive) {
                if (appSettings.keepScreenOn && isPrompterActive) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }

            VsluhTheme(settings = appSettings.theme) {
                VsluhApp(
                    store = store,
                    ttsController = ttsController,
                    appSettings = appSettings,
                    initialRules = initialRules,
                    onSettingsChange = { updated ->
                        appSettings = updated
                        store.saveAppSettings(updated)
                        ttsController.updateSettings(updated)
                    },
                    onPrompterActiveChange = { active ->
                        isPrompterActive = active
                    },
                )
            }
        }
    }

    override fun onPause() {
        super.onPause()
        pausedByLifecycle = true
    }

    override fun onResume() {
        super.onResume()
        // If the user went to System TTS Settings / Store to install RHVoice or download voices
        // and returned while idle, refresh engines & voices automatically.
        if (pausedByLifecycle && ttsController.state.value.playbackState == PlaybackState.IDLE) {
            pausedByLifecycle = false
            ttsController.refreshEngine()
        }
    }

    override fun onDestroy() {
        ttsController.release()
        super.onDestroy()
    }
}
