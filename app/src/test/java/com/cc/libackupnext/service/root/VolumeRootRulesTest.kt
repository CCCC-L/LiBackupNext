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
 * 排除规则、DIR 请求构造（asPath / label / excludes 分层）、协议 JSON 字段名。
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

    // ==================== volumeRootExcludes ====================

    @Test
    fun `卷根排除总是包含 Android 且本地仓库路径归一成物理绝对路径`() {
        val excludes = volumeRootExcludes(
            source = "/data/media/0",
            localRepoPaths = listOf(
                "/storage/emulated/0/Download/T",
                "/data/media/0/OtherRepo/",
                "file:///sdcard/RepoAlias",
                "/storage/self/primary/PrimaryRepo"
            )
        )

        assertEquals(
            listOf(
                "!/data/media/0/Android",
                "!/data/media/0/Download/T",
                "!/data/media/0/OtherRepo",
                "!/data/media/0/RepoAlias",
                "!/data/media/0/PrimaryRepo"
            ),
            excludes
        )
    }

    @Test
    fun `排除规则只收卷内真子目录且去重`() {
        val excludes = volumeRootExcludes(
            source = "/data/media/0/",
            localRepoPaths = listOf(
                // 仓库就在卷根本身：绝不能排掉整个 source
                "/storage/emulated/0",
                "/data/media/0",
                "",
                "   ",
                // 卷外仓库与别的用户卷：不该出现在本卷排除里
                "/data/local/tmp/repo",
                "/storage/emulated/10/repo",
                "/storage/emulated/0abc/not-root",
                // 正常项重复出现只留一份
                "/storage/emulated/0/Download/T",
                "/data/media/0/Download/T/"
            )
        )

        assertEquals(
            listOf("!/data/media/0/Android", "!/data/media/0/Download/T"),
            excludes
        )
        excludes.forEach { rule ->
            assertFalse("规则不应带尾斜杠：$rule", rule.endsWith("/"))
            assertFalse("规则不应带 /** 以免丢失目录剪枝：$rule", rule.endsWith("/**"))
        }
    }

    @Test
    fun `仓库目录名含 glob 元字符时按字面量转义`() {
        val excludes = volumeRootExcludes(
            source = "/data/media/0",
            localRepoPaths = listOf("/storage/emulated/0/Re[po]*?")
        )
        assertEquals("!/data/media/0/Android", excludes.first())
        // globset 开启 backslash escape 时，孤立的 ']' 本身即字面量，转义 '[' 即可
        assertEquals("!/data/media/0/Re\\[po]\\*\\?", excludes[1])
    }

    @Test
    fun `空或非绝对路径及系统根 source 不产生排除规则`() {
        assertTrue(volumeRootExcludes("", listOf("/a/b")).isEmpty())
        assertTrue(volumeRootExcludes("relative/path", listOf("relative/path/r")).isEmpty())
        assertTrue(volumeRootExcludes("/", listOf("/a/b")).isEmpty())
    }

    // ==================== RusticRequestBuilder DIR 分支 ====================

    @Test
    fun `内部存储卷根备份平铺 asPath 且排除放顶层`() {
        val repos = listOf("/storage/emulated/0/Download/T", "/data/local/tmp/outside")
        val request = builder().build(
            BackupOptions(
                packageName = "/storage/emulated/0",
                appName = "0",
                version = "",
                userId = 0,
                timestamp = 1700000000000L,
                parents = mapOf("dir" to "abcd1234"),
                localRepoPaths = repos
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

        // item.excludes 必须为空：非空会整体替换顶层 excludes
        assertTrue(item.excludes.isEmpty())
        assertEquals(
            listOf(
                "!.thumbnails",
                "!.trashed*",
                "!/data/media/0/Android",
                "!/data/media/0/Download/T"
            ),
            request.excludes
        )
    }

    @Test
    fun `物理形式卷根同样识别为卷根`() {
        val request = builder().build(
            BackupOptions(packageName = "/data/media/0", appName = "0")
        )!!
        assertEquals("", request.items.single().asPath)
        assertTrue("!/data/media/0/Android" in request.excludes)
    }

    @Test
    fun `普通目录备份保持原有 asPath 与顶层排除不受影响`() {
        val request = builder().build(
            BackupOptions(
                packageName = "/storage/emulated/0/DCIM",
                appName = "DCIM",
                localRepoPaths = listOf("/storage/emulated/0/Download/T")
            )
        )!!

        val item = request.items.single()
        assertEquals("DCIM", item.asPath)
        assertEquals("/storage/emulated/0/DCIM:dir", item.label)
        assertTrue(item.excludes.isEmpty())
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

    @Test
    fun `BackupOptions 的 localRepoPaths 序列化与缺省兼容`() {
        val options = BackupOptions(
            packageName = "/storage/emulated/0",
            localRepoPaths = listOf("/storage/emulated/0/Download/T")
        )
        val text = options.toJsonText()
        assertTrue("\"localRepoPaths\"" in text)
        assertEquals(options, text.parseJson<BackupOptions>())

        val legacy = "{\"packageName\":\"/storage/emulated/0\"}".parseJson<BackupOptions>()
        assertTrue(legacy.localRepoPaths.isEmpty())
    }
}
