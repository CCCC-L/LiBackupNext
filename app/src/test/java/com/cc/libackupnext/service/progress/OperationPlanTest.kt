package com.cc.libackupnext.service.progress

import com.cc.libackupnext.data.BackupEntry
import com.cc.libackupnext.data.BackupGroup
import com.cc.libackupnext.data.BackupSnapshot
import com.cc.libackupnext.data.BackupStepStatus
import com.cc.libackupnext.data.SnapshotKind
import com.cc.libackupnext.data.BackupProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 进度模型的纯函数测试：不起 Android、不碰仓库、不绑 root 服务。 */
class OperationPlanTest {

    // ==================== 造数据 ====================

    private fun snap(kind: SnapshotKind) = BackupSnapshot(
        id = "${kind.key}-id",
        label = "com.test:${kind.key}",
        tags = "测试|1.0.0|0|100",
        time = 100
    )

    private fun entry(vararg kinds: SnapshotKind) =
        BackupEntry(title = "测试", time = 100, snapshots = kinds.map { snap(it) })

    private fun progress(stage: String, state: String) =
        BackupProgress(stage = stage, state = state, files = 3, reason = "r")

    // ==================== 备份步骤 ====================

    @Test
    fun `备份步骤只包含勾选的分组，且按固定顺序排列`() {
        val steps = DefaultOperationPlanner.backupSteps(setOf(BackupGroup.DATA, BackupGroup.APK))

        // APK 分组展开成 apk / obb / permissions，加 data；顺序固定
        assertEquals(
            listOf(
                SnapshotKind.APK,
                SnapshotKind.OBB,
                SnapshotKind.PERMISSIONS,
                SnapshotKind.DATA
            ),
            steps.map { it.kind }
        )
        assertTrue(steps.all { it.status == BackupStepStatus.WAITING })
    }

    /**
     * 全选（apk + user + data）必须七步齐全。
     *
     * 少一行就等于告诉用户「这一步没备份」——曾经因为步骤表被截断，SSAID 和 data 两行
     * 从来没出现过，而实际上两样都备份成功了。
     */
    @Test
    fun `全选备份时展开成七步，SSAID 排在 data 之前`() {
        val steps = DefaultOperationPlanner.backupSteps(
            setOf(BackupGroup.APK, BackupGroup.USER, BackupGroup.DATA)
        )

        assertEquals(
            listOf(
                SnapshotKind.APK,
                SnapshotKind.OBB,
                SnapshotKind.PERMISSIONS,
                SnapshotKind.USER,
                SnapshotKind.USER_DE,
                SnapshotKind.SSAID,
                SnapshotKind.DATA
            ),
            steps.map { it.kind }
        )
    }

    @Test
    fun `系统数据排在应用内容之后`() {
        val steps = DefaultOperationPlanner.backupSteps(
            setOf(BackupGroup.WIFI, BackupGroup.APK, BackupGroup.SMS, BackupGroup.MMS)
        )
        val kinds = steps.map { it.kind }

        assertTrue(
            "Wi-Fi 必须排在 apk 之后",
            kinds.indexOf(SnapshotKind.WIFI) > kinds.indexOf(SnapshotKind.APK)
        )
        assertTrue("短信必须先于彩信", kinds.indexOf(SnapshotKind.SMS) < kinds.indexOf(SnapshotKind.MMS))
    }

    @Test
    fun `没有勾选任何分组时步骤为空`() {
        assertTrue(DefaultOperationPlanner.backupSteps(emptySet()).isEmpty())
    }

    // ==================== 恢复步骤 ====================

    @Test
    fun `恢复步骤只列出这条备份里真实存在的快照`() {
        val entry = entry(SnapshotKind.APK, SnapshotKind.USER)
        // 勾了 data，但这条备份里没有 data 快照
        val steps = DefaultOperationPlanner.restoreSteps(
            entry.selectedSnapshots(setOf(BackupGroup.APK, BackupGroup.USER, BackupGroup.DATA))
        )

        assertEquals(listOf(SnapshotKind.APK, SnapshotKind.USER), steps.map { it.kind })
    }

    // ==================== 进度合并 ====================

    @Test
    fun `进度事件只更新匹配的那一步`() {
        val steps = DefaultOperationPlanner.backupSteps(setOf(BackupGroup.APK))
        val running = DefaultOperationPlanner.applyProgress(steps, progress("apk", "running"))

        val apk = running.first { it.kind == SnapshotKind.APK }
        assertEquals(BackupStepStatus.RUNNING, apk.status)
        assertEquals(3, apk.files)

        // 其它步骤不受影响
        assertTrue(
            running.filter { it.kind != SnapshotKind.APK }
                .all { it.status == BackupStepStatus.WAITING }
        )
    }

