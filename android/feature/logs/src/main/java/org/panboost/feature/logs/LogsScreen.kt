package org.panboost.feature.logs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Article
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.panboost.core.logging.AppLog
import org.panboost.core.ui.design.AppTopBar
import org.panboost.core.ui.design.BadgeTone
import org.panboost.core.ui.design.Metrics
import org.panboost.core.ui.design.SoftCard
import org.panboost.core.ui.design.StatusBadge
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 日志屏 —— 卡片式重构。
 *
 * 环形缓冲 500 条实时滚动（自动跟底）；ERROR 红 / WARN 橙 / INFO 常色。
 */
@Composable
fun LogsScreen(
    viewModel: LogsViewModel = hiltViewModel(),
) {
    val entries by viewModel.entries.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(entries.size) {
        if (entries.isNotEmpty()) listState.animateScrollToItem(entries.size - 1)
    }
    Scaffold(
        topBar = {
            // v0.7：分享（发微信/邮件）+ 存 TXT（落到系统下载目录）
            // 双通道。Android 10+ MediaStore 免权限；9- 需存储权限。
            val legacyPermission = androidx.activity.compose.rememberLauncherForActivityResult(
                androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
            ) { granted ->
                if (granted) {
                    val path = viewModel.exportToTxtFile()
                    android.widget.Toast.makeText(
                        context,
                        path?.let { "已保存：$it" } ?: "保存失败——请改用「分享」导出",
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                } else {
                    android.widget.Toast.makeText(
                        context,
                        "未授予存储权限——请改用「分享」导出",
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                }
            }
            AppTopBar(title = "运行日志（${entries.size}）") {
                TextButton(
                    onClick = {
                        if (android.os.Build.VERSION.SDK_INT >= 29) {
                            val path = viewModel.exportToTxtFile()
                            android.widget.Toast.makeText(
                                context,
                                path?.let { "已保存：$it" } ?: "保存失败——请改用「分享」导出",
                                android.widget.Toast.LENGTH_LONG,
                            ).show()
                        } else {
                            legacyPermission.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        }
                    },
                ) { Text("存TXT") }
                TextButton(
                    onClick = {
                        val text = viewModel.exportLogs()
                        val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(
                                android.content.Intent.EXTRA_SUBJECT,
                                "盘加速运行日志",
                            )
                            putExtra(android.content.Intent.EXTRA_TEXT, text)
                        }
                        runCatching {
                            context.startActivity(
                                android.content.Intent.createChooser(send, "导出运行日志"),
                            )
                        }
                    },
                ) { Text("分享") }
            }
        },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            SoftCard(modifier = Modifier.padding(horizontal = Metrics.screenPad, vertical = Metrics.gap)) {
                Text(
                    "「分享」发到微信/邮件；「存TXT」直接落到系统下载目录（Android 10+ 免权限）。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(Metrics.gapSmall),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    horizontal = Metrics.screenPad,
                    vertical = Metrics.gapSmall,
                ),
            ) {
                items(entries) { e -> LogRow(e) }
            }
        }
    }
}

@Composable
private fun LogRow(e: AppLog.Entry) {
    val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(e.time))
    val tone: BadgeTone
    val textColor: androidx.compose.ui.graphics.Color
    when (e.level) {
        "ERROR" -> { tone = BadgeTone.Error; textColor = MaterialTheme.colorScheme.error }
        "WARN" -> { tone = BadgeTone.Warning; textColor = org.panboost.core.ui.design.AuroraPalette.Warning }
        else -> { tone = BadgeTone.Neutral; textColor = MaterialTheme.colorScheme.onSurface }
    }
    SoftCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Metrics.gapSmall),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        ) {
            Text(time, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            StatusBadge(text = e.level, tone = tone)
            Text(e.tag, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
        }
        Text(
            e.msg,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            color = textColor,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
