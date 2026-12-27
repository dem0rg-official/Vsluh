package com.vsluh.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import com.vsluh.app.data.AppStore
import com.vsluh.app.model.AppSettings
import com.vsluh.app.model.LineMood
import com.vsluh.app.model.PronunciationRule
import com.vsluh.app.model.TextDocument
import com.vsluh.app.tts.PronunciationEngine
import com.vsluh.app.tts.TtsController
import com.vsluh.app.ui.components.LocalAppSettings
import com.vsluh.app.ui.components.LocalHazeState
import com.vsluh.app.ui.components.SurfaceBackdrop
import com.vsluh.app.ui.screens.EditorScreen
import com.vsluh.app.ui.screens.LibraryScreen
import com.vsluh.app.ui.screens.PrompterScreen
import com.vsluh.app.ui.screens.SettingsScreen
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource

private sealed interface AppScreen {
    data object Library : AppScreen
    data class Prompter(val documentId: String, val autoStart: Boolean) : AppScreen
    data class Editor(val document: TextDocument, val isNew: Boolean, val returnToPrompterId: String?) : AppScreen
    data class Settings(val previous: AppScreen) : AppScreen
}

@Composable
fun VsluhApp(
    store: AppStore,
    ttsController: TtsController,
    appSettings: AppSettings,
    initialRules: List<PronunciationRule>,
    openDocumentIdFromNotification: String?,
    onConsumeNotificationDocId: () -> Unit,
    onSettingsChange: (AppSettings) -> Unit,
    onPrompterActiveChange: (Boolean) -> Unit,
) {
    var documents by remember { mutableStateOf(store.loadDocuments()) }
    var pronunciationRules by remember { mutableStateOf(initialRules) }
    var currentScreen by remember { mutableStateOf<AppScreen>(AppScreen.Library) }
    val ttsState by ttsController.state.collectAsState()

    fun updateDocuments(next: List<TextDocument>) {
        documents = next
        store.saveDocuments(next)
    }

    fun savePronunciationRule(word: String, replacement: String) {
        val cleanKey = PronunciationEngine.stripStressMarks(word.trim())
        if (cleanKey.isBlank() || replacement.isBlank()) return
        val existingIdx = pronunciationRules.indexOfFirst {
            PronunciationEngine.stripStressMarks(it.word).equals(cleanKey, ignoreCase = true)
        }
        val next = if (existingIdx >= 0) {
            pronunciationRules.mapIndexed { idx, r ->
                if (idx == existingIdx) r.copy(word = cleanKey, replacement = replacement.trim(), enabled = true) else r
            }
        } else {
            listOf(PronunciationRule(word = cleanKey, replacement = replacement.trim())) + pronunciationRules
        }
        pronunciationRules = next
        store.savePronunciationRules(next)
        ttsController.updatePronunciationRules(next)
    }

    fun deletePronunciationRule(id: String) {
        val next = pronunciationRules.filterNot { it.id == id }
        pronunciationRules = next
        store.savePronunciationRules(next)
        ttsController.updatePronunciationRules(next)
    }

    LaunchedEffect(openDocumentIdFromNotification, documents) {
        val targetId = openDocumentIdFromNotification
        if (!targetId.isNullOrBlank() && documents.any { it.id == targetId }) {
            currentScreen = AppScreen.Prompter(targetId, autoStart = false)
            onConsumeNotificationDocId()
        }
    }

    LaunchedEffect(currentScreen) {
        onPrompterActiveChange(currentScreen is AppScreen.Prompter)
    }

    BackHandler(enabled = currentScreen !is AppScreen.Library) {
        currentScreen = when (val s = currentScreen) {
            is AppScreen.Settings -> s.previous
            is AppScreen.Editor -> {
                if (s.returnToPrompterId != null) AppScreen.Prompter(s.returnToPrompterId, autoStart = false)
                else AppScreen.Library
            }
            is AppScreen.Prompter -> AppScreen.Library
            AppScreen.Library -> AppScreen.Library
        }
    }

    val rootHazeState = remember { HazeState() }
    CompositionLocalProvider(
        LocalAppSettings provides appSettings,
        LocalHazeState provides rootHazeState,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background),
        ) {
            SurfaceBackdrop(modifier = Modifier.hazeSource(rootHazeState))

            Crossfade(
                targetState = currentScreen,
                animationSpec = tween(160),
                label = "screenCrossfade",
            ) { screen ->
                when (screen) {
                    AppScreen.Library -> {
                        LibraryScreen(
                            documents = documents,
                            ttsState = ttsState,
                            onOpenDocument = { doc, autoStart ->
                                currentScreen = AppScreen.Prompter(doc.id, autoStart = autoStart)
                            },
                            onCreateDocument = {
                                currentScreen = AppScreen.Editor(
                                    document = TextDocument(),
                                    isNew = true,
                                    returnToPrompterId = null,
                                )
                            },
                            onEditDocument = { doc ->
                                currentScreen = AppScreen.Editor(
                                    document = doc,
                                    isNew = false,
                                    returnToPrompterId = null,
                                )
                            },
                            onDeleteDocument = { id ->
                                if (ttsState.activeDocumentId == id) {
                                    ttsController.stop(resetIndex = true)
                                }
                                updateDocuments(documents.filterNot { it.id == id })
                            },
                            onToggleMiniPlayer = { ttsController.togglePlayPause() },
                            onStopMiniPlayer = { ttsController.stop(resetIndex = false) },
                            onOpenSettings = {
                                currentScreen = AppScreen.Settings(previous = AppScreen.Library)
                            },
                            onRefreshTts = { ttsController.refreshEngine() },
                        )
                    }

                    is AppScreen.Prompter -> {
                        val doc = documents.firstOrNull { it.id == screen.documentId }
                        if (doc == null) {
                            LaunchedEffect(Unit) { currentScreen = AppScreen.Library }
                        } else {
                            PrompterScreen(
                                document = doc,
                                autoStart = screen.autoStart,
                                ttsController = ttsController,
                                ttsState = ttsState,
                                pronunciationRules = pronunciationRules,
                                onUpdateSettings = onSettingsChange,
                                onSaveLastLine = { lineIdx ->
                                    if (doc.lastLineIndex != lineIdx) {
                                        updateDocuments(
                                            documents.map {
                                                if (it.id == doc.id) it.copy(lastLineIndex = lineIdx) else it
                                            }
                                        )
                                    }
                                },
                                onUpdateLineMood = { lineIdx, mood ->
                                    val updatedMoods = doc.lineMoods.toMutableMap().apply {
                                        if (mood == LineMood.AUTO) remove(lineIdx) else put(lineIdx, mood)
                                    }
                                    updateDocuments(
                                        documents.map {
                                            if (it.id == doc.id) it.copy(lineMoods = updatedMoods) else it
                                        }
                                    )
                                },
                                onSavePronunciationRule = { word, repl -> savePronunciationRule(word, repl) },
                                onEditDocument = {
                                    ttsController.pause()
                                    currentScreen = AppScreen.Editor(
                                        document = doc,
                                        isNew = false,
                                        returnToPrompterId = doc.id,
                                    )
                                },
                                onOpenSettings = {
                                    currentScreen = AppScreen.Settings(
                                        previous = AppScreen.Prompter(doc.id, autoStart = false),
                                    )
                                },
                                onBack = {
                                    currentScreen = AppScreen.Library
                                },
                            )
                        }
                    }

                    is AppScreen.Editor -> {
                        EditorScreen(
                            initial = screen.document,
                            isNew = screen.isNew,
                            rustCore = ttsController.rustCore,
                            onSave = { saved ->
                                val exists = documents.any { it.id == saved.id }
                                val next = if (exists) {
                                    documents.map { if (it.id == saved.id) saved else it }
                                } else {
                                    listOf(saved) + documents
                                }
                                updateDocuments(next)
                                currentScreen = if (screen.returnToPrompterId != null || screen.isNew) {
                                    AppScreen.Prompter(saved.id, autoStart = false)
                                } else {
                                    AppScreen.Library
                                }
                            },
                            onBack = {
                                currentScreen = if (screen.returnToPrompterId != null) {
                                    AppScreen.Prompter(screen.returnToPrompterId, autoStart = false)
                                } else {
                                    AppScreen.Library
                                }
                            },
                        )
                    }

                    is AppScreen.Settings -> {
                        SettingsScreen(
                            settings = appSettings,
                            ttsState = ttsState,
                            rustCore = ttsController.rustCore,
                            pronunciationRules = pronunciationRules,
                            onUpdate = onSettingsChange,
                            onSavePronunciationRule = { word, repl -> savePronunciationRule(word, repl) },
                            onDeletePronunciationRule = { id -> deletePronunciationRule(id) },
                            onTestVoice = { customText ->
                                val sample = customText ?: if (ttsState.activeLocaleTag.startsWith("ru", ignoreCase = true)) {
                                    "Мороз и солнце; день чудесный! Ещё ты дремлешь, друг прелестный — пора, красавица, проснись!"
                                } else {
                                    "The quick brown fox jumps over the lazy dog."
                                }
                                ttsController.speakPreview(sample, bypassRules = customText != null)
                            },
                            onRefreshTts = { ttsController.refreshEngine() },
                            onBack = { currentScreen = screen.previous },
                        )
                    }
                }
            }
        }
    }
}
