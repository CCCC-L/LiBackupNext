package com.cc.libackupnext.service.root.sysdata

import android.content.Context
import android.net.LinkAddress
import android.net.ProxyInfo
import android.net.Uri
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiConfigurationHidden
import android.net.wifi.WifiEnterpriseConfig
import android.net.wifi.WifiEnterpriseConfigHidden
import android.net.wifi.WifiManager
import android.net.wifi.WifiManagerHidden
import android.os.Build
import android.util.Log
import com.cc.libackupnext.data.SnapshotKind
import com.cc.libackupnext.data.json.ProxyDto
import com.cc.libackupnext.data.json.StaticIpDto
import com.cc.libackupnext.data.json.WifiBackupFile
import com.cc.libackupnext.data.json.WifiEnterpriseDto
import com.cc.libackupnext.data.json.WifiNetworkDto
import com.cc.libackupnext.service.json.parseJson
import com.cc.libackupnext.service.json.toJsonText
import com.cc.libackupnext.util.AppLog
import dev.rikka.tools.refine.Refine
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.BitSet

/**
 * 已保存的 Wi-Fi（明文密码、企业网参数、代理与静态 IP；不含 WEP）。
 *
 * 公开 `getConfiguredNetworks()` 只返回本应用创建的网络，必须走隐藏接口
 * `getPrivilegedConfiguredNetworks()` 才能拿到全量与明文密码。系统会把过渡模式拆成
 * 同 `networkId` 的多行返回，因此 `count` 与 `export` 共用 `mergedWifiDtos`：先排除 WEP，
 * 再按 SSID 收敛，保证界面「x 个网络」与快照 `wifi.json` 条数一致。
 */
internal object WifiHandler : SystemDataHandler {

    private const val TAG = "WifiHandler"

    override val kind: SnapshotKind = SnapshotKind.WIFI

    override fun count(context: Context): Int? = runCatching {
        mergedWifiDtos(context).size
    }.onFailure { AppLog.w(TAG, "统计 Wi-Fi 失败", it) }.getOrNull()

    override fun export(context: Context): String =
        WifiBackupFile(networks = mergedWifiDtos(context)).toJsonText()

    override fun restore(context: Context, text: String): RestoreResult =
        restoreWifi(context, text.parseJson<WifiBackupFile>())

    // ==================== 导出 ====================

    private fun rawWifiConfigs(context: Context): List<WifiConfiguration> {
        val manager = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return emptyList()
        val hidden = Refine.unsafeCast<WifiManagerHidden>(manager)
        return hidden.privilegedConfiguredNetworks.orEmpty()
    }

    private fun mergedWifiDtos(context: Context): List<WifiNetworkDto> =
        mergeWifiDtosBySsid(
            rawWifiConfigs(context)
                .filterNot { hasWepKeyMaterial(it.wepKeys) }
                .map { exportWifiConfig(it) }
        )

