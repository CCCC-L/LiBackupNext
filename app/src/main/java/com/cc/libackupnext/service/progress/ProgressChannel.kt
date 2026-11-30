package com.cc.libackupnext.service.progress

import android.os.SharedMemory
import com.cc.libackupnext.data.BackupProgress
import com.cc.libackupnext.service.json.parseJson
import com.cc.libackupnext.util.AppLog
import kotlinx.coroutines.delay
import java.nio.ByteBuffer

/**
 * 备份 / 恢复的进度通道（主进程侧）。
 *
 * 主进程建一块很小的共享内存（[ProgressSlotReader.REGION_SIZE] 字节，按 stage 分槽），
 * 自己映射一份用于读，再把 [SharedMemory] 随 AIDL 交给 `:root` 让 Rust 写同一块物理页。
 *
 * 这样进度**不走 IPC**：`root` 那边写内存，这边每 [POLL_INTERVAL_MS] 读一次版本号，
 * 变了的槽才解析。读一次是 16 个 int 的比较，比一次 binder 调用便宜三个数量级。
 *
 * 和「增量事件 + 环形缓冲」的差别在语义：槽里永远是**当前真相**，所以
 * 主进程被系统冻结多久都不影响正确性 —— 解冻后读到的就是最新状态，
 * 不存在「丢帧」「乱序」「补发」这些事。
 */
internal class ProgressChannel private constructor(
    private val memory: SharedMemory,
    /**
     * 原始映射。**必须留着强引用**：`MappedByteBuffer` 被 GC 时会 `munmap`，
     * 而 `reader` 里只是它的 duplicate，不保证撑得住这块映射。
     */
    private val mapping: ByteBuffer,
    private val reader: ProgressSlotReader,
) {

    /** 交给 `:root` 的那块内存（AIDL 参数用）。 */
    val shared: SharedMemory get() = memory

    /** 一直读到协程被取消：每轮把变化的槽喂给 [onProgress]。 */
    suspend fun pump(onProgress: (BackupProgress) -> Unit) {
        while (true) {
            // 单帧出错不能拖死整条通道：否则这一笔剩下的进度全都收不到
            runCatching { drain(onProgress) }
                .onFailure { AppLog.w(TAG, "读取进度失败（忽略这一轮）", it) }
            delay(POLL_INTERVAL_MS)
        }
    }

    /** 读一轮变过的槽。 */
    fun drain(onProgress: (BackupProgress) -> Unit) {
        deliver(reader.readChanged(), onProgress)
    }

    /**
     * 收尾补读：**全量**读一遍，把每一格的最终状态都送出去。
     *
     * 和 [drain] 的差别是它不看「变没变」。这一下是安全的：root 侧摘掉进度端之后
     * 才回包（摘的时候会等正在写的那一帧写完），所以拿到回包时不可能还有人写；
     * 而「整条完整状态重放一遍」本身幂等，能把中途任何一次漏送都补回来 ——
     * 轮询时机没赶上、版本簿记错过、上层某次回调抛异常，都在这里兜住。
     */
    fun drainAll(onProgress: (BackupProgress) -> Unit) {
        deliver(reader.readAll(), onProgress)
    }

    /** 每条槽内容是**该步骤的完整状态**，所以置上 `full`：读端整体替换，不做字段合并。 */
    private fun deliver(bodies: List<SlotBody>, onProgress: (BackupProgress) -> Unit) {
        for (body in bodies) {
            val parsed = runCatching { body.json.parseJson<BackupProgress>() }.getOrNull()
                ?: continue
            runCatching { onProgress(parsed.copy(full = true)) }
                .onFailure { AppLog.w(TAG, "投递进度失败（跳过这一条）", it) }
        }
    }

    /**
     * 所有已知 stage 的当前状态（`stage -> state`），用来判断「哪些步骤已经做完」。
     *
     * 只在 root 服务意外死掉、需要补做时用：槽是主进程建的内存，root 死了内容还在，
     * 所以能准确知道断在哪一步。
     */
    fun stageStates(): Map<String, String> =
        reader.readAll().mapNotNull { body ->
            runCatching { body.json.parseJson<BackupProgress>() }.getOrNull()
                ?.let { it.stage to it.state }
        }.toMap()

    fun close() {
        runCatching { memory.close() }
    }

    companion object {
        private const val TAG = "ProgressChannel"

        /** 60ms 一轮：界面上看不出延迟，读内存的代价可以忽略。 */
        const val POLL_INTERVAL_MS = 60L

        /**
         * 开一块进度区。
         *
         * 失败返回 null，调用方按「这次没有实时进度」继续跑 —— 进度是附加信息，
         * 不该让备份 / 恢复失败。
         */
        fun open(): ProgressChannel? {
            val memory = runCatching {
                SharedMemory.create(
                    "libackup-progress-${System.nanoTime()}",
                    ProgressSlotReader.REGION_SIZE
                )
            }.getOrNull()
            if (memory == null) {
                AppLog.w(TAG, "创建进度区失败，这次没有实时进度")
                return null
            }

            val buffer = runCatching { memory.mapReadOnly() }.getOrNull()
            if (buffer == null) {
                runCatching { memory.close() }
                AppLog.w(TAG, "映射进度区失败，这次没有实时进度")
                return null
            }
            return ProgressChannel(memory, buffer, ProgressSlotReader(buffer))
        }
    }
}
