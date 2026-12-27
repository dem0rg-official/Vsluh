package com.vsluh.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import com.vsluh.app.tts.PlaybackState
import com.vsluh.app.tts.VsluhPlaybackService
import com.vsluh.app.ui.VsluhApp
import com.vsluh.app.ui.theme.VsluhTheme

class MainActivity : ComponentActivity() {
    private var pausedByLifecycle = false
    private val pendingOpenDocId = mutableStateOf<String?>(null)

    private val requestNotificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Lock screen media card appears automatically once granted */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        extractDocumentFromIntent(intent)
        maybeRequestNotificationPermission()

        val app = VsluhApplication.instance
        val store = app.store
        val ttsController = app.ttsController
        val initialSettings = store.loadAppSettings()
        val initialRules = store.loadPronunciationRules()

        setContent {
            var appSettings by remember { mutableStateOf(initialSettings) }
            var isPrompterActive by remember { mutableStateOf(false) }
            val openDocId by pendingOpenDocId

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
                    openDocumentIdFromNotification = openDocId,
                    onConsumeNotificationDocId = { pendingOpenDocId.value = null },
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        extractDocumentFromIntent(intent)
    }

    private fun extractDocumentFromIntent(intent: Intent?) {
        val docId = intent?.getStringExtra(VsluhPlaybackService.EXTRA_OPEN_DOCUMENT_ID)
        if (!docId.isNullOrBlank()) {
            pendingOpenDocId.value = docId
        }
    }

    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        pausedByLifecycle = true
    }

    override fun onResume() {
        super.onResume()
        val controller = VsluhApplication.instance.ttsController
        if (pausedByLifecycle && controller.state.value.playbackState == PlaybackState.IDLE) {
            pausedByLifecycle = false
            controller.refreshEngine()
        }
    }
}