    @Suppress("DEPRECATION")
    private fun exportWifiConfig(config: WifiConfiguration): WifiNetworkDto = WifiNetworkDto(
        ssid = unquote(config.SSID),
        password = unquote(config.preSharedKey),
        hidden = config.hiddenSSID,
        keyMgmt = keyMgmtOf(config.allowedKeyManagement),
        enabled = config.status != WifiConfiguration.Status.DISABLED,
        macRandom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            config.macRandomizationSetting
        } else {
            null
        },
        ip = staticIpOf(config),
        proxy = config.httpProxy?.let { proxy ->
            ProxyDto(
                pac = proxy.pacFileUrl?.toString(),
                host = proxy.host,
                port = proxy.port.takeIf { it > 0 },
                exclusions = proxy.exclusionList?.takeIf { it.isNotEmpty() }?.toList()
            )
        },
        enterprise = exportEnterprise(config)
    )

    /**
     * 静态 IP；DHCP 时返回 null。
     * `getIpConfiguration()` 一直是隐藏方法，全版本走 Refine；`setIpConfiguration` 的 33 分界只在恢复侧。
     */
    private fun staticIpOf(config: WifiConfiguration): StaticIpDto? {
        val ipConfig = runCatching {
            Refine.unsafeCast<WifiConfigurationHidden>(config).ipConfiguration
        }.getOrNull() ?: return null

        val static = runCatching { ipConfig.staticIpConfiguration }.getOrNull() ?: return null
        // 显式标可空，避免平台类型下 ?. 被判多余
        val linkAddress: LinkAddress? = static.ipAddress
        val dnsServers: List<InetAddress>? = static.dnsServers
        return StaticIpDto(
            address = linkAddress?.toString(),
            gateway = static.gateway?.hostAddress,
            dns = dnsServers?.takeIf { it.isNotEmpty() }?.mapNotNull { it.hostAddress },
            domains = static.domains?.takeIf { it.isNotBlank() }
        )
    }

    /** `allowedKeyManagement` 是个 BitSet，存成「哪些位是 true」的数组。 */
    private fun keyMgmtOf(bits: BitSet?): List<Int> {
        if (bits == null) return emptyList()
        return (0 until bits.size()).filter { bits.get(it) }
    }

    /** 读取 keystore 中的 CA 别名；部分 Android 12 无 plural 接口时降级单别名。 */
    private fun caAliasesOf(hidden: WifiEnterpriseConfigHidden): List<String>? {
        val plural = runCatching { hidden.caCertificateAliases?.filter { it.isNotBlank() } }.getOrNull()
        if (!plural.isNullOrEmpty()) return plural

        val single = runCatching { hidden.caCertificateAlias }.getOrNull()
        return single?.takeIf { it.isNotBlank() }?.let { listOf(it) }
    }

    @Suppress("DEPRECATION")
    private fun exportEnterprise(config: WifiConfiguration): WifiEnterpriseDto? {
        val ent = config.enterpriseConfig ?: return null
        if (keyMgmtOf(config.allowedKeyManagement).none { it in ENTERPRISE_KEY_MGMT } || ent.eapMethod < 0) {
            return null
        }
        val hidden = Refine.unsafeCast<WifiEnterpriseConfigHidden>(ent)

        val certs = runCatching { ent.caCertificates }
            .getOrNull()
            ?.mapNotNull { cert -> runCatching { certToBase64(cert) }.getOrNull() }
            ?.takeIf { it.isNotEmpty() }

        return WifiEnterpriseDto(
            eapMethod = ent.eapMethod,
            phase2Method = ent.phase2Method,
            identity = ent.identity,
            anonymousIdentity = ent.anonymousIdentity,
            password = ent.password,
            domainSuffixMatch = ent.domainSuffixMatch,
            altSubjectMatch = ent.altSubjectMatch,
            subjectMatch = ent.subjectMatch,
            decoratedIdentityPrefix = ent.decoratedIdentityPrefix,
            plmn = ent.plmn,
            realm = ent.realm,
            caCerts = certs,
            caCertAliases = caAliasesOf(hidden),
            caPath = runCatching { hidden.caPath }.getOrNull()?.takeIf { it.isNotBlank() },
            clientKeyAlias = runCatching { ent.clientKeyPairAlias }.getOrNull(),
            trustOnFirstUse = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                runCatching { ent.isTrustOnFirstUseEnabled }.getOrNull()
            } else {
                null
            },
            minTlsVersion = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                runCatching { ent.minimumTlsVersion }.getOrNull()
            } else {
                null
            }
        )
    }

    // ==================== 恢复 ====================

    @Suppress("DEPRECATION")
    private fun restoreWifi(context: Context, backup: WifiBackupFile): RestoreResult {
        val manager = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return RestoreResult(0, 0)

        // 同名（SSID）的网络已经存在就跳过 —— 不覆盖本机现有配置与密码
        val existing = rawWifiConfigs(context)
            .map { unquote(it.SSID) }
            .filter { it.isNotBlank() }
        val plan = planWifiRestore(backup.networks, existing)

        var added = 0
        var skipped = 0
        var failed = 0

        for ((network, action) in plan) {
            when (action) {
                WifiRestoreAction.IGNORE -> Unit

                WifiRestoreAction.SKIP -> {
                    skipped++
                    Log.d(TAG, "跳过已存在或无法完整重建的 Wi-Fi：${network.ssid}")
                }

                WifiRestoreAction.ADD -> {
                    val config = buildWifiConfig(network)
                    val result = runCatching { manager.addNetworkPrivileged(config) }
                        .onFailure { Log.w(TAG, "addNetworkPrivileged 异常：${network.ssid}", it) }
                        .getOrNull()
                    if (result == null ||
                        result.statusCode != WifiManager.AddNetworkResult.STATUS_SUCCESS ||
                        result.networkId < 0
                    ) {
                        Log.w(TAG, "添加 Wi-Fi 失败：${network.ssid} status=${result?.statusCode}")
                        failed++
                        continue
                    }

                    val networkId = result.networkId
                    if (network.enabled == false) {
                        runCatching { manager.disableNetwork(networkId) }
                    } else {
                        // false = 不强制立即连接
                        runCatching { manager.enableNetwork(networkId, false) }
                    }
                    added++
                }
            }
        }
        return RestoreResult(added, skipped, failed)
    }

    @Suppress("DEPRECATION")
    private fun buildWifiConfig(network: WifiNetworkDto): WifiConfiguration {
        val config = WifiConfiguration()
        config.SSID = quote(network.ssid)
        config.hiddenSSID = network.hidden

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            config.macRandomizationSetting =
                network.macRandom ?: WifiConfiguration.RANDOMIZATION_AUTO
        }

        network.password.takeIf { it.isNotEmpty() }?.let { password ->
            config.preSharedKey = quote(password)
        }

        applyKeyMgmt(config, network.keyMgmt)

        network.proxy?.let { proxy ->
            config.httpProxy = buildProxy(proxy)
        }

        network.ip?.let { ip ->
            val ipConfig = StaticIpFactory.build(
                ip.address?.takeIf { it.isNotBlank() },
                ip.gateway?.takeIf { it.isNotBlank() },
                ip.dns,
                ip.domains?.takeIf { it.isNotBlank() }
            )
            if (ipConfig != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    config.setIpConfiguration(ipConfig)
                } else {
                    runCatching {
                        Refine.unsafeCast<WifiConfigurationHidden>(config).setIpConfiguration(ipConfig)
                    }.onFailure { Log.w(TAG, "设置静态 IP 失败：${network.ssid}", it) }
                }
            }
        }

        network.enterprise?.let { entDto ->
            config.enterpriseConfig = buildEnterpriseConfig(entDto)
        }

        return config
    }

    /**
     * 写入安全性。
     *
     * 直接给 `allowedKeyManagement` 设 `{1,8}` 会被系统当成单组位集存成纯 SAE `[8]`；
     * 改用 `addSecurityParams(securityType)` 逐个添加安全参数，才能还原出同 networkId 的
     * WPA2 与 WPA3 行。接口缺失（如 Android 12）或执行失败时回退 `allowedKeyManagement` 设位。
     */
    private fun applyKeyMgmt(config: WifiConfiguration, keyMgmt: List<Int>) {
        val types = securityTypesForKeyMgmt(keyMgmt)
        if (types.isNotEmpty() && supportsAddSecurityParams) {
            val applied = runCatching {
                val hidden = Refine.unsafeCast<WifiConfigurationHidden>(config)
                types.forEach { hidden.addSecurityParams(it) }
            }.isSuccess
            if (applied) return
        }
        config.allowedKeyManagement.clear()
        if (keyMgmt.isEmpty()) config.allowedKeyManagement.set(0)
        keyMgmt.forEach { if (it >= 0) config.allowedKeyManagement.set(it) }
    }

    @Suppress("DEPRECATION")
    private fun buildEnterpriseConfig(dto: WifiEnterpriseDto): WifiEnterpriseConfig {
        val ent = WifiEnterpriseConfig()
        if (dto.eapMethod >= 0) ent.setEapMethod(dto.eapMethod)
        ent.setPhase2Method(dto.phase2Method)

        dto.identity?.takeIf { it.isNotEmpty() }?.let { ent.setIdentity(it) }
        dto.anonymousIdentity?.takeIf { it.isNotEmpty() }?.let { ent.setAnonymousIdentity(it) }
        dto.password?.takeIf { it.isNotEmpty() && it != MASKED_PASSWORD }?.let { ent.setPassword(it) }
        dto.domainSuffixMatch?.takeIf { it.isNotEmpty() }?.let { ent.setDomainSuffixMatch(it) }
        dto.altSubjectMatch?.takeIf { it.isNotEmpty() }?.let { ent.setAltSubjectMatch(it) }
        dto.subjectMatch?.takeIf { it.isNotEmpty() }?.let { ent.setSubjectMatch(it) }
        dto.decoratedIdentityPrefix?.takeIf { it.isNotEmpty() }?.let { ent.setDecoratedIdentityPrefix(it) }
        dto.plmn?.takeIf { it.isNotEmpty() }?.let { ent.setPlmn(it) }
        dto.realm?.takeIf { it.isNotEmpty() }?.let { ent.setRealm(it) }

        applyEnterpriseCa(ent, dto)

        dto.clientKeyAlias?.takeIf { it.isNotBlank() }?.let {
            runCatching { ent.setClientKeyPairAlias(it) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && dto.trustOnFirstUse != null) {
            runCatching { ent.enableTrustOnFirstUse(dto.trustOnFirstUse) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && dto.minTlsVersion != null) {
            runCatching { ent.minimumTlsVersion = dto.minTlsVersion }
        }
        return ent
    }

    /** CA 恢复优先级：内联证书导入（跨机可用）> keystore 别名重绑（同机）> `ca_path`。 */
    private fun applyEnterpriseCa(ent: WifiEnterpriseConfig, dto: WifiEnterpriseDto) {
        val inlineCerts = dto.caCerts
            ?.mapNotNull { runCatching { base64ToCert(it) }.getOrNull() }
            .orEmpty()
        val aliases = dto.caCertAliases?.filter { it.isNotBlank() }.orEmpty()

        when {
            inlineCerts.isNotEmpty() ->
                runCatching { ent.setCaCertificates(inlineCerts.toTypedArray()) }

            aliases.isNotEmpty() -> {
                val hidden = Refine.unsafeCast<WifiEnterpriseConfigHidden>(ent)
                // plural 接口在部分 Android 12 上不存在时，降级重绑第一个别名
                runCatching { hidden.setCaCertificateAliases(aliases.toTypedArray()) }
                    .onFailure { runCatching { hidden.setCaCertificateAlias(aliases.first()) } }
            }

            !dto.caPath.isNullOrBlank() ->
                runCatching { Refine.unsafeCast<WifiEnterpriseConfigHidden>(ent).setCaPath(dto.caPath) }
        }
    }

    @Suppress("DEPRECATION")
    private fun buildProxy(proxy: ProxyDto): ProxyInfo? {
        val pac = proxy.pac?.takeIf { it.isNotBlank() }
        if (pac != null) return ProxyInfo.buildPacProxy(Uri.parse(pac))

        val host = proxy.host?.takeIf { it.isNotBlank() } ?: return null
        val port = proxy.port ?: 0
        val exclusions = proxy.exclusions

        return if (exclusions.isNullOrEmpty()) {
            ProxyInfo.buildDirectProxy(host, port)
        } else {
            ProxyInfo.buildDirectProxy(host, port, exclusions)
        }
    }

    private fun certToBase64(cert: X509Certificate): String =
        Base64.getEncoder().encodeToString(cert.encoded)

    private fun base64ToCert(text: String): X509Certificate {
        val bytes = Base64.getDecoder().decode(text)
        return CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(bytes)) as X509Certificate
    }

    /** 用临时实例探测一次隐藏接口 `addSecurityParams(int)` 在当前 ROM 是否可用。 */
    private val supportsAddSecurityParams: Boolean by lazy {
        runCatching {
            Refine.unsafeCast<WifiConfigurationHidden>(WifiConfiguration())
                .addSecurityParams(WifiConfiguration.SECURITY_TYPE_OPEN)
            true
        }.getOrDefault(false)
    }

    /** `WifiConfiguration` 里的 SSID / 密码都要带引号。 */
    private fun quote(value: String): String = "\"" + value.replace("\"", "\\\"") + "\""

    private fun unquote(value: String?): String =
        value.orEmpty().removeSurrounding("\"").replace("\\\"", "\"")
}

