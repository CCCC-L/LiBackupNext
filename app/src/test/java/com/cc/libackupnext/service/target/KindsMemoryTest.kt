package com.cc.libackupnext.service.target

import com.cc.libackupnext.data.BackupGroup
import com.cc.libackupnext.data.BackupTarget
import com.cc.libackupnext.data.prefs.KindsMemoryPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 勾选记忆的纯逻辑测试：不碰 SharedPreferences，用内存实现顶替。 */
class KindsMemoryTest {

    /** 按目标分片，和真实实现同构：写一片不动别的片。 */
    private class FakePrefs : KindsMemoryPrefs {

        val data = mutableMapOf<Int, MutableMap<BackupTarget, Map<String, Set<BackupGroup>>>>()

        override fun read(userId: Int, targets: List<BackupTarget>) = buildMap {
            targets.forEach { target -> data[userId]?.get(target)?.let { putAll(it) } }
        }

        override fun write(userId: Int, target: BackupTarget, values: Map<String, Set<BackupGroup>>) {
            val slice = data.getOrPut(userId) { HashMap() }
            if (values.isEmpty()) slice.remove(target) else slice[target] = values
            if (slice.isEmpty()) data.remove(userId)
        }
    }

    private val all: Set<BackupGroup> = BackupTarget.APP.kinds.toSet()
    private val pkg = "com.test.app"
    private val dir = "/storage/emulated/0/DCIM"
    private val appOnly = listOf(BackupTarget.APP)

    private fun memory(prefs: FakePrefs = FakePrefs()) = PrefsKindsMemory(prefs)

    // ==================== 读 ====================

    @Test
    fun `没记过就是空表`() {
        assertTrue(memory().snapshot(0, appOnly).isEmpty())
    }

    @Test
    fun `记过子集就读回子集`() {
        val memory = memory()
        memory.remember(0, BackupTarget.APP, mapOf(pkg to setOf(BackupGroup.APK)))
        assertEquals(mapOf(pkg to setOf(BackupGroup.APK)), memory.snapshot(0, appOnly))
    }

    @Test
    fun `整批覆盖，不会留下上一次的包名`() {
        val memory = memory()
        memory.remember(0, BackupTarget.APP, mapOf("com.a" to setOf(BackupGroup.APK)))
        memory.remember(0, BackupTarget.APP, mapOf("com.b" to setOf(BackupGroup.DATA)))

        assertEquals(mapOf("com.b" to setOf(BackupGroup.DATA)), memory.snapshot(0, appOnly))
    }

    // ==================== 写 ====================

    @Test
    fun `等于全量就不记`() {
        val prefs = FakePrefs()
        memory(prefs).remember(0, BackupTarget.APP, mapOf(pkg to all))
        assertTrue(prefs.data.isEmpty())
    }

    @Test
    fun `整行没勾也要记，读回来是空集`() {
        val memory = memory()
        memory.remember(0, BackupTarget.APP, mapOf(pkg to emptySet()))

        // 空集不是「没记过」
        assertEquals(mapOf(pkg to emptySet<BackupGroup>()), memory.snapshot(0, appOnly))
    }

    @Test
    fun `同一个包名按用户分开记`() {
        val memory = memory()
        memory.remember(0, BackupTarget.APP, mapOf(pkg to setOf(BackupGroup.APK)))

        assertEquals(mapOf(pkg to setOf(BackupGroup.APK)), memory.snapshot(0, appOnly))
        assertTrue(memory.snapshot(10, appOnly).isEmpty())
    }

    // ==================== 按目标隔离 ====================

    @Test
    fun `文件夹写记忆不影响应用页`() {
        val memory = memory()
        memory.remember(0, BackupTarget.APP, mapOf(pkg to setOf(BackupGroup.APK)))
        // 文件页备份一次，把某个文件夹整行不勾
        memory.remember(0, BackupTarget.DIR, mapOf(dir to emptySet()))

        assertEquals(mapOf(pkg to setOf(BackupGroup.APK)), memory.snapshot(0, appOnly))
        assertEquals(
            mapOf(dir to emptySet<BackupGroup>()),
            memory.snapshot(0, listOf(BackupTarget.DIR))
        )
    }

    @Test
    fun `文件夹勾上就是全量，不记`() {
        val prefs = FakePrefs()
        // 单列目标的全量是 {DIR}，不是应用的三列
        memory(prefs).remember(0, BackupTarget.DIR, mapOf(dir to setOf(BackupGroup.DIR)))
        assertTrue(prefs.data.isEmpty())
    }

    @Test
    fun `一次读多个目标，键不撞就合在一起`() {
        val memory = memory()
        memory.remember(0, BackupTarget.APP, mapOf(pkg to setOf(BackupGroup.APK)))
        memory.remember(0, BackupTarget.WIFI, mapOf("wifi" to emptySet()))

        assertEquals(
            mapOf(pkg to setOf(BackupGroup.APK), "wifi" to emptySet<BackupGroup>()),
            memory.snapshot(0, listOf(BackupTarget.APP, BackupTarget.WIFI))
        )
    }
}
