package com.cc.libackupnext.data

/**
 * 文件夹选择器第一屏里用户手动添加的存储位置入口。
 *
 * 这类目录不是挂载点（`/proc/mounts` 里没有它），所以不能像共享挂载那样动态发现，
 * 只能由用户填 [path] 和 [label] 后持久化保存；添加 / 修改时校验目录是否存在，
 * 列第一屏时全部列出（目录暂时不在也留着）。
 *
 * @param path 目录绝对路径，已规范化（无末尾斜杠、无 `.` / `..` 段）
 * @param label 列表上显示的名字；添加时留空则取路径最后一段目录名
 */
data class ShareDir(
    val path: String,
    val label: String
)

/**
 * 首次使用（还没有 `share_dirs` 配置）时的默认入口：虚拟SD卡目录。
 *
 * 只是初始值，不是写死的内置项 —— 之后存的就是用户自己的清单；目录不存在时
 * 列第一屏会自动跳过。
 */
val DefaultShareDirs: List<ShareDir> = listOf(ShareDir("/mnt/rannki", "rannki"))