// ==================== 纯逻辑（供 JVM 单测） ====================

/** WEP 与开放网 keyMgmt 都是 bit 0，只能靠 `wepKeys` 是否有非空槽位区分。 */
internal fun hasWepKeyMaterial(raw: Array<String?>?): Boolean =
    raw?.any { !it.isNullOrEmpty() } == true

private val SUITE_B_192_KEY_MGMT = setOf(
    WifiConfiguration.KeyMgmt.SUITE_B_192,
    WifiConfiguration.KeyMgmt.WPA_EAP,
    WifiConfiguration.KeyMgmt.IEEE8021X
)

private val EAP_SECURITY_KEY_MGMT = setOf(
    WifiConfiguration.KeyMgmt.WPA_EAP,
    WifiConfiguration.KeyMgmt.IEEE8021X,
    WifiConfiguration.KeyMgmt.WPA_EAP_SHA256,
    WifiConfiguration.KeyMgmt.FT_EAP
)

private val PSK_KEY_MGMT = setOf(
    WifiConfiguration.KeyMgmt.WPA_PSK,
    WifiConfiguration.KeyMgmt.WPA_PSK_SHA256,
    WifiConfiguration.KeyMgmt.WPA2_PSK
)

private val PERSONAL_KEY_MGMT = PSK_KEY_MGMT + setOf(
    WifiConfiguration.KeyMgmt.NONE,
    WifiConfiguration.KeyMgmt.SAE,
    WifiConfiguration.KeyMgmt.OWE
)

