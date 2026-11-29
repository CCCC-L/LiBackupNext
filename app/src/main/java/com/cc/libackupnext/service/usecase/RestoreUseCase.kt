package com.cc.libackupnext.service.usecase

import com.cc.libackupnext.data.AppInfo
import com.cc.libackupnext.data.BackupEntry
import com.cc.libackupnext.data.BackupGroup
import com.cc.libackupnext.data.BackupProgress
import com.cc.libackupnext.data.BackupSnapshot
import com.cc.libackupnext.data.BackupTarget
import com.cc.libackupnext.data.SnapshotKind
import com.cc.libackupnext.data.kind
import com.cc.libackupnext.data.prefs.RestorePrefs
import com.cc.libackupnext.service.gateway.DeviceGateway
import com.cc.libackupnext.service.gateway.RepoWriter
import com.cc.libackupnext.service.media.MediaRescanner
import com.cc.libackupnext.service.progress.OperationPlanner
import com.cc.libackupnext.service.target.BackupTargets
import com.cc.libackupnext.util.AppLog

/**
 * 恢复的业务编排：判断能不能恢复、停掉应用、再交给仓库执行。
 *
 * 和 [RepoWriter.restoreSnapshots] 的分工：
 * - `restoreSnapshots` 只负责把「恢复这几条快照」的命令送下去；
 * - 这里负责**前置判断和运行环境**：勾选是否有效、应用没装时能不能恢复、
 *   恢复前要不要先杀掉应用进程、恢复完文件夹要不要重建媒体索引。
 *
 * 前置判断本身委托给 [OperationPlanner.restoreBlockedReason]（纯逻辑，可单测），
 * 这里只负责在正确时机调用它，并把结果翻译成 `Result.failure`。
 */
interface RestoreUseCase {

    /** 这次真正要恢复的快照（已按设置剔除 SSAID）；进度列表和请求都用它，过滤只有这一处。 */
    fun plannedSnapshots(entry: BackupEntry, groups: Set<BackupGroup>): List<BackupSnapshot>

    /**
     * 恢复一行里勾选的快照。
     *
     * @param installed 应用当前是否已安装（未安装且没勾 apk 时无法恢复数据）
     * @return 成功时返回**是否需要重启**：写了 SSAID 就是 true，重启后才生效
     */
    suspend fun restore(
        app: AppInfo,
        entry: BackupEntry,
        groups: Set<BackupGroup>,
        installed: Boolean,
        onProgress: (BackupProgress) -> Unit = {}
    ): Result<Boolean>
}

/**
 * [RestoreUseCase] 的默认实现。
 *
 * 依赖五个接口：执行（[RepoWriter]）、判断（[OperationPlanner]）、停应用（[DeviceGateway]）、
 * 备份目标（[BackupTargets]）、媒体索引（[MediaRescanner]）。全是抽象，
 * 所以这层可以用假实现 + 真的 planner 直接测。
 */
internal class DefaultRestoreUseCase(
    private val writer: RepoWriter,
    private val planner: OperationPlanner,
    private val device: DeviceGateway,
    private val targets: BackupTargets,
    private val media: MediaRescanner,
    private val prefs: RestorePrefs,
) : RestoreUseCase {

    /**
     * 设置里没开「恢复应用设备标识」时要剔掉的样子。
     */
    private val excludedKinds: Set<SnapshotKind>
        get() = if (prefs.restoreSsaid) emptySet() else SSAID_KINDS

    override fun plannedSnapshots(
        entry: BackupEntry,
        groups: Set<BackupGroup>
    ): List<BackupSnapshot> =
        entry.selectedSnapshots(groups).filterNot { it.kind() in excludedKinds }

    override suspend fun restore(
        app: AppInfo,
        entry: BackupEntry,
        groups: Set<BackupGroup>,
        installed: Boolean,
        onProgress: (BackupProgress) -> Unit
    ): Result<Boolean> {
        planner.restoreBlockedReason(entry, groups, installed)?.let {
            return Result.failure(IllegalStateException(it))
        }

        // SSAID 要改系统文件、还得重启，只在用户明确打开开关时才写。
        // 剔除之后请求里没有它，root 侧自然就不会碰 settings_ssaid.xml
        val toRestore = plannedSnapshots(entry, groups)
        // 剔完之后还剩 SSAID，才说明这次真的写了系统文件
        val needsReboot = toRestore.any { it.kind() == SnapshotKind.SSAID }

        // 恢复前先停掉应用：一边写一边被覆盖会拿到半新半旧的数据
        // （目录 / 系统数据不是应用，没有进程可停）
        if (BackupTarget.of(app) == BackupTarget.APP) {
            device.stop(app.packageName, app.userId)
        }

        val result = writer.restoreSnapshots(app, toRestore, onProgress)

        // 快照声明的大小和实际恢复出来的文件数是两条独立证据：
        // 声明 0 说明备份本身是空的，声明正常但目录里没文件说明恢复没写进去
        AppLog.i(
            TAG,
            "恢复 ${app.packageName}：快照 ${toRestore.size} 条，" +
                    "声明大小 ${toRestore.sumOf { it.size }} 字节"
        )

        // 目录恢复成功后它又回到磁盘上了，顺手加回备份目标：否则这一行会一直是
        // 「已移除 / 只剩备份」的划线状态，用户还得手动用 + 号再加一次。
        if (result.isSuccess && BackupTarget.of(app) == BackupTarget.DIR) {
            targets.addDir(app.packageName)
            // 重建索引是额外的扫描动作（设置里默认关闭），加回备份目标不受它影响
            if (prefs.rescanMediaAfterRestore) {
                rescanMedia(app, onProgress)
            }
        }

        return result.map { needsReboot }
    }

    /**
     * 重建媒体索引：目录恢复走的是物理路径 `/data/media/…`，MediaProvider 不知道这些文件存在，
     * 失败不影响恢复结果：文件已经在磁盘上了，索引只决定「看不看得见」。
     */
    private suspend fun rescanMedia(app: AppInfo, onProgress: (BackupProgress) -> Unit) {
        val stage = SnapshotKind.MEDIA.key
        onProgress(BackupProgress(stage = stage, state = "running"))

        val result = runCatching {
            media.rescan(app.packageName) { processed, total ->
                onProgress(
                    BackupProgress(
                        stage = stage,
                        state = BackupProgress.STATE_PROGRESS,
                        total = total.toLong(),
                        current = processed.toLong()
                    )
                )
            }
        }.onFailure { AppLog.w(TAG, "媒体索引更新失败：${app.packageName}", it) }
            .getOrNull()

        onProgress(
            BackupProgress(
                stage = stage,
                // 扫描本身失败时标「跳过」而不是「完成」：文件在磁盘上，
                // 但索引没建好，说「完成」是在骗人
                state = if (result == null) "skipped" else "done",
                reason = result?.text ?: "相册索引更新失败"
            )
        )
    }

    private companion object {
        const val TAG = "RestoreUseCase"

        /** 设置里没开「恢复SSAID」时要剔掉的样子。 */
        val SSAID_KINDS = setOf(SnapshotKind.SSAID)
    }
}
