package com.cc.libackupnext.service.progress

import com.cc.libackupnext.data.BackupProgress
import com.cc.libackupnext.service.json.parseJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 进度槽协议：读端解析规则 + 和 Rust 侧的跨语言一致性。
 *
 * `progress_slots_golden.bin` 是 Rust 侧 `export_golden` 导出的真实字节
 * （见 `rustic_bridge/src/progress_slots.rs`）。Kotlin 只按布局解析它——
 * 两端只要有一个字段的偏移或字节序对不上，这个测试就会红。
 */
class ProgressSlotReaderTest {

    private fun region(): ByteBuffer =
        ByteBuffer.allocate(ProgressSlotReader.REGION_SIZE).order(ByteOrder.BIG_ENDIAN)

    /** 版本号是本机字节序（见 [ProgressSlotReader] 类注释），测试里也要这么读写。 */
    private fun versionsOf(buffer: ByteBuffer): ByteBuffer =
        buffer.duplicate().order(ByteOrder.nativeOrder())

    /** 按协议写一格（测试用，生产写端在 Rust）。 */
    private class FakeWriter(private val buffer: ByteBuffer) {
        private val fence = Fence()
        private val versions = buffer.duplicate().order(ByteOrder.nativeOrder())

        fun write(slot: Int, json: String) {
            val at = ProgressSlotReader.slotOffset(slot)
            val body = json.toByteArray(Charsets.UTF_8)
            val current = versions.getInt(at)
            versions.putInt(at, current + 1) // 奇数：写入中
            fence.release()
            buffer.duplicate().apply {
                position(at + 8)
                put(body)
            }
            buffer.putInt(at + 4, body.size) // 长度：大端
            fence.release()
            versions.putInt(at, current + 2) // 偶数：稳定
        }
    }

    private fun golden(): ByteBuffer {
        val bytes = javaClass.getResourceAsStream("/progress_slots_golden.bin")
            ?.use { it.readBytes() }
            ?: error("缺少金标准文件，按 progress_slots.rs 里的 export_golden 重新导出")
        return ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
    }

    @Test
    fun `布局常量和 Rust 侧一致`() {
        assertEquals(32, ProgressSlotReader.SLOT_COUNT)
        assertEquals(320, ProgressSlotReader.SLOT_SIZE)
        assertEquals(8, ProgressSlotReader.HEADER_SIZE)
        assertEquals(312, ProgressSlotReader.BODY_CAP)
        assertEquals(10248, ProgressSlotReader.REGION_SIZE)
        assertEquals(8, ProgressSlotReader.slotOffset(0))
        assertEquals(8 + 31 * 320, ProgressSlotReader.slotOffset(31))
    }

    /**
     * 槽位是写端内部的事（读端按正文里的 `stage` 认人），但清单来自 `SnapshotKind`：
     * 加新的备份类型只需要改枚举，不用改 Rust。这条测一下清单里确实带上了现有全部类型。
     */
    @Test
    fun `stage 清单覆盖全部快照类型`() {
        val stages = com.cc.libackupnext.data.SnapshotKind.entries.map { it.key }
        assertTrue("清单不能超过槽数，否则后面的类型会没有进度", stages.size <= ProgressSlotReader.SLOT_COUNT)
        assertEquals(stages.size, stages.distinct().size)
        assertTrue(stages.containsAll(listOf("apk", "user", "ssaid", "data", "media")))
    }

    /** 跨语言：Rust 写出来的字节，Kotlin 必须原样解析成同一条状态。 */
    @Test
    fun `能解析 Rust 导出的金标准区`() {
        val reader = ProgressSlotReader(golden())

        val bodies = reader.readChanged()
        // apk=0 / data=4 / ssaid=6（下标由 SnapshotKind 的声明顺序决定，golden 和 Rust 一致）
        assertEquals(listOf(0, 4, 6), bodies.map { it.slot })
        // 每次写净增 2（奇数写入中 / 偶数稳定）：apk 和 data 写过两次（状态 + 字节进度）
        assertEquals(listOf(4, 4, 2), bodies.map { it.version })

        val apk = bodies[0].json.parseJson<BackupProgress>()
        assertEquals("apk", apk.stage)
        assertEquals("running", apk.state)
        assertEquals(8388608L, apk.total)
        assertEquals(1048576L, apk.current)

        val data = bodies[1].json.parseJson<BackupProgress>()
        assertEquals("data", data.stage)
        assertEquals(1234L, data.files)
        assertEquals(3L, data.errors)

        // 中文原因必须原样出来（UTF-8 编解码任一端写错都会在这里露出来）
        val ssaid = bodies[2].json.parseJson<BackupProgress>()
        assertEquals("ssaid", ssaid.stage)
        assertEquals("skipped", ssaid.state)
        assertEquals("系统尚未给应用分配SSAID", ssaid.reason)

        // 没变化就不该再报一遍
        assertTrue(reader.readChanged().isEmpty())
        // 但全量读仍然拿得到（界面重新打开时用）
        assertEquals(3, reader.readAll().size)
    }

    @Test
    fun `写进来的状态能读到，且只报一次变化`() {
        val buffer = region()
        val reader = ProgressSlotReader(buffer)
        FakeWriter(buffer).write(3, """{"stage":"data","state":"running","total":10,"current":4}""")

        val first = reader.readChanged()
        assertEquals(1, first.size)
        assertEquals(3, first[0].slot)
        assertEquals("data", first[0].json.parseJson<BackupProgress>().stage)

        assertTrue("第二次读不该重复报", reader.readChanged().isEmpty())
    }

    @Test
    fun `写端正在写（奇数版本）时不读，写完再读`() {
        val buffer = region()
        val reader = ProgressSlotReader(buffer)
        val at = ProgressSlotReader.slotOffset(2)
        val versions = versionsOf(buffer)
        FakeWriter(buffer).write(2, """{"stage":"user","state":"running"}""")

        // 模拟「写端已经把版本改成奇数，正文还没写完」
        versions.putInt(at, versions.getInt(at) + 1)
        assertTrue("奇数版本必须跳过", reader.readChanged().isEmpty())

        // 写端收尾（补回偶数）
        versions.putInt(at, versions.getInt(at) + 1)
        assertEquals("user", reader.readChanged().single().json.parseJson<BackupProgress>().stage)
    }

    @Test
    fun `没写过的槽和长度非法的槽都不返回`() {
        val buffer = region()
        val reader = ProgressSlotReader(buffer)

        // 空区：版本 0、长度 0
        assertTrue(reader.readAll().isEmpty())

        // 长度超过正文上限：宁可丢弃，也不解析半条 JSON
        val at = ProgressSlotReader.slotOffset(4)
        versionsOf(buffer).putInt(at, 2)
        buffer.putInt(at + 4, ProgressSlotReader.BODY_CAP + 1)
        assertTrue(reader.readAll().isEmpty())
    }
}
