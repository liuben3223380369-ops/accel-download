package org.panboost.feature.accounts

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.ManageAccounts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.panboost.core.domain.AccountEntry
import org.panboost.core.domain.PanCatalog
import org.panboost.core.ui.design.AppTheme
import org.panboost.core.ui.design.AppTopBar
import org.panboost.core.ui.design.BadgeTone
import org.panboost.core.ui.design.BrandGradient
import org.panboost.core.ui.design.GradientHeroCard
import org.panboost.core.ui.design.IconBadge
import org.panboost.core.ui.design.Metrics
import org.panboost.core.ui.design.SoftCard
import org.panboost.core.ui.design.StatusBadge

/**
 * 账号管理屏 —— 卡片式重构。
 *
 * 18 网盘宫格卡片：已登录徽标 / 未验证徽标；点卡片去登录；
 * 卡片上「粘贴 / 删除」操作（手动 Cookie 兜底）。
 */
@Composable
fun AccountsScreen(
    onLoginPan: (String) -> Unit,
    onOpenLogs: () -> Unit = {},
    viewModel: AccountsViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(uiState.snackbar) {
        uiState.snackbar?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.onIntent(AccountsIntent.SnackbarShown)
        }
    }
    AccountsScreenContent(
        uiState = uiState,
        onIntent = viewModel::onIntent,
        onLoginPan = onLoginPan,
        onOpenLogs = onOpenLogs,
        snackbarHostState = snackbarHostState,
    )
}

@Composable
internal fun AccountsScreenContent(
    uiState: AccountsUiState,
    onIntent: (AccountsIntent) -> Unit,
    onLoginPan: (String) -> Unit,
    onOpenLogs: () -> Unit = {},
    snackbarHostState: SnackbarHostState,
) {
    Scaffold(
        topBar = {
            AppTopBar(title = "账号") {
                TextButton(onClick = onOpenLogs) { Text("日志") }
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = Metrics.screenPad),
        ) {
            GradientHeroCard(
                title = "已验证 ${uiState.verifiedCount} 个网盘",
                subtitle = "点卡片登录 · 粘贴 Cookie 为登录页打不开时的兜底方式",
                icon = Icons.Filled.ManageAccounts,
                gradient = BrandGradient.primary,
            )
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                horizontalArrangement = Arrangement.spacedBy(Metrics.gap),
                verticalArrangement = Arrangement.spacedBy(Metrics.gap),
                modifier = Modifier.padding(top = Metrics.gap),
            ) {
                items(uiState.entries, key = { it.pan.key }) { entry ->
                    AccountCard(
                        entry = entry,
                        verifyOk = uiState.verifyResults[entry.pan.key],
                        implemented = entry.pan.key in uiState.implementedPans,
                        onClick = { onLoginPan(entry.pan.key) },
                        onRemove = { onIntent(AccountsIntent.Remove(entry.pan.key)) },
                        onPaste = { onIntent(AccountsIntent.OpenPasteDialog(entry.pan.key)) },
                    )
                }
            }
        }
    }

    if (uiState.pasteDialogFor != null) {
        val panName = PanCatalog.byKey(uiState.pasteDialogFor!!)?.name.orEmpty()
        AlertDialog(
            onDismissRequest = { onIntent(AccountsIntent.ClosePasteDialog) },
            title = { Text("粘贴 Cookie（$panName）", fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = uiState.pasteValue,
                    onValueChange = { onIntent(AccountsIntent.PasteValueChanged(it)) },
                    label = { Text("浏览器登录后复制的完整 Cookie 串") },
                    minLines = 3,
                    maxLines = 6,
                    shape = RoundedCornerShape(Metrics.tile),
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
                    onClick = { onIntent(AccountsIntent.SavePaste) },
                    enabled = uiState.pasteValue.isNotBlank(),
                    shape = RoundedCornerShape(Metrics.tile),
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { onIntent(AccountsIntent.ClosePasteDialog) }) {
                    Text("取消")
                }
            },
        )
    }
}

@Composable
private fun AccountCard(
    entry: AccountEntry,
    onClick: () -> Unit,
    onRemove: () -> Unit,
    onPaste: () -> Unit,
    verifyOk: Boolean? = null,
    implemented: Boolean = true,
) {
    SoftCard(
        onClick = onClick,
        containerColor = if (entry.verified && verifyOk != false) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surface
        },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconBadge(
                icon = Icons.Filled.Cloud,
                size = 40,
                tint = if (entry.verified && verifyOk != false) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                container = if (entry.verified && verifyOk != false) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surfaceVariant,
            )
            Column(modifier = Modifier.weight(1f).padding(start = 10.dp)) {
                Text(entry.pan.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, maxLines = 1)
            }
        }
        StatusBadge(
            // v0.6：键齐全≠登录有效——实测结果直接反映到徽标
            // v0.10：未实现浏览的网盘如实标注「未接入浏览」
            text = when {
                !implemented -> "未接入浏览"
                entry.verified && verifyOk == false -> "实测无效"
                entry.verified && verifyOk == true -> "已登录·实测✓"
                entry.verified -> "已登录"
                entry.hasCookie -> "未验证"
                else -> "未登录"
            },
            tone = when {
                !implemented -> BadgeTone.Neutral
                entry.verified && verifyOk == false -> BadgeTone.Error
                entry.verified -> BadgeTone.Success
                entry.hasCookie -> BadgeTone.Warning
                else -> BadgeTone.Neutral
            },
        )
        Row(horizontalArrangement = Arrangement.spacedBy(Metrics.gapSmall)) {
            AssistChip(
                onClick = onPaste,
                shape = RoundedCornerShape(Metrics.pill),
                label = { Text("粘贴", style = MaterialTheme.typography.labelSmall) },
            )
            if (entry.hasCookie) {
                AssistChip(
                    onClick = onRemove,
                    shape = RoundedCornerShape(Metrics.pill),
                    label = { Text("删除", style = MaterialTheme.typography.labelSmall) },
                )
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun AccountsScreenPreview() {
    AppTheme {
        AccountsScreenContent(
            uiState = AccountsUiState(
                entries = PanCatalog.all.take(6).mapIndexed { i, pan ->
                    AccountEntry(pan, hasCookie = i < 3, verified = i < 2)
                }
            ),
            onIntent = {},
            onLoginPan = {},
            snackbarHostState = remember { SnackbarHostState() },
        )
    }
}
