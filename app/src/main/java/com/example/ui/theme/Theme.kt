package com.example.ui.theme

import android.os.Build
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

private val StudioDarkColorScheme = darkColorScheme(
    primary = CoralPrimary,
    onPrimary = Color(0xFF1E0803),
    primaryContainer = CoralPrimaryContainer,
    onPrimaryContainer = CoralOnPrimaryContainer,
    secondary = AmberSecondary,
    onSecondary = Color(0xFF281600),
    secondaryContainer = AmberSecondaryContainer,
    onSecondaryContainer = AmberOnSecondaryContainer,
    tertiary = MintTertiary,
    onTertiary = Color(0xFF002117),
    tertiaryContainer = MintTertiaryContainer,
    onTertiaryContainer = MintOnTertiaryContainer,
    background = StudioObsidian,
    onBackground = AlabasterText,
    surface = StudioSurface,
    onSurface = AlabasterText,
    surfaceVariant = StudioSurfaceElevated,
    onSurfaceVariant = SlateMutedText,
    surfaceContainer = StudioSurfaceElevated,
    surfaceContainerHigh = StudioSurfaceHighest,
    outline = StudioOutline,
    outlineVariant = Color(0xFF262A42),
    error = ErrorCrimson,
    onError = Color(0xFF2F0007),
    errorContainer = ErrorContainerDark,
    onErrorContainer = Color(0xFFFFDADE)
)

private val StudioLightColorScheme = lightColorScheme(
    primary = CoralPrimaryLight,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFDAD2),
    onPrimaryContainer = Color(0xFF410E03),
    secondary = AmberSecondaryLight,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFFFDFC0),
    onSecondaryContainer = Color(0xFF331B00),
    tertiary = MintTertiaryLight,
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFC0F7E6),
    onTertiaryContainer = Color(0xFF002117),
    background = WarmStudioPaper,
    onBackground = WarmInk,
    surface = WarmStudioCard,
    onSurface = WarmInk,
    surfaceVariant = WarmStudioCardAlt,
    onSurfaceVariant = WarmMutedInk,
    surfaceContainer = WarmStudioCardAlt,
    surfaceContainerHigh = Color(0xFFE9E2DA),
    outline = WarmStudioOutline,
    outlineVariant = Color(0xFFEAE3DC),
    error = Color(0xFFBA1A1A),
    onError = Color.White
)

val SoundVaultShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp)
)

@Composable
fun SoundVaultTheme(
    darkTheme: Boolean = true,
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> StudioDarkColorScheme
        else -> StudioLightColorScheme
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = SoundVaultTypography,
        shapes = SoundVaultShapes,
        content = content
    )
}
