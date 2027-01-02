package com.cc.libackupnext.service.root

import android.content.Context
import android.graphics.Bitmap
import android.os.UserManagerHidden
import androidx.core.graphics.drawable.toBitmap
import com.cc.libackupnext.data.BackupTarget
import com.cc.libackupnext.data.MediaPath
import com.cc.libackupnext.data.SnapshotKind
import com.cc.libackupnext.data.json.BackupItemDto
import com.cc.libackupnext.data.json.BackupOptions
import com.cc.libackupnext.data.json.RusticBackupRequest
import dev.rikka.tools.refine.Refine
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * 这批源要不要关掉 inode 比较。
 *
 * 例外是 FUSE 视图：SD 卡、非主用户这些路径的 inode 编号由用户态分配，重挂载后
 * 可能整体变一遍，全量重读没有任何收益。对它们关掉比较也不损失正确性 ——
 * 真改过内容时 ctime 一定会变，靠 ctime 仍然能发现。
 */
internal fun ignoreInodeFor(sources: List<String>): Boolean =
    sources.isNotEmpty() && sources.all { !it.startsWith("/data/") }

/** 备份源目录的绝对前缀（`*` 对应 userId / 包名）。 */
private val BACKUP_ROOTS = listOf(
    "/data/user/*/*",
    "/data/user_de/*/*",
    "/data/media/*/Android/data/*",
    "/data/media/*/Android/obb/*"
)

/** 只排应用数据目录**顶层**的这些目录，子目录里的同名目录不动。 */
private val BACKUP_EXCLUDED_NAMES = listOf(".ota", "cache", "code_cache", "no_backup", "lib")

/**
 * 备份时排除的目录（gitignore 语义，`!` 开头表示「排除」）。
 *
 * 缓存、原生库、OTA 临时文件占空间大又没有恢复价值。
 */
private val BACKUP_EXCLUDES: List<String> = buildList {
    BACKUP_ROOTS.forEach { root ->
        BACKUP_EXCLUDED_NAMES.forEach { name -> add("!$root/$name") }
    }
}

/**
 * apk的过滤规则，只保留指定文件夹的下的apk文件，其他的全都过滤，包括子文件夹
 */
private val APK_EXCLUDES = listOf("**/*.apk", "!*/", "!.*/")

/** 主用户内部存储的常见别名前缀（不含已统一走 [MediaPath.physical] 的 `/storage/emulated/0`）。 */
private val PRIMARY_VOLUME_ALIASES = listOf("/sdcard", "/storage/self/primary")

/**
 * 内部存储卷根（`source` 为 `/data/media/<n>`）备份的额外排除规则：排除 `Android`（避免与各应用外部数据重复）
 * 和所有已保存本地仓库的物理目录（清单已含当前仓库），防止仓库把自身备进去。
 * 卷外路径、空路径、`source` 本身一律忽略，绝不能把整卷排光。
 *
 * rustic 把 `excludes` 交给 `OverrideBuilder`：`!` 开头表示排除，这里写全物理路径（与 [BACKUP_EXCLUDES] 一致），
 * 不带尾 `/`、不加双星递归后缀，命中目录条目自身即剪枝整棵子树。
 */
internal fun volumeRootExcludes(source: String, localRepoPaths: List<String>): List<String> {
    val root = source.trimEnd('/')
    if (!root.startsWith('/') || root.length <= 1) return emptyList()
    val repoExcludes = localRepoPaths.asSequence()
        .map(::localRepoPhysicalDir)
        .filter { it.startsWith("$root/") }
        .distinct()
        .map { "!${escapeOverrideGlob(it)}" }
        .toList()
    return listOf("!${escapeOverrideGlob(root)}/Android") + repoExcludes
}

