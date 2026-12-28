package com.cc.libackupnext.service.usecase

import com.cc.libackupnext.data.prefs.BackupPrefs
import com.cc.libackupnext.data.prefs.parsePausedAppKey
import com.cc.libackupnext.service.root.AppManagerClient
import com.cc.libackupnext.util.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 进程被强杀后（冻结与替身挂载在内核里依然自保持）的恢复入口，在启动或崩溃续命时调用 [resumeAll]。
 *
 * [mutex] 让 [resumeAll] 与 [BackupUseCase] 的「写凭据 + 打标 + pause」整段互斥，避免并发误解冻（TOCTOU）。
 * 活跃标记 [activeKey] 是单值变量（同一时刻最多冻结一个应用），只能在持有 [mutex] 时经
 * [markHeld] / [unmarkHeld] 读写。
 */
object PausedAppRecovery {

    private const val TAG = "PausedAppRecovery"

    private val mutex = Mutex()
    private var activeKey: String? = null

    fun markHeld(key: String) {
        activeKey = key
    }

    fun unmarkHeld(key: String) {
        if (activeKey == key) activeKey = null
    }

    suspend fun <T> withRecoveryLock(block: suspend () -> T): T = mutex.withLock { block() }

    /**
     * 清理孤儿冻结与 prefs 凭据：跳过当前活跃 key，只有确认解冻成功才删对应 prefs 记录（绝不整表清空）。
     *
     * @param recoverOrphans 孤儿 cgroup 冻结清理；默认走 root 侧，单测注入替身避免绑定真实 root 服务
     * @param resumeOne 单个应用解冻，返回是否确认解除；默认走 root 侧，单测可注入替身
     */
    suspend fun resumeAll(
        prefs: BackupPrefs,
        recoverOrphans: suspend (keepKeys: List<String>) -> Unit =
            { AppManagerClient.recoverOrphanFreezes(it) },
        resumeOne: suspend (packageName: String, userId: Int) -> Boolean =
            { pkg, user -> AppManagerClient.resumeApp(pkg, user) },
    ) {
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val held = activeKey

                // 即使 prefs 为空也要扫：强杀可能发生在 root 侧已冻结、prefs 尚未落盘的间隙
                try {
                    recoverOrphans(listOfNotNull(held))
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    AppLog.w(TAG, "recoverOrphanFreezes failed", t)
                }

                for (key in prefs.pausedApps()) {
                    if (key == held) continue
                    val (packageName, userId) = parsePausedAppKey(key) ?: continue
                    val resumed = try {
                        resumeOne(packageName, userId)
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        AppLog.w(TAG, "resumeApp failed for $key", t)
                        false
                    }
                    if (resumed) prefs.removePausedApp(key)
                }
            }
        }
    }
}
