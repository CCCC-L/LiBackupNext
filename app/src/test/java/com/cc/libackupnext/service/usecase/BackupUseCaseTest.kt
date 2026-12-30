package com.cc.libackupnext.service.usecase

import com.cc.libackupnext.data.AppBackupSummary
import com.cc.libackupnext.data.AppInfo
import com.cc.libackupnext.data.BackupEntry
import com.cc.libackupnext.data.BackupGroup
import com.cc.libackupnext.data.BackupProgress
import com.cc.libackupnext.data.BackupRequest
import com.cc.libackupnext.data.BackupSnapshot
import com.cc.libackupnext.data.RepoOverview
import com.cc.libackupnext.data.SavedRepo
import com.cc.libackupnext.data.SnapshotKind
import com.cc.libackupnext.data.UserAccount
import com.cc.libackupnext.data.json.BackupOptions
import com.cc.libackupnext.data.json.RusticBackupRequest
import com.cc.libackupnext.data.prefs.BackupPrefs
import com.cc.libackupnext.data.prefs.RepoDisplay
import com.cc.libackupnext.service.gateway.DeviceGateway
import com.cc.libackupnext.service.gateway.RepoReader
import com.cc.libackupnext.service.gateway.DeletionResult
import com.cc.libackupnext.service.gateway.RepoWriter
import com.cc.libackupnext.service.json.toJsonText
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 备份编排的行为测试：**不依赖 Android、不绑 root 服务**。
 *
 * 这正是阶段 2~5 拆分的直接产出：`DefaultBackupUseCase` 的四个依赖
 * （reader / writer / prefs / appControl）全是接口，换成假的就能在 JVM 里跑。
 * 拆分之前这些行为只能靠真机手测。
 *
 * 重点覆盖三条容易回归的策略：
 * 1. 备份期间暂停应用、结束后一定恢复（否则应用会「打不开」）；
 * 2. 单个备份成功要导出自身 APK，批量则留给整批结束统一做；
 * 3. 清理过期备份失败不能影响备份结果。
 */
class BackupUseCaseTest {

    // ==================== 假实现 ====================

    private class FakePrefs(
        override var backupSelf: Boolean = false,
    ) : BackupPrefs {
        override var keepScreenOn: Boolean = false
        override var fetchIconFromRepo: Boolean = false
        override var rescanMediaAfterRestore: Boolean = false
        override var restoreSsaid: Boolean = false
        private val extraDirsState = MutableStateFlow<Set<String>>(emptySet())
        override var extraDirs: Set<String>
            get() = extraDirsState.value
            set(value) {
                extraDirsState.value = value
            }
        override val extraDirsFlow: StateFlow<Set<String>> = extraDirsState.asStateFlow()
        private val paused = mutableSetOf<String>()

        override fun addPausedApp(key: String) { paused += key }
        override fun removePausedApp(key: String) { paused -= key }
        override fun pausedApps(): Set<String> = paused.toSet()
        override fun clearPausedApps() { paused.clear() }
    }

    /**
     * 只关心当前仓库的上限：默认当前仓库叫 `/repo/a`，
     * 测试可以再塞别的仓库进 [savedRepos] 验证「只看当前仓库」。
     */
    private class FakeRepoDisplay(
        override val location: String = "/repo/a",
        limit: Int = 0,
        extra: List<SavedRepo> = emptyList()
    ) : RepoDisplay {
        override val savedRepos: List<SavedRepo> =
            listOf(SavedRepo(id = location, name = "当前", location = location, password = "pw", retentionLimit = limit)) + extra
        override val currentAddress: String get() = location
        override val redactedLocation: String get() = location
    }

    /** 只关心暂停 / 恢复；其余设备操作在备份编排里用不到。 */
    private class FakeDevice : DeviceGateway {
        var paused = false
        var resumed = false
        var pauseResult: Boolean = true
        var pauseError: Throwable? = null
        var resumeError: Throwable? = null
        var onPause: (() -> Unit)? = null