/**
 * 把 `keyMgmt` 位值映射为 securityType 列表（给 `addSecurityParams(int)` 用）。
 * 同一安全类型的多个 keyMgmt 位归并为一个 securityType；空列表按开放网处理。
 * 混入无法归并的组合（如个人位与企业位混设、WAPI 等特殊位）返回空列表，由调用方回退设 BitSet。
 */
internal fun securityTypesForKeyMgmt(keyMgmt: List<Int>): List<Int> {
    val bits = keyMgmt.toSet()
    if (bits.isEmpty()) return listOf(WifiConfiguration.SECURITY_TYPE_OPEN)

    if (WifiConfiguration.KeyMgmt.SUITE_B_192 in bits) {
        return if (bits.all { it in SUITE_B_192_KEY_MGMT }) {
            listOf(WifiConfiguration.SECURITY_TYPE_EAP_SUITE_B)
        } else {
            emptyList()
        }
    }
    if (bits.all { it in EAP_SECURITY_KEY_MGMT }) return listOf(WifiConfiguration.SECURITY_TYPE_EAP)

    if (bits.all { it in PERSONAL_KEY_MGMT }) {
        val types = LinkedHashSet<Int>()
        if (WifiConfiguration.KeyMgmt.NONE in bits) types += WifiConfiguration.SECURITY_TYPE_OPEN
        if (bits.any { it in PSK_KEY_MGMT }) types += WifiConfiguration.SECURITY_TYPE_PSK
        if (WifiConfiguration.KeyMgmt.SAE in bits) types += WifiConfiguration.SECURITY_TYPE_SAE
        if (WifiConfiguration.KeyMgmt.OWE in bits) types += WifiConfiguration.SECURITY_TYPE_OWE
        return types.toList()
    }
    return emptyList()
}

