package com.cc.libackupnext.service.root

import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import com.cc.libackupnext.util.AppLog
import java.io.File
import java.io.FileOutputStream

/**
 * 备份期的进程冻结器：优先冻结 `uid_<uid>` 父级 cgroup（cgroup v2 `cgroup.freeze`）并加替身锁；
 * 不支持或共享 uid 等场景退回按包名精确匹配的 SIGSTOP（同步保护 `oom_score_adj`）。
 *
 * 组合原理：
 * - 内核 freezer 层级压制：父级 `freeze=1` 时子级写 0、`SIGCONT` 均无效，新 fork 进程出生即冻；
 * - 只写父级、不碰子级 `pid_*` 的 `cgroup.freeze`，不干扰系统 `CachedAppOptimizer` 的子级状态机；
 * - 替身锁把普通文件 bind mount 到父级 `cgroup.freeze`（及存在的 `cgroup.kill`）上，外部写 0 / kill=1
 *   只会落进替身文件，真实 kernfs 不变，因此**不需要常驻守卫循环**，被冻进程 CPU 增量为 0；
 * - 替身挂载在全局挂载命名空间（mount-master），`:root` 退出后依然自保持（重启手机才清零），
 *   所以持久化凭据是跨进程恢复的唯一依据；
 * - 解冻必须先循环 `umount` 确认替身全部卸下，再写真实父级 `cgroup.freeze=0`。
 *
 * 替身文件、meta 与 SIGSTOP 的 oom 原值统一放在 `filesDir/freeze_lock`。
 * 所有方法都在 `:root`（uid 0）进程内同步执行，内部统一用 [lock] 串行化。
 */
internal object CgroupFreezer {

    private const val TAG = "CgroupFreezer"

    private const val FREEZE_POLL_TIMEOUT_MS = 1_500L
    private const val THAW_POLL_TIMEOUT_MS = 1_000L
    private const val SIGSTOP_SETTLE_TIMEOUT_MS = 800L
    private const val MAX_UMOUNT_LAYERS = 16

    private val UID_DIR_REGEX = Regex("""uid_(\d+)""")
    private val DECOY_MOUNT_REGEX = Regex("""/uid_(\d+)/cgroup\.(?:freeze|kill)$""")
    private val UNSAFE_KEY_CHARS = Regex("[^A-Za-z0-9_.]")

    private val lock = Any()
    private lateinit var workDir: File

    /** 当前唯一持有的冻结（产品约定同一时刻最多冻结一个应用；仅在 [lock] 内读写）。 */
    private var currentHold: CgroupHold? = null

    /** 降级 SIGSTOP 保存的原始 oom_score_adj：key `包名|userId` -> (pid -> adj)，磁盘另有 `.oom` 备份。 */
    private val signalSavedOom = HashMap<String, MutableMap<Int, Int>>()

    /** 在 `:root` binder 初始化时调用一次，绑定私有落盘目录。 */
    fun init(filesDir: File) {
        workDir = File(filesDir, "freeze_lock")
    }

    private fun requireWorkDir(): File {
        if (!::workDir.isInitialized) error("CgroupFreezer not initialized")
        return workDir
    }

    private class CgroupHold(
        val key: String,
        val uid: Int,
        val uidDir: String,
        val savedOom: MutableMap<Int, Int>,
    )

    // ==================== 对外入口 ====================

    /**
     * 暂停应用：优先父级 cgroup 冻结 + 替身锁；不支持或失败时降级到按包名匹配的 SIGSTOP。
     *
     * cgroup 方式只要锁建立成功就返回 true（哪怕当前 0 个进程在跑：预冻结父级后，备份途中推送/广播
     * 拉起来的新进程也会出生即冻，不会醒来写数据）。SIGSTOP 降级返回是否确实有进程被停住。
     */
    fun pause(key: String, packageName: String, uid: Int, allowCgroup: Boolean): Boolean {
        if (allowCgroup && ::workDir.isInitialized) {
            val frozen = runCatching { freezeByCgroup(key, uid) }
                .onFailure { AppLog.w(TAG, "cgroup freeze failed for $packageName($uid), fallback to SIGSTOP", it) }
                .getOrDefault(false)
            if (frozen) return true
        }
        return pauseBySignal(key, packageName, uid)
    }

