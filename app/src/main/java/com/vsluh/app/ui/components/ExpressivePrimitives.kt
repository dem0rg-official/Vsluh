package com.vsluh.app.ui.components

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SettingsVoice
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.vsluh.app.model.AppSettings
import com.vsluh.app.model.SurfaceStyle
import com.vsluh.app.tts.TtsController
import com.vsluh.app.tts.TtsStatus
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect

val LocalAppSettings = compositionLocalOf { AppSettings() }
val LocalHazeState = compositionLocalOf<HazeState?> { null }

@Composable
fun SurfaceBackdrop(modifier: Modifier = Modifier) {
    val style = LocalAppSettings.current.surfaceStyle
    val bg = MaterialTheme.colorScheme.background
    val surfaceLow = MaterialTheme.colorScheme.surfaceContainerLow
    val primaryContainer = MaterialTheme.colorScheme.primaryContainer
    val isDark = bg.luminance() < 0.5f

    when (style) {
        SurfaceStyle.SOLID -> {
            Box(modifier = modifier.fillMaxSize().background(bg))
        }

        SurfaceStyle.FROSTED -> {
            val topTint = if (isDark) primaryContainer.copy(alpha = 0.16f) else primaryContainer.copy(alpha = 0.24f)
            val bottomTint = if (isDark) surfaceLow.copy(alpha = 0.65f) else surfaceLow.copy(alpha = 0.50f)
            Canvas(modifier = modifier.fillMaxSize()) {
                drawRect(color = bg)
                drawRect(
                    brush = Brush.verticalGradient(
                        0.0f to topTint,
                        0.32f to Color.Transparent,
                        0.76f to Color.Transparent,
                        1.0f to bottomTint,
                    )
                )
            }
        }
    }
}

@Composable
fun FrostedGlassSurface(
    modifier: Modifier = Modifier,
    shape: Shape = MaterialTheme.shapes.large,
    alpha: Float = 0.78f,
    hazeOverride: HazeState? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    val surfaceStyle = LocalAppSettings.current.surfaceStyle
    val hazeState = hazeOverride ?: LocalHazeState.current
    val bg = MaterialTheme.colorScheme.background
    val isDark = bg.luminance() < 0.5f
    val base = if (isDark) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surfaceContainerLowest
    val onSurface = MaterialTheme.colorScheme.onSurface

    when (surfaceStyle) {
        SurfaceStyle.SOLID -> {
            Surface(
                modifier = modifier,
                shape = shape,
                color = MaterialTheme.colorScheme.surfaceContainer,
                contentColor = onSurface,
                tonalElevation = 2.dp,
            ) {
                Box(content = content)
            }
        }

        SurfaceStyle.FROSTED -> {
            // Чистое матовое стекло (Haze blur) без лишних бликов и с аккуратным ровным контуром
            val tintAlpha = if (isDark) {
                (alpha * 0.78f).coerceIn(0.54f, 0.78f)
            } else {
                (alpha * 0.86f).coerceIn(0.66f, 0.84f)
            }
            val hazeModifier = if (hazeState != null) {
                Modifier.hazeEffect(
                    state = hazeState,
                    style = HazeStyle(
                        backgroundColor = base,
                        tint = HazeTint(base.copy(alpha = tintAlpha)),
                        blurRadius = 26.dp,
                        noiseFactor = 0.06f,
                    ),
                )
            } else {
                Modifier.background(base.copy(alpha = (tintAlpha + 0.12f).coerceAtMost(0.95f)))
            }
            Surface(
                modifier = modifier,
                shape = shape,
                color = Color.Transparent,
                contentColor = onSurface,
                border = BorderStroke(1.dp, onSurface.copy(alpha = if (isDark) 0.10f else 0.08f)),
                tonalElevation = 0.dp,
            ) {
                Box(
                    modifier = Modifier
                        .clip(shape)
                        .then(hazeModifier),
                    content = content,
                )
            }
        }
    }
}

fun Modifier.springPressScale(
    interactionSource: MutableInteractionSource,
    pressedScale: Float = 0.95f,
): Modifier = composed {
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isPressed) pressedScale else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessHigh,
        ),
        label = "pressScale",
    )
    this.graphicsLayer(scaleX = scale, scaleY = scale)
}

@Composable
fun rememberHapticTrigger(): () -> Unit {
    val enabled = LocalAppSettings.current.hapticFeedback
    val haptic = LocalHapticFeedback.current
    return {
        if (enabled) {
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
    }
}

@Composable
fun StatusPill(
    text: String,
    containerColor: Color = MaterialTheme.colorScheme.secondaryContainer,
    contentColor: Color = MaterialTheme.colorScheme.onSecondaryContainer,
) {
    Surface(
        shape = CircleShape,
        color = containerColor,
        contentColor = contentColor,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

@Composable
fun SettingsSectionCard(
    title: String,
    icon: ImageVector,
    content: @Composable ColumnScope.() -> Unit,
) {
    FrostedGlassSurface(shape = MaterialTheme.shapes.large, alpha = 0.76f, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
            content()
        }
    }
}

@Composable
fun SettingsSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val haptic = rememberHapticTrigger()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable {
                haptic()
                onCheckedChange(!checked)
            }
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(
            checked = checked,
            onCheckedChange = {
                haptic()
                onCheckedChange(it)
            },
        )
    }
}

@Composable
fun TtsWarningBanner(
    status: TtsStatus,
    message: String,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (status == TtsStatus.READY || status == TtsStatus.INITIALIZING) return
    val context = LocalContext.current
    val isMissingLang = status == TtsStatus.MISSING_LANGUAGE_DATA

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.88f),
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    Icons.Rounded.WarningAmber,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = if (isMissingLang) "Нужен голосовой пакет TTS" else "TTS-движок не найден",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Button(
                    onClick = {
                        if (isMissingLang) TtsController.openInstallTtsData(context)
                        else TtsController.openSystemTtsSettings(context)
                    },
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    Icon(Icons.Rounded.SettingsVoice, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Настройки TTS", maxLines = 1, softWrap = false)
                }
                FilledTonalButton(
                    onClick = onRefresh,
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Icon(Icons.Rounded.Refresh, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("Обновить", maxLines = 1, softWrap = false)
                }
            }
        }
    }
}
