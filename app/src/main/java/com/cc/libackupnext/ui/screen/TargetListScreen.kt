package com.cc.libackupnext.ui.screen

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.cc.libackupnext.data.AppBackupSummary
import com.cc.libackupnext.data.AppInfo
import com.cc.libackupnext.data.BackupTarget
import com.cc.libackupnext.data.MediaPath
import com.cc.libackupnext.data.target.TargetSpecs
import com.cc.libackupnext.data.target.TargetViewKind
import com.cc.libackupnext.ui.BottomBarContentSpace
import com.cc.libackupnext.ui.BottomBarHorizontalInset
import com.cc.libackupnext.ui.PageContentPadding
import com.cc.libackupnext.ui.component.AppItemCard
import com.cc.libackupnext.ui.component.AppListContainer
import com.cc.libackupnext.ui.component.isMissing
import com.cc.libackupnext.ui.component.targetViewOf

/**
 * 列表里的一行：属于哪个目标 + 展示数据。
 *
 * 一页可以列多个目标（以后的「其他」页就是 Wi-Fi / 通话记录 / 联系人各一行），
 * 所以目标跟着行走，而不是整页共用一个。
 */
data class TargetRow(val target: BackupTarget, val item: AppInfo)

/**
 * 备份目标列表：应用页 / 文件页 / 其他页共用。
 *
 * 图标、标题、副标题、要不要置灰都由 [com.cc.libackupnext.ui.component.TargetView] 决定，
 * 这里只负责排版、备份数、下拉刷新和点击。
 *
 * @param extraBottomText 第三行下面的小字（应用页按安装/更新/备份时间排序时显示对应时间）
 * @param extraAction 右下角浮着的按钮（文件页的「添加文件夹」），不需要就传 null
 * @param onRefresh 下拉刷新的动作，由调用方给：应用页重拉应用列表，文件页重算目录 + 备份数。
 *   传 null 表示这一页不支持下拉
 * @param isRefreshing 刷新转圈的状态，同样由调用方维护
 * @param subtitleOf 副标题；不传就用目标自己的（包名 / 路径）。「其他」页用它显示条数
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun TargetListScreen(
    rows: List<TargetRow>,
    summaries: Map<String, AppBackupSummary>,
    listState: LazyListState,
    onOpen: ((AppInfo) -> Unit)? = null,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PageContentPadding,
    extraBottomText: (AppInfo) -> String? = { null },
    extraAction: (@Composable () -> Unit)? = null,
    isRefreshing: Boolean = false,
    onRefresh: (() -> Unit)? = null,
    subtitleOf: ((TargetRow) -> String?)? = null,
    /**
     * 文件夹目标：这个目录现在还在不在。
     *
     * 判据要按当前用户算（别的用户的目录只有 root 判得准），所以由调用方注入；
     * 应用和固定目标不看这个。
     */
    exists: (String) -> Boolean = { true },
    /** 是否显示「x个备份」脚注；黑名单页传 false。 */
    showBackupCount: Boolean = true,
    /** 行尾内容；传了就完全接管，不再回退到目标默认的。 */
    trailingOf: ((TargetRow) -> (@Composable () -> Unit)?)? = null,
) {
    Box(modifier = modifier.fillMaxSize()) {
        if (onRefresh == null) {
            ListContent(
                rows, summaries, listState, onOpen, contentPadding, extraBottomText, subtitleOf,
                exists, showBackupCount, trailingOf
            )
        } else {
            // 下拉刷新：手势只作用于列表，刷新时不显示全屏 loading
            val pullState = rememberPullToRefreshState()
            PullToRefreshBox(
                isRefreshing = isRefreshing,
                onRefresh = onRefresh,
                state = pullState,
                modifier = Modifier.fillMaxSize(),
                indicator = {
                    PullToRefreshDefaults.IndicatorBox(
                        state = pullState,
                        isRefreshing = isRefreshing,
                        modifier = Modifier.align(Alignment.TopCenter)
                    ) {
                        // IndicatorBox 空闲时也组合内容（仅靠位移藏到屏外）；而 Expressive 指示器
                        // 首次组合要算 7 个 Morph 插值并常驻两个无限动画，多页预组合会成倍拖慢主线程。
                        if (isRefreshing || pullState.distanceFraction > 0f) {
                            ContainedLoadingIndicator(
                                modifier = Modifier.align(Alignment.Center)
                            )
                        }
                    }
                }
            ) {
                ListContent(
                    rows, summaries, listState, onOpen, contentPadding, extraBottomText, subtitleOf,
                    exists, showBackupCount, trailingOf
                )
            }
        }

        if (extraAction != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(
                        end = BottomBarHorizontalInset,
                        bottom = BottomBarContentSpace
                    )
            ) {
                extraAction()
            }
        }
    }
}

@Composable
private fun ListContent(
    rows: List<TargetRow>,
    summaries: Map<String, AppBackupSummary>,
    listState: LazyListState,
    onOpen: ((AppInfo) -> Unit)?,
    contentPadding: PaddingValues,
    extraBottomText: (AppInfo) -> String?,
    subtitleOf: ((TargetRow) -> String?)?,
    exists: (String) -> Boolean,
    showBackupCount: Boolean,
    trailingOf: ((TargetRow) -> (@Composable () -> Unit)?)?,
) {
    AppListContainer(
        items = rows,
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = contentPadding,
        // 一页可能有多个目标，key 要带上目标，否则不同目标下同名的条目会撞
        key = { _, row -> "${row.target.name}:${row.item.packageName}" }
    ) { _, row, shape ->
        val view = targetViewOf(
            target = row.target,
            app = row.item,
            isMissing = row.target.isMissing(row.item) ||
                    (TargetSpecs.of(row.target).viewKind == TargetViewKind.DIR &&
                            !exists(row.item.packageName)),
            subtitle = subtitleOf?.invoke(row)
        )

        AppItemCard(
            icon = { view.Icon() },
            frozen = view.isFrozen,
            dimmed = view.isMissing,
            tone = view.tone,
            title = view.title,
            subtitle = view.subtitle,
            // 目录的备份列表跨用户共享，查概况要用归一后的身份
            bottomText = if (showBackupCount) {
                "${summaries[MediaPath.backupKey(row.item.packageName)]?.count ?: 0} 个备份"
            } else {
                ""
            },
            extraBottomText = extraBottomText(row.item),
            shape = shape,
            // 传了 trailingOf 就完全由调用方决定行尾
            trailingContent = if (trailingOf != null) trailingOf.invoke(row) else view.trailing(),
            // onOpen 为 null 表示行不可点
            onClick = onOpen?.let { open -> { open(row.item) } }
        )
    }
}
