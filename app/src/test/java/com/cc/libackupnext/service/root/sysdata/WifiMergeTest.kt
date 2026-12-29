package com.cc.libackupnext.service.root.sysdata

import com.cc.libackupnext.data.json.StaticIpDto
import com.cc.libackupnext.data.json.WifiBackupFile
import com.cc.libackupnext.data.json.WifiEnterpriseDto
import com.cc.libackupnext.data.json.WifiNetworkDto
import com.cc.libackupnext.service.json.parseJson
import com.cc.libackupnext.service.json.toJsonText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wi-Fi 导出收敛、WEP 排除与恢复计划。
 *
 * 三处口径必须一致：界面「x 个网络」、快照内 wifi.json 条数、恢复时看到的条目数。
 */
class WifiMergeTest {

    private fun wifi(
        ssid: String,
        password: String = "pass",
        keyMgmt: List<Int> = listOf(1, 4),
        enabled: Boolean? = null,
        ip: StaticIpDto? = null,
        enterprise: WifiEnterpriseDto? = null
    ) = WifiNetworkDto(
        ssid = ssid,
        password = password,
        hidden = false,
        keyMgmt = keyMgmt,
        enabled = enabled,
        ip = ip,
        enterprise = enterprise
    )

    // ==================== 导出收敛 ====================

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
                wifi("Home", keyMgmt = listOf(1), enabled = null, ip = null),
                wifi("Home", keyMgmt = listOf(1, 8), enabled = false, ip = ip)
            )
        )

        assertEquals(1, merged.size)
        assertEquals(listOf(1, 8), merged[0].keyMgmt)
        assertEquals(false, merged[0].enabled)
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

    // ==================== 恢复计划 ====================

    @Test
    fun `恢复时空 SSID 忽略不计跳过，本机已有和快照重复都跳过`() {
        val plan = planWifiRestore(
            networks = listOf(
                wifi(""),
                wifi("   "),
                wifi("Existing"),
                wifi("New"),
                wifi("New")
            ),
            existingSsids = listOf("Existing")
        ).map { it.second }

        assertEquals(
            listOf(
                WifiRestoreAction.IGNORE,
                WifiRestoreAction.IGNORE,
                WifiRestoreAction.SKIP,
                WifiRestoreAction.ADD,
                WifiRestoreAction.SKIP
            ),
            plan
        )
    }

    @Test
    fun `普通 WPA2 WPA3 过渡模式多条 key_mgmt 正常恢复`() {
        val plan = planWifiRestore(
            listOf(wifi("Personal", keyMgmt = listOf(1, 8))),
            existingSsids = emptyList()
        )

        assertEquals(WifiRestoreAction.ADD, plan.single().second)
    }

    @Test
    fun `企业网老快照缺 enterprise 字段跳过而不算失败`() {
        val plan = planWifiRestore(
            listOf(wifi("Corp", keyMgmt = listOf(2))),
            existingSsids = emptyList()
        )

        assertEquals(WifiRestoreAction.SKIP, plan.single().second)
    }

    @Test
    fun `PEAP 与 TTLS 必须有真密码，框架掩码星号不可恢复`() {
        val peapOk = WifiEnterpriseDto(eapMethod = 0, phase2Method = 3, password = "secret")
        val peapMasked = peapOk.copy(password = "*")
        val peapBlank = peapOk.copy(password = "")
        val ttlsNoPassword = WifiEnterpriseDto(eapMethod = 2, phase2Method = 1)

        val plan = planWifiRestore(
            listOf(
                wifi("PEAP_OK", keyMgmt = listOf(2), enterprise = peapOk),
                wifi("PEAP_MASK", keyMgmt = listOf(2), enterprise = peapMasked),
                wifi("PEAP_EMPTY", keyMgmt = listOf(2), enterprise = peapBlank),
                wifi("TTLS_MASK", keyMgmt = listOf(2), enterprise = ttlsNoPassword)
            ),
            existingSsids = emptyList()
        ).map { it.second }

        assertEquals(
            listOf(
                WifiRestoreAction.ADD,
                WifiRestoreAction.SKIP,
                WifiRestoreAction.SKIP,
                WifiRestoreAction.SKIP
            ),
            plan
        )
    }

    @Test
    fun `EAP_TLS 只有本机存在客户端私钥别名时才尝试恢复`() {
        val tlsWithAlias = WifiEnterpriseDto(eapMethod = 1, phase2Method = 0, clientKeyAlias = "key")
        val tlsNoAlias = tlsWithAlias.copy(clientKeyAlias = null)

        val plan = planWifiRestore(
            listOf(
                wifi("TLS_ALIAS", keyMgmt = listOf(2), enterprise = tlsWithAlias),
                wifi("TLS_NO_ALIAS", keyMgmt = listOf(2), enterprise = tlsNoAlias)
            ),
            existingSsids = emptyList()
        ).map { it.second }

        assertEquals(listOf(WifiRestoreAction.ADD, WifiRestoreAction.SKIP), plan)
    }

    // ==================== securityType 映射 ====================

    @Test
    fun `keyMgmt 映射 securityType 覆盖过渡模式与企业与开放加密`() {
        assertEquals(listOf(2), securityTypesForKeyMgmt(listOf(1)))
        assertEquals(listOf(4), securityTypesForKeyMgmt(listOf(8)))
        assertEquals(listOf(2, 4), securityTypesForKeyMgmt(listOf(1, 8)))
        assertEquals(listOf(0), securityTypesForKeyMgmt(listOf(0)))
        assertEquals(listOf(3), securityTypesForKeyMgmt(listOf(2, 3)))
        assertEquals(listOf(5), securityTypesForKeyMgmt(listOf(2, 3, 10)))
        assertEquals(listOf(6), securityTypesForKeyMgmt(listOf(9)))
        assertEquals(listOf(0, 6), securityTypesForKeyMgmt(listOf(0, 9)))
        assertEquals(listOf(0), securityTypesForKeyMgmt(emptyList()))
        // 无法安全归并的特殊位或混合位返回空列表（调用方回退 BitSet）
        assertEquals(emptyList<Int>(), securityTypesForKeyMgmt(listOf(13)))
        assertEquals(emptyList<Int>(), securityTypesForKeyMgmt(listOf(2, 8)))
        assertEquals(emptyList<Int>(), securityTypesForKeyMgmt(listOf(1, 2)))
    }

    @Test
    fun `WEP 按 wepKeys 非空槽识别，开放网络不误判`() {
        assertFalse(hasWepKeyMaterial(null))
        assertFalse(hasWepKeyMaterial(arrayOfNulls(4)))
        assertFalse(hasWepKeyMaterial(arrayOf("", null, "", "")))
        // 开放网络 key_mgmt 也是 [0]，只要 wepKeys 为空就不算 WEP
        assertFalse(hasWepKeyMaterial(emptyArray()))
        assertTrue(hasWepKeyMaterial(arrayOf(null, null, "1234567890", null)))
    }

    // ==================== JSON 兼容 ====================

    @Test
    fun `老快照 JSON 没有新字段也能解析`() {
        val oldJson = """
            {
              "networks": [
                {
                  "ssid": "Legacy",
                  "password": "12345678",
                  "hidden": false,
                  "key_mgmt": [1, 8]
                }
              ]
            }
        """.trimIndent()

        val parsed = oldJson.parseJson<WifiBackupFile>()
        val item = parsed.networks.single()
        assertNull(item.enabled)
        assertNull(item.enterprise)
        assertNull(item.ip)
        assertEquals(WifiRestoreAction.ADD, planWifiRestore(parsed.networks, emptyList()).single().second)
    }

    @Test
    fun `新字段序列化往返一致且个人网不写出 enterprise`() {
        val personal = wifi("Home", enabled = false)
        val personalJson = personal.toJsonText()
        assertFalse(personalJson.contains("enterprise"))
        assertEquals(personal, personalJson.parseJson<WifiNetworkDto>())

        val enterprise = WifiEnterpriseDto(
            eapMethod = 0,
            phase2Method = 3,
            identity = "user@example.com",
            password = "pw",
            domainSuffixMatch = "example.com",
            caCerts = listOf("MIIB..."),
            caCertAliases = listOf("CACERT_alias_1"),
            caPath = "/etc/ssl/certs"
        )
        val dto = wifi("Corp", keyMgmt = listOf(2, 12), enterprise = enterprise)
        val decoded = dto.toJsonText().parseJson<WifiNetworkDto>()
        assertEquals(dto, decoded)
        assertFalse(decoded.toJsonText().contains("wep_keys"))
    }

    @Test
    fun `老快照里的 WEP 条目解析后按跳过处理，不误当开放网写入`() {
        val oldJson = """
            {
              "networks": [
                {
                  "ssid": "LegacyWep",
                  "password": "",
                  "hidden": false,
                  "key_mgmt": [0],
                  "wep_keys": ["1234567890"],
                  "wep_tx_key": 0
                }
              ]
            }
        """.trimIndent()

        val parsed = oldJson.parseJson<WifiBackupFile>()
        // 解析出的 wepKeys 只用于判跳过；新导出重新构造 DTO 不会写出 wep_keys
        assertEquals(listOf("1234567890"), parsed.networks.single().wepKeys)
        assertEquals(WifiRestoreAction.SKIP, planWifiRestore(parsed.networks, emptyList()).single().second)
        assertFalse(wifi("FreshExport").toJsonText().contains("wep_keys"))
    }
}
