package com.cc.libackupnext.service.root

import android.content.ContextWrapper
import com.cc.libackupnext.data.json.BackupOptions
import com.cc.libackupnext.data.json.RestoreOwner
import com.cc.libackupnext.data.json.RestoreTreeItem
import com.cc.libackupnext.service.json.parseJson
import com.cc.libackupnext.service.json.toJsonText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 内部存储卷根（`/data/media/<n>`）平铺备份与恢复的纯规则测试：
 * DIR 请求构造（asPath / label / 顶层排除）、协议 JSON 字段名。
 */
class VolumeRootRulesTest {

    private fun builder(): RusticRequestBuilder {
        // JVM 单测 classpath 没有隐藏类 IAppOpsService，AppState 构造器的 lazy 委托会链接它；
        // DIR 分支不触碰 appState，这里跳过构造器分配实例。
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe")
        field.isAccessible = true
        val unsafe = field.get(null)
        val appState = unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, AppState::class.java) as AppState
        return RusticRequestBuilder(ContextWrapper(null), appState)
    }

    // ==================== RusticRequestBuilder DIR 分支 ====================

    @Test
    fun `内部存储卷根备份平铺 asPath 且 label 与 tag 不变`() {
        val request = builder().build(
            BackupOptions(
                packageName = "/storage/emulated/0",
                appName = "0",
                version = "",
                userId = 0,
                timestamp = 1700000000000L,
                parents = mapOf("dir" to "abcd1234")
            )
        )!!

        val item = request.items.single()
        assertEquals("", item.asPath)
        assertEquals("/storage/emulated/0:dir", item.label)
        assertEquals(listOf("/data/media/0"), item.sources)
        // label 与 tag 生成规则完全不变
        assertTrue(item.tags.single().startsWith("0||"))
        assertTrue(item.tags.single().endsWith("|1700000000000"))
        assertEquals("abcd1234", item.parent)
        assertEquals(listOf("!.thumbnails", "!.trashed*"), request.excludes)
    }

    @Test
    fun `物理形式卷根同样识别为卷根`() {
        val request = builder().build(
            BackupOptions(packageName = "/data/media/0", appName = "0")
        )!!
        assertEquals("", request.items.single().asPath)
        assertEquals(listOf("!.thumbnails", "!.trashed*"), request.excludes)
    }

    @Test
    fun `普通目录备份保持原有 asPath 与排除不受影响`() {
        val request = builder().build(
            BackupOptions(
                packageName = "/storage/emulated/0/DCIM",
                appName = "DCIM"
            )
        )!!

        val item = request.items.single()
        assertEquals("DCIM", item.asPath)
        assertEquals("/storage/emulated/0/DCIM:dir", item.label)
        assertEquals(listOf("!.thumbnails", "!.trashed*"), request.excludes)
    }

    // ==================== 协议 JSON ====================

    @Test
    fun `RestoreTreeItem 的 volume_root 序列化与默认值兼容`() {
        val item = RestoreTreeItem(
            id = "abc",
            dest = "/data/media/0",
            owner = RestoreOwner.Fixed(1023, 1023),
            labelTarget = "/data/media/0",
            volumeRoot = true
        )
        val json = item.toJsonText().replace(" ", "")
        assertTrue("\"volume_root\":true" in json)
        assertFalse("\"parent_context\"" in json)
        val decoded = json.parseJson<RestoreTreeItem>()
        assertTrue(decoded.volumeRoot)

        // false 是默认值：encodeDefaults=false 下不写出，老请求缺字段解析回 false
        val plain = item.copy(volumeRoot = false).toJsonText()
        assertFalse("\"volume_root\"" in plain)
        assertFalse(plain.parseJson<RestoreTreeItem>().volumeRoot)
    }
}