    /** 取消暂停。@return 是否确认解冻（false 时调用方保留恢复凭据重试）。 */
    fun resume(key: String, packageName: String, uid: Int?): Boolean {
        var cgroupOk = true
        synchronized(lock) {
            if (::workDir.isInitialized) {
                val hold = currentHold
                when {
                    // 包已被卸载导致 uid 为 null 时，靠当前持有项也能找回 uid
                    hold != null && hold.key == key -> {
                        cgroupOk = thawCgroupLocked(hold.uid, hold.uidDir, hold.savedOom)
                        if (cgroupOk) currentHold = null
                    }
                    // `:root` 重启过导致内存持有为空：按 uid 从落盘 meta 和 cgroup 目录兜底清
                    uid != null && (hold == null || hold.uid == uid) -> {
                        val meta = readMeta(uid)
                        val uidDir = meta.uidDir ?: findUidCgroupDir(uid, allowCreate = false)
                        cgroupOk = thawCgroupLocked(uid, uidDir, meta.oom)
                    }
                }
            }
            resumeBySignalLocked(key, packageName, uid)
        }
        return cgroupOk
    }

    /**
     * 全量扫描并清理所有不在 [keepUids]（正在备份持有的 uid）里的遗留冻结，仅在启动/崩溃恢复时调用。
     */
    fun recoverOrphanFreezes(keepUids: Set<Int>) {
        if (!::workDir.isInitialized) return
        synchronized(lock) {
            // 强杀可能导致单一凭据缺失，四个来源取并集兜底
            val candidateUids = HashSet<Int>().apply {
                currentHold?.let { add(it.uid) }
                addAll(scanMetaUids())
                addAll(scanDecoyMountedUids())
                addAll(scanFrozenUidDirs())
            }

            for (uid in candidateUids) {
                if (uid in keepUids) continue
                val hold = currentHold?.takeIf { it.uid == uid }
                val meta = readMeta(uid)
                val uidDir = hold?.uidDir ?: meta.uidDir ?: findUidCgroupDir(uid, allowCreate = false)
                val mergedOom = HashMap<Int, Int>().apply {
                    putAll(meta.oom)
                    hold?.let { putAll(it.savedOom) }
                }
                val cleaned = runCatching { thawCgroupLocked(uid, uidDir, mergedOom) }
                    .onFailure { AppLog.w(TAG, "recover orphan freeze failed for uid=$uid", it) }
                    .getOrDefault(false)
                if (cleaned && hold != null) {
                    currentHold = null
                }
            }
            cleanStaleTmpFiles()
        }
    }

    // ==================== cgroup v2 冻结 ====================

