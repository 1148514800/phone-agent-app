package com.paos.locale

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val PaosLightColorScheme = lightColorScheme(
    primary = Color(0xFF5147C7),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE6E3FF),
    onPrimaryContainer = Color(0xFF322A82),
    secondary = Color(0xFF006D66),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFC4F3E8),
    onSecondaryContainer = Color(0xFF064E48),
    tertiary = Color(0xFF98442A),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFFE1D4),
    onTertiaryContainer = Color(0xFF712B15),
    background = Color(0xFFF5F6FB),
    onBackground = Color(0xFF191D32),
    surface = Color(0xFFF5F6FB),
    onSurface = Color(0xFF191D32),
    surfaceVariant = Color(0xFFE7E8F2),
    onSurfaceVariant = Color(0xFF535A72),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFEEF0F8),
    surfaceContainer = Color(0xFFECEEF7),
    surfaceContainerHigh = Color(0xFFE1E4EF),
    surfaceContainerHighest = Color(0xFFDDE0EE),
    outlineVariant = Color(0xFFD9DDEB),
    outline = Color(0xFF767B92),
    error = Color(0xFFB91C1C),
    onError = Color.White,
    errorContainer = Color(0xFFFEF2F2),
    onErrorContainer = Color(0xFF991B1B)
)

val PaosDarkColorScheme = darkColorScheme(
    primary = Color(0xFFBDB8FF),
    onPrimary = Color(0xFF211B62),
    primaryContainer = Color(0xFF322A82),
    onPrimaryContainer = Color(0xFFE6E3FF),
    secondary = Color(0xFF6ADCCA),
    onSecondary = Color(0xFF083A36),
    secondaryContainer = Color(0xFF064E48),
    onSecondaryContainer = Color(0xFFC4F3E8),
    tertiary = Color(0xFFC4B5FD),
    onTertiary = Color(0xFF2E1065),
    tertiaryContainer = Color(0xFF712B15),
    onTertiaryContainer = Color(0xFFFFE1D4),
    background = Color(0xFF10121D),
    onBackground = Color(0xFFE1E4EF),
    surface = Color(0xFF10121D),
    onSurface = Color(0xFFE1E4EF),
    surfaceVariant = Color(0xFF272B3D),
    onSurfaceVariant = Color(0xFFB5BBD4),
    surfaceContainerLowest = Color(0xFF1B1E2E),
    surfaceContainerLow = Color(0xFF202336),
    surfaceContainer = Color(0xFF272B3D),
    surfaceContainerHigh = Color(0xFF30344B),
    surfaceContainerHighest = Color(0xFF383D56),
    outlineVariant = Color(0xFF414660),
    outline = Color(0xFF888FA9),
    error = Color(0xFFF87171),
    onError = Color(0xFF450A0A),
    errorContainer = Color(0xFF3F1518),
    onErrorContainer = Color(0xFFFECACA)
)

private val PaosShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun PaosDesign(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalMotionEnabled provides systemMotionEnabled()) {
        MaterialTheme(
            colorScheme = if (dark) PaosDarkColorScheme else PaosLightColorScheme,
            shapes = PaosShapes,
            content = content
        )
    }
}

@Composable
fun EmptySheet(icon: ImageVector) {
    val colors = MaterialTheme.colorScheme
    Box(Modifier.size(164.dp, 132.dp), contentAlignment = Alignment.Center) {
        Box(Modifier.size(152.dp, 100.dp).background(colors.primaryContainer.copy(alpha = 0.42f), CircleShape))
        Box(Modifier.offset(x = (-10).dp).rotate(-14f).size(66.dp, 82.dp)
            .background(colors.secondaryContainer, MaterialTheme.shapes.small))
        Box(Modifier.offset(x = 6.dp).rotate(8f).size(66.dp, 82.dp)
            .background(colors.primary, MaterialTheme.shapes.small), contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(40.dp), tint = colors.onPrimary)
        }
        Box(Modifier.offset(x = 59.dp, y = (-35).dp).rotate(45f).size(11.dp)
            .background(colors.tertiary, RoundedCornerShape(3.dp)))
        Box(Modifier.offset(x = (-63).dp, y = 22.dp).size(8.dp).background(colors.secondary, CircleShape))
    }
}
