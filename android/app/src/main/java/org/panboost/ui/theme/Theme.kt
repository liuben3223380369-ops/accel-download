package org.panboost.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import org.panboost.core.ui.design.AppTheme

/**
 * 应用主题入口。
 *
 * 视觉系统（极光配色 / 圆角 / 字体）统一定义在 :core:ui:design，
 * 这里做薄转发，保持 app 层入口稳定。
 */
@Composable
fun PanBoostTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    AppTheme(darkTheme = darkTheme, content = content)
}
