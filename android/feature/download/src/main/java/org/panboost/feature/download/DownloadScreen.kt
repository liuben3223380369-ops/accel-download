package org.panboost.feature.download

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
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.panboost.core.domain.DownloadStatus
import org.panboost.core.domain.DownloadTask
import org.panboost.core.ui.design.AppTheme
import org.panboost.core.ui.design.BadgeTone
import org.panboost.core.ui.design.BrandGradient
import org.panboost.core.ui.design.GradientHeroCard
import org.panboost.core.ui.design.Metrics
import org.panboost.core.ui.design.SectionTitle
import org.panboost.core.ui.design.SoftCard
import org.panboost.core.ui.design.StatusBadge

/**
 * 下载屏 —— 纯函数渲染 UiState → Compose。
 *
 * 卡片式重构：渐变 Hero 头部 + 独立输入卡片 + 精致任务卡（状态徽章 / 圆角进度）。
 * 业务逻辑全部经 Intent 交 ViewModel，UI 无业务分支。
 */
@Composable
fun DownloadScreen(
    viewModel: DownloadViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    DownloadScreenContent(uiState = uiState, onIntent = viewModel::onIntent)
}

@Composable
internal fun DownloadScreenContent(
    uiState: DownloadUiState,
    onIntent: (DownloadIntent) -> Unit,
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = Metrics.screenPad),
        verticalArrangement = Arrangement.spacedBy(Metrics.gap),
    ) {
        item {
            GradientHeroCard(
                title = "下载中心",
                subtitle = if (uiState.activeCount > 0) {
                    "进行中 ${uiState.activeCount} 个任务 · 快速连点不会重复排队"
                } else {
                    "多线程分块加速 · 断点续传 · 内容校验"
                },
                icon = Icons.Filled.Download,
                gradient = BrandGradient.primary,
            )
        }

        item {
            SoftCard {
                SectionTitle(title = "新建下载", icon = Icons.Filled.Link)
                OutlinedTextField(
                    value = uiState.urlInput,
                    onValueChange = { onIntent(DownloadIntent.UrlChanged(it)) },
                    label = { Text("粘贴下载直链（URL）") },
                    placeholder = { Text("https://…", style = MaterialTheme.typography.bodySmall) },
                    singleLine = true,
                    shape = RoundedCornerShape(Metrics.tile),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(Metrics.gapSmall),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    ThreadsOptions.forEach { opt ->
                        FilterChip(
                            selected = uiState.threadsChoice == opt,
                            onClick = { onIntent(DownloadIntent.ThreadsChanged(opt)) },
                            label = { Text(opt, style = MaterialTheme.typography.labelSmall) },
                        )
                    }
                }
                // v0.15：两项高级开关——对所有下载入口生效（含网盘文件列表）
                Row(
                    horizontalArrangement = Arrangement.spacedBy(Metrics.gapSmall),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    FilterChip(
                        selected = uiState.rampMode,
                        onClick = { onIntent(DownloadIntent.RampChanged(!uiState.rampMode)) },
                        label = { Text("渐进加速", style = MaterialTheme.typography.labelSmall) },
                    )
                    FilterChip(
                        selected = uiState.ignoreCap,
                        onClick = { onIntent(DownloadIntent.IgnoreCapChanged(!uiState.ignoreCap)) },
                        label = { Text("突破限速保护", style = MaterialTheme.typography.labelSmall) },
                    )
                }
                Text(
                    text = "线程选择对所有下载生效 · 渐进加速=从少量连接逐步加到目标(撞限流自动恢复) · " +
                        "突破保护=无视网盘并发上限(可能导致 503，风险自负)",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = { onIntent(DownloadIntent.StartUrlDownload) },
                    enabled = uiState.urlInput.startsWith("http"),
                    shape = RoundedCornerShape(Metrics.tile),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("开始下载（${uiState.threadsChoice} 线程）", fontWeight = FontWeight.SemiBold)
                }
                OutlinedButton(
                    onClick = { onIntent(DownloadIntent.StartMockDownload) },
                    shape = RoundedCornerShape(Metrics.tile),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        if (uiState.activeCount > 0) {
                            "模拟下载 5MB（${uiState.activeCount} 个进行中）"
                        } else {
                            "模拟下载 5MB"
                        }
                    )
                }
            }
        }

        item {
            if (uiState.hasTasks) {
                SectionTitle(title = "任务列表", icon = Icons.Filled.Speed)
            }
        }

        items(uiState.tasks, key = { it.id }) { task ->
            TaskCard(
                task = task,
                onCancel = { onIntent(DownloadIntent.Cancel(task.id)) },
                onRetry = { onIntent(DownloadIntent.Retry(task.id)) },
            )
        }

        if (!uiState.hasTasks) {
            item {
                SoftCard {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("暂无下载任务", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "在上面粘贴直链，或从「分享 / 网盘」页添加任务",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TaskCard(
    task: DownloadTask,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
) {
    val (tone, label) = when (task.status) {
        DownloadStatus.SUCCEEDED -> BadgeTone.Success to "已完成"
        DownloadStatus.FAILED -> BadgeTone.Error to "失败"
        DownloadStatus.CANCELLED -> BadgeTone.Neutral to "已取消"
        DownloadStatus.RUNNING -> BadgeTone.Info to "下载中"
        DownloadStatus.QUEUED -> BadgeTone.Warning to "排队中"
    }
    SoftCard(
        containerColor = when (task.status) {
            DownloadStatus.SUCCEEDED -> MaterialTheme.colorScheme.primaryContainer
            DownloadStatus.FAILED, DownloadStatus.CANCELLED -> MaterialTheme.colorScheme.errorContainer
            else -> MaterialTheme.colorScheme.surface
        },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Metrics.gapSmall),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(task.fileName, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1)
                Text(
                    statusLine(task),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            StatusBadge(text = label, tone = tone)
        }
        when (task.status) {
            DownloadStatus.QUEUED, DownloadStatus.RUNNING ->
                OutlinedButton(onClick = onCancel, shape = RoundedCornerShape(Metrics.pill)) { Text("取消") }
            DownloadStatus.FAILED, DownloadStatus.CANCELLED ->
                OutlinedButton(onClick = onRetry, shape = RoundedCornerShape(Metrics.pill)) { Text("重试") }
            DownloadStatus.SUCCEEDED ->
                StatusBadge(text = "完成 · ${fmt(task.totalBytes)}", tone = BadgeTone.Success)
        }
        if (task.status == DownloadStatus.RUNNING
            || (task.status == DownloadStatus.SUCCEEDED && task.totalBytes > 0)
        ) {
            LinearProgressIndicator(
                progress = { task.progress.coerceIn(0f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Metrics.pill)),
            )
        }
    }
}

private fun statusLine(task: DownloadTask): String = when (task.status) {
    DownloadStatus.QUEUED -> "排队中"
    DownloadStatus.RUNNING ->
        "${fmt(task.downloadedBytes)} / ${fmt(task.totalBytes)} · ${fmt(task.speedBps)}/s"
    DownloadStatus.SUCCEEDED -> "完成 · ${fmt(task.totalBytes)}"
    DownloadStatus.FAILED -> "失败"
    DownloadStatus.CANCELLED -> "已取消"
}

private fun fmt(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> "%.1fMB".format(bytes / 1024f / 1024f)
    bytes >= 1024 -> "%dKB".format(bytes / 1024)
    else -> "${bytes}B"
}

@Preview(showBackground = true)
@Composable
private fun DownloadScreenPreview() {
    AppTheme {
        DownloadScreenContent(
            uiState = DownloadUiState(
                tasks = listOf(
                    DownloadTask(
                        id = "1",
                        url = "mock://a.bin",
                        fileName = "电影合集.mp4",
                        mimeType = "application/octet-stream",
                        totalBytes = 5L * 1024 * 1024,
                        downloadedBytes = 2 * 1024 * 1024,
                        status = DownloadStatus.RUNNING,
                        progress = 0.4f,
                    ),
                    DownloadTask(
                        id = "2",
                        url = "mock://b.bin",
                        fileName = "资料归档.zip",
                        mimeType = "application/octet-stream",
                        totalBytes = 5L * 1024 * 1024,
                        downloadedBytes = 5L * 1024 * 1024,
                        status = DownloadStatus.SUCCEEDED,
                        progress = 1f,
                    ),
                )
            ),
            onIntent = {},
        )
    }
}

internal val ThreadsOptions = listOf(
    "auto", "8", "16", "64", "128", "256", "512", "1024",
)
