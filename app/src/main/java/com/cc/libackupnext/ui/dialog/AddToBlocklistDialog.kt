package com.cc.libackupnext.ui.dialog

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.cc.libackupnext.data.AppInfo
import com.cc.libackupnext.ui.component.AppDialog
import com.cc.libackupnext.ui.di.LocalBlocklist

/**
 * 「加入黑名单」的确认弹窗，批量页多选和应用信息页共用。
 *
 * @param onConfirmed 写盘之后调用，后续动作（清勾选 / 返回）由调用方决定
 */
@Composable
fun AddToBlocklistDialog(
    apps: List<AppInfo>,
    onDismiss: () -> Unit,
    onConfirmed: () -> Unit,
) {
    val blocklist = LocalBlocklist.current
    AppDialog(
        title = "加入黑名单？",
        onDismiss = onDismiss,
        confirmText = "加入",
        onConfirm = {
            // 一次写盘
            blocklist.add(apps.map { it.packageName })
            onConfirmed()
        }
    ) {
        // 单个说名字，多个说数量
        Text(
            if (apps.size == 1) {
                "「${apps.first().name}」将不再显示，也不再参与备份。"
            } else {
                "${apps.size} 个应用将不再显示，也不再参与备份。"
            }
        )
    }
}
