package com.vsluh.app.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vsluh.app.model.*
import com.vsluh.app.tts.PlaybackState
import com.vsluh.app.tts.TtsController
import com.vsluh.app.tts.TtsStatus
import com.vsluh.app.tts.TtsUiState
import com.vsluh.app.ui.components.*
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource

@Composable
fun LibraryScreen(
    documents: List<TextDocument>,
    ttsState: TtsUiState,
    onOpenDocument: (TextDocument, Boolean) -> Unit,
    onCreateDocument: () -> Unit,
    onEditDocument: (TextDocument) -> Unit,
    onDeleteDocument: (String) -> Unit,
    onToggleMiniPlayer: () -> Unit,
    onStopMiniPlayer: () -> Unit,
    onOpenSettings: () -> Unit,
    onRefreshTts: () -> Unit,
) {
    val settings = LocalAppSettings.current
    val haptic = rememberHapticTrigger()
    var query by remember { mutableStateOf("") }
    var deleteCandidate by remember { mutableStateOf<TextDocument?>(null) }

    val filteredDocs = remember(documents, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) documents
        else documents.filter {
            it.title.lowercase().contains(q) ||
                it.author.lowercase().contains(q) ||
                it.body.lowercase().contains(q)
        }
    }

    val activeEngineLabel = remember(ttsState.engines, ttsState.activeEnginePackage) {
        ttsState.engines.firstOrNull { it.packageName == ttsState.activeEnginePackage }?.label
            ?: when (ttsState.status) {
                TtsStatus.READY -> "Системный TTS"
                TtsStatus.INITIALIZING -> "Подключение TTS..."
                TtsStatus.MISSING_LANGUAGE_DATA -> "Нет русского голоса"
                else -> "TTS не найден"
            }
    }

    val miniPlayerDoc = remember(documents, ttsState.activeDocumentId, ttsState.playbackState) {
        if (ttsState.playbackState == PlaybackState.IDLE || ttsState.activeDocumentId.isBlank()) null
        else documents.firstOrNull { it.id == ttsState.activeDocumentId }
    }

    val libraryHaze = remember { HazeState() }

    Scaffold(
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onBackground,
        floatingActionButton = {
            val fabInteraction = remember { MutableInteractionSource() }
            ExtendedFloatingActionButton(
                onClick = {
                    haptic()
                    onCreateDocument()
                },
                interactionSource = fabInteraction,
                modifier = Modifier
                    .padding(bottom = if (miniPlayerDoc != null) 78.dp else 0.dp)
                    .springPressScale(fabInteraction),
                shape = CircleShape,
                icon = { Icon(Icons.Rounded.Add, contentDescription = null) },
                text = { Text("Новый текст", maxLines = 1, softWrap = false) },
            )
        },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .hazeSource(libraryHaze),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = 92.dp,
                    bottom = if (miniPlayerDoc != null) 172.dp else 96.dp,
                ),
            ) {
                if (ttsState.status != TtsStatus.READY && ttsState.status != TtsStatus.INITIALIZING) {
                    item(key = "tts_warning") {
                        TtsWarningBanner(
                            status = ttsState.status,
                            message = ttsState.statusMessage,
                            onRefresh = onRefreshTts,
                        )
                    }
                }

                if (documents.size > 2) {
                    item(key = "search_bar") {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            placeholder = { Text("Поиск по названию, автору или тексту...") },
                            leadingIcon = { Icon(Icons.Rounded.Search, null) },
                            trailingIcon = {
                                if (query.isNotEmpty()) {
                                    IconButton(onClick = { query = "" }) {
                                        Icon(Icons.Rounded.Close, "Очистить")
                                    }
                                }
                            },
                            singleLine = true,
                            shape = CircleShape,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                if (filteredDocs.isEmpty()) {
                    item(key = "empty_state") {
                        FrostedGlassSurface(
                            shape = MaterialTheme.shapes.extraLarge,
                            modifier = Modifier.fillMaxWidth().padding(top = 18.dp),
                        ) {
                            Column(
                                modifier = Modifier.padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Rounded.MenuBook,
                                    contentDescription = null,
                                    modifier = Modifier.size(48.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                                Text(
                                    if (documents.isEmpty()) "Библиотека пуста" else "Ничего не найдено",
                                    style = MaterialTheme.typography.titleLarge,
                                )
                                Text(
                                    if (documents.isEmpty()) {
                                        "Добавьте стихотворение, прозу или текст выступления — приложение озвучит его как трек и поможет выучить в режиме суфлёра."
                                    } else {
                                        "Попробуйте изменить поисковый запрос."
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }
                } else {
                    items(filteredDocs, key = { it.id }) { doc ->
                        val isCurrentlyPlaying = ttsState.activeDocumentId == doc.id &&
                            (ttsState.playbackState == PlaybackState.SPEAKING || ttsState.playbackState == PlaybackState.PAUSED_BETWEEN_LINES)
                        DocumentCard(
                            document = doc,
                            isPlayingThis = isCurrentlyPlaying,
                            settings = settings,
                            onQuickPlay = {
                                haptic()
                                onOpenDocument(doc, true)
                            },
                            onOpen = {
                                haptic()
                                onOpenDocument(doc, false)
                            },
                            onEdit = {
                                haptic()
                                onEditDocument(doc)
                            },
                            onDelete = {
                                haptic()
                                deleteCandidate = doc
                            },
                        )
                    }
                }
            }

            // Floating Frosted Glass Header
            FrostedGlassSurface(
                shape = RoundedCornerShape(24.dp),
                alpha = 0.78f,
                hazeOverride = libraryHaze,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.primaryContainer,
                            modifier = Modifier.size(44.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    Icons.Rounded.RecordVoiceOver,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "Вслух",
                                style = MaterialTheme.typography.headlineMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                activeEngineLabel,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    FilledTonalIconButton(
                        onClick = {
                            haptic()
                            onOpenSettings()
                        },
                    ) {
                        Icon(Icons.Rounded.Settings, contentDescription = "Настройки")
                    }
                }
            }

            // Floating Mini-Player when a track is active in background
            miniPlayerDoc?.let { playingDoc ->
                val isPlaying = ttsState.playbackState == PlaybackState.SPEAKING ||
                    ttsState.playbackState == PlaybackState.PAUSED_BETWEEN_LINES
                val progress = if (ttsState.durationMs > 0) {
                    (ttsState.positionMs.toFloat() / ttsState.durationMs).coerceIn(0f, 1f)
                } else 0f

                FrostedGlassSurface(
                    shape = RoundedCornerShape(24.dp),
                    alpha = 0.86f,
                    hazeOverride = libraryHaze,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .clickable {
                            haptic()
                            onOpenDocument(playingDoc, false)
                        },
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Surface(
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    modifier = Modifier.size(38.dp),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            Icons.Rounded.GraphicEq,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        playingDoc.title.ifBlank { "Без названия" },
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        "${TtsController.formatTrackTime(ttsState.positionMs)} / ${TtsController.formatTrackTime(ttsState.durationMs)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                FilledTonalIconButton(
                                    onClick = {
                                        haptic()
                                        onToggleMiniPlayer()
                                    },
                                    modifier = Modifier.size(38.dp),
                                ) {
                                    Icon(
                                        if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                        contentDescription = if (isPlaying) "Пауза" else "Играть",
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        haptic()
                                        onStopMiniPlayer()
                                    },
                                    modifier = Modifier.size(38.dp),
                                ) {
                                    Icon(Icons.Rounded.Close, contentDescription = "Остановить")
                                }
                            }
                        }
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth().height(3.dp),
                        )
                    }
                }
            }
        }
    }

    deleteCandidate?.let { doc ->
        AlertDialog(
            onDismissRequest = { deleteCandidate = null },
            title = { Text("Удалить текст?") },
            text = {
                Text("«${doc.title.ifBlank { "Без названия" }}» будет удалён из локальной библиотеки.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        onDeleteDocument(doc.id)
                        deleteCandidate = null
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Text("Удалить")
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteCandidate = null }) { Text("Отмена") }
            },
        )
    }
}

