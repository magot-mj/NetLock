package com.netlock.app.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

private val LightError = Color(0xFFA94A4A)
private val LightOnError = Color(0xFFFFFFFF)
private val LightErrorContainer = Color(0xFFF3E2E2)
private val LightOnErrorContainer = Color(0xFF5D2323)

private val DarkError = Color(0xFFD08C8C)
private val DarkOnError = Color(0xFF3E1818)
private val DarkErrorContainer = Color(0xFF4F2B2B)
private val DarkOnErrorContainer = Color(0xFFF0DADA)

private val LightColors = lightColorScheme(
    primary = Color(0xFF445E7C),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDDE6F0),
    onPrimaryContainer = Color(0xFF1E3249),
    secondary = Color(0xFF5C6672),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE7EBEF),
    onSecondaryContainer = Color(0xFF28303A),
    error = LightError,
    onError = LightOnError,
    errorContainer = LightErrorContainer,
    onErrorContainer = LightOnErrorContainer,
    background = Color(0xFFF6F7F9),
    onBackground = Color(0xFF1A1E24),
    surface = Color(0xFFF6F7F9),
    onSurface = Color(0xFF1A1E24),
    surfaceVariant = Color(0xFFECEFF3),
    onSurfaceVariant = Color(0xFF5C6570),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFCFCFD),
    surfaceContainer = Color(0xFFF1F3F6),
    surfaceContainerHigh = Color(0xFFEAEDF1),
    surfaceContainerHighest = Color(0xFFE2E6EB),
    outline = Color(0xFF8B939D),
    outlineVariant = Color(0xFFD4DAE1)
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF9BB4D0),
    onPrimary = Color(0xFF182A3E),
    primaryContainer = Color(0xFF2B3E54),
    onPrimaryContainer = Color(0xFFD7E3F0),
    secondary = Color(0xFFA0AAB5),
    onSecondary = Color(0xFF1E242B),
    secondaryContainer = Color(0xFF2B3139),
    onSecondaryContainer = Color(0xFFD8DEE5),
    error = DarkError,
    onError = DarkOnError,
    errorContainer = DarkErrorContainer,
    onErrorContainer = DarkOnErrorContainer,
    background = Color(0xFF101318),
    onBackground = Color(0xFFE5E9EE),
    surface = Color(0xFF101318),
    onSurface = Color(0xFFE5E9EE),
    surfaceVariant = Color(0xFF1D2229),
    onSurfaceVariant = Color(0xFF9AA4AF),
    surfaceContainerLowest = Color(0xFF0C0F13),
    surfaceContainerLow = Color(0xFF171B21),
    surfaceContainer = Color(0xFF1C2128),
    surfaceContainerHigh = Color(0xFF242A32),
    surfaceContainerHighest = Color(0xFF2D343E),
    outline = Color(0xFF5C6570),
    outlineVariant = Color(0xFF313842)
)

private val NetLockShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(20.dp)
)

@Composable
fun NetLockTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            val dyn = if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            dyn.copy(
                error = if (darkTheme) DarkError else LightError,
                onError = if (darkTheme) DarkOnError else LightOnError,
                errorContainer = if (darkTheme) DarkErrorContainer else LightErrorContainer,
                onErrorContainer = if (darkTheme) DarkOnErrorContainer else LightOnErrorContainer
            )
        }
        darkTheme -> DarkColors
        else -> LightColors
    }

    MaterialTheme(
        colorScheme = colorScheme,
        shapes = NetLockShapes,
        content = content
    )
}
