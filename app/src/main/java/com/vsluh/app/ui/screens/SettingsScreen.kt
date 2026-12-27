package com.vsluh.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vsluh.app.RustCore
import com.vsluh.app.model.*
import com.vsluh.app.tts.PronunciationEngine
import com.vsluh.app.tts.TtsController
import com.vsluh.app.tts.TtsStatus
import com.vsluh.app.tts.TtsUiState
import com.vsluh.app.ui.components.*
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource

@Composable
fun SettingsScreen(
    settings: AppSettings,
    ttsState: TtsUiState,
    rustCore: RustCore,
    pronunciationRules: List<PronunciationRule>,
    onUpdate: (AppSettings) -> Unit,
    onSavePronunciationRule: (word: String, replacement: String) -> Unit,
    onDeletePronunciationRule: (String) -> Unit,
    onTestVoice: (String?) -> Unit,
    onRefreshTts: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val haptic = rememberHapticTrigger()
    val settingsHaze = remember { HazeState() }

    var showPopularCatalog by remember { mutableStateOf(false) }
    var showAddRuleDialog by remember { mutableStateOf(false) }
    var voiceQuery by remember { mutableStateOf("") }

    val availableLanguages = remember(ttsState.voices) {
        ttsState.voices
            .groupBy { it.localeTag.substringBefore("-").lowercase() }
            .entries
            .map { (langCode, voices) ->
                val sample = voices.first()
                langCode to sample.languageDisplay.substringBefore(" (")
            }
            .sortedWith(
                compareByDescending<Pair<String, String>> { it.first == "ru" }
                    .thenBy { it.second }
            )
    }

    var selectedLangFilter by remember(settings.ttsLocaleTag, availableLanguages) {
        val currentLang = settings.ttsLocaleTag.substringBefore("-").lowercase()
        val hasCurrent = availableLanguages.any { it.first == currentLang }
        mutableStateOf(if (hasCurrent) currentLang else availableLanguages.firstOrNull()?.first ?: "ru")
    }

    val filteredVoices = remember(ttsState.voices, selectedLangFilter, voiceQuery) {
        val byLang = if (availableLanguages.isEmpty()) ttsState.voices
        else ttsState.voices.filter { it.localeTag.substringBefore("-").lowercase() == selectedLangFilter }
        val q = voiceQuery.trim().lowercase()
        if (q.isEmpty()) byLang
        else byLang.filter {
            it.friendlyName.lowercase().contains(q) ||
                it.detailLabel.lowercase().contains(q) ||
                it.name.lowercase().contains(q)
        }
    }

    val installedEnginePackages = remember(ttsState.engines) {
        ttsState.engines.map { it.packageName }.toSet()
    }

    Scaffold(
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onBackground,
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .hazeSource(settingsHaze)
                    .verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 16.dp, top = 80.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // 1. Offline TTS Engine, Voices & Popular Catalog
                SettingsSectionCard(title = "Голос и движок (TTS)", icon = Icons.Rounded.RecordVoiceOver) {
                    if (ttsState.status != TtsStatus.READY && ttsState.status != TtsStatus.INITIALIZING) {
                        TtsWarningBanner(
                            status = ttsState.status,
                            message = ttsState.statusMessage,
                            onRefresh = onRefreshTts,
                        )
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                ttsState.statusMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.weight(1f),
                            )
                            StatusPill("${ttsState.voices.size} голосов")
                        }
                    }

                    if (ttsState.engines.isNotEmpty()) {
                        Text("Установленные TTS-движки", style = MaterialTheme.typography.labelLarge)
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                        ) {
                            ttsState.engines.forEach { eng ->
                                val selected = ttsState.activeEnginePackage == eng.packageName
                                FilterChip(
                                    selected = selected,
                                    onClick = {
                                        haptic()
                                        onUpdate(
                                            settings.copy(
                                                ttsEnginePackage = eng.packageName,
                                                ttsVoiceName = "",
                                            )
                                        )
                                    },
                                    label = { Text(eng.label, maxLines = 1, softWrap = false) },
                                )
                            }
                        }
                    }

                    if (availableLanguages.isNotEmpty()) {
                        Text("Язык", style = MaterialTheme.typography.labelLarge)
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                        ) {
                            availableLanguages.forEach { (code, label) ->
                                FilterChip(
                                    selected = selectedLangFilter == code,
                                    onClick = {
                                        haptic()
                                        selectedLangFilter = code
                                        val firstVoice = ttsState.voices.firstOrNull {
                                            it.localeTag.substringBefore("-").lowercase() == code
                                        }
                                        if (firstVoice != null) {
                                            onUpdate(
                                                settings.copy(
                                                    ttsLocaleTag = firstVoice.localeTag,
                                                    ttsVoiceName = firstVoice.name,
                                                )
                                            )
                                        }
                                    },
                                    label = { Text(label, maxLines = 1, softWrap = false) },
                                )
                            }
                        }
                    }

                    if (filteredVoices.isNotEmpty() || voiceQuery.isNotBlank()) {
                        Text("Доступные голоса (${filteredVoices.size})", style = MaterialTheme.typography.labelLarge)
                        if (filteredVoices.size > 6 || voiceQuery.isNotBlank()) {
                            OutlinedTextField(
                                value = voiceQuery,
                                onValueChange = { voiceQuery = it },
                                placeholder = { Text("Поиск голоса...") },
                                leadingIcon = { Icon(Icons.Rounded.Search, null, modifier = Modifier.size(18.dp)) },
                                singleLine = true,
                                shape = CircleShape,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            filteredVoices.forEach { voice ->
                                val selected = ttsState.activeVoiceName == voice.name
                                Surface(
                                    shape = MaterialTheme.shapes.medium,
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f)
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.55f)
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(MaterialTheme.shapes.medium)
                                        .clickable {
                                            haptic()
                                            onUpdate(
                                                settings.copy(
                                                    ttsLocaleTag = voice.localeTag,
                                                    ttsVoiceName = voice.name,
                                                )
                                            )
                                        },
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                            Text(
                                                voice.friendlyName,
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                voice.detailLabel,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        StatusPill(
                                            text = if (voice.isNetworkRequired) "Сеть" else "Офлайн",
                                            containerColor = if (voice.isNetworkRequired) {
                                                MaterialTheme.colorScheme.surfaceContainerHighest
                                            } else {
                                                MaterialTheme.colorScheme.tertiaryContainer
                                            },
                                            contentColor = if (voice.isNetworkRequired) {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            } else {
                                                MaterialTheme.colorScheme.onTertiaryContainer
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Popular Voices & Engines Catalog CTA
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.medium)
                            .clickable {
                                haptic()
                                showPopularCatalog = true
                            },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(
                                    Icons.Rounded.LibraryMusic,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                )
                                Column {
                                    Text(
                                        "Популярные офлайн-голоса",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    )
                                    Text(
                                        "RHVoice (Александр, Анна, Елена), Sherpa/Silero, Милена...",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f),
                                    )
                                }
                            }
                            Icon(
                                Icons.Rounded.ChevronRight,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        }
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                    ) {
                        Button(
                            onClick = {
                                haptic()
                                onTestVoice(null)
                            },
                            enabled = ttsState.status == TtsStatus.READY,
                            shape = CircleShape,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            Icon(Icons.Rounded.PlayArrow, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(5.dp))
                            Text("Проверить голос", maxLines = 1, softWrap = false)
                        }
                        FilledTonalButton(
                            onClick = {
                                haptic()
                                TtsController.openSystemTtsSettings(context)
                            },
                            shape = CircleShape,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            Icon(Icons.Rounded.SettingsVoice, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(5.dp))
                            Text("TTS Android", maxLines = 1, softWrap = false)
                        }
                    }
                }

                // 2. Expressiveness & Voice Personas
                SettingsSectionCard(title = "Выразительность и амплуа", icon = Icons.Rounded.AutoAwesome) {
                    Text("Стиль декламации", style = MaterialTheme.typography.labelLarge)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                    ) {
                        ExpressionStyle.entries.forEach { st ->
                            FilterChip(
                                selected = settings.expressionStyle == st,
                                onClick = {
                                    haptic()
                                    onUpdate(settings.copy(expressionStyle = st))
                                },
                                label = { Text(st.shortLabel, maxLines = 1, softWrap = false) },
                            )
                        }
                    }
                    Text(
                        settings.expressionStyle.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Text("Амплуа чтеца (тембр и подача)", style = MaterialTheme.typography.labelLarge)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                    ) {
                        VoicePersona.entries.forEach { persona ->
                            FilterChip(
                                selected = settings.voicePersona == persona,
                                onClick = {
                                    haptic()
                                    val nextExpr = persona.preferredExpression ?: settings.expressionStyle
                                    onUpdate(
                                        settings.copy(
                                            voicePersona = persona,
                                            expressionStyle = nextExpr,
                                        )
                                    )
                                },
                                label = { Text(persona.label, maxLines = 1, softWrap = false) },
                            )
                        }
                    }
                    Text(
                        settings.voicePersona.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    SettingsSwitchRow(
                        title = "Умные паузы по пунктуации",
                        subtitle = "Плавные переносы строк без знака препинания и выраженные паузы на ! ? ...",
                        checked = settings.smartPunctuationPauses,
                        onCheckedChange = { onUpdate(settings.copy(smartPunctuationPauses = it)) },
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Студийный звук (Rust DSP)", style = MaterialTheme.typography.labelLarge)
                        StatusPill(
                            text = if (rustCore.isNativeActive) "Rust активен" else "Fallback",
                            containerColor = if (rustCore.isNativeActive) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.surfaceContainerHighest,
                            contentColor = if (rustCore.isNativeActive) MaterialTheme.colorScheme.onTertiaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                    ) {
                        DspAudioMode.entries.forEach { dm ->
                            FilterChip(
                                selected = settings.dspAudioMode == dm,
                                onClick = {
                                    haptic()
                                    onUpdate(settings.copy(dspAudioMode = dm))
                                },
                                label = { Text(dm.label, maxLines = 1, softWrap = false) },
                            )
                        }
                    }
                    Text(
                        settings.dspAudioMode.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SettingsSwitchRow(
                        title = "Объём зала (мягкая реверберация)",
                        subtitle = "Убирает «сухой телефонный» оттенок TTS — тёплое звучание сцены",
                        checked = settings.stageAmbienceEnabled,
                        onCheckedChange = { onUpdate(settings.copy(stageAmbienceEnabled = it)) },
                    )
                    SettingsSwitchRow(
                        title = "Обрезать лишние паузы TTS",
                        subtitle = "Убирает пустую тишину в начале/конце фраз для живого ритма стиха",
                        checked = settings.trimTtsSilence,
                        onCheckedChange = { onUpdate(settings.copy(trimTtsSilence = it)) },
                    )
                }

                // 3. Russian Stress & Pronunciation Dictionary
                SettingsSectionCard(title = "Ударения и произношение", icon = Icons.Rounded.Spellcheck) {
                    if (rustCore.isNativeActive && rustCore.dictionaryEntryCount > 0) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "Бинарный словарь Rust готов",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Medium,
                            )
                            StatusPill(
                                text = "${rustCore.dictionaryEntryCount / 1000}K словоформ",
                                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                            )
                        }
                    }
                    SettingsSwitchRow(
                        title = "Полный словарь ударений (Rust, 900K)",
                        subtitle = "Автоматическая расстановка ударений и «ё» по 900 000+ русским словоформам",
                        checked = settings.fullStressDictionaryEnabled,
                        onCheckedChange = { onUpdate(settings.copy(fullStressDictionaryEnabled = it)) },
                    )
                    SettingsSwitchRow(
                        title = "Авто-ёфикация (е → ё)",
                        subtitle = "Восстанавливает букву «ё» при озвучке (работает даже в Google TTS)",
                        checked = settings.autoYoEnabled,
                        onCheckedChange = { onUpdate(settings.copy(autoYoEnabled = it)) },
                    )
                    SettingsSwitchRow(
                        title = "Словарь поэтических ударений",
                        subtitle = "Исправляет частые архаизмы и стихотворные слова (скрыпит → скрипи́т, вечо́р и др.)",
                        checked = settings.builtInPoeticDictionary,
                        onCheckedChange = { onUpdate(settings.copy(builtInPoeticDictionary = it)) },
                    )

                    Text("Способ передачи ударений в TTS", style = MaterialTheme.typography.labelLarge)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                    ) {
                        StressMode.entries.forEach { sm ->
                            FilterChip(
                                selected = settings.stressMode == sm,
                                onClick = {
                                    haptic()
                                    onUpdate(settings.copy(stressMode = sm))
                                },
                                label = { Text(sm.label, maxLines = 1, softWrap = false) },
                            )
                        }
                    }
                    Text(
                        settings.stressMode.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "Свой словарь (${pronunciationRules.size})",
                            style = MaterialTheme.typography.labelLarge,
                        )
                        FilledTonalButton(
                            onClick = {
                                haptic()
                                showAddRuleDialog = true
                            },
                            shape = CircleShape,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Icon(Icons.Rounded.Add, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Добавить", maxLines = 1, softWrap = false)
                        }
                    }

                    if (pronunciationRules.isEmpty()) {
                        Text(
                            "Добавьте сюда слова с неправильным ударением (или удерживайте любую строку прямо в суфлёре).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            pronunciationRules.forEach { rule ->
                                Surface(
                                    shape = MaterialTheme.shapes.medium,
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.6f),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 8.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = "${rule.word} → ${rule.replacement}",
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Medium,
                                            modifier = Modifier.weight(1f),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Row {
                                            IconButton(
                                                onClick = {
                                                    haptic()
                                                    onTestVoice(rule.replacement)
                                                },
                                                modifier = Modifier.size(34.dp),
                                            ) {
                                                Icon(Icons.AutoMirrored.Rounded.VolumeUp, "Прослушать", modifier = Modifier.size(18.dp))
                                            }
                                            IconButton(
                                                onClick = {
                                                    haptic()
                                                    onDeletePronunciationRule(rule.id)
                                                },
                                                modifier = Modifier.size(34.dp),
                                            ) {
                                                Icon(Icons.Rounded.DeleteOutline, "Удалить", modifier = Modifier.size(18.dp))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // 4. Speech Rate, Pitch, Pauses & Countdown
                SettingsSectionCard(title = "Темп, тон и паузы", icon = Icons.Rounded.Speed) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Базовая скорость речи", style = MaterialTheme.typography.labelLarge)
                        StatusPill("${String.format("%.2f", settings.speechRate)}x")
                    }
                    Slider(
                        value = settings.speechRate,
                        onValueChange = {
                            val snapped = (it * 20f).toInt() / 20f
                            onUpdate(settings.copy(speechRate = snapped.coerceIn(0.5f, 2.0f)))
                        },
                        valueRange = 0.5f..2.0f,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                        listOf(0.70f to "0.7x", 0.85f to "0.85x", 1.0f to "1.0x", 1.25f to "1.25x").forEach { (rate, label) ->
                            FilterChip(
                                selected = kotlin.math.abs(settings.speechRate - rate) < 0.03f,
                                onClick = {
                                    haptic()
                                    onUpdate(settings.copy(speechRate = rate))
                                },
                                label = { Text(label, maxLines = 1, softWrap = false) },
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Базовый тон (Pitch)", style = MaterialTheme.typography.labelLarge)
                        StatusPill("${String.format("%.2f", settings.pitch)}x")
                    }
                    Slider(
                        value = settings.pitch,
                        onValueChange = {
                            val snapped = (it * 20f).toInt() / 20f
                            onUpdate(settings.copy(pitch = snapped.coerceIn(0.5f, 1.6f)))
                        },
                        valueRange = 0.5f..1.6f,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Пауза между строками", style = MaterialTheme.typography.labelLarge)
                        StatusPill("${String.format("%.2f", settings.linePauseMs / 1000f)} с")
                    }
                    Slider(
                        value = settings.linePauseMs.toFloat(),
                        onValueChange = {
                            val step = ((it / 200f).toInt() * 200).coerceIn(0, 4000)
                            onUpdate(settings.copy(linePauseMs = step))
                        },
                        valueRange = 0f..4000f,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Пауза между строфами", style = MaterialTheme.typography.labelLarge)
                        StatusPill("${String.format("%.2f", settings.stanzaPauseMs / 1000f)} с")
                    }
                    Slider(
                        value = settings.stanzaPauseMs.toFloat(),
                        onValueChange = {
                            val step = ((it / 200f).toInt() * 200).coerceIn(0, 6000)
                            onUpdate(settings.copy(stanzaPauseMs = step))
                        },
                        valueRange = 0f..6000f,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Пауза повторения («По строкам»)", style = MaterialTheme.typography.labelLarge)
                        StatusPill("${String.format("%.1f", settings.lineRepeatPauseMs / 1000f)} с")
                    }
                    Slider(
                        value = settings.lineRepeatPauseMs.toFloat(),
                        onValueChange = {
                            val step = ((it / 250f).toInt() * 250).coerceIn(500, 8000)
                            onUpdate(settings.copy(lineRepeatPauseMs = step))
                        },
                        valueRange = 500f..8000f,
                    )

                    Text("Обратный отсчёт перед стартом", style = MaterialTheme.typography.labelLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(0 to "Выкл", 3 to "3 сек", 5 to "5 сек").forEach { (sec, label) ->
                            FilterChip(
                                selected = settings.countdownSeconds == sec,
                                onClick = {
                                    haptic()
                                    onUpdate(settings.copy(countdownSeconds = sec))
                                },
                                label = { Text(label, maxLines = 1, softWrap = false) },
                            )
                        }
                    }
                }

                // 5. Prompter & Screen
                SettingsSectionCard(title = "Суфлёр и экран", icon = Icons.AutoMirrored.Rounded.MenuBook) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Размер шрифта суфлёра", style = MaterialTheme.typography.labelLarge)
                        StatusPill("${settings.prompterFontSizeSp} sp")
                    }
                    Slider(
                        value = settings.prompterFontSizeSp.toFloat(),
                        onValueChange = { onUpdate(settings.copy(prompterFontSizeSp = it.toInt())) },
                        valueRange = 16f..44f,
                    )
                    SettingsSwitchRow(
                        title = "Подсветка текущего слова",
                        subtitle = "Если TTS-движок передаёт границы слов (иначе подсвечивается вся строка)",
                        checked = settings.highlightWords,
                        onCheckedChange = { onUpdate(settings.copy(highlightWords = it)) },
                    )
                    SettingsSwitchRow(
                        title = "Не выключать экран",
                        subtitle = "Экран остаётся активным во время чтения в суфлёре",
                        checked = settings.keepScreenOn,
                        onCheckedChange = { onUpdate(settings.copy(keepScreenOn = it)) },
                    )
                    SettingsSwitchRow(
                        title = "Тактильный отклик",
                        subtitle = "Виброотдача при нажатии кнопок и переключении строк",
                        checked = settings.hapticFeedback,
                        onCheckedChange = { onUpdate(settings.copy(hapticFeedback = it)) },
                    )
                }

                // 6. Appearance
                SettingsSectionCard(title = "Оформление", icon = Icons.Rounded.Palette) {
                    Text("Режим темы", style = MaterialTheme.typography.labelLarge)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                    ) {
                        ThemeMode.entries.forEach { m ->
                            FilterChip(
                                selected = settings.theme.mode == m,
                                onClick = {
                                    haptic()
                                    onUpdate(settings.copy(theme = settings.theme.copy(mode = m)))
                                },
                                label = { Text(m.label, maxLines = 1, softWrap = false) },
                            )
                        }
                    }

                    Text("Цветовая палитра", style = MaterialTheme.typography.labelLarge)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                    ) {
                        ThemePalette.entries.forEach { pal ->
                            FilterChip(
                                selected = settings.theme.palette == pal,
                                onClick = {
                                    haptic()
                                    onUpdate(settings.copy(theme = settings.theme.copy(palette = pal)))
                                },
                                leadingIcon = {
                                    Box(
                                        modifier = Modifier
                                            .size(12.dp)
                                            .clip(CircleShape)
                                            .background(Color(pal.previewColor))
                                    )
                                },
                                label = { Text(pal.label, maxLines = 1, softWrap = false) },
                            )
                        }
                    }

                    Text("Стиль поверхностей", style = MaterialTheme.typography.labelLarge)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                    ) {
                        SurfaceStyle.entries.forEach { st ->
                            FilterChip(
                                selected = settings.surfaceStyle == st,
                                onClick = {
                                    haptic()
                                    onUpdate(settings.copy(surfaceStyle = st))
                                },
                                label = { Text(st.label, maxLines = 1, softWrap = false) },
                            )
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
            }

            // Floating Frosted Glass Header
            FrostedGlassSurface(
                shape = RoundedCornerShape(24.dp),
                alpha = 0.78f,
                hazeOverride = settingsHaze,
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
                        Text("Настройки", style = MaterialTheme.typography.titleLarge)
                    }
                    TextButton(
                        onClick = {
                            haptic()
                            onUpdate(AppSettings())
                        },
                    ) {
                        Text("Сбросить", maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }

    // Popular Offline Voices & Engines Catalog Dialog
    if (showPopularCatalog) {
        AlertDialog(
            onDismissRequest = { showPopularCatalog = false },
            title = { Text("Популярные офлайн-голоса") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        "Установите любой из этих классических офлайн TTS-движков на телефон — его голоса сразу появятся во «Вслух».",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    PopularTtsCatalog.forEach { item ->
                        val isInstalled = item.packageName in installedEnginePackages
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        item.title,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (isInstalled) {
                                        StatusPill(
                                            text = "Установлен",
                                            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                                        )
                                    }
                                }
                                Text(
                                    item.voicesSummary,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    item.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        item.stressSupport,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (isInstalled) {
                                        FilledTonalButton(
                                            onClick = {
                                                onUpdate(
                                                    settings.copy(
                                                        ttsEnginePackage = item.packageName,
                                                        ttsVoiceName = "",
                                                    )
                                                )
                                                showPopularCatalog = false
                                            },
                                            shape = CircleShape,
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                        ) {
                                            Text("Выбрать", maxLines = 1, softWrap = false)
                                        }
                                    } else {
                                        Button(
                                            onClick = {
                                                TtsController.openExternalLink(
                                                    context = context,
                                                    primaryUrl = item.playStoreUrl,
                                                    fallbackUrl = item.fallbackWebUrl,
                                                )
                                            },
                                            shape = CircleShape,
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                        ) {
                                            Text("Установить", maxLines = 1, softWrap = false)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onRefreshTts()
                        showPopularCatalog = false
                    },
                ) {
                    Text("Обновить список")
                }
            },
            dismissButton = {
                TextButton(onClick = { showPopularCatalog = false }) { Text("Закрыть") }
            },
        )
    }

    // Add Custom Pronunciation / Stress Rule Dialog
    if (showAddRuleDialog) {
        AddPronunciationRuleDialog(
            onTest = { text -> onTestVoice(text) },
            onSave = { word, replacement ->
                onSavePronunciationRule(word, replacement)
                showAddRuleDialog = false
            },
            onDismiss = { showAddRuleDialog = false },
        )
    }
}

@Composable
private fun AddPronunciationRuleDialog(
    onTest: (String) -> Unit,
    onSave: (word: String, replacement: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var word by remember { mutableStateOf("") }
    var replacement by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Новое правило ударения") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = word,
                    onValueChange = {
                        word = it
                        if (replacement.isBlank() || PronunciationEngine.stripStressMarks(replacement) == word.dropLast(1)) {
                            replacement = it
                        }
                    },
                    label = { Text("Слово в тексте (напр. замок)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                val cleanWord = PronunciationEngine.stripStressMarks(word.trim())
                if (cleanWord.length >= 2) {
                    Text(
                        "Нажмите на ударную гласную:",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                    ) {
                        cleanWord.forEachIndexed { idx, ch ->
                            if (PronunciationEngine.isRussianVowel(ch)) {
                                FilledTonalButton(
                                    onClick = {
                                        replacement = PronunciationEngine.applyStressAtVowel(cleanWord, idx)
                                        onTest(replacement)
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.defaultMinSize(minWidth = 34.dp, minHeight = 34.dp),
                                ) {
                                    Text(
                                        if (ch == 'ё' || ch == 'Ё') "$ch" else "$ch${PronunciationEngine.COMBINING_ACUTE}",
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            } else {
                                Box(
                                    modifier = Modifier.height(34.dp).padding(horizontal = 2.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(ch.toString(), color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }

                OutlinedTextField(
                    value = replacement,
                    onValueChange = { replacement = it },
                    label = { Text("Как произносить (за́мок / заамок)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        onClick = { if (replacement.isNotBlank()) onTest(replacement) },
                        enabled = replacement.isNotBlank(),
                        shape = CircleShape,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.VolumeUp, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("Послушать", maxLines = 1, softWrap = false)
                    }
                    if (PronunciationEngine.hasStressMark(replacement)) {
                        OutlinedButton(
                            onClick = {
                                replacement = PronunciationEngine.toPhoneticBoost(replacement)
                                onTest(replacement)
                            },
                            shape = CircleShape,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text("Усилить (а→аа)", maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = word.isNotBlank() && replacement.isNotBlank(),
                onClick = { onSave(word.trim(), replacement.trim()) },
            ) {
                Text("Сохранить")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Отмена") }
        },
    )
}
