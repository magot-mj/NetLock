package com.netlock.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
fun MinimalCard(
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    contentPadding: PaddingValues = PaddingValues(14.dp),
    verticalSpacing: Dp = 10.dp,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = containerColor,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp
    ) {
        Column(
            modifier = Modifier.padding(contentPadding),
            verticalArrangement = Arrangement.spacedBy(verticalSpacing),
            content = content
        )
    }
}

@Composable
fun TogglePill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    height: Dp = 34.dp
) {
    val shape = RoundedCornerShape(10.dp)
    val bg = when {
        selected && enabled -> MaterialTheme.colorScheme.primaryContainer
        selected && !enabled -> MaterialTheme.colorScheme.surfaceContainerHighest
        else -> Color.Transparent
    }
    val fg = when {
        selected && enabled -> MaterialTheme.colorScheme.onPrimaryContainer
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val border = if (selected) {
        null
    } else {
        BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    }

    Surface(
        modifier = modifier
            .height(height)
            .clip(shape)
            .clickable(enabled = enabled, onClick = onClick),
        shape = shape,
        color = bg,
        border = border
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 12.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = fg,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

enum class LockMode { LOCK, FOCUS, FREEZE }

fun lockModeFrom(blockAllInternet: Boolean, suspendNonEssential: Boolean): LockMode = when {
    !blockAllInternet && suspendNonEssential -> LockMode.FREEZE
    blockAllInternet && suspendNonEssential -> LockMode.FOCUS
    else -> LockMode.LOCK
}

fun lockModeActionLabel(mode: LockMode, allowEssentialApps: Boolean): String = when (mode) {
    LockMode.LOCK -> "Lock"
    LockMode.FREEZE -> "Freeze"
    LockMode.FOCUS -> if (allowEssentialApps) "Focus" else "Blackout"
}

@Composable
fun LockModeSelector(
    selectedMode: LockMode,
    allowEssentialApps: Boolean,
    onSelectMode: (LockMode) -> Unit,
    onToggleEssential: () -> Unit,
    lockEnabled: Boolean = true,
    focusEnabled: Boolean = true,
    freezeEnabled: Boolean = true,
    essentialEnabled: Boolean = true,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            TogglePill(
                label = "Lock",
                selected = selectedMode == LockMode.LOCK,
                enabled = lockEnabled,
                onClick = { onSelectMode(LockMode.LOCK) },
                modifier = Modifier.weight(1f)
            )
            TogglePill(
                label = "Focus",
                selected = selectedMode == LockMode.FOCUS,
                enabled = focusEnabled,
                onClick = { onSelectMode(LockMode.FOCUS) },
                modifier = Modifier.weight(1f)
            )
            TogglePill(
                label = "Freeze",
                selected = selectedMode == LockMode.FREEZE,
                enabled = freezeEnabled,
                onClick = { onSelectMode(LockMode.FREEZE) },
                modifier = Modifier.weight(1f)
            )
        }
        if (selectedMode != LockMode.FREEZE) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Essential",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = if (essentialEnabled) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
                Switch(
                    checked = allowEssentialApps,
                    enabled = essentialEnabled,
                    onCheckedChange = { next ->
                        if (next != allowEssentialApps) onToggleEssential()
                    }
                )
            }
        }
    }
}

@Composable
fun PresetRowWithCustom(
    presets: List<Int>,
    selectedPreset: Int,
    customText: String,
    onSelectPreset: (Int) -> Unit,
    onCustomChange: (String) -> Unit,
    unitSuffix: String,
    maxDigits: Int,
    formatPreset: (Int) -> String,
    modifier: Modifier = Modifier,
    placeholder: String = unitSuffix,
    customValid: Boolean = true,
    height: Dp = 34.dp
) {
    val shape = RoundedCornerShape(10.dp)
    val customActive = customText.isNotBlank()

    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        presets.forEach { value ->
            val selected = !customActive && selectedPreset == value
            val bg = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent
            val fg = if (selected) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
            val borderColor = if (selected) Color.Transparent else MaterialTheme.colorScheme.outlineVariant

            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(height)
                    .clip(shape)
                    .background(bg)
                    .then(
                        if (!selected) Modifier.border(1.dp, borderColor, shape) else Modifier
                    )
                    .clickable { onSelectPreset(value) },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = formatPreset(value),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = fg,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }

        val inputBg = if (customActive) {
            if (customValid) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.errorContainer
        } else {
            Color.Transparent
        }
        val inputBorder = when {
            customActive && !customValid -> MaterialTheme.colorScheme.error
            customActive -> Color.Transparent
            else -> MaterialTheme.colorScheme.outlineVariant
        }
        val inputFg = when {
            customActive && !customValid -> MaterialTheme.colorScheme.onErrorContainer
            customActive -> MaterialTheme.colorScheme.onPrimaryContainer
            else -> MaterialTheme.colorScheme.onSurface
        }

        val suffixColor = if (customActive) {
            inputFg.copy(alpha = 0.75f)
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
        }
        val suffixTransformation = remember(unitSuffix, suffixColor) {
            VisualTransformation { text ->
                if (text.isEmpty()) {
                    TransformedText(AnnotatedString(""), OffsetMapping.Identity)
                } else {
                    val originalLen = text.length
                    val transformed = buildAnnotatedString {
                        append(text)
                        withStyle(SpanStyle(color = suffixColor)) {
                            append(unitSuffix)
                        }
                    }
                    val mapping = object : OffsetMapping {
                        override fun originalToTransformed(offset: Int): Int = offset.coerceIn(0, originalLen)
                        override fun transformedToOriginal(offset: Int): Int = offset.coerceIn(0, originalLen)
                    }
                    TransformedText(transformed, mapping)
                }
            }
        }

        Box(
            modifier = Modifier
                .weight(1.25f)
                .height(height)
                .clip(shape)
                .background(inputBg)
                .then(
                    if (inputBorder != Color.Transparent) {
                        Modifier.border(1.dp, inputBorder, shape)
                    } else {
                        Modifier
                    }
                )
                .padding(horizontal = 6.dp),
            contentAlignment = Alignment.Center
        ) {
            BasicTextField(
                value = customText,
                onValueChange = { raw ->
                    onCustomChange(raw.filter { it.isDigit() }.take(maxDigits))
                },
                singleLine = true,
                textStyle = MaterialTheme.typography.labelSmall.copy(
                    color = inputFg,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                visualTransformation = suffixTransformation,
                modifier = Modifier.fillMaxWidth(),
                decorationBox = { innerTextField ->
                    Box(
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        if (customText.isEmpty()) {
                            Text(
                                text = placeholder,
                                style = MaterialTheme.typography.labelSmall,
                                color = suffixColor,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                        innerTextField()
                    }
                }
            )
        }
    }
}
