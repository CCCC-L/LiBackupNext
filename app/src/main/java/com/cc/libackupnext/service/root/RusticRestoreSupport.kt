package com.cc.libackupnext.service.root

import android.content.Context
import com.cc.libackupnext.data.SnapshotKind
import com.cc.libackupnext.data.json.RestoreOwner
import com.cc.libackupnext.data.json.RestoreTreeItem
import com.cc.libackupnext.data.json.RestoreTreeRequest
import com.cc.libackupnext.service.json.AppJson
import com.cc.libackupnext.service.json.toJsonText
import com.cc.libackupnext.util.AppLog
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.nio.ByteBuffer

/**
 * 恢复的底层动作：把快照解到目标路径，并按归属策略处理 SELinux 标签与目录权限（原生收尾优先，未完成回退 shell）。
 *
 * cacheDir（临时解包目录）、nativeError（提前短路）、nativeRestore 均由构造注入，不读全局状态。
 */
internal class RusticRestoreSupport(
    private val context: Context,
    private val nativeError: String?,
    private val nativeRestore: (ByteBuffer) -> Int,
) {

    /** 从仓库里取回备份文件原文；坏文件抛 IllegalArgumentException 让调用方标成「跳过」。 */
    fun loadJsonFromRepo(id: String, kind: String): String {
        val (dir, text) = unpackSnapshot(id, kind)
        dir.deleteRecursively()
        return text
    }

    /**
     * 把系统数据快照解到临时目录，返回这个目录 —— **调用方负责删**。
     *
     * 和 [loadJsonFromRepo] 的区别：彩信的附件是独立文件，不能只把 JSON 读成字符串。
     */
    fun loadSystemDirFromRepo(id: String, kind: SnapshotKind): File =
        unpackSnapshot(id, kind.key).first

    /**
     * 把单文件快照解到 cacheDir 下的临时目录，校验里面确实有个能解析的 JSON 对象。
     *
     * 返回「目录 to JSON 原文」，目录**由调用方负责删**。失败时这里自己删干净再抛。
     */
    private fun unpackSnapshot(id: String, key: String): Pair<File, String> {
        val dir = File(context.cacheDir, "restore_$key").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            val error = restoreTo(id, dir.absolutePath, delete = false)
            if (error.isNotBlank()) throw IllegalStateException(error)

            // 快照里一定有一个 <key>.json（导出时就是这么写的）
            val text = try {
                File(dir, "$key.json").readText()
            } catch (t: Throwable) {
                throw IllegalArgumentException()
            }
            // 先确认是个 JSON 对象，再交给各 handler 按类型解码
            if (runCatching { AppJson.parseToJsonElement(text).jsonObject }.isFailure) {
                throw IllegalArgumentException()
            }
            return dir to text
        } catch (t: Throwable) {
            dir.deleteRecursively()
            throw t
        }
    }

    /**
     * 把一个快照解到 [dest]，并收尾 [target] 的归属、SELinux 标签与目录权限。
     *
     * 普通目录 / 应用数据快照带顶层目录名，[dest] 默认取 [target] 的父目录；导出图标等解包根即目标自身的场景传 `dest = target`。
     * 内部存储卷根（[volumeRoot] = true，平铺快照）强制解到 [target] 自身并忽略 [parentContext]。
     * 收尾由 Rust 在解包时完成（仅 [RestoreOwner.Fixed] 应用 dirMode / 标签），未完成时回退 shell `fixupTree`；
     * 但卷根绝不回退（`chcon -R` / `chmod -R` 会改到卷下现有非快照目录），直接报错返回。
     *
     * @param stage 快照类型，Rust 侧用它给字节进度帧标 stage
     * @param delete 恢复后删掉 [dest] 里快照没有的文件。**里面还有别的东西时绝不能开**
     * @param parentContext 用父目录的 SELinux 上下文（普通卷内目录传 true）
     * @param dirMode 目录权限覆盖（八进制字符串如 "2770"）；null = 用快照目录权限
     * @param volumeRoot 是否为内部存储卷根平铺快照恢复
     * @return 出错时返回给用户看的说明，成功返回 null
     */
    fun restoreTree(
        snapshotId: String,
        target: File,
        owner: RestoreOwner,
        stage: String = "",
        delete: Boolean = false,
        // target 都是 File(父目录, 名字) 拼出来的，父目录一定在
        dest: File = target.parentFile!!,
        parentContext: Boolean = false,
        dirMode: String? = null,
        // 这次恢复的全部快照 id，见 [RestoreTreeRequest.siblings]
        siblings: List<String> = emptyList(),
        volumeRoot: Boolean = false
    ): String? {
        val startedAt = System.currentTimeMillis()
        val dirModeBits = dirMode?.toIntOrNull(8)
        val item = RestoreTreeItem(
            id = snapshotId,
            dest = (if (volumeRoot) target else dest).absolutePath,
            delete = delete,
            stage = stage,
            owner = owner,
            dirMode = dirModeBits,
            labelTarget = target.absolutePath,
            parentContext = parentContext && !volumeRoot,
            volumeRoot = volumeRoot
        )
        val (error, needFixup) = runRestoreItem(item, siblings)
        if (error.isNotBlank()) return error
        val restored = System.currentTimeMillis()

        val invalidDirMode = dirMode != null && dirModeBits == null
        if (owner is RestoreOwner.Fixed && (needFixup || invalidDirMode)) {
            if (volumeRoot) {
                AppLog.w("恢复", "卷根恢复原生收尾未完成（needFixup=$needFixup, invalidDirMode=$invalidDirMode），已拒绝回退 shell 修正")
                return "卷根恢复权限/标签收尾未完成，已停止以免改到整卷现有目录，请重试恢复"
            }
            AppLog.w("恢复", "原生收尾未完全生效，回退 shell 修正 ${target.absolutePath}")
            // uid/gid 传 null：归属已由 Rust 设好，再 chown -R 会清掉已恢复的 setuid/setgid 位
            fixupTree(target, uid = null, gid = null, parentContext = parentContext, dirMode = dirMode)
        }
        AppLog.d(
            "恢复",
            "落盘 $stage：解包 ${restored - startedAt}ms / 收尾 ${System.currentTimeMillis() - restored}ms"
        )
        return null
    }

    /** 把单个快照按 [RestoreOwner.Keep]（不动归属）解到 [dest]，不做 SELinux / dirMode 收尾。 */
    fun restoreTo(
        id: String,
        dest: String,
        delete: Boolean,
        stage: String = "",
        siblings: List<String> = emptyList()
    ): String {
        val item = RestoreTreeItem(
            id = id,
            dest = dest,
            delete = delete,
            stage = stage,
            owner = RestoreOwner.Keep
        )
        return runRestoreItem(item, siblings).first
    }

    /** 执行单条 [RestoreTreeItem] 的 native 解包，返回「失败响应 JSON（空串 = 成功）to 是否需回退 shell 收尾」。 */
    private fun runRestoreItem(item: RestoreTreeItem, siblings: List<String>): Pair<String, Boolean> {
        val payload = RestoreTreeRequest(items = listOf(item), siblings = siblings).toJsonText()
        val (error, response) = runNativeCall(payload, nativeRestore, nativeError, failText = "恢复失败")
        return error to (response?.needFixup ?: false)
    }
}
