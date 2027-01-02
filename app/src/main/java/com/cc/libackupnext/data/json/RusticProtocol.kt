@file:OptIn(ExperimentalSerializationApi::class)

package com.cc.libackupnext.data.json

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * rustic 通道的所有 JSON 结构。
 *
 * 字段名与 `rustic_bridge/src/lib.rs` 里的 serde 结构体一一对应，一个字都不能改：
 * 请求由 Rust 的 `Deserialize` 解析，响应由 Rust 的 `Serialize` 生成。
 * 没有 `#[serde(default)]` 的 Rust 字段在这里不设 Kotlin 默认值，保证一定会被写出。
 */

/** 任意请求里取出透传的操作 id（主进程 / root 两侧日志串成一条链）。 */
@Serializable
data class OperationEnvelope(val op: String = "")

/**
 * Rust 侧 BridgeResponse：`{"ok":true}` 或 `{"ok":false,"error":"...","reason":"password"}`。
 *
 * [reason] 是 [com.cc.libackupnext.data.FailureReason] 的 wire 值；缺省表示底层
 * 也给不出结论，主进程只能拿原文兜底。
 */
@Serializable
data class OkResponse(
    // 失败响应由主进程重新拼成 JSON 传给上层，默认值不写出就会丢字段
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val ok: Boolean = false,
    val error: String? = null,
    val reason: String? = null,
    /** 404 时找不到的对象路径；其余原因为 null。 */
    val path: String? = null,
    /** 仅恢复响应使用：原生收尾有失败项，调用方需回退 shell fixupTree。 */
    @SerialName("need_fixup") val needFixup: Boolean = false
)

// ==================== 主进程 -> root / Rust 的请求 ====================

@Serializable
data class ListSnapshotsRequest(@SerialName("package_name") val packageName: String = "")

@Serializable
data class DeleteSnapshotsRequest(val ids: List<String>)

/** 删除结果：`skipped` 是被锁定拦下、没删掉的快照数。 */
@Serializable
data class DeleteSnapshotsResponse(
    val ok: Boolean = false,
    val skipped: Int = 0,
    val error: String? = null,
    val reason: String? = null,
    val path: String? = null
)

@Serializable
data class UpdateDescriptionRequest(
    val ids: List<String>,
    val description: String? = null
)

/** 加锁 / 解锁：锁状态写进快照自带的 `delete` 字段，改完 id 会变。 */
@Serializable
data class SetSnapshotLockRequest(
    val ids: List<String>,
    val locked: Boolean
)

@Serializable
data class ExportSnapshotRequest(val id: String, val dest: String)

/** 初始化 / 校验仓库的候选凭据，只随这一次请求下传，不写全局配置。 */
@Serializable
data class InitRepoRequest(
    val path: String,
    val password: String,
    val options: Map<String, String> = emptyMap(),
    /** true = 直接建库（主进程已判定是空仓库）；false = 只打开。 */
    @SerialName("force_init") val forceInit: Boolean = false
)

/** 查仓库结构：只列目录，不需要密码。 */
@Serializable
data class RepoLayoutRequest(
    val path: String,
    val options: Map<String, String> = emptyMap()
)

/** 五类文件的存在情况；「算不算完整」由 `service.gateway.RepoLayout` 判定。 */
@Serializable
data class RepoLayoutResponse(
    val ok: Boolean = false,
    val config: Boolean = false,
    val keys: Boolean = false,
    val data: Boolean = false,
    val index: Boolean = false,
    val snapshots: Boolean = false,
    val error: String? = null,
    val reason: String? = null,
    val path: String? = null
)

/**
 * 主进程发给 root 的备份请求。
 *
 * `apk / obb / user / data / permissions` 这些 key 就是 [com.cc.libackupnext.data.SnapshotKind.key]，
 * 由 root 侧 RusticRequestBuilder 逐个 optBoolean 读取；固定 5 项，不用动态 Map。
 */
