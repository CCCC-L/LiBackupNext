package com.cc.libackupnext.e2e

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cc.libackupnext.App
import com.cc.libackupnext.data.AppInfo
import com.cc.libackupnext.data.BackupEntry
import com.cc.libackupnext.data.BackupGroup
import com.cc.libackupnext.data.BackupProgress
import com.cc.libackupnext.data.SnapshotKind
import com.cc.libackupnext.data.dirAppInfo
import com.cc.libackupnext.data.kind
import com.cc.libackupnext.service.di.AppContainer
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 端到端验证（直接驱动 App.container 的真实备份/恢复链路）：
 * 1. Termux：备份 -> pm uninstall 卸载干净 -> 恢复（APK 重装 + 数据回写）-> 全量校验。
 * 2. 文件夹（跨属主跨权限 + 空目录 + 完全空白顶层目录）：备份 -> 原地破坏覆盖恢复 / rm -rf 后恢复。
 */
@RunWith(AndroidJUnit4::class)
class OwnershipE2ETest {

    private data class NodeMeta(val mode: Int, val uid: Int, val gid: Int, val type: String)

    companion object {
        private const val TAG = "OwnershipE2E"
    }

    private fun log(msg: String) {
        Log.i(TAG, msg)
        println("[$TAG] $msg")
    }

    private fun shell(cmd: String, check: Boolean = true): List<String> {
        val out = ArrayList<String>()
        val err = ArrayList<String>()
        val r = Shell.cmd(cmd).to(out, err).exec()
        if (check && !r.isSuccess) {
            throw IllegalStateException(
                "root shell failed (${r.code}): $cmd\nERR=${err.joinToString("\n")}\nOUT=${out.take(15).joinToString("\n")}"
            )
        }
        return out
    }

    private fun su(cmd: String): String = shell(cmd).joinToString("\n").trim()

    private fun existsAsRoot(path: String): Boolean =
        su("[ -e '$path' ] && echo 1 || echo 0") == "1"

    /** pm path 在包未安装时退出码为 1，不能用 su() 的非零即抛封装。 */
    private fun pmPath(pkg: String): String =
        shell("pm path '$pkg'", check = false).joinToString("\n").trim()

    private fun pidOf(pkg: String): String =
        shell("pidof '$pkg'", check = false).joinToString(" ").trim()

    private fun modeOf(path: String): Int = su("stat -c '%a' '$path'").toInt()

    private fun selinuxCtx(path: String): String = su("ls -Zd '$path'").substringBefore(' ')

    /** toybox find -exec {} + 在长路径下会 E2BIG(126)，统一用 -print0 | xargs -0 -n 128 分批。 */
    private fun findPrunedCmd(root: String, extra: String = ""): String =
        "find '$root' -path '$root/cache' -prune -o -path '$root/code_cache' -prune -o $extra-print0"

    /** 排除 cache / code_cache 的全量 lstat 快照（toybox stat 默认 lstat，软链接取链接自身属性）。 */
    private fun statMap(root: String): Map<String, NodeMeta> {
        val lines = shell("${findPrunedCmd(root)} | xargs -0 -n 128 stat -c '%a|%u|%g|%F|%n'")
        val map = LinkedHashMap<String, NodeMeta>()
        for (line in lines) {
            if (line.isBlank()) continue
            val p = line.split('|', limit = 5)
            if (p.size < 5) continue
            map[p[4]] = NodeMeta(p[0].toInt(), p[1].toInt(), p[2].toInt(), p[3])
        }
        return map
    }

    /** 排除 cache / code_cache 的普通文件 sha256：path -> sha256。 */
    private fun shaMap(root: String): Map<String, String> {
        val lines = shell("${findPrunedCmd(root, "-type f ")} | xargs -0 -n 128 sha256sum")
        val map = HashMap<String, String>()
        for (line in lines) {
            if (line.length > 66 && line[64] == ' ' && line[65] == ' ') {
                map[line.substring(66)] = line.substring(0, 64)
            }
        }
        return map
    }

