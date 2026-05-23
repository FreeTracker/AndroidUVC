package net.d7z.net.oss.uvc.ui.theme

import android.app.Activity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.core.view.WindowCompat

private val CameraLightColors = lightColorScheme(
    primary = Color(0xFF0E5A52),
    onPrimary = Color(0xFFF9FAFB),
    primaryContainer = Color(0xFFD9F0EA),
    onPrimaryContainer = Color(0xFF093B36),
    secondary = Color(0xFF9B5B30),
    onSecondary = Color(0xFFFFFBF8),
    secondaryContainer = Color(0xFFF7E2D2),
    onSecondaryContainer = Color(0xFF5E3416),
    tertiary = Color(0xFF415A77),
    onTertiary = Color(0xFFF7FAFC),
    tertiaryContainer = Color(0xFFD6E4F5),
    onTertiaryContainer = Color(0xFF1B324D),
    background = Color(0xFFF4EEE6),
    onBackground = Color(0xFF1D2939),
    surface = Color(0xFFFFFBF6),
    onSurface = Color(0xFF1D2939),
    surfaceBright = Color(0xFFFFFBF6),
    surfaceDim = Color(0xFFE6DDD2),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF8F1E9),
    surfaceContainer = Color(0xFFF1E8DD),
    surfaceContainerHigh = Color(0xFFECE1D4),
    surfaceContainerHighest = Color(0xFFE5D9CB),
    surfaceVariant = Color(0xFFE8DED0),
    onSurfaceVariant = Color(0xFF5E6B78),
    surfaceTint = Color(0xFF0E5A52),
    inverseSurface = Color(0xFF1D2939),
    inverseOnSurface = Color(0xFFF7EFE5),
    inversePrimary = Color(0xFF8FD2C6),
    error = Color(0xFFB3261E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFF9DEDC),
    onErrorContainer = Color(0xFF410E0B),
    outline = Color(0xFFCDBCA9),
    outlineVariant = Color(0xFFE0D2C2),
    scrim = Color(0xFF000000)
)

private val CameraDarkColors = darkColorScheme(
    primary = Color(0xFF8FD2C6),
    onPrimary = Color(0xFF003730),
    primaryContainer = Color(0xFF0A4A43),
    onPrimaryContainer = Color(0xFFD9F0EA),
    secondary = Color(0xFFF2BE98),
    onSecondary = Color(0xFF5A2D10),
    secondaryContainer = Color(0xFF7A4320),
    onSecondaryContainer = Color(0xFFF7E2D2),
    tertiary = Color(0xFFB4CAE6),
    onTertiary = Color(0xFF132C46),
    tertiaryContainer = Color(0xFF2A425E),
    onTertiaryContainer = Color(0xFFD6E4F5),
    background = Color(0xFF101820),
    onBackground = Color(0xFFE7EEF5),
    surface = Color(0xFF18232D),
    onSurface = Color(0xFFE7EEF5),
    surfaceBright = Color(0xFF34424F),
    surfaceDim = Color(0xFF101820),
    surfaceContainerLowest = Color(0xFF0B1118),
    surfaceContainerLow = Color(0xFF141E27),
    surfaceContainer = Color(0xFF19252F),
    surfaceContainerHigh = Color(0xFF22313D),
    surfaceContainerHighest = Color(0xFF2D3B47),
    surfaceVariant = Color(0xFF253341),
    onSurfaceVariant = Color(0xFFB9C5D1),
    surfaceTint = Color(0xFF8FD2C6),
    inverseSurface = Color(0xFFE7EEF5),
    inverseOnSurface = Color(0xFF1D2939),
    inversePrimary = Color(0xFF0E5A52),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    outline = Color(0xFF77889A),
    outlineVariant = Color(0xFF3D4D5E),
    scrim = Color(0xFF000000)
)

@Composable
@Suppress("DEPRECATION")
fun CameraComposeTheme(content: @Composable () -> Unit) {
    val darkTheme = isSystemInDarkTheme()
    val colorScheme = if (darkTheme) CameraDarkColors else CameraLightColors
    val view = LocalView.current

    val typography = MaterialTheme.typography.copy(
        headlineSmall = MaterialTheme.typography.headlineSmall.copy(
            fontFamily = FontFamily.Serif,
            fontWeight = FontWeight.Bold
        ),
        titleLarge = MaterialTheme.typography.titleLarge.copy(
            fontFamily = FontFamily.Serif,
            fontWeight = FontWeight.SemiBold
        ),
        bodyLarge = MaterialTheme.typography.bodyLarge.copy(
            fontFamily = FontFamily.SansSerif
        ),
        bodyMedium = MaterialTheme.typography.bodyMedium.copy(
            fontFamily = FontFamily.SansSerif
        ),
        labelLarge = MaterialTheme.typography.labelLarge.copy(
            fontFamily = FontFamily.Monospace
        )
    )

    MaterialTheme(
        colorScheme = colorScheme,
        typography = typography
    ) {
        if (!view.isInEditMode) {
            SideEffect {
                val window = (view.context as? Activity)?.window ?: return@SideEffect
                window.statusBarColor = colorScheme.surfaceContainer.toArgb()
                window.navigationBarColor = colorScheme.background.toArgb()
                WindowCompat.getInsetsController(window, view).apply {
                    isAppearanceLightStatusBars = !darkTheme
                    isAppearanceLightNavigationBars = !darkTheme
                }
            }
        }

        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
            contentColor = MaterialTheme.colorScheme.onBackground,
            content = content
        )
    }
}
