package org.panboost.feature.history

import org.panboost.core.ui.fmtSize

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material3.AssistChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.panboost.core.domain.DownloadHistoryEntry
import org.panboost.core.domain.DownloadHistoryList
import org.panboost.core.ui.design.AppTheme
import org.panboost.core.ui.design.AppTopBar
import org.panboost.core.ui.design.BadgeTone
import org.panboost.core.ui.design.BrandGradient
import org.panboost.core.ui.design.EmptyStateCard
import org.panboost.core.ui.design.GradientHeroCard
import org.panboost.core.ui.design.Metrics
import org.panboost.core.ui.design.SoftCard
import org.panboost.core.ui.design.StatusBadge
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 下载历史屏 —— 卡片式重构。
 *
 * 永久记录（200 条）/ 记录开关 / 清空 / 失败重跑。
 */
@Composable
fun HistoryScreen(
    viewModel: HistoryViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    HistoryScreenContent(
        uiState = uiState,
        onClear = viewModel::clear,
        onToggleEnabled = viewModel::setEnabled,
        onRetry = viewModel::retry,
    )
}

@Composable
internal fun HistoryScreenContent(
    uiState: DownloadHistoryList,
    onClear: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onRetry: (DownloadHistoryEntry) -> Unit,
) {
    Scaffold(
        topBar = {
            AppTopBar(title = "下载历史") {
                TextButton(onClick = onClear) { Text("清空") }
            }
        },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = Metrics.screenPad),
            verticalArrangement = Arrangement.spacedBy(Metrics.gap),
        ) {
            item {
                GradientHeroCard(
                    title = "${uiState.items.size} 条记录",
                    subtitle = "永久保存最近 200 条下载记录",
                    icon = Icons.Filled.History,
                    gradient = BrandGradient.cool,
                )
            }

            item {
                SoftCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column {
                            Text("记录下载历史", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                "关闭不影响下载功能",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = uiState.enabled, onCheckedChange = onToggleEnabled)
                    }
                }
            }

            if (uiState.items.isEmpty()) {
                item {
                    SoftCard {
                        EmptyStateCard(
                            icon = Icons.Filled.History,
                            title = if (uiState.enabled) "暂无下载记录" else "记录已关闭",
                            message = if (uiState.enabled) "完成一次下载后，记录会出现在这里" else "下载不受影响，随时可重新开启记录",
                        )
                    }
                }
            }

            items(uiState.items, key = { "${it.ts}-${it.url}" }) { entry ->
                HistoryCard(entry = entry, onRetry = { onRetry(entry) })
            }
        }
    }
}

@Composable
private fun HistoryCard(entry: DownloadHistoryEntry, onRetry: () -> Unit) {
    val (tone, label) = when (entry.status) {
        "完成" -> BadgeTone.Success to "完成"
        "失败" -> BadgeTone.Error to "失败"
        "已取消" -> BadgeTone.Neutral to "已取消"
        else -> BadgeTone.Info to entry.status
    }
    SoftCard(
        containerColor = when (entry.status) {
            "完成" -> MaterialTheme.colorScheme.surface
            "失败", "已取消" -> MaterialTheme.colorScheme.errorContainer
            else -> MaterialTheme.colorScheme.surface
        },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(entry.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, modifier = Modifier.weight(1f))
            StatusBadge(text = label, tone = tone)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = buildString {
                    append(fmtSize(entry.size))
                    if (entry.speed > 0) {
                        append(" · ")
                        append(fmtSize(entry.speed))
                        append("/s")
                    }
                },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(entry.ts)),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (entry.status in setOf("失败", "已取消")) {
            AssistChip(
                onClick = onRetry,
                shape = RoundedCornerShape(Metrics.pill),
                label = { Text("重跑") },
            )
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun HistoryPreview() {
    AppTheme {
        HistoryScreenContent(
            uiState = DownloadHistoryList(
                items = listOf(
                    DownloadHistoryEntry(
                        System.currentTimeMillis() - 3600_000,
                        "https://dl.quark.cn/x", "电影.mp4",
                        2L * 1024 * 1024 * 1024, "完成", 25 * 1024 * 1024,
                    ),
                    DownloadHistoryEntry(
                        System.currentTimeMillis() - 600_000,
                        "https://dl.quark.cn/y", "文档.zip",
                        15L * 1024 * 1024, "失败", 0,
                    ),
                )
            ),
            onClear = {},
            onToggleEnabled = {},
            onRetry = {},
        )
    }
}