    /**
     * 比对节点集合（缺失与多余都不允许）、类型、mode 与归属。
     * expectedUid/expectedGid 返回 null 时回退用快照基线 [NodeMeta.uid]/[NodeMeta.gid]。
     */
    private fun assertTreeMatches(
        label: String,
        before: Map<String, NodeMeta>,
        after: Map<String, NodeMeta>,
        expectedUid: (path: String) -> Int? = { null },
        expectedGid: (path: String) -> Int? = { null }
    ) {
        val missing = before.keys - after.keys
        assertTrue("$label 丢失节点 (${missing.size}): ${missing.take(20)}", missing.isEmpty())
        val extra = after.keys - before.keys
        assertTrue("$label 多出节点 (${extra.size}): ${extra.take(20)}", extra.isEmpty())

        val mismatches = ArrayList<String>()
        for ((path, b) in before) {
            val a = after[path] ?: continue
            if (a.type != b.type) {
                mismatches += "$path 类型 $b vs $a"
                continue
            }
            if (a.mode != b.mode) {
                mismatches += "$path mode 期望 ${b.mode} 实际 ${a.mode}"
            }
            val wantUid = expectedUid(path) ?: b.uid
            if (a.uid != wantUid) mismatches += "$path uid 期望 $wantUid 实际 ${a.uid}"
            val wantGid = expectedGid(path) ?: b.gid
            if (a.gid != wantGid) mismatches += "$path gid 期望 $wantGid 实际 ${a.gid}"
        }
        log("$label 校验: 节点数=${before.size}, 不一致=${mismatches.size}")
        if (mismatches.isNotEmpty()) {
            fail("$label 权限/属主不一致 (${mismatches.size} 条):\n" + mismatches.take(40).joinToString("\n"))
        }
    }

    private fun assertNodeMeta(label: String, meta: NodeMeta?, mode: Int, uid: Int, gid: Int) {
        val m = checkNotNull(meta) { "$label 基线节点不存在" }
        assertEquals("$label mode", mode, m.mode)
        assertEquals("$label uid", uid, m.uid)
        assertEquals("$label gid", gid, m.gid)
    }

    private fun assertShaMatches(label: String, before: Map<String, String>, after: Map<String, String>) {
        val diffs = before.mapNotNull { (path, h) ->
            val h2 = after[path]
            if (h2 != h) "$path sha 不一致 ($h vs $h2)" else null
        }
        log("$label 内容 sha256 校验: 文件数=${before.size}, 不一致=${diffs.size}")
        if (diffs.isNotEmpty()) {
            fail("$label 内容不一致 (${diffs.size} 条):\n" + diffs.take(30).joinToString("\n"))
        }
    }

    private fun progressLogger(tag: String): (BackupProgress) -> Unit = { p ->
        if (p.full || p.state == "done" || p.state == "failed" || p.state == "skipped") {
            log("[$tag][progress] stage=${p.stage} state=${p.state} files=${p.files} err=${p.errors} reason=${p.reason}")
        }
    }

    private suspend fun backupAndFindEntry(
        container: AppContainer,
        appInfo: AppInfo,
        groups: Set<BackupGroup>,
        requiredKinds: Set<SnapshotKind>
    ): BackupEntry {
        val beforeIds = container.reader.listSnapshots(appInfo.packageName).getOrThrow().map { it.id }.toSet()
        log("开始备份 ${appInfo.packageName} groups=$groups")
        val t0 = System.currentTimeMillis()
        val res = container.backup.backup(
            app = appInfo,
            groups = groups,
            onProgress = progressLogger("backup:${appInfo.packageName}"),
            operationId = System.currentTimeMillis()
        )
        if (!res.isSuccess) {
            throw IllegalStateException("备份失败 ${appInfo.packageName}: ${res.exceptionOrNull()?.stackTraceToString()}")
        }
        log("备份成功 ${appInfo.packageName} 耗时 ${System.currentTimeMillis() - t0}ms")

        val entries = container.reader.loadEntries(appInfo.packageName, appInfo.name).getOrThrow()
        val found = entries.filter { e -> e.snapshots.any { it.id !in beforeIds } }
            .maxByOrNull { it.time }
            ?: throw IllegalStateException("备份后未在仓库找到新备份行：${appInfo.packageName}")
        val kinds = found.snapshots.mapNotNull { it.kind() }.toSet()
        log("新备份行 time=${found.time} kinds=$kinds sizes=${found.snapshots.map { "${it.kind()}:${it.size}" }}")
        for (k in requiredKinds) {
            assertTrue("新备份行缺少快照类型 $k（实际 $kinds）", k in kinds)
        }
        return found
    }