@Serializable
data class BackupOptions(
    val op: String = "",
    val packageName: String = "",
    val appName: String = "",
    val version: String = "",
    val userId: Int = 0,
    val apk: Boolean = false,
    val obb: Boolean = false,
    val user: Boolean = false,
    val data: Boolean = false,
    val permissions: Boolean = false,
    val timestamp: Long = 0,
    val includeIcon: Boolean = true,
    val parents: Map<String, String>? = null,
    val batch: String? = null,
    /**
     * 固定目标（Wi-Fi / 联系人 / 通话记录 / 短信）要备份哪几项，值是 [SnapshotKind.key]。
     *
     * 应用 / 文件夹不看这个字段（它们由上面几个 bool 决定）；
     * null 表示「全备」，老客户端不带这个字段时行为不变。
     */
    val kinds: List<String>? = null,
    /** 覆盖备份时沿用旧快照备注和原生快照时间的旧快照 id 列表；label / tag 全用新值。 */
    val inheritFrom: List<String>? = null,
    /**
     * 所有已保存本地仓库的目录路径（仅内部存储卷根备份用来排除仓库自身，普通目录 / 应用忽略）。
     *
     * 由主进程从 `savedRepos` 读好经请求传给 :root，root 进程不直接读 SharedPreferences（跨进程内存缓存不刷新）。
     */
    val localRepoPaths: List<String> = emptyList()
)

/** 主进程发给 root 的恢复请求（root 侧自己消费，不直接透传给 Rust）。 */
@Serializable
data class RestoreSnapshotsRequest(
    val op: String = "",
    val userId: Int = 0,
    val packageName: String = "",
    val delete: Boolean = true,
    val items: List<RestoreKindItem> = emptyList()
)

@Serializable
data class RestoreKindItem(val kind: String, val id: String)

// ==================== root -> Rust 的请求 ====================

/** Rust 的 BackupRequest / BackupItem。 */
@Serializable
data class RusticBackupRequest(
    val items: List<BackupItemDto>,
    val excludes: List<String> = emptyList(),
    val batch: String? = null,
    /** 覆盖备份时各 item 按类型配对继承备注和原生快照时间的旧快照 id 列表。 */
    @SerialName("inherit_from") val inheritFrom: List<String> = emptyList()
)

@Serializable
data class BackupItemDto(
    val stage: String,
    val label: String,
    val tags: List<String>,
    val sources: List<String>,
    @SerialName("as_path") val asPath: String? = null,
    @SerialName("skip_reason") val skipReason: String? = null,
    val parent: String? = null,
    val excludes: List<String> = emptyList(),
    /**
     * 判断文件有没有变时不比较 inode。
     *
     * 只对 inode 不可信的源打开（SD 卡 / 非主用户这类 FUSE 视图），
     * 规则见 [com.cc.libackupnext.service.root.ignoreInodeFor]。
     */
    @SerialName("ignore_inode") val ignoreInode: Boolean = false,
    /** Rust 的 BackupItem 没有这个字段（serde 忽略未知键），只给 Kotlin 侧标记用。 */
    val system: Boolean? = null
)

/** Rust 的 RestoreRequest / RestoreItem（单快照解包）。 */
@Serializable
data class RestoreTreeRequest(
    val items: List<RestoreTreeItem>,
    /**
     * 这一笔恢复会用到的**全部**快照 id：一次带下去，Rust 侧第一笔就并行读完，
     * 后面几笔直接命中缓存，少付好几个往返（每读一次快照元数据 ~500 ms）。
     */
    val siblings: List<String> = emptyList()
)

@Serializable
data class RestoreTreeItem(
    val id: String,
    val dest: String,
    val delete: Boolean = false,
    /** 快照类型（apk / user / data …）。Rust 侧用它给字节进度帧标 stage。 */
    val stage: String = "",
    /** 归属策略，与 Rust 的 `OwnerPolicy` 一一对应。 */
    val owner: RestoreOwner,
    /** 目录权限覆盖（POSIX 权限位，如 0o2770 = 1528）；null = 用快照权限。仅 Fixed 生效。 */
    @SerialName("dir_mode") val dirMode: Int? = null,
    /** 原生标签与目录权限覆盖的作用根（target 路径）。仅 Fixed 生效。 */
    @SerialName("label_target") val labelTarget: String? = null,
    /** 标签源取 labelTarget 的父目录（外部存储无 MLS 类别）并无条件刷；false = 取自身标签，仅含 `:c` 时刷。 */
    @SerialName("parent_context") val parentContext: Boolean = false,
    /**
     * 内部存储卷根（平铺快照）专用：解到 [labelTarget] 自身，整树固定刷 `u:object_r:media_rw_data_file:s0`（不走 ctx 探测）。
     * 卷根在 Android 上恒已存在，只刷根标签、不动根的 uid/gid/mode；收尾异常也不回退 shell `fixupTree`。
     */
    @SerialName("volume_root") val volumeRoot: Boolean = false
)