/** 框架返回的企业密码掩码，不能当成真密码写回。 */
private const val MASKED_PASSWORD = "*"

private val PASSWORD_REQUIRED_EAP_METHODS = setOf(
    WifiEnterpriseConfig.Eap.PEAP,
    WifiEnterpriseConfig.Eap.TTLS,
    WifiEnterpriseConfig.Eap.PWD
)

private val ENTERPRISE_KEY_MGMT = setOf(
    WifiConfiguration.KeyMgmt.WPA_EAP,
    WifiConfiguration.KeyMgmt.IEEE8021X,
    WifiConfiguration.KeyMgmt.WPA_EAP_SHA256,
    WifiConfiguration.KeyMgmt.SUITE_B_192,
    WifiConfiguration.KeyMgmt.FT_EAP,
    WifiConfiguration.KeyMgmt.OSEN,
    WifiConfiguration.KeyMgmt.WAPI_CERT,
    WifiConfiguration.KeyMgmt.DPP
)

/**
 * 按 SSID 收敛导出列表：
 * - 空 / 空白 SSID 直接剔除；
 * - 同 SSID 且密码一致的多条合并 `key_mgmt` 并集，并补齐首条缺失的可空字段；
 * - 同 SSID 但密码不同（安全类型不同导致 configKey 不同）保留首条，与恢复「同名不覆盖」一致。
 */
