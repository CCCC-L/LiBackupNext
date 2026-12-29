package com.cc.libackupnext.service.root.sysdata

import com.cc.libackupnext.data.json.StaticIpDto
import com.cc.libackupnext.data.json.WifiNetworkDto
import org.junit.Assert.assertEquals
import org.junit.Test

/** Wi-Fi 导出按 SSID 收敛：界面「x 个网络」与快照 `wifi.json` 条数保持一致。 */
class WifiMergeTest {

    private fun wifi(
        ssid: String,
        password: String = "pass",
        keyMgmt: List<Int> = listOf(1, 4),
        ip: StaticIpDto? = null
    ) = WifiNetworkDto(
        ssid = ssid,
        password = password,
        hidden = false,
        keyMgmt = keyMgmt,
        ip = ip
    )

    @Test
    fun `空白 SSID 不计入导出与条数`() {
        val merged = mergeWifiDtosBySsid(
            listOf(wifi(""), wifi("   "), wifi("Home"), wifi("Home"))
        )

        assertEquals(listOf("Home"), merged.map { it.ssid })
    }

    @Test
    fun `同 SSID 同密码合并 key_mgmt 并集并补齐缺失字段`() {
        val ip = StaticIpDto(address = "192.168.1.20/24", gateway = "192.168.1.1")
        val merged = mergeWifiDtosBySsid(
            listOf(
                wifi("Home", keyMgmt = listOf(1), ip = null),
                wifi("Home", keyMgmt = listOf(1, 8), ip = ip)
            )
        )

        assertEquals(1, merged.size)
        assertEquals(listOf(1, 8), merged[0].keyMgmt)
        assertEquals(ip, merged[0].ip)
    }

    @Test
    fun `同 SSID 不同密码保留首条不合并`() {
        val merged = mergeWifiDtosBySsid(
            listOf(
                wifi("Dual", password = "first", keyMgmt = listOf(1)),
                wifi("Dual", password = "second", keyMgmt = listOf(8)),
                wifi("Other", password = "other")
            )
        )

        assertEquals(2, merged.size)
        assertEquals("first", merged[0].password)
        assertEquals(listOf(1), merged[0].keyMgmt)
        assertEquals("Other", merged[1].ssid)
    }
}
