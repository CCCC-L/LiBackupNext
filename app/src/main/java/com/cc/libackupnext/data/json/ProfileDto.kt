package com.cc.libackupnext.data.json

import kotlinx.serialization.Serializable

/**
 * 配置文件的 JSON 结构：标签 + 黑名单 + 设置。
 */
@Serializable
data class ProfileDto(
    val schema: Int,
    val exportedAt: String,
    val tags: Map<String, Set<String>>,
    val blocklist: Set<String>,
    val settings: ProfileSettingsDto,
    /** 已保存的仓库清单（含密码与远程服务凭据；导出密码留空时会以明文落盘）。必填。 */
    val repos: List<ProfileRepoDto>
)

/**
 * 一条已保存仓库的记录。
 *
 * 完整带 `password` 和协议凭据 —— 换台设备恢复后可以直接切换，不用一个个重输。
 * 保护方式取决于导出时有没有填密码：填了整份 AES-GCM 加密，留空则是用户明确选择的明文导出。
 * **不要**在导出流程以外复用这个 DTO 去落盘。
 */
@Serializable
data class ProfileRepoDto(
    val id: String,
    val name: String,
    val protocol: String,
    val path: String,
    val values: Map<String, String> = emptyMap(),
    /** rustic 仓库密码。 */
    val password: String,
    /** 该仓库的最大备份数；旧配置文件没有此字段，导入时用旧全局值兜底。 */
    val retentionLimit: Int? = null
)

/**
 * 可以跨设备搬运的设置项。
 *
 * 每个字段都必须是「与设备无关」的：换一台机器，同样的值仍然成立。
 * 判断标准是「它会不会指向本机特有的东西」—— `extraDirs` 就是典型反例，
 * 所以它不在这里。
 */
@Serializable
data class ProfileSettingsDto(
    val sortType: String,
    val sortReverse: Boolean,
    val showSystemApps: Boolean,
    val colorSeed: String,
    val colorStyle: String,
    val colorSpec: String,
    val backupSelf: Boolean,
    val keepScreenOn: Boolean,
    /** 旧版全局最大备份数，仅用于导入旧配置时兜底。 */
    val retentionLimit: Int = 0,
    val fetchIconFromRepo: Boolean,
    val restoreSsaid: Boolean,
    val rescanMediaAfterRestore: Boolean,
    val checkUpdateOnLaunch: Boolean,
    val verboseLog: Boolean
)