        override suspend fun pause(packageName: String, userId: Int): Boolean {
            onPause?.invoke()
            pauseError?.let { throw it }
            paused = true
            return pauseResult
        }

        override suspend fun resume(packageName: String, userId: Int) {
            resumeError?.let { throw it }
            paused = false
            resumed = true
        }

        override suspend fun stop(packageName: String, userId: Int) = Unit

        override suspend fun setWifiEnabled(enabled: Boolean): Result<Unit> = TODO()
        override suspend fun getUsers(): List<UserAccount> = TODO()
        override suspend fun getInstalledApps(userId: Int): List<AppInfo> = TODO()
        override suspend fun getIcon(packageName: String, userId: Int): ByteArray? = TODO()
        override suspend fun existingDirs(paths: List<String>): Result<Set<String>> = TODO()
        override suspend fun forceStop(packageName: String, userId: Int) = TODO()
        override suspend fun freeze(packageName: String, userId: Int) = TODO()
        override suspend fun unfreeze(packageName: String, userId: Int) = TODO()
        override suspend fun clearData(packageName: String, userId: Int) = TODO()
        override suspend fun uninstall(packageName: String, userId: Int) = TODO()
    }

    private class FakeWriter : RepoWriter {
        var writeResult: Result<Unit> = Result.success(Unit)
        var writeCount = 0
        var exported = false
        var deletedIds: List<String> = emptyList()
        var lastBatchId: String? = null
        var lastRequest: BackupRequest? = null
        var lastOperationId: Long = 0
        var lastDeleteIds: List<String> = emptyList()

        var onWrite: (() -> Unit)? = null

        override suspend fun write(
            request: BackupRequest,
            deleteIds: List<String>,
            batchId: String?,
            operationId: Long,
            iconAlreadyBackedUp: Boolean?,
            parentIds: Map<SnapshotKind, String>?,
            onProgress: (BackupProgress) -> Unit
        ): Result<Unit> {
            onWrite?.invoke()
            writeCount++
            lastBatchId = batchId
            lastRequest = request
            lastOperationId = operationId
            lastDeleteIds = deleteIds
            return writeResult
        }

        override suspend fun exportSelfApk() { exported = true }

        override suspend fun deleteSnapshots(ids: List<String>): Result<Unit> {
            deletedIds = ids
            return Result.success(Unit)
        }

        override suspend fun restoreSnapshots(
            app: AppInfo,
            snapshots: List<BackupSnapshot>,
            onProgress: (BackupProgress) -> Unit
        ): Result<Unit> = TODO()

        override suspend fun deleteSelected(
            entry: BackupEntry,
            groups: Set<BackupGroup>
        ): Result<Unit> = TODO()

        override suspend fun deleteAll(packageName: String): Result<DeletionResult> = TODO()

        override suspend fun setEntryLock(
            entry: BackupEntry,
            locked: Boolean
        ): Result<Unit> = TODO()

        override suspend fun updateEntryDescription(
            entry: BackupEntry,
            description: String?
        ): Result<Unit> = TODO()

        override suspend fun prune(onProgress: (BackupProgress) -> Unit): Result<Int> = TODO()

        override suspend fun estimatePrune(): Result<Long> = TODO()
    }

    private class FakeReader : RepoReader {
        var snapshotsResult: Result<List<BackupSnapshot>> = Result.success(emptyList())
        var listCalls = 0

        override suspend fun listSnapshots(packageName: String?): Result<List<BackupSnapshot>> {
            listCalls++
            return snapshotsResult
        }

        override suspend fun repoOverview(): Result<List<RepoOverview>> = TODO()
        override suspend fun loadEntries(
            packageName: String,
            appName: String
        ): Result<List<BackupEntry>> = TODO()

        override suspend fun backupApps(userId: Int, overview: List<RepoOverview>?): List<AppInfo> =
            TODO()