    private fun freezeByCgroup(key: String, uid: Int): Boolean {
        synchronized(lock) {
            val existing = currentHold
            if (existing != null) {
                if (existing.key == key && isFrozen(existing.uidDir) &&
                    isMountPoint("${existing.uidDir}/cgroup.freeze")
                ) {
                    return true
                }
                // 先还原旧记录再重建，避免 oom 原值被已有的 -1000 覆盖污染
                thawCgroupLocked(existing.uid, existing.uidDir, existing.savedOom)
                currentHold = null
            }

            val uidDir = findUidCgroupDir(uid, allowCreate = true) ?: return false
            val freezeFile = File(uidDir, "cgroup.freeze")
            if (!freezeFile.canWrite()) return false

            // 清理该 uid 在上个 `:root` 周期残留的替身锁或未解冻状态
            val freezePath = "$uidDir/cgroup.freeze"
            val leftoverMeta = readMeta(uid)
            val hasLeftover = leftoverMeta.hasAny || freezePath in mountPointSet() || isFreezeEnabled(freezeFile)
            if (hasLeftover) {
                thawCgroupLocked(uid, leftoverMeta.uidDir ?: uidDir, leftoverMeta.oom)
            }

            // 凭据必须先落盘再冻结：两步之间强杀否则会留下既无 meta 又无挂载的孤儿冻结
            writeMeta(uid, uidDir, emptyMap())

            // 只写父级，绝不写子级 pid_* 的 cgroup.freeze
            writeCgroupValue(freezeFile, "1")
            if (!waitFrozen(uidDir, expected = true, FREEZE_POLL_TIMEOUT_MS)) {
                AppLog.w(TAG, "cgroup $uidDir not reported frozen 1 in time (keep lock, D-state may delay flag)")
            }

            // 防备份内存压力下被 lmkd 回收；原值落盘供 `:root` 重启后恢复
            val savedOom = HashMap<Int, Int>()
            for (pid in pidsOfUid(uid)) {
                readOomScoreAdj(pid)?.let { adj ->
                    savedOom[pid] = adj
                    writeOomScoreAdj(pid, -1000)
                }
            }
            writeMeta(uid, uidDir, savedOom)

            if (!mountDecoyLocked("decoy_$uid", "1\n", freezePath)) {
                // 替身没挂上说明锁不牢，回滚后交上层降级 SIGSTOP
                AppLog.w(TAG, "cgroup.freeze decoy not mounted for uid=$uid, rollback and fallback")
                thawCgroupLocked(uid, uidDir, savedOom)
                return false
            }

            val killFile = File(uidDir, "cgroup.kill")
            if (killFile.exists() && !mountDecoyLocked("kill_$uid", "0\n", killFile.absolutePath)) {
                // 裸 freeze 锁仍在，仍强于降级 SIGSTOP
                AppLog.w(TAG, "cgroup.kill decoy not mounted for uid=$uid, keep cgroup.freeze lock")
            }

            currentHold = CgroupHold(
                key = key,
                uid = uid,
                uidDir = uidDir,
                savedOom = savedOom,
            )
            AppLog.i(TAG, "frozen uid=$uid at $uidDir (${savedOom.size} procs oom-protected)")
            return true
        }
    }

    /** @return 替身已卸净且真实 `cgroup.freeze` 已确认解冻（或本就不存在冻结）。 */
    private fun thawCgroupLocked(
        uid: Int,
        uidDir: String?,
        oomToRestore: Map<Int, Int>,
    ): Boolean {
        val mountTargets = LinkedHashSet<String>()
        if (uidDir != null) {
            mountTargets += "$uidDir/cgroup.freeze"
            mountTargets += "$uidDir/cgroup.kill"
        }
        for (mp in mountPointSet()) {
            if (isDecoyPathForUid(mp, uid)) mountTargets += mp
        }

        var allUnmounted = true
        for (target in mountTargets) {
            if (!unmountAll(target)) allUnmounted = false
        }
        if (!allUnmounted) {
            AppLog.w(TAG, "some decoy mounts could not be removed for uid=$uid")
        }

        // 必须先确认真实文件已暴露（非挂载点）再写 0，否则写进替身文件就永远解不开
        val dir = uidDir ?: findUidCgroupDir(uid, allowCreate = false)
        var freezeOk = true
        if (dir != null) {
            val freezeFile = File(dir, "cgroup.freeze")
            if (freezeFile.exists()) {
                freezeOk = !isMountPoint(freezeFile.absolutePath)
                if (freezeOk) {
                    runCatching { writeCgroupValue(freezeFile, "0") }
                        .onFailure { AppLog.w(TAG, "write cgroup.freeze=0 failed for $uid: ${it.message}") }
                    freezeOk = waitFrozen(dir, expected = false, THAW_POLL_TIMEOUT_MS)
                }
                if (!freezeOk) AppLog.w(TAG, "cgroup.freeze of uid=$uid not confirmed thawed")
            }
        }

        // 校验 uid 防 PID 复用误改无关进程
        oomToRestore.forEach { (pid, adj) ->
            if (isProcessOwnedBy(pid, uid)) {
                writeOomScoreAdj(pid, adj)
            }
        }

        // 未完全恢复时保留对应凭据，供下次重试；uid 目录留给系统回收
        if (allUnmounted) {
            File(requireWorkDir(), "decoy_$uid").delete()
            File(requireWorkDir(), "kill_$uid").delete()
            if (freezeOk) File(requireWorkDir(), "meta_$uid").delete()
        }
        return allUnmounted && freezeOk
    }