internal fun mergeWifiDtosBySsid(dtos: List<WifiNetworkDto>): List<WifiNetworkDto> {
    val groups = dtos.filter { it.ssid.isNotBlank() }.groupBy { it.ssid }
    return groups.values.map { group ->
        val first = group.first()
        if (group.size == 1) return@map first

        val compatible = group.filter { it.password == first.password }
        first.copy(
            keyMgmt = compatible.flatMap { it.keyMgmt }.filter { it >= 0 }.distinct().sorted(),
            enabled = first.enabled ?: compatible.firstNotNullOfOrNull { it.enabled },
            macRandom = first.macRandom ?: compatible.firstNotNullOfOrNull { it.macRandom },
            ip = first.ip ?: compatible.firstNotNullOfOrNull { it.ip },
            proxy = first.proxy ?: compatible.firstNotNullOfOrNull { it.proxy },
            enterprise = first.enterprise ?: compatible.firstNotNullOfOrNull { it.enterprise }
        )
    }
}

internal enum class WifiRestoreAction {
    ADD,
    SKIP,
    IGNORE
}

private fun canRebuildEnterprise(network: WifiNetworkDto): Boolean {
    val ent = network.enterprise
    val hasEnterpriseBits = network.keyMgmt.any { it in ENTERPRISE_KEY_MGMT }
    if (ent == null) return !hasEnterpriseBits
    if (ent.eapMethod < 0) return false

    // EAP-TLS 需要客户端私钥；跨机带不走私钥，只有本机 keystore 别名仍在时才能按别名尝试
    if (ent.eapMethod == WifiEnterpriseConfig.Eap.TLS) return !ent.clientKeyAlias.isNullOrBlank()

    if (ent.eapMethod in PASSWORD_REQUIRED_EAP_METHODS) {
        return !ent.password.isNullOrEmpty() && ent.password != MASKED_PASSWORD
    }

    return true
}

/**
 * 为快照中的每条网络决定恢复动作（纯函数，顺序与输入一致）：
 * - 空 SSID：IGNORE，不计入 added / skipped / failed；
 * - 老快照 WEP 条目、本机已有或快照内重复的 SSID、无法完整重建的企业网：SKIP；
 * - 其余：ADD。
 */
internal fun planWifiRestore(
    networks: List<WifiNetworkDto>,
    existingSsids: Collection<String>
): List<Pair<WifiNetworkDto, WifiRestoreAction>> {
    val seen = existingSsids.toHashSet()
    return networks.map { network ->
        val action = when {
            network.ssid.isBlank() -> WifiRestoreAction.IGNORE
            !network.wepKeys.isNullOrEmpty() -> WifiRestoreAction.SKIP
            !seen.add(network.ssid) -> WifiRestoreAction.SKIP
            !canRebuildEnterprise(network) -> WifiRestoreAction.SKIP
            else -> WifiRestoreAction.ADD
        }
        network to action
    }
}
