package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Shapes
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val JarvisDarkColorScheme = darkColorScheme(
    primary = JarvisCyan,
    onPrimary = JarvisDeepSpace,
    primaryContainer = JarvisCyanContainer,
    onPrimaryContainer = JarvisOnCyanContainer,
    secondary = JarvisElectricBlue,
    onSecondary = JarvisDeepSpace,
    secondaryContainer = JarvisBlueContainer,
    onSecondaryContainer = JarvisOnBlueContainer,
    tertiary = JarvisAmber,
    onTertiary = JarvisDeepSpace,
    tertiaryContainer = JarvisAmberContainer,
    onTertiaryContainer = JarvisOnAmberContainer,
    background = JarvisDeepSpace,
    onBackground = JarvisTextPrimary,
    surface = JarvisNavySurface,
    onSurface = JarvisTextPrimary,
    surfaceVariant = JarvisPanel,
    onSurfaceVariant = JarvisTextSecondary,
    surfaceContainerLowest = JarvisDeepSpace,
    surfaceContainerLow = JarvisNavySurface,
    surfaceContainer = JarvisPanel,
    surfaceContainerHigh = JarvisPanelElevated,
    surfaceContainerHighest = JarvisPanelHighest,
    outline = JarvisOutline,
    outlineVariant = JarvisOutlineSubtle,
    error = JarvisCrimson,
    onError = Color.White,
    errorContainer = JarvisCrimsonContainer,
    onErrorContainer = Color(0xFFFFDAD6)
)

private val JarvisLightColorScheme = lightColorScheme(
    primary = JarvisLightPrimary,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFB3EBFA),
    onPrimaryContainer = Color(0xFF001F27),
    secondary = JarvisLightSecondary,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFD6E6FA),
    onSecondaryContainer = Color(0xFF0A2240),
    tertiary = JarvisLightTertiary,
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFFE0A3),
    onTertiaryContainer = Color(0xFF2B1800),
    background = JarvisLightBg,
    onBackground = JarvisLightOnSurface,
    surface = JarvisLightSurface,
    onSurface = JarvisLightOnSurface,
    surfaceVariant = JarvisLightSurfaceAlt,
    onSurfaceVariant = JarvisLightOnSurfaceVariant,
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = JarvisLightBg,
    surfaceContainer = JarvisLightSurfaceAlt,
    surfaceContainerHigh = Color(0xFFD8E7F5),
    surfaceContainerHighest = Color(0xFFCCE0F2),
    outline = JarvisLightOutline,
    outlineVariant = Color(0xFFD4E2F0),
    error = Color(0xFFBA1A1A),
    onError = Color.White
)

private val JarvisShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun jarvisOutlinedTextFieldColors(): TextFieldColors {
    val scheme = MaterialTheme.colorScheme
    return OutlinedTextFieldDefaults.colors(
        focusedTextColor = scheme.onSurface,
        unfocusedTextColor = scheme.onSurface,
        disabledTextColor = scheme.onSurface.copy(alpha = 0.6f),
        errorTextColor = scheme.error,
        focusedContainerColor = scheme.surfaceContainerLow,
        unfocusedContainerColor = scheme.surfaceContainerLow,
        disabledContainerColor = scheme.surfaceContainerLowest,
        cursorColor = scheme.primary,
        errorCursorColor = scheme.error,
        selectionColors = TextSelectionColors(
            handleColor = scheme.primary,
            backgroundColor = scheme.primary.copy(alpha = 0.32f)
        ),
        focusedBorderColor = scheme.primary,
        unfocusedBorderColor = scheme.outline,
        focusedPlaceholderColor = scheme.onSurfaceVariant,
        unfocusedPlaceholderColor = scheme.onSurfaceVariant,
        focusedLabelColor = scheme.primary,
        unfocusedLabelColor = scheme.onSurfaceVariant
    )
}

@Composable
fun JarvisAiTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) JarvisDarkColorScheme else JarvisLightColorScheme
    val selectionColors = TextSelectionColors(
        handleColor = colorScheme.primary,
        backgroundColor = colorScheme.primary.copy(alpha = 0.32f)
    )

    MaterialTheme(
        colorScheme = colorScheme,
        typography = JarvisTypography,
        shapes = JarvisShapes
    ) {
        CompositionLocalProvider(
            LocalContentColor provides colorScheme.onSurface,
            LocalTextSelectionColors provides selectionColors,
            content = content
        )
    }
}