    // ==================== 路径解析与文件状态 ====================

    /** 从 `/proc/self/mountinfo` 找 cgroup2 挂载点（不能写死 `/sys/fs/cgroup`：小米 HyperOS 挂在 `/dev/cg2_bpf`）。 */
    private fun cgroup2MountPoint(): String? {
        val lines = runCatching { File("/proc/self/mountinfo").readLines() }.getOrNull() ?: return null
        var fallback: String? = null
        for (line in lines) {
            val parts = line.split(' ')
            val sep = parts.indexOf("-")
            if (sep < 5 || parts.size <= sep + 1) continue
            if (parts[sep + 1] != "cgroup2") continue
            val mp = unescapeMountPath(parts[4])
            if (mp == "/sys/fs/cgroup") return mp
            if (fallback == null) fallback = mp
        }
        return fallback
    }

    private fun findUidCgroupDir(uid: Int, allowCreate: Boolean): String? {
        val mp = cgroup2MountPoint() ?: return null
        val candidates = LinkedHashSet<String>()
        candidates += "$mp/apps/uid_$uid"
        candidates += "$mp/uid_$uid"
        candidates += "$mp/system/uid_$uid"

        // 从运行中进程的 `0::` 路径推导父级 uid 目录（兼容 /apps 等厂商前缀）
        val cgPath = cgroupPathOfUid(uid)
        if (cgPath != null) {
            val parentRel = cgPath.substringBeforeLast('/', "")
            if (parentRel == "uid_$uid" || parentRel.endsWith("/uid_$uid")) {
                candidates += mp + "/" + parentRel.removePrefix("/")
            }
        }

        for (dir in candidates) {
            if (File(dir, "cgroup.freeze").exists()) return dir
        }

        if (allowCreate) {
            // 应用 0 进程时系统可能尚未建 uid_<uid> 目录：预建目录同样具备 cgroup.freeze，且新进程会直接落进来
            val createBases = ArrayList<String>()
            createBases += "$mp"
            if (File("$mp/apps").isDirectory) createBases += "$mp/apps"
            for (base in createBases) {
                val dir = File(base, "uid_$uid")
                runCatching { dir.mkdir() }
                if (File(dir, "cgroup.freeze").exists()) return dir.absolutePath
            }
        }
        return null
    }

    private fun cgroupPathOfUid(uid: Int): String? {
        for (pid in pidsOfUid(uid)) {
            val path = runCatching {
                File("/proc/$pid/cgroup").useLines { lines ->
                    lines.firstOrNull { it.startsWith("0::") }?.removePrefix("0::")?.trim()
                }
            }.getOrNull()
            if (!path.isNullOrEmpty()) return path
        }
        return null
    }

    private fun readFrozenFlag(uidDir: String): String? = runCatching {
        File(uidDir, "cgroup.events").useLines { lines ->
            lines.firstOrNull { it.startsWith("frozen ") }?.substringAfter(' ')?.trim()
        }
    }.getOrNull()

    private fun isFrozen(uidDir: String): Boolean = readFrozenFlag(uidDir) == "1"

