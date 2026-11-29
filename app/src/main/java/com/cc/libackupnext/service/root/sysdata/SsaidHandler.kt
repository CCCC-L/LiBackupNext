package com.cc.libackupnext.service.root.sysdata

import android.content.Context
import android.os.Process
import com.android.internal.util.BinaryXmlPullParser as InternalPullParser
import com.android.internal.util.BinaryXmlSerializer as InternalSerializer
import com.android.modules.utils.BinaryXmlPullParser as ModulesPullParser
import com.android.modules.utils.BinaryXmlSerializer as ModulesSerializer
import com.cc.libackupnext.data.SnapshotKind
import com.cc.libackupnext.data.json.SsaidBackupFile
import com.cc.libackupnext.service.json.parseJson
import com.cc.libackupnext.service.json.toJsonText
import com.cc.libackupnext.service.root.fixupTree
import com.cc.libackupnext.util.AppLog
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlSerializer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream

/**
 * 应用的 SSAID（`Settings.Secure.ANDROID_ID`），随 user 一起备份。
 *
 * 存在 `/data/system/users/<userId>/settings_ssaid.xml`（ABX），key 是本机 uid，
 * `package` 只是备注。应用第一次读 ANDROID_ID 时才生成条目。
 *
 * ABX 解析器 / 序列化器的类位置随版本变（13 在 `internal.util`，15+ 在 `modules.utils`），
 * 分别由 [newParser] / [serialize] 取。
 *
 * 恢复要重启才生效 —— SettingsProvider 在 system_server 里缓存着。
 */
internal object SsaidHandler : SystemDataHandler {

    private const val TAG = "SsaidHandler"
    private const val FILE_NAME = "settings_ssaid.xml"

    override val kind: SnapshotKind = SnapshotKind.SSAID

    /** 取不到条目时给用户看的提示。 */
    override val exportFailedReason: String get() = "系统尚未给应用分配SSAID"

    /** 不在「其他」页展示，也没有整机口径的条数。 */
    override fun count(context: Context): Int? = null

    /** 没有「全量导出」这回事：SSAID 必须按应用取。 */
    override fun export(context: Context): String? = null

    override fun export(context: Context, userId: Int, uid: Int?): String? {
        if (uid == null) {
            AppLog.w(TAG, "取不到 uid，跳过 SSAID（user $userId）")
            return null
        }

        val file = fileOf(userId)
        val entries = runCatching { readEntries(file) }
            .onFailure { AppLog.w(TAG, "读 $FILE_NAME 失败：${file.length()} 字节", it) }
            .getOrNull() ?: return null

        val key = uid.toString()
        val entry = entries[key]
        // 有条目但 value 是空的（部分 ROM 用 defaultValue 表示「还没生成」），同样算没有
        if (entry == null || entry.value.isBlank()) {
            // 定位用：表里到底有哪些 key、package 是什么，和我们要的 uid 差在哪
            AppLog.w(
                TAG,
                "没有 uid=$key 的条目：${file.absolutePath} ${file.length()} 字节，" +
                    "共 ${entries.size} 条，样例 " +
                    entries.values.take(3).joinToString { "${it.name}/${it.attrs["package"]}" }
            )
            return null
        }

        // 包名是系统写进条目的备注，顺手存下来
        return SsaidBackupFile(
            packageName = entry.attrs["package"].orEmpty(),
            value = entry.value
        ).toJsonText()
    }

    override fun restore(context: Context, text: String): RestoreResult =
        // 没有包名 / uid 就写不了，走到这里说明调用方用错了入口
        RestoreResult(0, 0, 1)

    @Synchronized
    override fun restore(
        context: Context,
        text: String,
        userId: Int,
        uid: Int?
    ): RestoreResult {
        if (uid == null) return RestoreResult(0, 0, 1)

        val backup = runCatching { text.parseJson<SsaidBackupFile>() }.getOrNull()
            ?: return RestoreResult(0, 0, 1)
        if (backup.value.isBlank()) return RestoreResult(0, 0, 1)

        // key 是本机 uid 而不是快照里的旧值：应用重装后 uid 会变，得按当前的值写
        val key = uid.toString()

        val file = fileOf(userId)
        val entries = runCatching { readEntries(file) }.getOrElse {
            // 解析不了就绝不覆盖：写坏这个文件会让系统起不来
            AppLog.e(TAG, "解析 ${file.absolutePath} 失败，放弃写入", it)
            return RestoreResult(0, 0, 1)
        }

        val existing = entries[key]
        if (existing != null && existing.value == backup.value) {
            return RestoreResult(0, 1)
        }

        val next = mergeSsaid(entries.values, key, backup.value, backup.packageName)

        return runCatching {
            writeEntries(file, next)
            RestoreResult(1, 0)
        }.getOrElse {
            AppLog.e(TAG, "写入 ${file.absolutePath} 失败", it)
            RestoreResult(0, 0, 1)
        }
    }

    /** 彩信式的无参恢复对 SSAID 不适用，但带上应用后就能走到真正的写入。 */
    override fun restoreFrom(
        context: Context,
        dir: File,
        userId: Int,
        uid: Int?
    ): RestoreResult = restore(context, snapshotJson(dir, kind).readText(), userId, uid)