        override suspend fun backupOverview(
            appNames: Map<String, String>,
            overview: List<RepoOverview>?
        ): List<AppBackupSummary> = TODO()

        override suspend fun backupOverviewResult(
            appNames: Map<String, String>
        ): Result<List<AppBackupSummary>> = TODO()

        override suspend fun loadIcon(packageName: String): Result<ByteArray> = TODO()
        override suspend fun systemDataCounts(): Map<SnapshotKind, Int> = TODO()
        override suspend fun warmUp(): Result<Unit> = Result.success(Unit)
    }

    // ==================== 造数据 ====================

    private fun app() = AppInfo(
        name = "测试",
        packageName = "com.test",
        version = "1.0.0",
        versionCode = 1,
        installTime = 0,
        updateTime = 0,
        userId = 0,
        isSystem = false,
        isFrozen = false
    )

    private fun useCase(
        reader: FakeReader = FakeReader(),
        writer: FakeWriter = FakeWriter(),
        prefs: FakePrefs = FakePrefs(),
        control: FakeDevice = FakeDevice(),
        repos: FakeRepoDisplay = FakeRepoDisplay(),
    ) = DefaultBackupUseCase(reader, writer, prefs, control, repos)

    // ==================== 用例 ====================

    @Test
    fun `没勾选任何内容时直接失败，不碰仓库`() = runBlocking {
        val writer = FakeWriter()
        val result = useCase(writer = writer).backup(app(), emptySet())

        assertTrue(result.isFailure)
        assertEquals(0, writer.writeCount)
    }

    @Test
    fun `备份期间暂停应用，结束后一定恢复`() = runBlocking {
        val control = FakeDevice()
        val result = useCase(control = control).backup(app(), setOf(BackupGroup.APK))

        assertTrue(result.isSuccess)
        // 结束后必须恢复，否则用户看到的是「应用打不开」
        assertTrue("备份结束后必须恢复应用", control.resumed)
        assertFalse(control.paused)
    }

    @Test
    fun `备份失败也要恢复应用`() = runBlocking {
        val control = FakeDevice()
        val writer = FakeWriter().apply {
            writeResult = Result.failure(IllegalStateException("仓库满了"))
        }

        val result = useCase(writer = writer, control = control)
            .backup(app(), setOf(BackupGroup.APK))

        assertTrue(result.isFailure)
        assertTrue("失败路径同样要恢复应用", control.resumed)
    }

    @Test
    fun `单个备份成功后导出自身 APK`() = runBlocking {
        val writer = FakeWriter()
        useCase(writer = writer).backup(app(), setOf(BackupGroup.APK))

        assertTrue("单个备份要顺手把自身安装包放进仓库", writer.exported)
    }

    @Test
    fun `批量备份不导出自身，留给整批结束后统一做`() = runBlocking {
        val writer = FakeWriter()
        useCase(writer = writer).backup(
            app(), setOf(BackupGroup.APK), batchId = "batch-1"
        )

        assertFalse("批量模式由调用方统一导出", writer.exported)
        assertEquals("batch-1", writer.lastBatchId)
    }

    @Test
    fun `清理失败不影响备份结果`() = runBlocking {
        // 保留数开启，但查快照失败 —— 清理是收尾，不能把备份判成失败
        val repos = FakeRepoDisplay(limit = 1)
        val reader = FakeReader().apply {
            snapshotsResult = Result.failure(IllegalStateException("查快照失败"))
        }
        val writer = FakeWriter()

        val result = useCase(reader = reader, writer = writer, repos = repos)
            .backup(app(), setOf(BackupGroup.APK), knownBackupCount = 5)

        assertTrue("清理失败不该回滚备份", result.isSuccess)
        assertEquals("清理失败时返回 0 条", 0, result.getOrNull())
    }