    @Test
    fun `空 stage 的进度事件不改任何步骤`() {
        val steps = DefaultOperationPlanner.backupSteps(setOf(BackupGroup.APK))
        assertEquals(steps, DefaultOperationPlanner.applyProgress(steps, progress("", "done")))
    }

    @Test
    fun `未知 state 保留原来的状态，不倒退`() {
        val steps = DefaultOperationPlanner.backupSteps(setOf(BackupGroup.APK))
        val running = DefaultOperationPlanner.applyProgress(steps, progress("apk", "running"))
        val unknown = DefaultOperationPlanner.applyProgress(running, progress("apk", "whatever"))

        assertEquals(
            BackupStepStatus.RUNNING,
            unknown.first { it.kind == SnapshotKind.APK }.status
        )
    }

    /**
     * 已经落地的步骤不能被迟到的 running 拽回「进行中」。
     *
     * 解冻后积压的 oneway 帧可能晚于收口动作到达：那一步已经写了「完成」，
     * 再被一条 running 覆盖就会永久停在转圈上，而且 files / reason 也一起没了。
     */
    @Test
    fun `迟到的 running 帧不能把已完成的步骤拽回进行中`() {
        val steps = DefaultOperationPlanner.backupSteps(setOf(BackupGroup.APK))
        val done = DefaultOperationPlanner.applyProgress(
            steps,
            BackupProgress(stage = "apk", state = "done", files = 9, reason = "说明")
        )

        val late = DefaultOperationPlanner.applyProgress(done, progress("apk", "running"))

        val apk = late.first { it.kind == SnapshotKind.APK }
        assertEquals(BackupStepStatus.DONE, apk.status)
        assertEquals(9L, apk.files)
        assertEquals("说明", apk.reason)
    }

    /**
     * 传输帧只带过网字节和速度：不改步骤状态，也不能碰 total / current（源字节），否则百分比乱跳。
     */
    @Test
    fun `传输帧只更新过网字节，不动步骤状态和源字节进度`() {
        val stage = SnapshotKind.DATA.key
        var steps = DefaultOperationPlanner.backupSteps(setOf(BackupGroup.DATA))
        steps = DefaultOperationPlanner.applyProgress(steps, progress(stage, "running"))
        steps = DefaultOperationPlanner.applyProgress(
            steps,
            BackupProgress(stage = stage, state = BackupProgress.STATE_PROGRESS, total = 1000, current = 400)
        )
        steps = DefaultOperationPlanner.applyProgress(
            steps,
            BackupProgress(
                stage = stage,
                state = BackupProgress.STATE_TRANSFER,
                transferred = 300,
                transferSpeed = 5_000_000
            )
        )

        val data = steps.single { it.kind == SnapshotKind.DATA }
        assertEquals(BackupStepStatus.RUNNING, data.status)
        assertEquals(1000L, data.total)
        assertEquals(400L, data.current)
        assertEquals(300L, data.transferred)
        assertEquals(5_000_000L, data.transferSpeed)
    }

    // ==================== 失败标记 ====================

    @Test
    fun `失败只标记未完成的步骤，已完成的保持原样`() {
        var steps = DefaultOperationPlanner.backupSteps(setOf(BackupGroup.APK, BackupGroup.DATA))
        steps = DefaultOperationPlanner.applyProgress(steps, progress("apk", "done"))
        steps = DefaultOperationPlanner.applyProgress(steps, progress("obb", "running"))

        val failed = DefaultOperationPlanner.markFailed(steps)

        assertEquals(BackupStepStatus.DONE, failed.first { it.kind == SnapshotKind.APK }.status)
        assertEquals(BackupStepStatus.FAILED, failed.first { it.kind == SnapshotKind.OBB }.status)
        assertEquals(
            BackupStepStatus.FAILED,
            failed.first { it.kind == SnapshotKind.PERMISSIONS }.status
        )
    }

