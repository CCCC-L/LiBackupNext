package com.cc.libackupnext.service.tags

import com.cc.libackupnext.data.prefs.AppTagsPrefs
import kotlinx.coroutines.flow.StateFlow
import java.text.Collator
import java.util.Locale

/**
 * 标签的读写入口。界面不直接改 [AppTagsPrefs]，只发命令。
 *
 * 主存是「包名 -> 标签」
 * 需要「标签 -> 应用」时（命中数）用 [usageCounts] 现算，不落盘。
 */
interface AppTags {

    /** 包名 -> 标签。改了就发新值，列表据此当场收窄。 */
    val map: StateFlow<Map<String, Set<String>>>

    /** 这个应用有哪些标签；没打过标签就是空集。 */
    fun tagsOf(packageName: String): Set<String>

    /** 标签库里所有出现过的标签，已按拼音序排好。 */
    fun allTags(): List<String>

    /** 标签 -> 有多少个应用在用。编辑弹窗里每个建议标签右上角那个小数字。 */
    fun usageCounts(): Map<String, Int>

    /**
     * 把 [packages] 的标签**整体换成** [tags]（覆盖写，所见即所得）。
     *
     * [tags] 为空就把这些包从表里摘掉 —— 表里不留空集合，
     * 于是「没有应用在用的标签」自动从标签库里消失，不需要单独的清理逻辑。
     */
    fun set(packages: Collection<String>, tags: Set<String>)
}

/**
 * 标签排序：中文按拼音，和「应用名称」排序的手感一致。
 *
 * 规则放在 service 层，界面不再各写一份 `sorted()`。
 */
val TagOrder: Comparator<String> =
    Collator.getInstance(Locale.CHINA).let { collator ->
        Comparator { a, b -> collator.compare(a, b) }
    }

class PrefsAppTags(private val prefs: AppTagsPrefs) : AppTags {

    override val map: StateFlow<Map<String, Set<String>>> get() = prefs.tags

    override fun tagsOf(packageName: String): Set<String> =
        map.value[packageName].orEmpty()

    override fun allTags(): List<String> =
        map.value.values.flatten().distinct().sortedWith(TagOrder)

    override fun usageCounts(): Map<String, Int> {
        val counts = HashMap<String, Int>()
        map.value.values.forEach { tags ->
            tags.forEach { tag -> counts[tag] = (counts[tag] ?: 0) + 1 }
        }
        return counts
    }

    override fun set(packages: Collection<String>, tags: Set<String>) {
        if (packages.isEmpty()) return

        val current = map.value.toMutableMap()
        packages.forEach { packageName ->
            if (tags.isEmpty()) current.remove(packageName) else current[packageName] = tags
        }
        prefs.replace(current)
    }
}