    @Test
    fun `没到保留上限时跳过清理，不查仓库`() = runBlocking {
        val repos = FakeRepoDisplay(limit = 5)
        val reader = FakeReader()
        val writer = FakeWriter()

        // 已知 2 行，加这次是 3，没到 5
        val result = useCase(reader = reader, writer = writer, repos = repos)
            .backup(app(), setOf(BackupGroup.APK), knownBackupCount = 2)

        assertTrue(result.isSuccess)
        assertEquals("不该删任何东西", emptyList<String>(), writer.deletedIds)
        assertEquals("没到上限不该查仓库", 0, reader.listCalls)
    }

    @Test
    fun `当前仓库上限为 0 时不清理，别的仓库有上限也不影响`() = runBlocking {
        // 另一个仓库设了 1，但当前仓库是不限 —— 必须按当前仓库的 0 走
        val repos = FakeRepoDisplay(
            location = "/repo/a",
            limit = 0,
            extra = listOf(
                SavedRepo(id = "/repo/b", name = "B", location = "/repo/b", password = "pw", retentionLimit = 1)
            )
        )
        val reader = FakeReader()
        val writer = FakeWriter()

        val result = useCase(reader = reader, writer = writer, repos = repos)
            .backup(app(), setOf(BackupGroup.APK), knownBackupCount = 5)

        assertTrue(result.isSuccess)
        assertEquals("不限不该删任何东西", emptyList<String>(), writer.deletedIds)
        assertEquals("不限不该查仓库", 0, reader.listCalls)
    }

    @Test
    fun `当前仓库不在清单里时按不限处理，不删数据`() = runBlocking {
        // 比如导入配置后当前仓库不在新清单里：宁可不清，也不能误删
        val repos = FakeRepoDisplay(
            location = "/repo/current",
            limit = 0,
            extra = listOf(
                SavedRepo(id = "/repo/other", name = "别的", location = "/repo/other", password = "pw", retentionLimit = 1)
            )
        )
        val reader = FakeReader()
        val writer = FakeWriter()

        val result = useCase(reader = reader, writer = writer, repos = repos)
            .backup(app(), setOf(BackupGroup.APK), knownBackupCount = 5)

        assertTrue(result.isSuccess)
        assertEquals(emptyList<String>(), writer.deletedIds)
        assertEquals(0, reader.listCalls)
    }

    @Test
    fun `当前仓库的上限生效，删掉被替代的旧备份`() = runBlocking {
        // 5 行同内容备份，上限 2：最旧的 3 行被更新行整行覆盖，应被清理
        val snapshots = (1L..5L).map { stamp ->
            BackupSnapshot(
                id = "apk@$stamp",
                label = "com.test:apk",
                tags = "测试|1.0.0|0|$stamp",
                time = stamp
            )
        }
        val repos = FakeRepoDisplay(limit = 2)
        val reader = FakeReader().apply { snapshotsResult = Result.success(snapshots) }
        val writer = FakeWriter()

        val result = useCase(reader = reader, writer = writer, repos = repos)
            .backup(app(), setOf(BackupGroup.APK), knownBackupCount = 5)

        assertTrue(result.isSuccess)
        assertEquals(3, result.getOrNull())
        assertEquals(listOf("apk@1", "apk@2", "apk@3"), writer.deletedIds)
    }

    @Test
    fun `锁定的备份不允许覆盖，一个字节都不写`() = runBlocking {
        val writer = FakeWriter()
        val entry = BackupEntry(
            title = "测试",
            time = 1,
            snapshots = listOf(
                BackupSnapshot(
                    id = "a",
                    label = "com.test:apk",
                    tags = "测试|1.0.0|0|1",
                    time = 1,
                    locked = true
                )
            )
        )

        val result = useCase(writer = writer)
            .overwrite(app(), entry, setOf(BackupGroup.APK))

        assertTrue(result.isFailure)
        // 必须先拦：等 Rust 跳过删旧快照，仓库里会留下两份同 stamp 的快照
        assertEquals("锁定后不能覆盖", 0, writer.writeCount)
    }