    /**
     * 进度通道的一条消息 = 该步骤的**完整状态**（槽内容），必须整体替换。
     *
     * 这一条取代了以前的「成功收口」：收口是猜，槽是真值。
     */
    @Test
    fun `完整状态帧整体替换步骤，包括字节进度`() {
        var steps = DefaultOperationPlanner.backupSteps(setOf(BackupGroup.APK, BackupGroup.DATA))
        steps = DefaultOperationPlanner.applyProgress(
            steps,
            BackupProgress(
                stage = SnapshotKind.DATA.key,
                state = "running",
                files = 5,
                reason = "说明",
                total = 1000,
                current = 400,
                full = true
            )
        )

        val data = steps.first { it.kind == SnapshotKind.DATA }
        assertEquals(BackupStepStatus.RUNNING, data.status)
        assertEquals(5L, data.files)
        assertEquals("说明", data.reason)
        assertEquals(1000L, data.total)
        assertEquals(400L, data.current)

        // 下一条是「完成」：状态和文件数都要跟着变，字节进度保留（槽里本来就带着）
        val done = DefaultOperationPlanner.applyProgress(
            steps,
            BackupProgress(
                stage = SnapshotKind.DATA.key,
                state = "done",
                files = 12,
                errors = 2,
                total = 1000,
                current = 1000,
                full = true
            )
        ).first { it.kind == SnapshotKind.DATA }

        assertEquals(BackupStepStatus.DONE, done.status)
        assertEquals(12L, done.files)
        assertEquals(2L, done.errors)
        assertEquals(1000L, done.current)
    }

    // ==================== 恢复前置判断 ====================
    @Test
    fun `没勾选任何内容时不允许恢复`() {
        val reason = DefaultOperationPlanner.restoreBlockedReason(entry(SnapshotKind.APK), emptySet(), true)
        assertNotNull(reason)
    }

    @Test
    fun `只恢复目录时不要求应用已安装`() {
        val reason = DefaultOperationPlanner.restoreBlockedReason(
            entry(SnapshotKind.DIR),
            setOf(BackupGroup.DIR),
            installed = false
        )
        assertNull(reason)
    }

    @Test
    fun `只恢复系统数据时不要求应用已安装`() {
        val reason = DefaultOperationPlanner.restoreBlockedReason(
            entry(SnapshotKind.WIFI),
            setOf(BackupGroup.WIFI),
            installed = false
        )
        assertNull(reason)
    }

    @Test
    fun `只勾了 apk 且应用未安装时可以恢复`() {
        val reason = DefaultOperationPlanner.restoreBlockedReason(
            entry(SnapshotKind.APK),
            setOf(BackupGroup.APK),
            installed = false
        )
        assertNull(reason)
    }

    @Test
    fun `要恢复应用数据但没勾 apk 且未安装时拒绝`() {
        val reason = DefaultOperationPlanner.restoreBlockedReason(
            entry(SnapshotKind.USER),
            setOf(BackupGroup.USER),
            installed = false
        )
        assertEquals("应用未安装，无法恢复数据", reason)
    }

    @Test
    fun `要恢复应用数据且应用已安装时放行`() {
        val reason = DefaultOperationPlanner.restoreBlockedReason(
            entry(SnapshotKind.USER),
            setOf(BackupGroup.USER),
            installed = true
        )
        assertNull(reason)
    }

    // ==================== 覆盖 ====================

    @Test
    fun `应用没装时不允许覆盖备份`() {
        assertTrue(DefaultOperationPlanner.canOverwrite(installed = true))
        assertTrue(!DefaultOperationPlanner.canOverwrite(installed = false))
    }

    // ==================== 读取失败数 ====================

    /**
     * root 侧会把「这一步有几个文件读不出来」放进进度帧。它必须一路传到步骤上，
     * 否则弹窗只能说「完成」——而实际上快照里少了一部分文件。
     */
    @Test
    fun `进度里的读取失败数要落到对应步骤上`() {
        val steps = DefaultOperationPlanner.backupSteps(setOf(BackupGroup.DATA))
        val updated = DefaultOperationPlanner.applyProgress(
            steps,
            BackupProgress(stage = SnapshotKind.DATA.key, state = "done", files = 120, errors = 3)
        )

        val data = updated.single { it.kind == SnapshotKind.DATA }
        assertEquals(BackupStepStatus.DONE, data.status)
        assertEquals(120L, data.files)
        assertEquals(3L, data.errors)
    }

    @Test
    fun `没有读取失败时步骤上就是 0`() {
        val steps = DefaultOperationPlanner.backupSteps(setOf(BackupGroup.DATA))
        val updated = DefaultOperationPlanner.applyProgress(
            steps,
            BackupProgress(stage = SnapshotKind.DATA.key, state = "done", files = 120)
        )

        assertEquals(0L, updated.single { it.kind == SnapshotKind.DATA }.errors)
    }
}
