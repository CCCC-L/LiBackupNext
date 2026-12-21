package com.cc.libackupnext.service.root.sysdata

import android.content.Context
import com.cc.libackupnext.data.SnapshotKind
import java.io.File

/**
 * 把 [SystemDataExporter] 导出的内容写回系统。
 *
 * 大部分走 provider / WifiManager；SSAID 直接改 `settings_ssaid.xml`（改完要重启）。
 * 恢复是**合并**不是覆盖，同一份备份重复恢复不会翻倍。分派逻辑在 [SystemDataHandlers]。
 *
 * 异常原样抛给调用方（`RusticServer`）统一记日志，这里不重复记栈。
 */
internal object SystemDataRestorer {

    /** 从快照目录恢复（彩信要从里面读附件文件）。 */
    fun restoreFrom(context: Context, kind: SnapshotKind, dir: File): RestoreResult =
        SystemDataHandlers[kind]?.restoreFrom(context, dir) ?: RestoreResult(0, 0)

    /**
     * 按应用恢复：SSAID 要把值写回对应 uid 的条目。
     *
     * 其他类型忽略这两个参数，走整机版本。
     */
    fun restoreFrom(
        context: Context,
        kind: SnapshotKind,
        dir: File,
        userId: Int,
        uid: Int?
    ): RestoreResult =
        SystemDataHandlers[kind]?.restoreFrom(context, dir, userId, uid)
            ?: RestoreResult(0, 0)
}