    private fun waitFrozen(uidDir: String, expected: Boolean, timeoutMs: Long): Boolean {
        val target = if (expected) "1" else "0"
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (true) {
            val frozen = readFrozenFlag(uidDir)
            if (frozen == target) return true
            if (SystemClock.uptimeMillis() >= deadline) return false
            SystemClock.sleep(20)
        }
    }

    /** 兜底扫真实 `cgroup.freeze` 仍为 `1` 的 `uid_*` 目录，防无 meta、无挂载的残留。 */
    private fun scanFrozenUidDirs(): Set<Int> {
        val mp = cgroup2MountPoint() ?: return emptySet()
        val bases = listOf(mp, "$mp/apps").filter { File(it).isDirectory }
        val mountPoints = mountPointSet()
        val result = HashSet<Int>()
        for (base in bases) {
            val children = runCatching { File(base).list() }.getOrNull() ?: continue
            for (name in children) {
                val match = UID_DIR_REGEX.matchEntire(name) ?: continue
                val freezeFile = File(base, "$name/cgroup.freeze")
                if (!freezeFile.isFile || freezeFile.absolutePath in mountPoints) continue
                if (isFreezeEnabled(freezeFile)) match.groupValues[1].toIntOrNull()?.let(result::add)
            }
        }
        return result
    }

    private fun isFreezeEnabled(freezeFile: File): Boolean =
        runCatching { freezeFile.readText().trim() == "1" }.getOrDefault(false)

    // ==================== 挂载与替身操作 ====================

    /** 挂载替身文件并核实挂载点生效，最多尝试两次。 */
    private fun mountDecoyLocked(sourceName: String, content: String, targetPath: String): Boolean {
        if (isMountPoint(targetPath)) return true
        val source = File(requireWorkDir(), sourceName)
        writeDecoyFile(source, content)
        repeat(2) { attempt ->
            val result = runShell("mount --bind ${source.absolutePath} $targetPath")
            if (result.ok && isMountPoint(targetPath)) return true
            AppLog.w(TAG, "decoy mount missing on $targetPath (attempt ${attempt + 1}): ${result.reason()}")
        }
        return false
    }

    private fun unmountAll(target: String): Boolean {
        repeat(MAX_UMOUNT_LAYERS) {
            if (!isMountPoint(target)) return true
            val result = runShell("umount $target")
            if (!result.ok) {
                AppLog.w(TAG, "umount failed ($target): ${result.reason()}, try lazy umount")
                runShell("umount -l $target")
            }
            if (!isMountPoint(target)) return true
            SystemClock.sleep(15)
        }
        val clean = !isMountPoint(target)
        if (!clean) AppLog.w(TAG, "unable to fully unmount decoy at $target")
        return clean
    }

    private fun isMountPoint(path: String): Boolean = mountPointSet().contains(path)

    private fun mountPointSet(): Set<String> {
        val lines = runCatching { File("/proc/self/mountinfo").readLines() }.getOrNull() ?: return emptySet()
        val result = HashSet<String>(lines.size)
        for (line in lines) {
            val parts = line.split(' ')
            if (parts.size > 4) result += unescapeMountPath(parts[4])
        }
        return result
    }

    private fun unescapeMountPath(raw: String): String =
        raw.replace("\\040", " ").replace("\\011", "\t").replace("\\134", "\\")

    private fun isDecoyPathForUid(path: String, uid: Int): Boolean =
        path.contains("/uid_$uid/") &&
            (path.endsWith("/cgroup.freeze") || path.endsWith("/cgroup.kill"))

    private fun scanDecoyMountedUids(): Set<Int> {
        val lines = runCatching { File("/proc/self/mountinfo").readLines() }.getOrNull() ?: return emptySet()
        val result = HashSet<Int>()
        for (line in lines) {
            val parts = line.split(' ')
            if (parts.size <= 4) continue
            val match = DECOY_MOUNT_REGEX.find(unescapeMountPath(parts[4])) ?: continue
            match.groupValues[1].toIntOrNull()?.let(result::add)
        }
        return result
    }

