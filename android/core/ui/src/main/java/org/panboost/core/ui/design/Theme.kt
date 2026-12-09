package org.panboost.core.ui.design

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.panboost.core.ui.design.AuroraPalette as C

private val LightColors = lightColorScheme(
    primary = C.Indigo600,
    onPrimary = androidx.compose.ui.graphics.Color.White,
    primaryContainer = C.Indigo100,
    onPrimaryContainer = C.Indigo900,
    secondary = C.Teal600,
    onSecondary = androidx.compose.ui.graphics.Color.White,
    secondaryContainer = C.Teal100,
    onSecondaryContainer = C.Teal900,
    tertiary = C.Orange700,
    onTertiary = androidx.compose.ui.graphics.Color.White,
    tertiaryContainer = C.Orange100,
    onTertiaryContainer = C.Orange700,
    background = C.Paper,
    onBackground = C.Ink900,
    surface = C.Surface,
    onSurface = C.Ink900,
    surfaceVariant = C.SurfaceVariant,
    onSurfaceVariant = C.Ink500,
    surfaceTint = C.Indigo600,
    error = C.Error,
    onError = androidx.compose.ui.graphics.Color.White,
    errorContainer = C.ErrorLight,
    onErrorContainer = C.Ink900,
    outline = C.Ink300,
    outlineVariant = C.Line,
)

private val DarkColors = darkColorScheme(
    primary = C.Indigo300,
    onPrimary = C.Indigo900,
    primaryContainer = C.Indigo700,
    onPrimaryContainer = C.Indigo50,
    secondary = C.Teal400,
    onSecondary = C.Teal900,
    secondaryContainer = C.Teal700,
    onSecondaryContainer = C.Teal100,
    tertiary = C.Orange400,
    onTertiary = C.Orange700,
    tertiaryContainer = C.Orange700,
    onTertiaryContainer = C.Orange100,
    background = C.Night900,
    onBackground = C.NightText,
    surface = C.Night800,
    onSurface = C.NightText,
    surfaceVariant = C.Night700,
    onSurfaceVariant = C.NightTextDim,
    surfaceTint = C.Indigo300,
    error = C.Error,
    onError = androidx.compose.ui.graphics.Color.White,
    errorContainer = Color(0xFF7F1D1D),
    onErrorContainer = C.ErrorLight,
    outline = C.Night600,
    outlineVariant = C.Night600,
)

/** 圆润形状体系：卡片 24dp、内部 16dp、胶囊全圆。 */
val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp),
)

/** 强调排版：标题更重、行高更紧，数字/标签清晰。 */
val AppTypography = Typography(
    displayLarge = TextStyle(fontWeight = FontWeight.ExtraBold, fontSize = 40.sp, lineHeight = 46.sp),
    displayMedium = TextStyle(fontWeight = FontWeight.ExtraBold, fontSize = 34.sp, lineHeight = 40.sp),
    headlineLarge = TextStyle(fontWeight = FontWeight.Bold, fontSize = 30.sp, lineHeight = 36.sp),
    headlineMedium = TextStyle(fontWeight = FontWeight.Bold, fontSize = 26.sp, lineHeight = 32.sp),
    headlineSmall = TextStyle(fontWeight = FontWeight.Bold, fontSize = 22.sp, lineHeight = 28.sp),
    titleLarge = TextStyle(fontWeight = FontWeight.Bold, fontSize = 20.sp, lineHeight = 26.sp),
    titleMedium = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 16.sp, lineHeight = 22.sp),
    titleSmall = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 20.sp),
    bodyLarge = TextStyle(fontWeight = FontWeight.Normal, fontSize = 16.sp, lineHeight = 24.sp),
    bodyMedium = TextStyle(fontWeight = FontWeight.Normal, fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontWeight = FontWeight.Normal, fontSize = 12.sp, lineHeight = 18.sp),
    labelLarge = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 20.sp),
    labelMedium = TextStyle(fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 16.sp),
    labelSmall = TextStyle(fontWeight = FontWeight.Medium, fontSize = 11.sp, lineHeight = 14.sp),
)

/** 全局主题入口（供各 feature 与 Preview 复用）。 */
@Composable
fun AppTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        shapes = AppShapes,
        typography = AppTypography,
        content = content,
    )
}