/** 本地仓库位置换算成物理目录：支持 `/storage/emulated/<n>`、`/data/media/<n>` 及 [PRIMARY_VOLUME_ALIASES] 别名。 */
private fun localRepoPhysicalDir(raw: String): String {
    val p = MediaPath.physical(raw.removePrefix("file://").trim()).trimEnd('/')
    val alias = PRIMARY_VOLUME_ALIASES.firstOrNull { p == it || p.startsWith("$it/") } ?: return p
    return "/data/media/0" + p.removePrefix(alias)
}

/** 转义 gitignore / glob 元字符（`\` `*` `?` `[`），避免特殊仓库目录名被当通配符展开。 */
private fun escapeOverrideGlob(path: String): String = buildString(path.length) {
    for (c in path) {
        if (c == '\\' || c == '*' || c == '?' || c == '[') append('\\')
        append(c)
    }
}

internal class RusticRequestBuilder(
    private val context: Context,
    private val appState: AppState
) {

    fun build(options: BackupOptions): RusticBackupRequest? {
        val packageName = options.packageName
        val userId = options.userId
        val timestamp = options.timestamp.takeIf { it > 0 } ?: System.currentTimeMillis()
        val userName = userNameOf(userId)

        val appName = options.appName.ifBlank { packageName }
        val version = options.version

        // 类型 -> 上一次同类快照的 id，作为 rustic 的 parent 做增量备份
        val parents = options.parents

        // 拼成一个 tag：应用名|版本|用户名|时间戳
        // rustic 的 tags 是集合会排序，拆成多个就丢顺序了
        val tags = listOf(
            listOf(appName.replace("|", "/"), version, userName, timestamp.toString())
                .joinToString("|")
        )

        val batch = options.batch?.takeIf { it.isNotBlank() }

        // 目录备份：一个目录就是一个快照，label 是 `<绝对路径>:dir` —— 类型仍在最后，
        // 和应用 / 固定目标同构，SnapshotMeta 一套规则就能解析全部 label。
        // 普通目录快照里顶层目录名用文件夹名（as_path），恢复时落到父目录即可还原；
        // 内部存储卷根直接平铺（as_path = ""），恢复时解到卷根自身。
        if (packageName.startsWith('/')) {
            val dir = File(packageName)
            val volRoot = MediaPath.isEmulatedRoot(packageName)
            // 备份走物理路径：/storage/emulated/<n> 是 FUSE 视图，root 读写会被权限限制。
            // 判存在性也用同一份物理路径 —— 否则非主用户永远「目录不存在」，而且不报错。
            val source = MediaPath.physical(packageName)
            val dirItem = item(
                stage = SnapshotKind.DIR.key,
                // label 用归一后的路径：目录的备份列表跨用户共享（和应用按包名共享是同一条
                // 规则），「哪个用户备份的」记在 tag 里，不进 label
                label = "${MediaPath.normalize(packageName)}:${SnapshotKind.DIR.key}",
                tags = tags,
                sources = listOf(source),
                asPath = if (volRoot) "" else dir.name,
                skipReason = if (File(source).isDirectory) null else "目录不存在"
            ).copy(
                // 目录也要显式 parent：否则每次备份都要全量扫一遍仓库找同类最新快照
                parent = parents?.get(SnapshotKind.DIR.key)?.takeIf { it.isNotBlank() }
            )
            return RusticBackupRequest(
                items = listOf(dirItem),
                // 不备份.thumbnails 文件夹和 .trashed开头的文件；卷根再排 Android 与本地仓库。
                // 注意必须放顶层：item.excludes 非空会整体替换顶层 excludes。
                excludes = listOf("!.thumbnails", "!.trashed*") +
                    (if (volRoot) volumeRootExcludes(source, options.localRepoPaths) else emptyList()),
                batch = batch,
                inheritFrom = options.inheritFrom.orEmpty()
            )
        }

        // 系统数据（Wi-Fi / 联系人 / 通话记录 / 短信）：内容由 root 侧导出成 JSON。
        // 这里只声明要备份哪几项，sources 留空、由 RusticServer 导出后填。
        val fixedTarget = BackupTarget.entries
            .firstOrNull { it.fixedId != null && it.fixedId == packageName }
        if (fixedTarget != null) {
            // 这个目标支持的全部类型；用户勾了哪些就只备哪些（没传 kinds 时按全备处理）
            val available = fixedTarget.kinds.flatMap { it.kinds }
            val wanted = options.kinds
                ?.mapNotNull { SnapshotKind.of(it) }
                ?.filter { it in available }
                ?: available
            if (wanted.isEmpty()) return null

            val items = wanted.map { kind ->
                item(
                    stage = kind.key,
                    label = "$packageName:${kind.key}",
                    tags = tags,
                    sources = emptyList(),
                    // 兜底值：RusticServer 把内容导出成目录后，会把 as_path 覆盖成 "/"，
                    // 让整个导出目录就是快照根
                    asPath = "${kind.key}.json"
                ).copy(
                    system = true,
                    parent = parents?.get(kind.key)?.takeIf { it.isNotBlank() }
                )
            }

            return RusticBackupRequest(
                items = items,
                batch = batch,
                inheritFrom = options.inheritFrom.orEmpty()
            )
        }

        val items = mutableListOf<BackupItemDto>()

        // 图标：仓库里已经有同 label 的快照就不再备份（策略在 service 层判断）
        if (options.includeIcon) writeIcon(packageName)?.let { iconPath ->
            items.add(
                item(
                    stage = SnapshotKind.ICON.key,
                    label = "$packageName:${SnapshotKind.ICON.key}",
                    tags = listOf(packageName),
                    sources = listOf(iconPath),
                    asPath = File(iconPath).name
                )
            )
        }

        // 即使某个来源暂时不存在也要带上，Rust 侧会回报「跳过」
        if (options.apk) {
            val installDir = apkPaths(packageName)
                .firstOrNull()
                ?.let { File(it).parentFile?.absolutePath }
            items.add(
                item(
                    stage = SnapshotKind.APK.key,
                    label = "$packageName:${SnapshotKind.APK.key}",
                    tags = tags,
                    sources = listOfNotNull(installDir),
                    asPath = "/",
                    skipReason = if (installDir == null) "找不到 APK" else null,
                    excludes = APK_EXCLUDES
                )
            )
        }

        if (options.obb) {
            val obbPath = "/data/media/$userId/Android/obb/$packageName"
            items.add(
                item(
                    stage = SnapshotKind.OBB.key,
                    label = "$packageName:${SnapshotKind.OBB.key}",
                    tags = tags,
                    sources = listOf(obbPath),
                    asPath = packageName,
                    skipReason = skipReasonOf(obbPath)
                )
            )
        }

        // 已授予的运行时权限：写成 permissions.json 一起进仓库。
        if (options.permissions) {
            val permissionFile = appState.write(packageName, userId)
            items.add(
                item(
                    stage = SnapshotKind.PERMISSIONS.key,
                    label = "$packageName:${SnapshotKind.PERMISSIONS.key}",
                    tags = tags,
                    sources = listOfNotNull(permissionFile),
                    asPath = "permissions.json",
                    skipReason = if (permissionFile == null) "没有已授予的运行时权限" else null
                )
            )
        }

        if (options.user) {
            val userDataPath = "/data/user/$userId/$packageName"
            val userDePath = "/data/user_de/$userId/$packageName"

            items.add(
                item(
                    stage = SnapshotKind.USER.key,
                    label = "$packageName:${SnapshotKind.USER.key}",
                    tags = tags,
                    sources = listOf(userDataPath),
                    asPath = packageName,
                    skipReason = skipReasonOf(userDataPath)
                )
            )
            items.add(
                item(
                    stage = SnapshotKind.USER_DE.key,
                    label = "$packageName:${SnapshotKind.USER_DE.key}",
                    tags = tags,
                    sources = listOf(userDePath),
                    asPath = packageName,
                    skipReason = skipReasonOf(userDePath)
                )
            )

            // SSAID 跟着 user 一起走：它是应用判断「还是不是同一台设备」的标识，
            // 属于运行时状态而不是外部存储。sources 留空，由 RusticServer 导出后填。
            items.add(
                item(
                    stage = SnapshotKind.SSAID.key,
                    label = "$packageName:${SnapshotKind.SSAID.key}",
                    tags = tags,
                    sources = emptyList(),
                    asPath = "${SnapshotKind.SSAID.key}.json"
                ).copy(system = true)
            )
        }

        if (options.data) {
            val dataPath = "/data/media/$userId/Android/data/$packageName"
            items.add(
                item(
                    stage = SnapshotKind.DATA.key,
                    label = "$packageName:${SnapshotKind.DATA.key}",
                    tags = tags,
                    sources = listOf(dataPath),
                    asPath = packageName,
                    skipReason = skipReasonOf(dataPath)
                )
            )
        }

        if (items.isEmpty()) return null

        // 把 parent 挂到对应类型的 item 上：rustic 有了显式 parent 就不用
        // 「列一遍仓库里所有快照找最新」了（那是每个类型一次的全量扫描）
        val withParents = parents?.let { map ->
            items.map { item ->
                map[item.stage]?.takeIf { it.isNotBlank() }?.let { parent ->
                    item.copy(parent = parent)
                } ?: item
            }
        } ?: items

        return RusticBackupRequest(
            items = withParents,
            excludes = BACKUP_EXCLUDES,
            batch = batch,
            inheritFrom = options.inheritFrom.orEmpty()
        )
    }

    private fun skipReasonOf(path: String): String? =
        if (File(path).exists()) null else "路径不存在"

    /** 用户 id 对应的用户名，拿不到就退回 user<id>。 */
    private fun userNameOf(userId: Int): String = runCatching {
        val userManager = Refine.unsafeCast<UserManagerHidden>(
            context.getSystemService(Context.USER_SERVICE)
        )
        userManager.users.firstOrNull { it.id == userId }?.name
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: "user$userId"

    private fun item(
        stage: String,
        label: String,
        tags: List<String>,
        sources: List<String>,
        asPath: String?,
        skipReason: String? = null,
        excludes: List<String>? = null,
        // 默认按源的路径可信度决定，见 [ignoreInodeFor]
        ignoreInode: Boolean = ignoreInodeFor(sources)
    ): BackupItemDto = BackupItemDto(
        stage = stage,
        label = label,
        tags = tags,
        sources = sources,
        asPath = asPath,
        skipReason = skipReason,
        excludes = excludes.orEmpty(),
        ignoreInode = ignoreInode
    )

    /**
     * 把应用图标导出成 PNG，作为 icon 快照的源文件。
     *
     * 每次都在同一个路径上原地重写（inode 不变），并把 mtime 归零，所以只要图标
     * 内容没变，size / mtime / inode 三项都对得上。ctime 每次写都会变（内核维护，
     * 设不了），rustic 会因此重读这一个小文件 —— 代价可以忽略；而且「要不要再建
     * 一个 icon 快照」由调用方的 includeIcon 决定，本来也不靠这里的跳过。
     */
    private fun writeIcon(packageName: String): String? = runCatching {
        val drawable = context.packageManager.getApplicationIcon(packageName)
        val bitmap = drawable.toBitmap(192, 192)

        val file = File(context.cacheDir, "icon.png")
        ByteArrayOutputStream().use { buffer ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, buffer)
            file.writeBytes(buffer.toByteArray())
        }
        file.setLastModified(0L)

        file.absolutePath
    }.getOrNull()

    private fun apkPaths(packageName: String): List<String> = runCatching {
        val info = context.packageManager.getApplicationInfo(packageName, 0)
        buildList {
            info.sourceDir?.let { add(it) }
            info.splitSourceDirs?.forEach { add(it) }
        }.filter { File(it).isFile }
    }.getOrDefault(emptyList())
}
