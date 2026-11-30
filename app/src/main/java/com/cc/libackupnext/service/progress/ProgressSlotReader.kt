package com.cc.libackupnext.service.progress

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 进度共享内存的读端：主进程每 60ms 读一次，见 [ProgressChannel]。
 *
 * 布局和 `rustic_bridge/src/progress_slots.rs` 严格一致：
 *
 * ```text
 * 区起点 +0      u32 slotCount      // 大端（实际格数由 SnapshotKind 数量决定）
 * 区起点 +4      u32 reserved       // 大端
 * 区起点 +8      slot[0]
 * 每个槽 SLOT_SIZE = 320：
 *   +0   u32 version   // 奇数 = 正在写，偶数 = 稳定；**本机字节序**
 *   +4   u32 len       // 正文字节数，0 表示这格还没用过；大端
 *   +8   u8  body[len] // 一条 BackupProgress JSON
 * ```
 *
 * version 是本机字节序：它是 Rust 侧的 `AtomicU32`，原子读写不做字节序转换。
 * 同一台设备两个进程的本机字节序必然相同，所以这里只要求「用同一种序读」，
 * 不能用大端去读它（会得到 0x02000000 这种数）。
 *
 * 读的时候不锁、不问写端：先读版本 → 读正文 → 再读版本，两次不一致就丢弃等下一轮。
 * 所以**丢一次读没有代价**，下一轮还在那里；这也是它比「增量事件 + 环形缓冲」省心的原因。
 *
 * 调用方每秒读若干次即可（60ms 一次已经足够流畅），成本是 16 个 int 的比较。
 */
class ProgressSlotReader(buffer: ByteBuffer) {

    /** 自己复制一份：不改调用方的 position，并强制大端（协议固定大端）。 */
    private val buffer: ByteBuffer = buffer.duplicate().order(ByteOrder.BIG_ENDIAN)

    /** 读版本号用的视图：版本是本机字节序（Rust 侧是原子变量，见类注释）。 */
    private val versionsView: ByteBuffer = buffer.duplicate().order(ByteOrder.nativeOrder())

    /** 上一次读到的版本号，用来判断「变没变」。0 表示还没读过。 */
    private val versions = IntArray(SLOT_COUNT)

    private val fence = Fence()

    /** 只返回自上次读取后变过的槽。稳态下（没有进度）返回空列表。 */
    fun readChanged(): List<SlotBody> = read(onlyChanged = true)

    /** 全量读一遍：界面刚打开 / 从后台回来时用，一次拿到所有槽的当前状态。 */
    fun readAll(): List<SlotBody> = read(onlyChanged = false)

    private fun read(onlyChanged: Boolean): List<SlotBody> {
        val out = ArrayList<SlotBody>(4)
        val slice = buffer.duplicate()
        for (slot in 0 until SLOT_COUNT) {
            val at = slotOffset(slot)
            // 屏障：@Volatile 读在 ART 上是 acquire，防止下面的槽读取被提到版本判断之前
            fence.acquire()
            val version = versionsView.getInt(at)
            if (version and 1 == 1) continue                      // 写端正在改这一格
            if (onlyChanged && version == versions[slot]) continue // 没变过
            val len = buffer.getInt(at + 4)
            if (len <= 0 || len > BODY_CAP) continue               // 还没用过 / 长度非法
            val body = ByteArray(len)
            slice.position(at + 8)
            slice.get(body)
            if (versionsView.getInt(at) != version) continue        // 期间被改过，下轮再来
            versions[slot] = version
            out.add(SlotBody(slot, version, String(body, Charsets.UTF_8)))
        }
        return out
    }

    companion object {
        const val SLOT_COUNT = 32
        const val SLOT_SIZE = 320
        const val HEADER_SIZE = 8
        const val BODY_CAP = SLOT_SIZE - 8

        /** 整块区的字节数（8 + 32 * 320）。两边代码都按这个大小申请内存。 */
        const val REGION_SIZE = HEADER_SIZE + SLOT_COUNT * SLOT_SIZE

        fun slotOffset(slot: Int): Int = HEADER_SIZE + slot * SLOT_SIZE
    }
}

/** 一格的状态。[json] 是一条 [com.cc.libackupnext.data.BackupProgress]。 */
data class SlotBody(val slot: Int, val version: Int, val json: String)

/**
 * 极简内存屏障。
 *
 * minSdk 31 上没有 `VarHandle`（API 33 起才有），`sun.misc.Unsafe` 是隐藏 API；
 * `@Volatile` 字段的读 / 写在 ART 上分别带 acquire / release 语义，用它最确定。
 *
 * 这里不靠它传值，只用它的顺序保证：写端把正文和长度都写完再 `release()`，
 * 读端先 `acquire()` 再读，就不会看到「长度是新的、正文还是旧的」。
 */
internal class Fence {

    @Volatile
    private var token = 0

    /** acquire：之后的普通读取不会被重排到这行之前。返回值没有意义。 */
    fun acquire(): Int = token

    /** release：之前的普通写入对随后看到新 token 的读者可见。 */
    fun release() {
        token++
    }
}
