package com.cc.libackupnext.service.browse

import com.cc.libackupnext.data.RemoteRepo
import com.cc.libackupnext.data.ShareDir
import com.cc.libackupnext.data.prefs.ShareDirPrefs
import com.cc.libackupnext.service.gateway.DirectoryBrowser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalShareDirsTest {

    private class FakePrefs(initial: List<ShareDir> = emptyList()) : ShareDirPrefs {
        override var dirs: List<ShareDir> = initial
    }

    /** 只认给定的父子关系；没登记的父目录按「列不出来」处理（同 rclone 报错）。 */
    private class FakeBrowser(private val tree: Map<String, List<String>>) : DirectoryBrowser {
        override suspend fun listLocalDirs(path: String, create: String?): Result<List<String>> =
            tree[path]?.let { Result.success(it) }
                ?: Result.failure(IllegalStateException("directory not found"))

        override suspend fun listRemoteDirs(
            repo: RemoteRepo,
            path: String,
            create: String?
        ): Result<List<String>> = Result.failure(UnsupportedOperationException())
    }

    @Test
    fun normalizePath_cases() {
        assertEquals("/mnt/rannki", DefaultLocalShareDirs.normalizePath("/mnt/rannki/"))
        assertEquals("/mnt/rannki", DefaultLocalShareDirs.normalizePath(" /mnt//rannki "))
        assertEquals("/mnt/rannki", DefaultLocalShareDirs.normalizePath("/mnt/./rannki"))
        assertEquals("/", DefaultLocalShareDirs.normalizePath("/"))
        assertNull(DefaultLocalShareDirs.normalizePath("mnt/rannki"))
        assertNull(DefaultLocalShareDirs.normalizePath("/mnt/../x"))
        assertNull(DefaultLocalShareDirs.normalizePath(""))
    }

    @Test
    fun add_existingDir_blankLabelUsesLastSegment() = runBlocking {
        val prefs = FakePrefs()
        val dirs = DefaultLocalShareDirs(prefs, FakeBrowser(mapOf("/mnt" to listOf("rannki", "other"))))

        val result = dirs.add("/mnt/rannki/", "  ")

        assertEquals(ShareDir("/mnt/rannki", "rannki"), result.getOrThrow())
        assertEquals(listOf(ShareDir("/mnt/rannki", "rannki")), prefs.dirs)
    }

    @Test
    fun add_keepsCustomLabel() = runBlocking {
        val prefs = FakePrefs()
        val dirs = DefaultLocalShareDirs(prefs, FakeBrowser(mapOf("/mnt" to listOf("rannki"))))

        val result = dirs.add("/mnt/rannki", "虚拟SD卡")

        assertEquals(ShareDir("/mnt/rannki", "虚拟SD卡"), result.getOrThrow())
    }

    @Test
    fun add_missingDir_failsWithHint() = runBlocking {
        val prefs = FakePrefs()
        val dirs = DefaultLocalShareDirs(prefs, FakeBrowser(mapOf("/mnt" to listOf("rannki"))))

        val result = dirs.add("/mnt/nope", "")

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("目录不存在"))
        assertTrue(prefs.dirs.isEmpty())
    }

    @Test
    fun add_unlistableParent_failsWithHint() = runBlocking {
        val prefs = FakePrefs()
        val dirs = DefaultLocalShareDirs(prefs, FakeBrowser(emptyMap()))

        val result = dirs.add("/mnt/rannki", "")

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("目录不存在或无法访问"))
        assertTrue(prefs.dirs.isEmpty())
    }

    @Test
    fun add_relativePath_fails() = runBlocking {
        val prefs = FakePrefs()
        val dirs = DefaultLocalShareDirs(prefs, FakeBrowser(emptyMap()))

        val result = dirs.add("mnt/rannki", "")

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("绝对路径"))
    }

    @Test
    fun add_samePath_updatesLabelInPlace() = runBlocking {
        val prefs = FakePrefs(listOf(ShareDir("/mnt/a", "A"), ShareDir("/mnt/rannki", "旧名")))
        val dirs = DefaultLocalShareDirs(
            prefs,
            FakeBrowser(mapOf("/mnt" to listOf("a", "rannki")))
        )

        dirs.add("/mnt/rannki", "新名").getOrThrow()

        assertEquals(
            listOf(ShareDir("/mnt/a", "A"), ShareDir("/mnt/rannki", "新名")),
            prefs.dirs
        )
    }

    @Test
    fun add_root_usesFallbackLabel() = runBlocking {
        val prefs = FakePrefs()
        val dirs = DefaultLocalShareDirs(prefs, FakeBrowser(emptyMap()))

        val result = dirs.add("/", "")

        assertEquals(ShareDir("/", "根目录"), result.getOrThrow())
    }

    @Test
    fun volumes_listsAllAndSorts() {
        val prefs = FakePrefs(
            listOf(
                ShareDir("/mnt/rannki", "虚拟SD卡"),
                ShareDir("/mnt/gone", "没了"),
                ShareDir("/", "根目录")
            )
        )
        val dirs = DefaultLocalShareDirs(prefs, FakeBrowser(mapOf("/mnt" to listOf("rannki"))))

        val volumes = dirs.volumes()

        // 不按存在性过滤：目录不在了也照样列出
        assertEquals(listOf("/", "/mnt/gone", "/mnt/rannki"), volumes.map { it.path })
        assertEquals(listOf("根目录", "没了", "虚拟SD卡"), volumes.map { it.label })
    }

    @Test
    fun volumes_emptyByDefault() {
        val prefs = FakePrefs()
        val dirs = DefaultLocalShareDirs(prefs, FakeBrowser(emptyMap()))

        assertTrue(dirs.volumes().isEmpty())
    }

    @Test
    fun volumes_marksCustom() {
        val prefs = FakePrefs(listOf(ShareDir("/mnt/rannki", "rannki")))
        val dirs = DefaultLocalShareDirs(prefs, FakeBrowser(emptyMap()))

        val volumes = dirs.volumes()

        assertEquals(listOf(true), volumes.map { it.custom })
    }

    @Test
    fun update_changesPathAndLabelInPlace() = runBlocking {
        val prefs = FakePrefs(listOf(ShareDir("/mnt/a", "A"), ShareDir("/mnt/rannki", "旧名")))
        val dirs = DefaultLocalShareDirs(
            prefs,
            FakeBrowser(mapOf("/mnt" to listOf("a", "rannki", "b")))
        )

        val result = dirs.update("/mnt/rannki", "/mnt/b", "新名")

        assertEquals(ShareDir("/mnt/b", "新名"), result.getOrThrow())
        assertEquals(
            listOf(ShareDir("/mnt/a", "A"), ShareDir("/mnt/b", "新名")),
            prefs.dirs
        )
    }

    @Test
    fun update_toExistingPath_dropsDuplicate() = runBlocking {
        val prefs = FakePrefs(listOf(ShareDir("/mnt/a", "A"), ShareDir("/mnt/rannki", "旧名")))
        val dirs = DefaultLocalShareDirs(
            prefs,
            FakeBrowser(mapOf("/mnt" to listOf("a", "rannki")))
        )

        dirs.update("/mnt/rannki", "/mnt/a", "新A").getOrThrow()

        assertEquals(listOf(ShareDir("/mnt/a", "新A")), prefs.dirs)
    }

    @Test
    fun update_missingDir_failsAndKeepsOriginal() = runBlocking {
        val prefs = FakePrefs(listOf(ShareDir("/mnt/rannki", "旧名")))
        val dirs = DefaultLocalShareDirs(prefs, FakeBrowser(mapOf("/mnt" to listOf("rannki"))))

        val result = dirs.update("/mnt/rannki", "/mnt/nope", "新名")

        assertTrue(result.isFailure)
        assertEquals(listOf(ShareDir("/mnt/rannki", "旧名")), prefs.dirs)
    }

    @Test
    fun update_missingOriginal_appends() = runBlocking {
        val prefs = FakePrefs(listOf(ShareDir("/mnt/a", "A")))
        val dirs = DefaultLocalShareDirs(
            prefs,
            FakeBrowser(mapOf("/mnt" to listOf("a", "b")))
        )

        dirs.update("/mnt/gone", "/mnt/b", "B").getOrThrow()

        assertEquals(
            listOf(ShareDir("/mnt/a", "A"), ShareDir("/mnt/b", "B")),
            prefs.dirs
        )
    }

    @Test
    fun remove_deletesOnlyTarget() {
        val prefs = FakePrefs(listOf(ShareDir("/mnt/a", "A"), ShareDir("/mnt/rannki", "rannki")))
        val dirs = DefaultLocalShareDirs(prefs, FakeBrowser(emptyMap()))

        dirs.remove("/mnt/rannki")

        assertEquals(listOf(ShareDir("/mnt/a", "A")), prefs.dirs)
    }
}