    // ==================== 1. Termux：备份 -> 卸载 -> 恢复 ====================

    @Test(timeout = 1_200_000)
    fun termuxUninstallThenRestore(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val container = (context.applicationContext as App).container

        assertEquals("测试进程需要 root 可用", "0", su("id -u"))

        val pkg = "com.termux"
        if (pmPath(pkg).isBlank()) {
            // 若上一轮测试中途失败导致 Termux 仍处卸载状态，先用仓库最新完整备份恢复回初始态
            log("Termux 当前未安装，先用仓库最新完整备份恢复")
            val lastEntry = container.reader.loadEntries(pkg, "Termux").getOrThrow()
                .filter { e ->
                    val kinds = e.snapshots.mapNotNull { it.kind() }.toSet()
                    setOf(SnapshotKind.APK, SnapshotKind.USER, SnapshotKind.USER_DE, SnapshotKind.DATA).all { it in kinds }
                }
                .maxByOrNull { it.time }
                ?: throw IllegalStateException("仓库中找不到 Termux 完整备份，无法自愈")
            val appInfo = AppInfo(
                name = "Termux",
                packageName = pkg,
                version = "",
                versionCode = 0L,
                userId = 0,
                onlyInBackup = true
            )
            val r = container.restore.restore(
                app = appInfo,
                entry = lastEntry,
                groups = setOf(BackupGroup.APK, BackupGroup.USER, BackupGroup.DATA),
                installed = false,
                onProgress = progressLogger("selfHeal:$pkg")
            )
            assertTrue("自愈恢复应成功: ${r.exceptionOrNull()}", r.isSuccess)
            Thread.sleep(2000)
        }
        assertTrue("Termux 应处于已安装初始态", pmPath(pkg).isNotBlank())

        val versionName = su("dumpsys package $pkg | grep versionName= | head -n 1 | cut -d= -f2")
        val versionCode = su("dumpsys package $pkg | grep versionCode= | head -n 1").let { line ->
            Regex("""versionCode=(\d+)""").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        }
        val userRoot = "/data/user/0/$pkg"
        val deRoot = "/data/user_de/0/$pkg"
        val extRoot = "/data/media/0/Android/data/$pkg"
        val oldUid = su("stat -c '%u' '$userRoot'").toInt()
        log("Termux 当前 version=$versionName oldUid=$oldUid")

        // 1) 造标记数据（files / shared_prefs / user_de / Android data，含空目录与特殊权限）
        su(listOf(
            "mkdir -p $userRoot/files/restore_marker/nested $userRoot/files/restore_marker/empty_inner",
            "printf '%s' 'TERMUX_PROOF_20261231_ABC' > $userRoot/files/restore_marker/proof.txt",
            "printf '%s\\n' '#!/system/bin/sh' 'echo marker-ok' > $userRoot/files/restore_marker/exec_marker.sh",
            "printf '%s' 'deep-payload-12345' > $userRoot/files/restore_marker/nested/deep.txt",
            "printf '%s' '<map><string name=\"marker\">pref-777</string></map>' > $userRoot/shared_prefs/restore_pref.xml",
            "mkdir -p $deRoot/files $extRoot/marker_dir",
            "printf '%s' 'de-marker-67890' > $deRoot/files/de_marker.txt",
            "printf '%s' 'ext-data-marker-24680' > $extRoot/marker_dir/ext_marker.txt",
            "chown -R $oldUid:$oldUid $userRoot/files/restore_marker $userRoot/shared_prefs/restore_pref.xml $deRoot/files",
            "chmod 0751 $userRoot/files/restore_marker",
            "chmod 0703 $userRoot/files/restore_marker/nested",
            "chmod 0713 $userRoot/files/restore_marker/empty_inner",
            "chmod 0640 $userRoot/files/restore_marker/proof.txt",
            "chmod 0755 $userRoot/files/restore_marker/exec_marker.sh",
            "chmod 0604 $userRoot/files/restore_marker/nested/deep.txt",
            "chmod 0660 $userRoot/shared_prefs/restore_pref.xml",
            "chmod 0751 $deRoot/files",
            "chmod 0600 $deRoot/files/de_marker.txt",
            "chown -R $oldUid:1078 $extRoot",
            "chmod 2770 $extRoot $extRoot/marker_dir",
            "chmod 0660 $extRoot/marker_dir/ext_marker.txt"
        ).joinToString("; "))

        val beforeU = statMap(userRoot)
        val beforeDE = statMap(deRoot)
        val beforeEXT = statMap(extRoot)
        val shaU = shaMap(userRoot)
        val shaDE = shaMap(deRoot)
        val shaEXT = shaMap(extRoot)
        log("备份前统计: USER=${beforeU.size} 节点(${shaU.size} 文件), DE=${beforeDE.size} 节点, EXT=${beforeEXT.size} 节点")
        assertTrue("Termux USER 备份不应为空", beforeU.size > 100)

        // 2) 备份
        val appInfo = AppInfo(
            name = "Termux",
            packageName = pkg,
            version = versionName,
            versionCode = versionCode,
            userId = 0,
            onlyInBackup = false
        )
        val groups = setOf(BackupGroup.APK, BackupGroup.USER, BackupGroup.DATA)
        val entry = backupAndFindEntry(
            container, appInfo, groups,
            setOf(SnapshotKind.APK, SnapshotKind.USER, SnapshotKind.USER_DE, SnapshotKind.DATA)
        )

        // 3) 卸载并确认数据真的清空（残留的 user_de / 外部 data 一并清掉，测纯从零恢复）
        log("开始卸载 $pkg")
        val unOut = shell("pm uninstall --user 0 $pkg").joinToString(" ")
        log("pm uninstall 输出: $unOut")
        assertTrue("pm uninstall 应返回 Success: $unOut", unOut.contains("Success"))
        Thread.sleep(1500)
        assertEquals("卸载后 pm path 应为空", "", pmPath(pkg))
        assertFalse("卸载后 $userRoot 应不存在", existsAsRoot(userRoot))
        su("rm -rf '$deRoot' '$extRoot'")

        // 4) 恢复（installed=false，自动先装 APK 再按新 uid 回写数据）
        log("开始恢复（卸载后 installed=false）$pkg")
        val tRestore = System.currentTimeMillis()
        val restoreRes = container.restore.restore(
            app = appInfo.copy(onlyInBackup = true),
            entry = entry,
            groups = groups,
            installed = false,
            onProgress = progressLogger("restore:$pkg")
        )
        log("restore 返回 isSuccess=${restoreRes.isSuccess} 耗时 ${System.currentTimeMillis() - tRestore}ms err=${restoreRes.exceptionOrNull()}")
        assertTrue("恢复失败: ${restoreRes.exceptionOrNull()?.stackTraceToString()}", restoreRes.isSuccess)
        assertFalse("未勾选 SSAID 时不应要求重启", restoreRes.getOrThrow())

        // 5) 安装与新 uid 校验
        assertTrue("恢复后 pm path 应非空", pmPath(pkg).isNotBlank())
        val uidLine = su("pm list packages -U $pkg")
        val newUid = Regex("""uid:(\d+)""").find(uidLine)?.groupValues?.get(1)?.toInt()
            ?: throw IllegalStateException("拿不到恢复后 uid: $uidLine")
        log("恢复后 Termux 新 uid=$newUid（卸载前 $oldUid）")
        assertEquals("根目录属主应与 PM 分配的新 uid 一致", "$newUid:$newUid", su("stat -c '%u:%g' '$userRoot'"))
        assertEquals("versionName 应与备份前一致", versionName,
            su("dumpsys package $pkg | grep versionName= | head -n 1 | cut -d= -f2"))

        // 6) 内容与空目录抽查（精确 mode/uid/gid/多余节点由下方全量 assertTreeMatches 覆盖）
        assertEquals("TERMUX_PROOF_20261231_ABC", su("cat $userRoot/files/restore_marker/proof.txt"))
        assertEquals("deep-payload-12345", su("cat $userRoot/files/restore_marker/nested/deep.txt"))
        assertEquals("pref-777", Regex("""pref-\d+""").find(su("cat $userRoot/shared_prefs/restore_pref.xml"))?.value)
        assertEquals("de-marker-67890", su("cat $deRoot/files/de_marker.txt"))
        assertEquals("ext-data-marker-24680", su("cat $extRoot/marker_dir/ext_marker.txt"))
        assertEquals("空目录恢复后应为空", "", su("ls -A '$userRoot/files/restore_marker/empty_inner'"))

        // 7) 全量模式 / 属主 / 内容哈希对比
        assertTreeMatches("Termux USER", beforeU, statMap(userRoot), { newUid }, { newUid })
        assertTreeMatches("Termux USER_DE", beforeDE, statMap(deRoot), { newUid }, { newUid })
        assertTreeMatches("Termux DATA(Android/data)", beforeEXT, statMap(extRoot), { newUid }, { 1078 })
        assertShaMatches("Termux USER", shaU, shaMap(userRoot))
        assertShaMatches("Termux USER_DE", shaDE, shaMap(deRoot))
        assertShaMatches("Termux DATA(Android/data)", shaEXT, shaMap(extRoot))

        // 8) SELinux 上下文：USER 文件类别与根目录（installd 给新 uid 分配的类别）一致；EXT 与平台父目录一致
        val rootCtx = selinuxCtx(userRoot)
        log("USER 根目录 SELinux ctx=$rootCtx")
        for (sample in listOf(
            "$userRoot/files/restore_marker/proof.txt",
            "$userRoot/files/restore_marker/exec_marker.sh",
            "$userRoot/files/usr/bin/sh",
            "$userRoot/shared_prefs/restore_pref.xml"
        )) {
            assertEquals("SELinux 上下文应与根目录一致: $sample", rootCtx, selinuxCtx(sample))
        }
        val extParentCtx = selinuxCtx("/data/media/0/Android/data")
        val extRootCtx = selinuxCtx(extRoot)
        val extCtx = selinuxCtx("$extRoot/marker_dir/ext_marker.txt")
        log("EXT 父目录 ctx=$extParentCtx 根目录 ctx=$extRootCtx 标记文件 ctx=$extCtx")
        assertEquals("外部数据根目录 SELinux 上下文应与平台 Android/data 父目录一致", extParentCtx, extRootCtx)
        assertEquals("外部数据标记文件 SELinux 上下文应与根目录一致", extRootCtx, extCtx)

        // 9) 冷启动冒烟测试：进程能起来且不闪退
        val component = su("cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER $pkg | tail -n 1")
        log("启动 Termux: $component")
        assertTrue("应能解析出 Termux 启动 Activity", component.contains("/"))
        val startOut = shell("am start -n '$component'", check = false).joinToString("\n")
        log("am start 输出: $startOut")
        assertFalse("am start 不应报错: $startOut", startOut.contains("Error:"))
        Thread.sleep(6000)
        val pid = pidOf(pkg)
        log("Termux 启动后 pid=$pid")
        assertTrue("Termux 冷启动后进程应存活", pid.isNotBlank())
        shell("am force-stop $pkg", check = false)

        log("TERMUX_E2E_RESULT: PASS (oldUid=$oldUid, newUid=$newUid)")
    }

