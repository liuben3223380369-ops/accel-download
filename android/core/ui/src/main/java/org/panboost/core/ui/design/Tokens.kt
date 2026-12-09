package org.panboost.core.ui.design

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * 极光（Aurora）设计 token —— 全应用唯一的色值 / 渐变 / 圆角 / 间距来源。
 *
 * 主色为靛蓝紫（Indigo → Violet），辅助色青绿（Teal），强调色暖橙（Orange）。
 * 相比旧的单一蓝 #1D6FE8，这套色板有完整的明暗色阶与语义分层，
 * 配合 [org.panboost.core.ui.design.AppShapes] 的大圆角形成精致卡片式视觉。
 */
object AuroraPalette {
    // 品牌：靛蓝 → 紫
    val Indigo900 = Color(0xFF1E1B4B)
    val Indigo800 = Color(0xFF312E81)
    val Indigo700 = Color(0xFF4338CA)
    val Indigo600 = Color(0xFF4F46E5)
    val Indigo500 = Color(0xFF6366F1)
    val Indigo400 = Color(0xFF818CF8)
    val Indigo300 = Color(0xFFA5B0FF)
    val Indigo100 = Color(0xFFE0E7FF)
    val Indigo50 = Color(0xFFEEF2FF)

    // 辅助：青绿
    val Teal900 = Color(0xFF083344)
    val Teal700 = Color(0xFF0F766E)
    val Teal600 = Color(0xFF0E7C86)
    val Teal400 = Color(0xFF22D3EE)
    val Teal200 = Color(0xFFA5F3FC)
    val Teal100 = Color(0xFFCFFAFE)

    // 强调：暖橙
    val Orange700 = Color(0xFFC2410C)
    val Orange500 = Color(0xFFF97316)
    val Orange400 = Color(0xFFFDBA74)
    val Orange100 = Color(0xFFFFEDD5)

    // 中性浅色
    val Ink900 = Color(0xFF1A1B2E)
    val Ink700 = Color(0xFF3A3D57)
    val Ink500 = Color(0xFF5C5F77)
    val Ink300 = Color(0xFF8E91A8)
    val Paper = Color(0xFFF5F6FB)
    val Surface = Color(0xFFFFFFFF)
    val SurfaceVariant = Color(0xFFEDEFF7)
    val Line = Color(0xFFE4E6F0)

    // 中性深色
    val Night900 = Color(0xFF0D0F1C)
    val Night800 = Color(0xFF161A2E)
    val Night700 = Color(0xFF222741)
    val Night600 = Color(0xFF2E3352)
    val NightText = Color(0xFFE9EBF7)
    val NightTextDim = Color(0xFFA6A9C2)

    // 语义
    val Success = Color(0xFF059669)
    val SuccessLight = Color(0xFFD1FAE5)
    val Warning = Color(0xFFD97706)
    val WarningLight = Color(0xFFFEF3C7)
    val Error = Color(0xFFDC2626)
    val ErrorLight = Color(0xFFFEE2E2)
}

/** 品牌渐变（用于 Hero 卡片与主按钮，纯色不可表达时用）。 */
object BrandGradient {
    val primary = listOf(AuroraPalette.Indigo600, AuroraPalette.Indigo500, Color(0xFF8B5CF6))
    val cool = listOf(AuroraPalette.Indigo500, AuroraPalette.Teal400)
    val warm = listOf(AuroraPalette.Orange500, Color(0xFFEF4444))
    val success = listOf(AuroraPalette.Success, Color(0xFF10B981))
}

/** 统一的圆角与间距尺度（卡片式布局的节奏来源）。 */
object Metrics {
    val card = 24.dp
    val cardInner = 16.dp
    val tile = 20.dp
    val pill = 999.dp
    val screenPad = 16.dp
    val gap = 12.dp
    val gapSmall = 8.dp
}
