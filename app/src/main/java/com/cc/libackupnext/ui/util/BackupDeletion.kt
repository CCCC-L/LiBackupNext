package com.cc.libackupnext.ui.util

import android.content.Context
import com.cc.libackupnext.service.gateway.RepoWriter
import com.cc.libackupnext.util.AppLog
import com.cc.libackupnext.util.KeepAwake

/**
 * 删除某个包的全部备份，附带常亮和结果提示。
 *
 * 只管执行；删完怎么刷新列表交给调用方，两个页面的刷新时机不一样。
 *
 * @return 删掉的条数；null 表示失败，原因已经 toast 过
 */
suspend fun deleteAllBackupsWithFeedback(
    writer: RepoWriter,
    context: Context,
    packageName: String,
): Int? {
    KeepAwake.acquire(context)
    return try {
        writer.deleteAll(packageName)
            .onFailure {
                AppLog.e("删除", "删除失败", it)
                AppLog.toastOnMain("删除失败：${it.message ?: "未知错误"}")
            }
            .getOrNull()
            ?.also { count ->
                AppLog.toastOnMain(
                    if (count == 0) "没有可删除的备份" else "删除成功"
                )
            }
    } finally {
        KeepAwake.release()
    }
}