@Composable
private fun DocumentCard(
    document: TextDocument,
    isPlayingThis: Boolean,
    settings: AppSettings,
    onQuickPlay: () -> Unit,
    onOpen: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val parsed = remember(document.body) { parsePoemText(document.body) }
    val durationSec = remember(parsed, settings.speechRate, settings.linePauseMs, settings.stanzaPauseMs) {
        estimateReadingSeconds(parsed, settings.speechRate, settings.linePauseMs, settings.stanzaPauseMs)
    }
    val previewText = remember(parsed) {
        parsed.lines.take(2).joinToString("\n") { it.text }
    }
    val playInteraction = remember { MutableInteractionSource() }

    FrostedGlassSurface(
        shape = MaterialTheme.shapes.extraLarge,
        alpha = 0.74f,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = document.title.ifBlank { "Без названия" },
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (isPlayingThis) {
                            StatusPill(
                                text = "Играет",
                                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                            )
                        }
                    }
                    if (document.author.isNotBlank()) {
                        Text(
                            text = document.author,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Row {
                    IconButton(onClick = onEdit, modifier = Modifier.size(38.dp)) {
                        Icon(Icons.Rounded.Edit, "Редактировать", modifier = Modifier.size(20.dp))
                    }
                    IconButton(onClick = onDelete, modifier = Modifier.size(38.dp)) {
                        Icon(Icons.Rounded.DeleteOutline, "Удалить", modifier = Modifier.size(20.dp))
                    }
                }
            }

            if (previewText.isNotBlank()) {
                Text(
                    text = previewText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatusPill("${parsed.stanzaCount} строф")
                StatusPill("${parsed.lineCount} строк")
                if (durationSec > 0) {
                    StatusPill("~${formatDurationShort(durationSec)}")
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
            ) {
                Button(
                    onClick = onQuickPlay,
                    interactionSource = playInteraction,
                    shape = CircleShape,
                    modifier = Modifier
                        .weight(1f)
                        .springPressScale(playInteraction),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    Icon(Icons.Rounded.PlayArrow, null, modifier = Modifier.size(19.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Озвучить", maxLines = 1, softWrap = false)
                }
                FilledTonalButton(
                    onClick = onOpen,
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                ) {
                    Icon(Icons.AutoMirrored.Rounded.MenuBook, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Суфлёр", maxLines = 1, softWrap = false)
                }
            }
        }
    }
}
