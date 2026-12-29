package com.cc.libackupnext.data

/**
 * 批量页的两种模式。。
 */
enum class BackupBatchMode(val title: String) {
    /** 新建应用备份：列出所有已安装应用。 */
    CREATE("新建备份"),

    /** 管理应用备份：只列出仓库里有备份的应用，可批量删除 / 覆盖 / 恢复。 */
    MANAGE("管理备份");

    /** 切换菜单要去的另一种模式。 */
    val other: BackupBatchMode get() = if (this == CREATE) MANAGE else CREATE
}
