package com.cc.libackupnext.service.target

import com.cc.libackupnext.data.BackupGroup
import com.cc.libackupnext.data.BackupTarget
import com.cc.libackupnext.data.prefs.KindsMemoryPrefs

/**
 * 各页上次备份时的勾选范围，只给「恢复上次的勾选」用。
 *
 * 只存例外：等于该目标全量的不记。空集要记 —— 整行没勾是意图，恢复时不能退回全量。
 */
interface KindsMemory {

    /** 这几个目标记住的「键 -> 类型」，一次读完。没记过的行不在表里。 */
    fun snapshot(userId: Int, targets: List<BackupTarget>): Map<String, Set<BackupGroup>>

    /** 覆盖这一个目标的整页勾选，别的目标不动。 */
    fun remember(userId: Int, target: BackupTarget, kinds: Map<String, Set<BackupGroup>>)
}

internal class PrefsKindsMemory(private val prefs: KindsMemoryPrefs) : KindsMemory {

    override fun snapshot(userId: Int, targets: List<BackupTarget>) = prefs.read(userId, targets)

    override fun remember(userId: Int, target: BackupTarget, kinds: Map<String, Set<BackupGroup>>) {
        val full = target.kinds.toSet()
        prefs.write(userId, target, kinds.filterValues { it != full })
    }
}
