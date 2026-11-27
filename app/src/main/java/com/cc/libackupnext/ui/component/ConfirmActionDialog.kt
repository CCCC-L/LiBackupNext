package com.cc.libackupnext.ui.component

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable

/**
 * 破坏性操作的二次确认。标题和正文由调用方给，这里只负责外壳。
 */
@Composable
fun ConfirmActionDialog(
    title: String,
    message: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AppDialog(
        title = title,
        onDismiss = onDismiss,
        confirmText = "确定",
        onConfirm = onConfirm,
        destructive = true
    ) {
        Text(message)
    }
}
