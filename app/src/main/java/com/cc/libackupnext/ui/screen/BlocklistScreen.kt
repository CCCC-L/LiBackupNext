package com.cc.libackupnext.ui.screen

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.cc.libackupnext.data.AppBackupSummary
import com.cc.libackupnext.data.AppInfo
import com.cc.libackupnext.data.matchesQuery
import com.cc.libackupnext.data.BackupTarget
import com.cc.libackupnext.ui.AppTopBar
import com.cc.libackupnext.ui.component.AppDialog
import com.cc.libackupnext.ui.component.ConfirmActionDialog
import com.cc.libackupnext.ui.di.LocalRepoWriter
import com.cc.libackupnext.ui.dialog.BackupHelpDialog
import com.cc.libackupnext.ui.util.deleteAllBackupsWithFeedback
import kotlinx.coroutines.launch

/**
 * 黑名单管理页。
 *
 * 这里是唯一能看到被排除应用的地方，所以除了「移出」还允许删备份 ——
 * 那是它们仅剩的可操作入口。
 *
 * @param onBackupsDeleted 备份删完后通知上层刷新
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun BlocklistScreen(
    apps: List<AppInfo>,
    summaries: Map<String, AppBackupSummary>,
    onRemove: (AppInfo) -> Unit,
    onClear: () -> Unit,
    onBackupsDeleted: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val pageBackground = MaterialTheme.colorScheme.surfaceContainer
    val searchBarBackground = MaterialTheme.colorScheme.surfaceContainerHighest
    val listState = rememberLazyListState()
    val writer = LocalRepoWriter.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // 局部搜索：用 ViewModel 的全局状态会把应用页一起过滤掉
    var searchOpen by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var showHelp by remember { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }
    /** 行尾菜单展开的行（包名）。 */
    var menuFor by remember { mutableStateOf<String?>(null) }
    /** 待确认删除备份的应用。 */
    var pendingDelete by remember { mutableStateOf<AppInfo?>(null) }

    val query = searchQuery.trim()
    val visible = remember(apps, query) {
        if (query.isEmpty()) {
            apps
        } else {
            apps.filter { it.matchesQuery(query) }
        }
    }

    fun hasBackup(app: AppInfo): Boolean =
        (summaries[app.packageName]?.count ?: 0) > 0

    fun deleteBackups(app: AppInfo) {
        scope.launch {
            val count = deleteAllBackupsWithFeedback(
                writer = writer,
                context = context,
                packageName = app.packageName,
            )
            if (count != null) onBackupsDeleted()
        }
    }

    Scaffold(
        modifier = modifier,
        containerColor = pageBackground,
        topBar = {
            AppTopBar(
                // 不传 ViewModel：搜索和菜单都由这一页自己接管
                viewModel = null,
                title = "黑名单",
                pageBackground = pageBackground,
                searchBarBackground = searchBarBackground,
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                showUserButton = false,
                showSortMenu = false,
                // 中间按钮在这里不是排序，是帮助
                showMiddleButton = true,
                middleIcon = Icons.AutoMirrored.Outlined.HelpOutline,
                onMiddleClick = { showHelp = true },
                moreMenuContent = { onDismiss ->
                    DropdownMenuItem(
                        text = { Text("清空黑名单列表") },
                        enabled = apps.isNotEmpty(),
                        onClick = {
                            onDismiss()
                            showClearConfirm = true
                        }
                    )
                },
                searchOpen = searchOpen,
                searchQueryText = searchQuery,
                onToggleSearch = {
                    searchOpen = !searchOpen
                    if (!searchOpen) searchQuery = ""
                },
                onSearchQueryChange = { searchQuery = it },
            )
        }
    ) { padding ->
        if (visible.isEmpty()) {
            EmptyBlocklist(
                hasQuery = query.isNotEmpty(),
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
            )
        } else {
            TargetListScreen(
                rows = visible.map { TargetRow(BackupTarget.APP, it) },
                summaries = summaries,
                listState = listState,
                // 行不可点：这一页只做移出和删备份
                onOpen = null,
                modifier = Modifier.padding(padding),
                showBackupCount = false,
                // 兜底条目标题就是包名，副标题别再写一遍
                subtitleOf = { row ->
                    if (row.item.onlyInBackup) "未安装" else null
                },
                trailingOf = { row ->
                    val packageName = row.item.packageName
                    {
                        Box {
                            IconButton(onClick = { menuFor = packageName }) {
                                Icon(
                                    Icons.Default.MoreVert,
                                    contentDescription = "更多",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            DropdownMenu(
                                expanded = menuFor == packageName,
                                onDismissRequest = { menuFor = null },
                                shape = MaterialTheme.shapes.large,
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                            ) {
                                DropdownMenuItem(
                                    text = { Text("移出黑名单") },
                                    onClick = {
                                        menuFor = null
                                        onRemove(row.item)
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("删除备份") },
                                    enabled = hasBackup(row.item),
                                    onClick = {
                                        menuFor = null
                                        pendingDelete = row.item
                                    }
                                )
                            }
                        }
                    }
                }
            )
        }
    }

    if (showClearConfirm) {
        AppDialog(
            title = "清空黑名单？",
            onDismiss = { showClearConfirm = false },
            confirmText = "清空",
            destructive = true,
            onConfirm = {
                showClearConfirm = false
                onClear()
            }
        ) {
            Text("${apps.size} 个应用将重新出现在应用列表中。")
        }
    }

    pendingDelete?.let { app ->
        ConfirmActionDialog(
            title = "删除全部备份",
            message = "确定要删除「${app.name}」的全部备份吗？此操作不可撤销。",
            onDismiss = { pendingDelete = null },
            onConfirm = {
                pendingDelete = null
                deleteBackups(app)
            }
        )
    }

    if (showHelp) {
        BackupHelpDialog(
            lines = listOf(
                "加入黑名单的应用不再显示在应用列表、新建备份和管理备份中。",
                "它们也不会参与任何备份。",
                "已经存在的备份仍保留在仓库里，可以在这里单独删除。",
            ),
            onDismiss = { showHelp = false }
        )
    }
}

@Composable
private fun EmptyBlocklist(hasQuery: Boolean, modifier: Modifier = Modifier) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Text(
            text = if (hasQuery) "没有匹配的应用" else "还没有加入黑名单的应用",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
