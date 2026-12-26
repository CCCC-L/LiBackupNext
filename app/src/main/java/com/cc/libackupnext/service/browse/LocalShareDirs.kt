package com.cc.libackupnext.service.browse

import com.cc.libackupnext.data.LocalVolume
import com.cc.libackupnext.data.ShareDir
import com.cc.libackupnext.data.prefs.ShareDirPrefs
import com.cc.libackupnext.service.gateway.DirectoryBrowser

/**
 * 文件夹选择器第一屏的「自定义存储位置」入口：持久化 + 增删改校验。
 *
 * 这类目录不是挂载点（`/proc/mounts` 里没有它，比如虚拟SD卡的 `/mnt/rannki`），
 * 只能由用户填路径和名字后保存。添加 / 修改时校验目录是否存在，不走主进程
 * `File.isDirectory`：主进程的 `/mnt` 是 app 受限挂载命名空间，看不到全局命名空间里的目录；
 * 这里复用目录浏览那条 root 侧通道（[DirectoryBrowser.listLocalDirs] → :rclone，
 * mount-master），列父目录看最后一段在不在 —— 和之后点进目录用的是同一双眼睛。
 * 列第一屏时不按存在性过滤：保存的条目全部列出，目录暂时不在也留着。
 */
interface LocalShareDirs {

    /** 已保存的条目，按添加顺序。 */
    val dirs: List<ShareDir>

    /** 第一屏的卷列表：保存的条目全部列出（按路径排序），不探测存在性。 */
    fun volumes(): List<LocalVolume>

    /**
     * 校验并保存一条：路径规范化、label 留空取路径最后一段目录名、同路径覆盖 label。
     * 目录不存在或访问不了返回 failure，message 直接给界面提示。
     */
    suspend fun add(rawPath: String, rawLabel: String): Result<ShareDir>

    /**
     * 修改 [originalPath] 那条：校验规则和 [add] 一样，新记录占原来的位置；
     * 新路径和另一条重复时丢掉另一条（结果仍留在原位）。原来那条已不在清单里时按新增处理。
     */
    suspend fun update(originalPath: String, rawPath: String, rawLabel: String): Result<ShareDir>

    /** 删除一条（按路径）；清单里没有这条时什么都不做。 */
    fun remove(path: String)
}

class DefaultLocalShareDirs(
    private val prefs: ShareDirPrefs,
    private val browser: DirectoryBrowser,
) : LocalShareDirs {

    override val dirs: List<ShareDir> get() = prefs.dirs

    override fun volumes(): List<LocalVolume> =
        prefs.dirs
            .map { LocalVolume(it.path, it.label, custom = true) }
            .sortedBy { it.path }

    override suspend fun add(rawPath: String, rawLabel: String): Result<ShareDir> {
        val record = resolve(rawPath, rawLabel).getOrElse { return Result.failure(it) }
        prefs.dirs = prefs.dirs.upsert(record, anchor = record.path)
        return Result.success(record)
    }

    override suspend fun update(
        originalPath: String,
        rawPath: String,
        rawLabel: String
    ): Result<ShareDir> {
        val record = resolve(rawPath, rawLabel).getOrElse { return Result.failure(it) }
        val current = prefs.dirs
        // 原来那条还在就占它的位置；不在了（比如在别处被删）按新增处理
        val anchor = originalPath.takeIf { path -> current.any { it.path == path } } ?: record.path
        prefs.dirs = current.upsert(record, anchor = anchor)
        return Result.success(record)
    }

    override fun remove(path: String) {
        val current = prefs.dirs
        if (current.none { it.path == path }) return
        prefs.dirs = current.filterNot { it.path == path }
    }

    /**
     * 把 [record] 放进清单：[anchor] 在清单里时原位替换（同路径的另一条顺手去掉，
     * 避免改成已有路径后出现两条）；[anchor] 不在时同路径原位覆盖，否则追加到末尾。
     */
    private fun List<ShareDir>.upsert(record: ShareDir, anchor: String): List<ShareDir> {
        if (none { it.path == anchor }) {
            return if (any { it.path == record.path }) {
                map { if (it.path == record.path) record else it }
            } else {
                this + record
            }
        }
        return mapNotNull { item ->
            when (item.path) {
                anchor -> record
                record.path -> null
                else -> item
            }
        }
    }

    /** 路径规范化 + 目录存在性校验 + label 兜底，[add] 和 [update] 共用。 */
    private suspend fun resolve(rawPath: String, rawLabel: String): Result<ShareDir> {
        val path = normalizePath(rawPath)
            ?: return Result.failure(IllegalArgumentException("请输入以 / 开头的绝对路径"))
        val parent = parentOf(path)
        if (parent != null) {
            val dirs = browser.listLocalDirs(parent, null).getOrNull()
                ?: return Result.failure(IllegalStateException("目录不存在或无法访问：$path"))
            if (path.substringAfterLast('/') !in dirs) {
                return Result.failure(IllegalStateException("目录不存在：$path"))
            }
        }
        val label = rawLabel.trim().ifBlank {
            path.substringAfterLast('/').ifBlank { "根目录" }
        }
        return Result.success(ShareDir(path, label))
    }

    companion object {

        /** 规范化绝对路径：折叠重复斜杠、去掉末尾斜杠和 `.`，拒绝 `..`；不是绝对路径返回 null。 */
        fun normalizePath(raw: String): String? {
            val text = raw.trim()
            if (!text.startsWith("/")) return null
            val parts = text.split('/').filter { it.isNotEmpty() && it != "." }
            if (parts.any { it == ".." }) return null
            return if (parts.isEmpty()) "/" else "/" + parts.joinToString("/")
        }

        /** 父目录；根目录没有父，返回 null。 */
        private fun parentOf(path: String): String? {
            if (path == "/") return null
            return path.substringBeforeLast('/').ifEmpty { "/" }
        }
    }
}