    private fun writeDecoyFile(file: File, content: String) {
        requireWorkDir().mkdirs()
        runCatching { Os.chmod(requireWorkDir().absolutePath, 493) } // 0755，保证外部能遍历到挂载点
        writeCgroupValue(file, content)
        runCatching { Os.chmod(file.absolutePath, 438) } // 0666，保证 root 和 system 写入替身都返回成功
    }

    private fun writeCgroupValue(file: File, value: String) {
        FileOutputStream(file, false).use { it.write(value.toByteArray(Charsets.UTF_8)) }
    }

    // ==================== 元数据持久化（跨 :root 重启恢复 oom 原值） ====================

    private class MetaInfo(
        val uidDir: String?,
        val oom: Map<Int, Int>,
        val hasAny: Boolean,
    )

    private fun metaFile(uid: Int) = File(requireWorkDir(), "meta_$uid")

    /** 先写 `.tmp` 再改名，避免强杀留下半截文件；改名失败兜底直写。 */
    private fun writeTextAtomically(target: File, text: String) {
        val tmp = File(requireWorkDir(), target.name + ".tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(text, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun parsePidAdj(line: String): Pair<Int, Int>? {
        val pid = line.substringBefore('=').toIntOrNull()
        val adj = line.substringAfter('=', "").toIntOrNull()
        return if (pid != null && adj != null) pid to adj else null
    }

    private fun writeMeta(uid: Int, uidDir: String, oom: Map<Int, Int>) {
        runCatching {
            requireWorkDir().mkdirs()
            val text = buildString {
                appendLine("uidDir=$uidDir")
                oom.forEach { (pid, adj) -> appendLine("oom=$pid=$adj") }
            }
            writeTextAtomically(metaFile(uid), text)
        }.onFailure { AppLog.w(TAG, "write meta failed for uid=$uid", it) }
    }

    private fun readMeta(uid: Int): MetaInfo = runCatching {
        val f = metaFile(uid)
        if (!f.exists()) return MetaInfo(null, emptyMap(), false)
        val oom = HashMap<Int, Int>()
        var dir: String? = null
        f.readLines(Charsets.UTF_8).forEach { line ->
            when {
                line.startsWith("uidDir=") -> dir = line.removePrefix("uidDir=").trim()
                line.startsWith("oom=") ->
                    parsePidAdj(line.removePrefix("oom="))?.let { (pid, adj) -> oom[pid] = adj }
            }
        }
        MetaInfo(dir, oom, true)
    }.getOrDefault(MetaInfo(null, emptyMap(), false))

    private fun scanMetaUids(): Set<Int> {
        val names = runCatching { requireWorkDir().list() }.getOrNull() ?: return emptySet()
        val result = HashSet<Int>()
        for (name in names) {
            if (name.startsWith("meta_") && !name.endsWith(".tmp")) {
                name.removePrefix("meta_").toIntOrNull()?.let(result::add)
            }
        }
        return result
    }

    private fun cleanStaleTmpFiles() {
        val files = runCatching { requireWorkDir().listFiles() }.getOrNull() ?: return
        for (file in files) {
            if (file.name.endsWith(".tmp")) file.delete()
        }
    }

    // ==================== 降级 SIGSTOP ====================

    private fun signalOomFile(key: String): File =
        File(requireWorkDir(), "sig_${key.replace(UNSAFE_KEY_CHARS, "_")}.oom")

    private fun writeSignalOom(key: String, saved: Map<Int, Int>) {
        runCatching {
            requireWorkDir().mkdirs()
            val text = saved.entries.joinToString("\n") { "${it.key}=${it.value}" }
            writeTextAtomically(signalOomFile(key), text)
        }.onFailure { AppLog.w(TAG, "write signal oom meta failed for $key", it) }
    }

    private fun readSignalOom(key: String): Map<Int, Int> {
        if (!::workDir.isInitialized) return emptyMap()
        return runCatching {
            val f = signalOomFile(key)
            if (f.isFile) f.readLines(Charsets.UTF_8).mapNotNull(::parsePidAdj).toMap() else emptyMap()
        }.getOrDefault(emptyMap())
    }

    private fun pauseBySignal(key: String, packageName: String, uid: Int): Boolean {
        synchronized(lock) {
            val saved = HashMap<Int, Int>()
            var stopped = 0
            val deadline = SystemClock.uptimeMillis() + SIGSTOP_SETTLE_TIMEOUT_MS

            do {
                val targets = pidsOfPackage(uid, packageName)
                if (targets.isEmpty()) break
                var dirty = false
                for (pid in targets) {
                    if (!saved.containsKey(pid)) {
                        val adj = readOomScoreAdj(pid)
                        if (adj != null) {
                            saved[pid] = adj
                            dirty = true
                            writeOomScoreAdj(pid, -1000)
                        }
                    }
                    runCatching { Os.kill(pid, OsConstants.SIGSTOP) }
                }
                if (dirty) writeSignalOom(key, saved)
                stopped = targets.count { isStoppedState(it) }
                if (stopped == targets.size) break
                SystemClock.sleep(50)
            } while (SystemClock.uptimeMillis() < deadline)

            signalSavedOom[key] = saved
            AppLog.i(TAG, "fallback SIGSTOP for $packageName uid=$uid: $stopped procs stopped")
            // 容错判据：只要停住了部分进程就算暂停成功
            return stopped > 0
        }
    }

    private fun resumeBySignalLocked(key: String, packageName: String, uid: Int?) {
        val saved = HashMap<Int, Int>()
        if (::workDir.isInitialized) {
            saved.putAll(readSignalOom(key))
            signalOomFile(key).delete()
        }
        signalSavedOom.remove(key)?.let(saved::putAll)

        val pids = if (uid != null) pidsOfPackage(uid, packageName) else emptyList()
        pids.forEach { pid ->
            runCatching { Os.kill(pid, OsConstants.SIGCONT) }
        }
        saved.forEach { (pid, adj) ->
            if (isProcessOwnedBy(pid, uid)) writeOomScoreAdj(pid, adj)
        }
    }

    // ==================== /proc 辅助 ====================

    private fun pidsOfUid(uid: Int): List<Int> {
        val names = runCatching { File("/proc").list() }.getOrNull() ?: return emptyList()
        val result = ArrayList<Int>()
        for (name in names) {
            val pid = name.toIntOrNull() ?: continue
            if (isProcessOwnedBy(pid, uid)) result += pid
        }
        return result
    }

    private fun isProcessOwnedBy(pid: Int, expectedUid: Int?): Boolean {
        if (expectedUid == null) return false
        return runCatching { Os.stat("/proc/$pid").st_uid == expectedUid }.getOrDefault(false)
    }

    private fun pidsOfPackage(uid: Int, packageName: String): List<Int> =
        pidsOfUid(uid).filter { pid ->
            val cmdline = runCatching {
                File("/proc/$pid/cmdline").readText().substringBefore('\u0000')
            }.getOrDefault("")
            cmdline == packageName || cmdline.startsWith("$packageName:")
        }

    private fun isStoppedState(pid: Int): Boolean = runCatching {
        val stat = File("/proc/$pid/stat").readText()
        val closeParen = stat.lastIndexOf(')')
        if (closeParen < 0 || closeParen + 2 >= stat.length) return false
        val state = stat[closeParen + 2]
        state == 'T' || state == 't'
    }.getOrDefault(false)

    private fun readOomScoreAdj(pid: Int): Int? = runCatching {
        File("/proc/$pid/oom_score_adj").readText().trim().toIntOrNull()
    }.getOrNull()

    private fun writeOomScoreAdj(pid: Int, value: Int) {
        runCatching { File("/proc/$pid/oom_score_adj").writeText(value.toString()) }
    }
}
