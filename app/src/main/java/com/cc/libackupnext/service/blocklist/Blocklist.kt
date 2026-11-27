package com.cc.libackupnext.service.blocklist

import com.cc.libackupnext.data.prefs.BlocklistPrefs
import kotlinx.coroutines.flow.StateFlow

/**
 * 黑名单的读写入口。界面不直接改 [BlocklistPrefs]，只发命令。
 */
interface Blocklist {

    /** 被排除的包名。改了就发新值，应用列表据此当场收窄。 */
    val keys: StateFlow<Set<String>>

    /** 批量加入。已经在里面的包会被忽略。 */
    fun add(packageNames: Collection<String>)

    fun remove(packageName: String)

    /** 清空整个黑名单：所有被排除的应用重新出现在列表里。 */
    fun clear()
}

class PrefsBlocklist(private val prefs: BlocklistPrefs) : Blocklist {

    override val keys: StateFlow<Set<String>> get() = prefs.keys

    override fun add(packageNames: Collection<String>) = prefs.addAll(packageNames)

    override fun remove(packageName: String) = prefs.remove(packageName)

    override fun clear() = prefs.clear()
}
