@file:OptIn(ExperimentalSerializationApi::class)

package com.cc.libackupnext.data.json

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 作为普通文件进 rustic 快照的 JSON：permissions.json / wifi.json / contacts.json / calls.json。
 *
 * 这些文件会躺在老仓库里等以后恢复，字段名和层级必须保持原样。
 * 动态列（appops 的 op code、联系人的 data1..data15、通话记录的任意列名）用 Map 表达，
 * 不硬造实体类。
 */

// ==================== permissions.json（AppState） ====================

@Serializable
data class AppStateFile(
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val packageName: String = "",
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val userId: Int = 0,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val granted: List<String> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val requested: List<String> = emptyList(),
    val appops: AppOpsFile? = null,
    /**
     * null 表示快照里没有这个字段，恢复时**跳过**白名单处理。
     * 不能当成 false —— 那等于主动把用户的白名单清空。
     */
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val batteryWhitelist: Boolean? = null,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val standbyBucket: Int = -1
)

/** 包级 / uid 级的 op code -> 模式；JSON 里的 key 是数字字符串。 */
@Serializable
data class AppOpsFile(
    @SerialName("package") val packageModes: Map<String, Int> = emptyMap(),
    val uid: Map<String, Int> = emptyMap()
)

// ==================== wifi.json ====================

@Serializable
data class WifiBackupFile(val networks: List<WifiNetworkDto>)

@Serializable
data class WifiNetworkDto(
    val ssid: String,
    val password: String,
    val hidden: Boolean,
    @SerialName("key_mgmt") val keyMgmt: List<Int>,
    /** 是否为启用状态（false = 在系统里被停用）；null 为老快照未记录，恢复时按启用处理。 */
    val enabled: Boolean? = null,
    @SerialName("mac_random") val macRandom: Int? = null,
    val ip: StaticIpDto? = null,
    val proxy: ProxyDto? = null,
    val enterprise: WifiEnterpriseDto? = null,
    /** 仅为兼容解析保留：识别并跳过老快照里的 WEP 条目；不再导出，默认 null 不会写进新 JSON。 */
    @SerialName("wep_keys") val wepKeys: List<String>? = null
)

/**
 * 企业网（802.1X）参数；API 等级不够的可空字段不写。
 *
 * [caCerts] 存 Base64（X.509 DER）内联证书，但框架常把证书转存 keystore 后只回读别名，
 * 因此同时存 [caCertAliases] / [caPath] 供同机重绑。EAP-TLS 私钥不跨机搬运，
 * 只存 [clientKeyAlias] 供本机 keystore 别名仍在时恢复。
 */
@Serializable
data class WifiEnterpriseDto(
    @SerialName("eap_method") val eapMethod: Int,
    @SerialName("phase2_method") val phase2Method: Int,
    val identity: String? = null,
    @SerialName("anonymous_identity") val anonymousIdentity: String? = null,
    /** 明文密码；若框架只给掩码则为 `"*"`，恢复前会被判为不可重建。 */
    val password: String? = null,
    @SerialName("domain_suffix_match") val domainSuffixMatch: String? = null,
    @SerialName("alt_subject_match") val altSubjectMatch: String? = null,
    @SerialName("subject_match") val subjectMatch: String? = null,
    @SerialName("decorated_identity_prefix") val decoratedIdentityPrefix: String? = null,
    val plmn: String? = null,
    val realm: String? = null,
    /** 内联 CA 证书（Base64 X.509 DER），跨机恢复的主要凭据。 */
    @SerialName("ca_certs") val caCerts: List<String>? = null,
    /** keystore 里的 CA 证书别名（去掉了 `keystore://CACERT_` 前缀），用于同机重绑 CA。 */
    @SerialName("ca_cert_aliases") val caCertAliases: List<String>? = null,
    @SerialName("ca_path") val caPath: String? = null,
    @SerialName("client_key_alias") val clientKeyAlias: String? = null,
    /** Android 13+ TOFU（首次信任）。 */
    @SerialName("trust_on_first_use") val trustOnFirstUse: Boolean? = null,
    /** Android 14+ 最低 TLS 版本。 */
    @SerialName("min_tls_version") val minTlsVersion: Int? = null
)

@Serializable
data class StaticIpDto(
    val address: String? = null,
    val gateway: String? = null,
    val dns: List<String>? = null,
    val domains: String? = null
)

@Serializable
data class ProxyDto(
    val pac: String? = null,
    val host: String? = null,
    val port: Int? = null,
    val exclusions: List<String>? = null
)

// ==================== contacts.json ====================

@Serializable
data class ContactsBackup(val contacts: List<ContactDto>)

@Serializable
data class ContactDto(
    @SerialName("account_type") val accountType: String? = null,
    @SerialName("account_name") val accountName: String? = null,
    val data: List<ContactDataDto>
)

/** fields 是 ContentValues 的任意列（data1..data15），key 不能写死。 */
@Serializable
data class ContactDataDto(
    val mimetype: String,
    val fields: Map<String, String>
)

// ==================== calls.json ====================

/** 每行都是「列名 -> 值」的动态 Map：不同版本 / 厂商的列不一样。 */
@Serializable
data class CallsBackup(val calls: List<Map<String, String>>)

// ==================== sms.json ====================

/**
 * 短信：每行都是「标准列名 -> 值」。
 *
 * 只收 AOSP 定义的标准列，厂商私有列（oplus_* / rcs_* / bubble 这些）一个都不存 ——
 * 它们回写时会被 provider 拒绝，或者写进去让信息应用显示错乱。
 */
@Serializable
data class SmsBackup(val messages: List<Map<String, String>>)

// ==================== mms.json ====================

/** 彩信：一条 mms 行 + 它的地址表和 part 表。 */
@Serializable
data class MmsBackup(val messages: List<MmsDto>)

@Serializable
data class MmsDto(
    /** mms 表的字段（同样只收标准列） */
    val fields: Map<String, String>,
    /** content://mms/<id>/addr 的行：收件人 / 发件人 / 抄送 */
    val addrs: List<Map<String, String>> = emptyList(),
    val parts: List<MmsPartDto> = emptyList()
)

/**
 * 一个 part。
 *
 * @param fields part 表的字段；`_data` 不存 —— 它指向 provider 的私有目录，
 *   恢复时要重新生成
 * @param dataFile 附件在快照目录里的相对路径（`parts/xxx`）。附件是**独立文件**。
 */
@Serializable
data class MmsPartDto(
    val fields: Map<String, String>,
    val dataFile: String? = null
)

// ==================== ssaid.json ====================

/**
 * 一个应用的 SSAID：只存 `value`（唯一不可再生的内容）和 `package`（系统写的备注）。
 * 不存 uid —— 每次重装都会变，恢复按本机当前 uid 写。
 */
@Serializable
data class SsaidBackupFile(
    @SerialName("package") val packageName: String,
    val value: String
)