    private fun fileOf(userId: Int): File = File("/data/system/users/$userId/$FILE_NAME")

    // ==================== 读 ====================

    /** 读全部条目；文件不存在（这个用户从没生成过）返回空表。 */
    private fun readEntries(file: File): LinkedHashMap<String, SsaidEntry> {
        if (!file.isFile) return LinkedHashMap()
        return file.inputStream().buffered().use { parse(newParser(), it) }
    }

    /** 从 `<setting>` 读条目；属性原样保留。 */
    private fun parse(
        parser: XmlPullParser,
        input: InputStream
    ): LinkedHashMap<String, SsaidEntry> {
        val result = LinkedHashMap<String, SsaidEntry>()
        parser.setInput(input, "utf-8")
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name == "setting") {
                val attrs = LinkedHashMap<String, String>()
                for (index in 0 until parser.attributeCount) {
                    attrs[parser.getAttributeName(index)] = parser.getAttributeValue(index).orEmpty()
                }
                attrs["name"]?.let { result[it] = SsaidEntry(attrs) }
            }
            event = parser.next()
        }
        return result
    }

    // ==================== 写 ====================

    /**
     * 写回系统文件：序列化 → 临时文件 → 自查 → 修正归属 → 原子替换。
     * 任何一步失败都不碰原文件 —— 写坏这个文件系统起不来。
     */
    private fun writeEntries(file: File, entries: List<SsaidEntry>) {
        val dir = file.parentFile ?: error("找不到 ${file.absolutePath} 的父目录")
        val tmp = File(dir, "$FILE_NAME.tmp")
        try {
            tmp.writeBytes(serialize(entries))
            // 写完自己再解析一遍：序列化器的输出必须能被同一个 parser 读回来
            check(readEntries(tmp).isNotEmpty()) { "生成的 $FILE_NAME 解析为空" }

            check(
                fixupTree(
                    file = tmp,
                    uid = Process.SYSTEM_UID,
                    gid = Process.SYSTEM_UID,
                    parentContext = true,
                    dirMode = null,
                    fileMode = "600"
                )
            ) { "修正归属失败" }
            check(tmp.renameTo(file)) { "替换 $FILE_NAME 失败" }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun newParser(): XmlPullParser {
        val raw: Any = try {
            ModulesPullParser()
        } catch (_: NoClassDefFoundError) {
            InternalPullParser()
        }
        // 真实对象都实现了 XmlPullParser，stub 没声明 implements，所以先过一道 Any
        return raw as XmlPullParser
    }

    /** 条目 → ABX 字节。 */
    private fun serialize(entries: List<SsaidEntry>): ByteArray = try {
        val serializer = ModulesSerializer()
        buildAbx(entries, serializer as Any as XmlSerializer, serializer::startDocument)
    } catch (_: NoClassDefFoundError) {
        val serializer = InternalSerializer()
        buildAbx(entries, serializer as Any as XmlSerializer, serializer::startDocument)
    }

    /** `startDocument` 单独传：它是 `(String, Boolean)` 装箱签名，接口上那个是 primitive。 */
    private fun buildAbx(
        entries: List<SsaidEntry>,
        serializer: XmlSerializer,
        startDocument: (String, Boolean) -> Unit
    ): ByteArray {
        val out = ByteArrayOutputStream()
        serializer.setOutput(out, "utf-8")
        startDocument("utf-8", true)
        serializer.startTag(null, "settings")
        serializer.attribute(null, "version", "1")
        for (entry in entries) {
            serializer.startTag(null, "setting")
            for ((name, value) in entry.attrs) {
                serializer.attribute(null, name, value)
            }
            serializer.endTag(null, "setting")
        }
        serializer.endTag(null, "settings")
        serializer.endDocument()
        serializer.flush()
        return out.toByteArray()
    }
}

/**
 * 一条 `<setting>`。属性原样保留（`defaultValue` / `signature` 这些不能丢），我们只动 `value`。
 */
internal class SsaidEntry(val attrs: LinkedHashMap<String, String>) {

    val name: String get() = attrs["name"].orEmpty()

    val value: String get() = attrs["value"].orEmpty()

    val id: Int get() = attrs["id"]?.toIntOrNull() ?: -1

    fun withValue(newValue: String): SsaidEntry =
        SsaidEntry(LinkedHashMap(attrs).apply { put("value", newValue) })
}

/**
 * 把一条 SSAID 合进条目表。三条规则，错一条的现象都是「重启了也没变」：
 * 已有只改 `value`；新增 `id` 取现有最大值 + 1（照抄会撞，撞了整条被丢）；其他条目原样保留。
 */
internal fun mergeSsaid(
    entries: Collection<SsaidEntry>,
    key: String,
    value: String,
    packageName: String
): List<SsaidEntry> {
    val merged = entries.toMutableList()
    val index = merged.indexOfFirst { it.name == key }
    if (index >= 0) {
        merged[index] = merged[index].withValue(value)
    } else {
        merged += SsaidEntry(
            linkedMapOf(
                "id" to ((merged.maxOfOrNull { it.id } ?: -1) + 1).toString(),
                "name" to key,
                "value" to value,
                "package" to packageName
            )
        )
    }
    return merged
}