    @Test
    fun `覆盖备份只沿用备注和原生快照时间，应用名版本用户时间戳全用新值`() = runBlocking {
        val writer = FakeWriter()
        val entry = BackupEntry(
            title = "旧名字",
            time = 1_000L,
            snapshots = listOf(
                BackupSnapshot(
                    id = "apk-old",
                    label = "com.test:apk",
                    tags = "旧名字|0.9.0|旧用户|1000",
                    time = 1_000L,
                    description = "这条备注留着"
                ),
                BackupSnapshot(
                    id = "user-old",
                    label = "com.test:user",
                    tags = "旧名字|0.9.0|旧用户|1000",
                    time = 1_000L,
                    description = null
                )
            )
        )
        val newApp = app().copy(name = "新名字", version = "2.0.0", userId = 10)

        val result = useCase(writer = writer).overwrite(
            app = newApp,
            entry = entry,
            groups = setOf(BackupGroup.APK, BackupGroup.USER),
            operationId = 9_999_999L
        )

        assertTrue(result.isSuccess)
        assertEquals(listOf("apk-old", "user-old"), writer.lastDeleteIds)
        assertEquals(9_999_999L, writer.lastOperationId)
        val req = writer.lastRequest!!
        assertEquals("新名字", req.appName)
        assertEquals("2.0.0", req.version)
        assertEquals(10, req.userId)

        // 覆盖只传旧快照 id 列表（同一份 deleteIds）：备注和原生时间由 Rust 按类型配对继承，
        // 请求里不带备注原文和旧 label / tag
        val json = BackupOptions(inheritFrom = writer.lastDeleteIds).toJsonText()
        assertTrue(json.contains("\"inheritFrom\":[\"apk-old\",\"user-old\"]"))
        val rootJson = RusticBackupRequest(
            items = emptyList(),
            inheritFrom = writer.lastDeleteIds
        ).toJsonText()
        assertTrue(rootJson.contains("\"inherit_from\":[\"apk-old\",\"user-old\"]"))
        assertFalse(rootJson.contains("这条备注留着"))
        assertFalse(rootJson.contains("description"))
        assertFalse(rootJson.contains("tags"))
    }

    // ==================== 暂停恢复凭据与并发保护 ====================

    @After
    fun clearRecoveryHolds() {
        listOf("com.test|0", "com.orphan|0", "com.fail|0").forEach(PausedAppRecovery::unmarkHeld)
    }

    @Test
    fun `调 pause 之前 prefs 凭据已落盘，pause 失败后回滚且不解冻`() = runBlocking {
        val key = "com.test|0"
        val prefs = FakePrefs()
        val control = FakeDevice().apply { pauseResult = false }
        var credentialAtPause: Set<String> = emptySet()
        control.onPause = { credentialAtPause = prefs.pausedApps() }

        val result = useCase(prefs = prefs, control = control).backup(app(), setOf(BackupGroup.APK))

        assertTrue(result.isSuccess)
        assertEquals("调 device.pause 之前恢复凭据必须已写入 prefs", setOf(key), credentialAtPause)
        assertTrue("pause 未成功时不留残留凭据", prefs.pausedApps().isEmpty())
        assertFalse("pause 返回 false 不应触发 resume", control.resumed)
    }

    @Test
    fun `pause 抛异常时清理凭据并继续执行备份`() = runBlocking {
        val prefs = FakePrefs()
        val control = FakeDevice().apply {
            pauseError = IllegalStateException("root binder died")
        }
        val writer = FakeWriter()

        val result = useCase(writer = writer, prefs = prefs, control = control)
            .backup(app(), setOf(BackupGroup.APK))

        assertTrue(result.isSuccess)
        assertEquals(1, writer.writeCount)
        assertTrue(prefs.pausedApps().isEmpty())
        assertFalse(control.resumed)
    }

