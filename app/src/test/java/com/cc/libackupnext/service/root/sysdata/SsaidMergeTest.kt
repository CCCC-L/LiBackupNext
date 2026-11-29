package com.cc.libackupnext.service.root.sysdata

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * SSAID 合并规则。
 *
 * 这三条错了，现象都是「重启了也没变化」，是最难查的一类问题，所以单独测。
 */
class SsaidMergeTest {

    private fun entry(id: Int, name: String, value: String, pkg: String? = "com.test") =
        SsaidEntry(
            linkedMapOf<String, String>().apply {
                put("id", id.toString())
                put("name", name)
                put("value", value)
                pkg?.let { put("package", it) }
            }
        )

    @Test
    fun `已有条目只改 value，其他属性全部保留`() {
        val original = entry(3, "10123", "old", "com.foo")
        val other = entry(4, "10124", "keep", "com.bar")

        val merged = mergeSsaid(listOf(original, other), "10123", "new", "com.foo")

        assertEquals(2, merged.size)
        assertEquals("new", merged[0].value)
        // id / package 不能跟着变：id 变了等于换了一条记录
        assertEquals("3", merged[0].attrs["id"])
        assertEquals("com.foo", merged[0].attrs["package"])
        // 别的应用一个字都不动
        assertEquals(other.attrs, merged[1].attrs)
    }

    @Test
    fun `没有条目时追加，id 取现有最大值加一`() {
        val merged = mergeSsaid(
            listOf(entry(0, "10001", "a"), entry(7, "userkey", "b", "android")),
            "10002",
            "c",
            "com.new"
        )

        assertEquals(3, merged.size)
        val added = merged.last()
        assertEquals("10002", added.name)
        assertEquals("c", added.value)
        assertEquals("8", added.attrs["id"])
        assertEquals("com.new", added.attrs["package"])
    }

    @Test
    fun `空表时从 0 开始分配 id`() {
        val merged = mergeSsaid(emptyList(), "10001", "v", "com.foo")

        assertEquals(1, merged.size)
        assertEquals("0", merged[0].attrs["id"])
    }

    @Test
    fun `顺序和其他条目保持不变`() {
        val list = listOf(
            entry(0, "userkey", "key", "android"),
            entry(1, "10001", "a"),
            entry(2, "10002", "b")
        )

        val merged = mergeSsaid(list, "10001", "changed", "com.foo")

        assertEquals(listOf("userkey", "10001", "10002"), merged.map { it.name })
        // userkey 丢了系统会重新生成整机标识，绝不能动
        assertEquals("key", merged[0].value)
    }
}