    // ==================== 2. 文件夹（跨属主跨权限 + 空目录 + 全空目录） ====================

    @Test(timeout = 900_000)
    fun folderOwnershipAndEmptyDirsRestore(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val container = (context.applicationContext as App).container

        assertEquals("测试进程需要 root 可用", "0", su("id -u"))
        val base = "/data/local/tmp/owntest"
        val emptyBase = "/data/local/tmp/owntest_empty_root"

        // 1) 从零自建 fixture（不依赖磁盘上已有的目录），一次性声明各节点的最终属主与权限
        su(listOf(
            "rm -rf '$base' '$emptyBase'",
            "mkdir -p '$base/sub_shell' '$base/sub_system/nested' '$base/sub_sgid' '$base/sub_media'",
            "mkdir -p '$base/sub_root_only_mode' '$base/sub_appuid'",
            "mkdir -p '$base/empty_a' '$base/empty_b' '$base/sub_system/empty_nested' '$base/sub_shell/empty_c' '$emptyBase'",
            "printf '%s\\n' 'hello-shell' > '$base/sub_shell/a.txt'",
            "printf '%s\\n' 'hidden' > '$base/sub_shell/.hidden'",
            "ln -s sub_shell '$base/link_to_sub'",
            "printf '%s\\n' 'sys' > '$base/sub_system/nested/s.txt'",
            "printf '%s\\n' 'sgid' > '$base/sub_sgid/sgid.txt'",
            "printf '%s\\n' 'media' > '$base/sub_media/m.txt'",
            "printf '%s\\n' 'app' > '$base/sub_appuid/app.txt'",
            "printf '%s\\n' 'top' > '$base/top.txt'",
            "printf '%s\\n' '#!/system/bin/sh' 'echo ok' > '$base/exec.sh'",
            "chown 0:0 '$base'",
            "chmod 0750 '$base'",
            "chown -R 2000:2000 '$base/sub_shell'",
            "chown 0:0 '$base/sub_shell/.hidden'",
            "chmod 0771 '$base/sub_shell'",
            "chmod 0640 '$base/sub_shell/a.txt'",
            "chmod 0600 '$base/sub_shell/.hidden'",
            "chown -R 1000:1000 '$base/sub_system'",
            "chown 1000:2000 '$base/sub_system/nested'",
            "chmod 0700 '$base/sub_system'",
            "chmod 2770 '$base/sub_system/nested'",
            "chmod 0660 '$base/sub_system/nested/s.txt'",
            "chown -R 0:2000 '$base/sub_sgid'",
            "chmod 2751 '$base/sub_sgid'",
            "chmod 0640 '$base/sub_sgid/sgid.txt'",
            "chown -R 1023:1023 '$base/sub_media'",
            "chmod 0755 '$base/sub_media'",
            "chmod 0664 '$base/sub_media/m.txt'",
            "chmod 0777 '$base/sub_root_only_mode'",
            "chown -R 10123:10123 '$base/sub_appuid'",
            "chmod 0711 '$base/sub_appuid'",
            "chmod 0600 '$base/sub_appuid/app.txt'",
            "chmod 0644 '$base/top.txt'",
            "chown 2000:2000 '$base/exec.sh'",
            "chmod 4755 '$base/exec.sh'",
            "chown -h 2000:2000 '$base/link_to_sub'",
            "chown 2000:2000 '$base/empty_a'",
            "chown 1000:1000 '$base/empty_b'",
            "chown 1000:2000 '$base/sub_system/empty_nested'",
            "chown 2000:2000 '$base/sub_shell/empty_c'",
            "chmod 0754 '$base/empty_a'",
            "chmod 0711 '$base/empty_b'",
            "chmod 2755 '$base/sub_system/empty_nested'",
            "chmod 0702 '$base/sub_shell/empty_c'",
            "chown 2000:2000 '$emptyBase'",
            "chmod 0753 '$emptyBase'"
        ).joinToString("; "))

        val beforeBase = statMap(base)
        val shaBase = shaMap(base)
        val beforeEmpty = statMap(emptyBase)
        log("owntest 基线: ${beforeBase.size} 节点, ${shaBase.size} 文件; 空白目录 emptyBase 节点数=${beforeEmpty.size}")

        // 基线绝对值自检（证明 fixture 本身没造错，后续 assertTreeMatches 再证明恢复结果与基线一致）
        assertEquals("完全空白目录在磁盘上应只有根节点自己", 1, beforeEmpty.size)
        assertNodeMeta("顶层目录", beforeBase[base], 750, 0, 0)
        assertNodeMeta("顶层全空目录", beforeEmpty[emptyBase], 753, 2000, 2000)
        assertNodeMeta("setuid 脚本", beforeBase["$base/exec.sh"], 4755, 2000, 2000)
        assertNodeMeta("setgid 目录", beforeBase["$base/sub_sgid"], 2751, 0, 2000)
        assertNodeMeta("空目录 empty_a", beforeBase["$base/empty_a"], 754, 2000, 2000)
        assertNodeMeta("空目录 empty_b", beforeBase["$base/empty_b"], 711, 1000, 1000)
        assertNodeMeta("空目录 empty_nested", beforeBase["$base/sub_system/empty_nested"], 2755, 1000, 2000)
        assertNodeMeta("空目录 empty_c", beforeBase["$base/sub_shell/empty_c"], 702, 2000, 2000)

        // 2) 备份两个目录
        val app1 = dirAppInfo(base, userId = 0, onlyInBackup = false)
        val app2 = dirAppInfo(emptyBase, userId = 0, onlyInBackup = false)
        val dirGroups = setOf(BackupGroup.DIR)
        val entry1 = backupAndFindEntry(container, app1, dirGroups, setOf(SnapshotKind.DIR))
        val entry2 = backupAndFindEntry(container, app2, dirGroups, setOf(SnapshotKind.DIR))

        // uid>=10000 在 Recorded 下按设计跳过 chown：原地覆盖保持破坏后的 0:0，删除重建出来也是 root:root
        val appSubPrefix = "$base/sub_appuid"
        val expectedAppSubOwner: (String) -> Int? = { p ->
            if (p == appSubPrefix || p.startsWith("$appSubPrefix/")) 0 else null
        }

        // ---- 场景 A：原地破坏属主/权限/内容，不删目录，覆盖恢复 ----
        log("场景 A: 原地破坏 $base 权限属主后覆盖恢复")
        su(listOf(
            "chown -R 0:0 '$base'",
            "chown -h 0:0 '$base/link_to_sub'",
            "find '$base' -type d -exec chmod 0700 {} +",
            "find '$base' -type f -exec chmod 0600 {} +",
            "printf '%s' 'CORRUPTED' >> '$base/top.txt'",
            "chown 0:0 '$emptyBase'",
            "chmod 0700 '$emptyBase'"
        ).joinToString("; "))
        assertEquals("破坏后顶层 mode 应为 700", 700, modeOf(base))

        val rA = container.restore.restore(app1, entry1, dirGroups, installed = true, onProgress = progressLogger("restoreA"))
        assertTrue("场景 A 目录恢复失败: ${rA.exceptionOrNull()?.stackTraceToString()}", rA.isSuccess)
        assertTreeMatches("owntest 场景A", beforeBase, statMap(base), expectedAppSubOwner, expectedAppSubOwner)
        assertShaMatches("owntest 场景A", shaBase, shaMap(base))

        val rEmptyA = container.restore.restore(app2, entry2, dirGroups, installed = true)
        assertTrue("空白目录原地覆盖恢复失败: ${rEmptyA.exceptionOrNull()}", rEmptyA.isSuccess)
        assertTreeMatches("空白顶层目录场景A", beforeEmpty, statMap(emptyBase))

        // ---- 场景 B：rm -rf 整目录删除后恢复 ----
        log("场景 B: rm -rf 删除后恢复")
        su("rm -rf '$base' '$emptyBase'")
        assertFalse(existsAsRoot(base))
        assertFalse(existsAsRoot(emptyBase))

        val rB = container.restore.restore(app1, entry1, dirGroups, installed = false, onProgress = progressLogger("restoreB"))
        assertTrue("场景 B 目录恢复失败: ${rB.exceptionOrNull()?.stackTraceToString()}", rB.isSuccess)
        val rEmptyB = container.restore.restore(app2, entry2, dirGroups, installed = false)
        assertTrue("空白目录删除后恢复失败: ${rEmptyB.exceptionOrNull()}", rEmptyB.isSuccess)

        assertTreeMatches("owntest 场景B(删除重建)", beforeBase, statMap(base), expectedAppSubOwner, expectedAppSubOwner)
        assertShaMatches("owntest 场景B", shaBase, shaMap(base))
        assertTreeMatches("空白顶层目录场景B", beforeEmpty, statMap(emptyBase))

        log("FOLDER_E2E_RESULT: PASS")
    }
}