    @Test
    fun `备份块执行期间凭据一直保留在 prefs，正常结束后清掉`() = runBlocking {
        val prefs = FakePrefs()
        val writer = FakeWriter()
        var duringWrite: Set<String> = emptySet()
        writer.onWrite = { duringWrite = prefs.pausedApps() }

        val result = useCase(writer = writer, prefs = prefs).backup(app(), setOf(BackupGroup.APK))

        assertTrue(result.isSuccess)
        assertEquals("写仓库期间必须保留恢复凭据", setOf("com.test|0"), duringWrite)
        assertTrue("正常结束后凭据被清理", prefs.pausedApps().isEmpty())
    }

    @Test
    fun `解冻失败保留 prefs 凭据并摘掉活跃标记，resumeAll 能接手救回`() = runBlocking {
        val key = "com.test|0"
        val prefs = FakePrefs()
        val control = FakeDevice().apply {
            resumeError = IllegalStateException("应用解冻未完成")
        }

        val result = useCase(prefs = prefs, control = control).backup(app(), setOf(BackupGroup.APK))

        assertTrue("解冻失败不应把已写好的备份判为失败", result.isSuccess)
        assertEquals("解冻未确认成功时 prefs 凭据必须保留", setOf(key), prefs.pausedApps())

        // 后续启动/恢复流程接手：activeHolds 已摘标，resumeAll 应当能救回并删凭据
        val resumedPackages = mutableListOf<String>()
        PausedAppRecovery.resumeAll(
            prefs,
            recoverOrphans = {},
            resumeOne = { pkg, _ -> resumedPackages += pkg; true }
        )

        assertEquals(listOf("com.test"), resumedPackages)
        assertTrue(prefs.pausedApps().isEmpty())
    }

    @Test
    fun `resumeAll 跳过活跃持有项，孤儿恢复成功才删凭据`() = runBlocking {
        val heldKey = "com.test|0"
        val orphanKey = "com.orphan|0"
        val failKey = "com.fail|0"
        val prefs = FakePrefs().apply {
            addPausedApp(heldKey)
            addPausedApp(orphanKey)
            addPausedApp(failKey)
        }
        PausedAppRecovery.markHeld(heldKey)

        var keepSeen: List<String>? = null
        val resumedPkgs = mutableListOf<String>()
        PausedAppRecovery.resumeAll(
            prefs,
            recoverOrphans = { keep -> keepSeen = keep },
            resumeOne = { pkg, _ -> resumedPkgs += pkg; pkg != "com.fail" }
        )

        assertEquals("孤儿冻结清理也应带上活跃 uid 对应的 key 信息", listOf(heldKey), keepSeen)
        assertFalse("活跃备份持有的应用绝不能被 resumeAll 解冻", "com.test" in resumedPkgs)
        assertTrue(heldKey in prefs.pausedApps())

        assertTrue("孤儿恢复成功应从 prefs 移除", orphanKey !in prefs.pausedApps())
        assertTrue("孤儿恢复未确认成功必须保留凭据", failKey in prefs.pausedApps())
        assertTrue("com.fail" in resumedPkgs)
    }

    @Test
    fun `Mutex 保证 resumeAll 不会与打标段并发读取活跃标记`() = runBlocking {
        val heldKey = "com.test|0"
        val prefs = FakePrefs().apply { addPausedApp(heldKey) }
        var keepSeen: List<String>? = null
        val resumedPkgs = mutableListOf<String>()

        coroutineScope {
            val holder = launch(start = CoroutineStart.UNDISPATCHED) {
                PausedAppRecovery.withRecoveryLock {
                    PausedAppRecovery.markHeld(heldKey)
                    delay(150)
                }
            }
            val recovery = launch {
                PausedAppRecovery.resumeAll(
                    prefs,
                    recoverOrphans = { keep -> keepSeen = keep },
                    resumeOne = { pkg, _ -> resumedPkgs += pkg; true }
                )
            }
            holder.join()
            recovery.join()
        }

        assertEquals(listOf(heldKey), keepSeen)
        assertTrue(resumedPkgs.isEmpty())
        assertEquals(setOf(heldKey), prefs.pausedApps())
    }
}