/** 恢复归属三态，wire 形式为 `{"type":"fixed","uid":..,"gid":..}` / `{"type":"recorded"}` / `{"type":"keep"}`。 */
@Serializable
sealed interface RestoreOwner {
    /** 按传入的 uid/gid 逐节点恢复（应用数据、卷内文件夹、导出图标）。 */
    @Serializable
    @SerialName("fixed")
    data class Fixed(val uid: Int, val gid: Int) : RestoreOwner

    /** 按快照记录的属主/属组逐节点恢复（app uid 跳过，名字优先），不动 SELinux 标签。 */
    @Serializable
    @SerialName("recorded")
    data object Recorded : RestoreOwner

    /** 不动归属（APK / 系统数据等临时解包）。 */
    @Serializable
    @SerialName("keep")
    data object Keep : RestoreOwner
}

// ==================== Rust -> 主进程的响应 ====================

/** Rust 的 SnapshotInfo。 */
@Serializable
data class SnapshotDto(
    val id: String = "",
    val label: String = "",
    val tags: String = "",
    val time: Long = 0,
    val size: Long = 0,
    val description: String? = null,
    val locked: Boolean = false
)

@Serializable
data class ListSnapshotsResponse(
    val ok: Boolean = false,
    val snapshots: List<SnapshotDto> = emptyList(),
    val error: String? = null,
    val reason: String? = null,
    val path: String? = null
)

/** Rust 的 EntryInfo：Rust 侧已分好组、按原生快照时间排好序的一行。 */
@Serializable
data class EntryInfoDto(
    /** tag 里的时间戳（行显示与查找用的键） */
    val time: Long = 0,
    val version: String? = null,
    @SerialName("user_name") val userName: String? = null,
    val description: String? = null,
    val snapshots: List<SnapshotDto> = emptyList()
)

@Serializable
data class ListEntriesResponse(
    val ok: Boolean = false,
    val entries: List<EntryInfoDto> = emptyList(),
    val error: String? = null,
    val reason: String? = null,
    val path: String? = null
)

/** Rust 的 OverviewSnapshot。 */
@Serializable
data class OverviewSnapshotDto(
    val id: String = "",
    val label: String = "",
    val size: Long = 0,
    val locked: Boolean = false
)

/** Rust 的 PackageOverview。 */
@Serializable
data class PackageOverviewDto(
    @SerialName("package") val packageName: String = "",
    val count: Int = 0,
    val time: Long = 0,
    val tags: String = "",
    val description: String? = null,
    val snapshots: List<OverviewSnapshotDto> = emptyList(),
    @SerialName("has_apk") val hasApk: Boolean = false,
    @SerialName("apk_tags") val apkTags: String? = null,
    @SerialName("apk_time") val apkTime: Long = 0,
    @SerialName("has_icon") val hasIcon: Boolean = false
)

@Serializable
data class OverviewResponse(
    val ok: Boolean = false,
    val packages: List<PackageOverviewDto> = emptyList(),
    val error: String? = null,
    val reason: String? = null,
    val path: String? = null
)

@Serializable
data class CleanupResponse(
    val ok: Boolean = false,
    val removed: Int = 0,
    val error: String? = null,
    val reason: String? = null,
    val path: String? = null
)

@Serializable
data class EstimateResponse(
    val ok: Boolean = false,
    val bytes: Long = 0,
    val error: String? = null,
    val reason: String? = null,
    val path: String? = null
)

/** root 侧统计出来的三类系统数据条数；key 是 SnapshotKind.key。 */
@Serializable
data class SystemDataCountsResponse(
    val ok: Boolean = false,
    val counts: Map<String, Int> = emptyMap(),
    val error: String? = null
)

/**
 * 批量判断目录是否存在。路径必须是**物理路径**（`/data/media/<userId>/…`）：
 * root 在 `/storage/emulated/<userId>` 这种 FUSE 视图上会被权限挡住。
 */
@Serializable
data class StatDirsRequest(val paths: List<String> = emptyList())

@Serializable
data class StatDirsResponse(
    val ok: Boolean = false,
    val existing: List<String> = emptyList(),
    val error: String? = null
)
