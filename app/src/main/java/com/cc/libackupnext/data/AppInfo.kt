package com.cc.libackupnext.data

import kotlinx.serialization.Serializable

/**
 * 应用列表的纯元数据。
 *
 * 图标不再随列表一起传输：图标体积大、需要解码压缩，会拖慢列表首屏，
 * 应用数量多时还会撑爆 root 服务进程。图标改由 [com.cc.libackupnext.ui.util.AppIconStore]
 * 按需异步加载。
 */
@Serializable
data class AppInfo(

    val name: String = "",
    val packageName: String = "",
    val version: String = "",
    val versionCode: Long = 0,
    val installTime: Long = 0,
    val updateTime: Long = 0,
    val userId: Int = 0,
    val isSystem: Boolean = false,
    /** 是否已被冻结（ApplicationInfo.enabled == false）。 */
    val isFrozen: Boolean = false,

    /** 只在 rustic 备份里存在、当前用户并没有安装。 */
    val onlyInBackup: Boolean = false

)

/** 文件备份的伪应用：packageName 就是目录的绝对路径。 */
val AppInfo.isDirectory: Boolean get() = packageName.startsWith('/')

/** 名称或包名包含 [query]（忽略大小写）；应用页、批量页、黑名单页共用这一条。 */
fun AppInfo.matchesQuery(query: String): Boolean =
    name.contains(query, ignoreCase = true) || packageName.contains(query, ignoreCase = true)

/**
 * 备份里的版本和当前装的版本是否不一致（备份过之后应用又更新过）。
 * 任一侧拿不到版本都算「比不出来」，返回 fals
 *
 * @param backupVersion 某条备份传 `BackupEntry.version`，概况传 `AppBackupSummary.latest.version`
 * @param installed 目标当前是否存在；默认按 `onlyInBackup` 推，详情页有更准的页面状态时显式传
 */
fun AppInfo.isVersionChangedFrom(
    backupVersion: String?,
    installed: Boolean = !onlyInBackup
): Boolean = installed &&
        version.isNotBlank() &&
        !backupVersion.isNullOrBlank() &&
        backupVersion != version

/**
 * 把一个目录包装成 [AppInfo]，好复用应用详情页 / 批量页。
 *
 * @param userId 这个目录属于哪个用户（从路径解析）。界面的用户徽标、备份 tag 里的
 *   用户名都靠它；SD 卡这类不归属用户的传主用户 0。
 * @param onlyInBackup 只在 rustic 备份里存在。
 */
fun dirAppInfo(
    path: String,
    userId: Int = 0,
    onlyInBackup: Boolean = false
): AppInfo {
    val normalized = path.trimEnd('/').ifBlank { path }
    return AppInfo(
        name = normalized.substringAfterLast('/').ifBlank { normalized },
        packageName = normalized,
        version = "",
        versionCode = 0,
        installTime = 0,
        updateTime = 0,
        userId = userId,
        isSystem = false,
        isFrozen = false,
        onlyInBackup = onlyInBackup
    )
}

/** 文件页默认列出的目录。 */
val DefaultBackupDirs = listOf(
    "/storage/emulated/0/DCIM",
    "/storage/emulated/0/Download",
    "/storage/emulated/0/Music",
    "/storage/emulated/0/Pictures"
)
