package com.aethervm.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object AetherColors {
    val AmoledBlack = Color(0xFF000000)
    val GlassSurface = Color(0xFF0E1117).copy(alpha = 0.82f)
    val GlassSurfaceElevated = Color(0xFF161B24).copy(alpha = 0.90f)
    val GlassBorder = Color(0xFFFFFFFF).copy(alpha = 0.09f)

    val AccentCyan = Color(0xFF38BDF8)
    val AccentEmerald = Color(0xFF34D399)
    val AccentAmber = Color(0xFFFBBF24)
    val AccentRose = Color(0xFFFB7185)
    val AccentViolet = Color(0xFFA78BFA)

    val TextPrimary = Color(0xFFF8FAFC)
    val TextSecondary = Color(0xFF94A3B8)
    val TextMuted = Color(0xFF64748B)
}

private val AetherDarkScheme = darkColorScheme(
    primary = AetherColors.AccentCyan,
    onPrimary = Color(0xFF00141F),
    secondary = AetherColors.AccentEmerald,
    onSecondary = Color(0xFF001F14),
    tertiary = AetherColors.AccentViolet,
    background = AetherColors.AmoledBlack,
    onBackground = AetherColors.TextPrimary,
    surface = AetherColors.AmoledBlack,
    onSurface = AetherColors.TextPrimary,
    surfaceVariant = Color(0xFF11161F),
    onSurfaceVariant = AetherColors.TextSecondary,
    error = AetherColors.AccentRose,
    outline = AetherColors.GlassBorder
)

private val AetherTypography = Typography(
    headlineSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        color = AetherColors.TextPrimary
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        color = AetherColors.TextPrimary
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        color = AetherColors.TextSecondary
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        color = AetherColors.TextPrimary
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Normal,
        fontSize = 10.sp,
        lineHeight = 13.sp,
        color = AetherColors.TextMuted
    )
)

@Composable
fun AetherTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = AetherDarkScheme,
        typography = AetherTypography,
        content = content
    )
}
