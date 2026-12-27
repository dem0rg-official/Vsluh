package com.vsluh.app.ui.screens

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.vsluh.app.RustCore
import com.vsluh.app.model.*
import com.vsluh.app.tts.PronunciationEngine
import com.vsluh.app.ui.components.*
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.launch

@Composable
fun EditorScreen(
    initial: TextDocument,
    isNew: Boolean,
    rustCore: RustCore,
    onSave: (TextDocument) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val settings = LocalAppSettings.current
    val haptic = rememberHapticTrigger()
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var title by remember(initial.id) { mutableStateOf(initial.title) }
    var author by remember(initial.id) { mutableStateOf(initial.author) }
    var bodyField by remember(initial.id) {
        mutableStateOf(TextFieldValue(initial.body, TextRange(initial.body.length)))
    }
    var tabMode by remember { mutableStateOf(0) } // 0 = Edit, 1 = Preview stanzas

    val parsed = remember(bodyField.text) { parsePoemText(bodyField.text) }
    val estimatedSec = remember(parsed, settings.speechRate, settings.linePauseMs, settings.stanzaPauseMs) {
        estimateReadingSeconds(parsed, settings.speechRate, settings.linePauseMs, settings.stanzaPauseMs)
    }
    val canSave = bodyField.text.trim().isNotEmpty()
    val editorHaze = remember { HazeState() }

    fun performSave() {
        if (!canSave) return
        haptic()
        val autoTitle = title.trim().ifBlank {
            parsed.lines.firstOrNull()?.text?.take(36)?.trim() ?: "Новый текст"
        }
        onSave(
            initial.copy(
                title = autoTitle,
                author = author.trim(),
                body = bodyField.text.trimEnd(),
                updatedAt = System.currentTimeMillis(),
            )
        )
    }

    fun insertAcuteAtCursor() {
        val text = bodyField.text
        val cursor = bodyField.selection.end.coerceIn(0, text.length)
        if (cursor == 0) {
            scope.launch { snackbarHostState.showSnackbar("Поставьте курсор сразу после ударной гласной") }
            return
        }
        val prevChar = text[cursor - 1]
        if (!PronunciationEngine.isRussianVowel(prevChar)) {
            scope.launch { snackbarHostState.showSnackbar("Перед курсором должна быть гласная буква") }
            return
        }
        if (cursor < text.length && text[cursor] == PronunciationEngine.COMBINING_ACUTE) {
            return
        }
        val updated = text.substring(0, cursor) + PronunciationEngine.COMBINING_ACUTE + text.substring(cursor)
        bodyField = TextFieldValue(updated, TextRange(cursor + 1))
    }

    Scaffold(
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onBackground,
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .hazeSource(editorHaze)
                    .verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 16.dp, top = 84.dp, bottom = 32.dp)
                    .imePadding(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    SegmentedButton(
                        selected = tabMode == 0,
                        onClick = {
                            haptic()
                            tabMode = 0
                        },
                        shape = SegmentedButtonDefaults.itemShape(0, 2),
                    ) {
                        Text("Редактор", maxLines = 1, softWrap = false)
                    }
                    SegmentedButton(
                        selected = tabMode == 1,
                        onClick = {
                            haptic()
                            tabMode = 1
                        },
                        shape = SegmentedButtonDefaults.itemShape(1, 2),
                    ) {
                        Text("Строфы (${parsed.stanzaCount})", maxLines = 1, softWrap = false)
                    }
                }

                // Live stats pills
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StatusPill("${parsed.stanzaCount} строф")
                    StatusPill("${parsed.lineCount} строк")
                    StatusPill("${parsed.wordCount} слов")
                    if (estimatedSec > 0) {
                        StatusPill("~${formatDurationShort(estimatedSec)}")
                    }
                }

                if (tabMode == 0) {
                    FrostedGlassSurface(
                        shape = MaterialTheme.shapes.large,
                        alpha = 0.78f,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            OutlinedTextField(
                                value = title,
                                onValueChange = { title = it },
                                label = { Text("Название (например, «Зимнее утро»)") },
                                singleLine = true,
                                shape = MaterialTheme.shapes.medium,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = author,
                                onValueChange = { author = it },
                                label = { Text("Автор (необязательно)") },
                                singleLine = true,
                                shape = MaterialTheme.shapes.medium,
                                modifier = Modifier.fillMaxWidth(),
                            )

                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            ) {
                                FilledTonalButton(
                                    onClick = {
                                        haptic()
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        val clipText = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                                        if (!clipText.isNullOrBlank()) {
                                            val next = if (bodyField.text.isBlank()) clipText else "${bodyField.text}\n\n$clipText"
                                            bodyField = TextFieldValue(next, TextRange(next.length))
                                        }
                                    },
                                    shape = CircleShape,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                ) {
                                    Icon(Icons.Rounded.ContentPaste, null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(5.dp))
                                    Text("Вставить", maxLines = 1, softWrap = false)
                                }

                                FilledTonalButton(
                                    onClick = {
                                        haptic()
                                        insertAcuteAtCursor()
                                    },
                                    shape = CircleShape,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                ) {
                                    Text("а́ Ударение", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                                }

                                FilledTonalButton(
                                    onClick = {
                                        haptic()
                                        val restored = PronunciationEngine.autoRestoreYo(bodyField.text, rustCore)
                                        if (restored != bodyField.text) {
                                            bodyField = TextFieldValue(restored, TextRange(restored.length))
                                            scope.launch { snackbarHostState.showSnackbar("Буквы «ё» расставлены автоматически") }
                                        } else {
                                            scope.launch { snackbarHostState.showSnackbar("Все «ё» уже на месте") }
                                        }
                                    },
                                    shape = CircleShape,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                ) {
                                    Text("Авто-ё", maxLines = 1, softWrap = false)
                                }

                                if (rustCore.isNativeActive) {
                                    FilledTonalButton(
                                        onClick = {
                                            haptic()
                                            val stressed = PronunciationEngine.autoStressTextForDisplay(bodyField.text, rustCore)
                                            if (stressed != bodyField.text) {
                                                bodyField = TextFieldValue(stressed, TextRange(stressed.length))
                                                scope.launch { snackbarHostState.showSnackbar("Ударения расставлены по словарю (Rust)") }
                                            } else {
                                                scope.launch { snackbarHostState.showSnackbar("Ударения уже расставлены") }
                                            }
                                        },
                                        shape = CircleShape,
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                    ) {
                                        Text("Авто-ударения", maxLines = 1, softWrap = false)
                                    }
                                }

                                if (bodyField.text.isNotEmpty()) {
                                    TextButton(
                                        onClick = {
                                            haptic()
                                            bodyField = TextFieldValue("")
                                        },
                                        shape = CircleShape,
                                    ) {
                                        Text("Очистить", maxLines = 1, softWrap = false)
                                    }
                                }
                            }

                            OutlinedTextField(
                                value = bodyField,
                                onValueChange = { bodyField = it },
                                label = { Text("Текст стихотворения или выступления") },
                                placeholder = { Text("Пустая строка между абзацами создаёт новую строфу...") },
                                supportingText = {
                                    Text("Поставьте курсор после гласной и нажмите «а́ Ударение», чтобы закрепить ударение прямо в тексте.")
                                },
                                minLines = 10,
                                shape = MaterialTheme.shapes.medium,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                } else {
                    if (parsed.stanzas.isEmpty()) {
                        FrostedGlassSurface(
                            shape = MaterialTheme.shapes.large,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = "Введите текст на вкладке «Редактор», чтобы увидеть разбиение на строфы и строки.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(20.dp),
                            )
                        }
                    } else {
                        parsed.stanzas.forEachIndexed { stanzaIdx, stanzaLines ->
                            FrostedGlassSurface(
                                shape = MaterialTheme.shapes.large,
                                alpha = 0.78f,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = "Строфа ${stanzaIdx + 1}",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.Bold,
                                    )
                                    stanzaLines.forEach { line ->
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                            verticalAlignment = Alignment.Top,
                                        ) {
                                            Text(
                                                text = "${line.index + 1}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.width(22.dp).padding(top = 2.dp),
                                            )
                                            Text(
                                                text = line.text,
                                                style = MaterialTheme.typography.bodyLarge,
                                                modifier = Modifier.weight(1f),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Floating Frosted Glass Header
            FrostedGlassSurface(
                shape = RoundedCornerShape(24.dp),
                alpha = 0.78f,
                hazeOverride = editorHaze,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        FilledTonalIconButton(
                            onClick = {
                                haptic()
                                onBack()
                            },
                            modifier = Modifier.size(38.dp),
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Назад")
                        }
                        Text(
                            if (isNew) "Новый текст" else "Редактирование",
                            style = MaterialTheme.typography.titleLarge,
                        )
                    }
                    Button(
                        onClick = { performSave() },
                        enabled = canSave,
                        shape = CircleShape,
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    ) {
                        Icon(Icons.Rounded.Check, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("Сохранить", maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
}
