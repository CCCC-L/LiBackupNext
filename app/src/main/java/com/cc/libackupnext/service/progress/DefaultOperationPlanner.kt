package com.cc.libackupnext.service.progress

import com.cc.libackupnext.data.BackupEntry
import com.cc.libackupnext.data.BackupGroup
import com.cc.libackupnext.data.BackupSnapshot
import com.cc.libackupnext.data.BackupStep
import com.cc.libackupnext.data.BackupStepStatus
import com.cc.libackupnext.data.SnapshotKind
import com.cc.libackupnext.data.kind
import com.cc.libackupnext.data.BackupProgress

/**
 * [OperationPlanner] 的默认实现：全部是纯函数，没有 IO、没有 Android 依赖。
 */
object DefaultOperationPlanner : OperationPlanner {

    /**
     * 进度弹窗的步骤顺序：目录 → apk → obb → 权限 → user → user_de → ssaid → data → 系统数据。
     *
     * SSAID 跟着 user 走，所以排在 user_de 后面、data 前面，不和固定目标混在一起；
     * 固定目标（Wi-Fi / 联系人 / 通话记录 / 短彩信）两种模式都排在最后 —— 它们各自一个快照。
     */
    private val STEP_ORDER = listOf(
        SnapshotKind.DIR,
        SnapshotKind.APK,
        SnapshotKind.OBB,
        SnapshotKind.PERMISSIONS,
        SnapshotKind.USER,
        SnapshotKind.USER_DE,
        SnapshotKind.SSAID,
        SnapshotKind.DATA,
        SnapshotKind.WIFI,
        SnapshotKind.CONTACTS,
        SnapshotKind.CALLS,
        // 短信先于彩信：恢复时彩信的会话要建在短信已经建好的 thread 上
        SnapshotKind.SMS,
        SnapshotKind.MMS
    )

    override fun backupSteps(groups: Set<BackupGroup>): List<BackupStep> =
        STEP_ORDER.filter { kind -> groups.any { it.covers(kind) } }
            .map { BackupStep(it, BackupStepStatus.WAITING) }

    override fun restoreSteps(snapshots: List<BackupSnapshot>): List<BackupStep> {
        val kinds = snapshots.mapNotNull { it.kind() }.toSet()
        val steps = STEP_ORDER.filter { it in kinds }.map { BackupStep(it, BackupStepStatus.WAITING) }
        // 目录恢复完还要重建媒体索引：这一步真实存在，列出来让用户看见
        return if (SnapshotKind.DIR in kinds) {
            steps + BackupStep(SnapshotKind.MEDIA, BackupStepStatus.WAITING)
        } else {
            steps
        }
    }

    override fun applyProgress(
        steps: List<BackupStep>,
        progress: BackupProgress
    ): List<BackupStep> {
        if (progress.stage.isBlank()) return steps
        return steps.map { step ->
            when {
                step.kind.key != progress.stage -> step

                // 已经落地的步骤不能被一条迟到的 running 拽回「进行中」：
                // 帧是 oneway 的，冻结 / 解冻之间会乱序，回退还会把 files / reason 一起抹掉
                step.status != BackupStepStatus.WAITING &&
                        step.status != BackupStepStatus.RUNNING &&
                        statusOf(progress.state, step.status) == BackupStepStatus.RUNNING -> step

                // 进度通道的槽内容：这一条就是该步骤的完整状态，整体替换
                progress.full -> step.copy(
                    status = statusOf(progress.state, step.status),
                    files = progress.files,
                    errors = progress.errors,
                    reason = progress.reason,
                    total = progress.total,
                    current = progress.current
                )

                // 主进程自己合成的字节进度帧只带 total / current：files / reason
                // 在帧里是默认值，直接 copy 会把步骤已有的说明清掉
                progress.state == BackupProgress.STATE_PROGRESS -> step.copy(
                    total = progress.total,
                    current = progress.current
                )

                // 传输帧同理：只动传输相关的两个数，不碰步骤状态
                progress.state == BackupProgress.STATE_TRANSFER -> step.copy(
                    transferred = progress.transferred,
                    transferSpeed = progress.transferSpeed
                )

                else -> step.copy(
                    status = statusOf(progress.state, step.status),
                    files = progress.files,
                    errors = progress.errors,
                    reason = progress.reason
                )
            }
        }
    }

    override fun markFailed(steps: List<BackupStep>): List<BackupStep> = steps.map {
        when {
            // 目录都没恢复成功，谈不上重建索引：标「跳过」而不是「失败」
            it.kind == SnapshotKind.MEDIA && it.status == BackupStepStatus.WAITING ->
                it.copy(status = BackupStepStatus.SKIPPED, reason = "目录恢复失败，未重建索引")

            it.status == BackupStepStatus.WAITING || it.status == BackupStepStatus.RUNNING ->
                it.copy(status = BackupStepStatus.FAILED)

            else -> it
        }
    }

    override fun canOverwrite(installed: Boolean): Boolean = installed

    override fun restoreBlockedReason(
        entry: BackupEntry,
        groups: Set<BackupGroup>,
        installed: Boolean
    ): String? {
        val selected = entry.selectedSnapshots(groups)
        if (selected.isEmpty()) return "请先勾选要恢复的内容"

        // 目录和系统数据（Wi-Fi / 联系人 / 通话记录）都不依赖应用装没装
        if (selected.all {
                it.kind() == SnapshotKind.DIR || it.kind() in SnapshotKind.SYSTEM_KINDS
            }
        ) {
            return null
        }

        val hasApk = selected.any { it.kind() == SnapshotKind.APK }
        val needsApp = selected.any { it.kind() != SnapshotKind.APK }
        return if (needsApp && !hasApk && !installed) "应用未安装，无法恢复数据" else null
    }

    private fun statusOf(state: String, fallback: BackupStepStatus): BackupStepStatus =
        when (state) {
            "running" -> BackupStepStatus.RUNNING
            "done" -> BackupStepStatus.DONE
            "skipped" -> BackupStepStatus.SKIPPED
            else -> fallback
        }
}
