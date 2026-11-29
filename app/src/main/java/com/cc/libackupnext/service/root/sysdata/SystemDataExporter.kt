package com.cc.libackupnext.service.root.sysdata

import android.content.Context
import com.cc.libackupnext.data.SnapshotKind
import com.cc.libackupnext.util.AppLog
import java.io.File

/**
 * 需要 root 侧导出的数据（Wi-Fi / 联系人 / 通话 / 短彩信 / SSAID）的统一入口。
 *
 * 整机数据只读 ContentProvider 和 WifiManager，不碰数据库文件；SSAID 是例外，
 * 只能直接读 `settings_ssaid.xml`。全程在 root 进程里跑，不需要运行时权限。
 * 具体怎么做由 [SystemDataHandlers] 决定，这里只分派和兜异常。
 */
internal object SystemDataExporter {

    private const val TAG = "SystemDataExporter"

    /**
     * 整机一份的系统数据；SSAID 不在这里（它按应用取，和 user / data 一类）。
     *
     * 真源在 [SnapshotKind.SYSTEM_KINDS]；这里只是转发，保留旧调用方。
     */
    val SYSTEM_KINDS: List<SnapshotKind> = SnapshotKind.SYSTEM_KINDS

    /**
     * 把内容写进 [dir]（整个目录就是快照内容）；失败返回 false。
     *
     * 带大附件的类型（彩信）走这条：附件是独立文件，不经过内存。
     */
    fun exportTo(context: Context, kind: SnapshotKind, dir: File): Boolean = try {
        SystemDataHandlers[kind]?.exportTo(context, dir) ?: false
    } catch (t: Throwable) {
        // 导出失败会被标成「跳过」，属于典型的功能异常，必须留痕
        AppLog.e(TAG, "导出 ${kind.key} 失败（该项会被跳过）", t)
        false
    }

    /**
     * 按应用导出：SSAID 这类只取一个应用的数据。
     *
     * [uid] 是当前用户下这个包的 uid；[userId] 决定读哪个用户的文件。
     * 其他类型忽略这两个参数，走整机版本。
     */
    fun exportTo(
        context: Context,
        kind: SnapshotKind,
        dir: File,
        userId: Int,
        uid: Int?
    ): Boolean = try {
        SystemDataHandlers[kind]?.exportTo(context, dir, userId, uid) ?: false
    } catch (t: Throwable) {
        AppLog.e(TAG, "导出 ${kind.key} 失败（该项会被跳过）", t)
        false
    }

    /** 导出失败时写给用户看的原因（默认「导出失败」，SSAID 有更具体的说法）。 */
    fun failureReason(kind: SnapshotKind): String =
        SystemDataHandlers[kind]?.exportFailedReason ?: "导出失败"

    /** 列表页副标题用的条数；读不到返回 null。 */
    fun count(context: Context, kind: SnapshotKind): Int? = try {
        SystemDataHandlers[kind]?.count(context)
    } catch (t: Throwable) {
        AppLog.w(TAG, "统计 ${kind.key} 失败", t)
        null
    }
}
