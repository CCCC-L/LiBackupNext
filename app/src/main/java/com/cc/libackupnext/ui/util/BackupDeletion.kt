package com.cc.libackupnext.ui.util

import android.content.Context
import com.cc.libackupnext.service.gateway.DeletionResult
import com.cc.libackupnext.service.gateway.RepoWriter
import com.cc.libackupnext.util.AppLog
import com.cc.libackupnext.util.KeepAwake

/**
 * 删除某个包的全部备份，附带常亮和结果提示。
 * 锁定的备份会被保留，提示里必须说明，否则用户以为删失败了。
 * 删完怎么刷新列表交给调用方。
 *
 * @return null 表示失败，原因已经 toast 过
 */
suspend fun deleteAllBackupsWithFeedback(
    writer: RepoWriter,
    context: Context,
    packageName: String,
): DeletionResult? {
    KeepAwake.acquire(context)
    return try {
        writer.deleteAll(packageName)
            .onFailure {
                AppLog.e("删除", "删除失败", it)
                AppLog.toastOnMain("删除失败：${it.message ?: "未知错误"}")
            }
            .getOrNull()
            ?.also { result ->
                AppLog.toastOnMain(
                    when {
                        result.keptLocked > 0 && result.deleted > 0 ->
                            "已删除，${result.keptLocked} 条已锁定的备份保留"

                        result.keptLocked > 0 -> "备份已全部锁定，未删除"
                        result.deleted == 0 -> "没有可删除的备份"
                        else -> "删除成功"
                    }
                )
            }
    } finally {
        KeepAwake.release()
    }
}
