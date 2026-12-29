@file:OptIn(ExperimentalSerializationApi::class)

package com.cc.libackupnext.service.profile

import com.cc.libackupnext.data.json.ProfileDto
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/** 配置文件的失败原因。[message] 直接给界面展示，不要一律「导入失败」。 */
enum class ProfileError(val message: String) {
    /** 不是 JSON，或者不是本应用的配置文件（用户可能选错了文件）。 */
    NOT_PROFILE("这不是 LiBackupNext 的配置文件"),

    /** 是本应用的文件，但解析不出来：截断、下载不全、手改坏了。 */
    INCOMPLETE("配置文件不完整或已损坏"),

    /** 文件来自更新版本的应用，当前版本不认识。 */
    TOO_NEW("文件来自更新版本，请先升级应用"),

    /** 密码不对（AES-GCM 认证标签校验失败）。 */
    WRONG_PASSWORD("密码错误"),

    /** 文件是加密的，但导入时没有输入密码。 */
    PASSWORD_REQUIRED("该文件已加密，请输入密码"),

    /** 文件读不出来：URI 失效、权限被回收。 */
    UNREADABLE("无法读取该文件")
}

/** 解码结果：要么拿到完整配置，要么拿到一个原因。 */
sealed interface ProfileDecode {

    data class Ok(val profile: ProfileDto) : ProfileDecode

    data class Failed(val error: ProfileError) : ProfileDecode
}

/**
 * 配置文件的编码 / 解码。纯函数，不碰 IO、不碰 Android —— 可以直接单测。
 *
 * **全有或全无**：任何一处解析不出来就整体失败，绝不返回「能读到的部分」。
 * 导入是覆盖语义，写一半比不写更糟。
 */
object ProfileCodec {

    /**
     * 写文件专用的 Json 实例，和 [com.cc.libackupnext.service.json.AppJson] 分开：
     * - `encodeDefaults = true`：设置项全部写出
     */
    private val FileJson = Json {
        prettyPrint = true
        prettyPrintIndent = "  "
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encode(profile: ProfileDto): String =
        FileJson.encodeToString(ProfileDto.serializer(), profile)

    /**
     * 解码明文配置 JSON（未加密的文件，或信封解出的载荷）；带加密的文件走 [decodeFile]。
     *
     * @param currentSchema 当前应用的 versionCode；比它新的文件一律拒绝。
     */
    fun decode(text: String, currentSchema: Int): ProfileDecode {
        if (text.isBlank()) return ProfileDecode.Failed(ProfileError.NOT_PROFILE)

        // schema 是文件里第一个键，所以「像本应用的文件」这个判断在截断后依然成立
        val looksLikeOurs = text.contains("\"schema\"")

        val root = runCatching { Json.parseToJsonElement(text) }.getOrNull()
            ?: return ProfileDecode.Failed(
                if (looksLikeOurs) ProfileError.INCOMPLETE else ProfileError.NOT_PROFILE
            )
        if (root !is JsonObject) return ProfileDecode.Failed(ProfileError.NOT_PROFILE)

        val schema = (root["schema"] as? JsonPrimitive)?.intOrNull
            ?: return ProfileDecode.Failed(ProfileError.NOT_PROFILE)
        if (schema > currentSchema) return ProfileDecode.Failed(ProfileError.TOO_NEW)

        val profile = runCatching {
            FileJson.decodeFromString(ProfileDto.serializer(), text)
        }.getOrNull() ?: return ProfileDecode.Failed(ProfileError.INCOMPLETE)

        return ProfileDecode.Ok(profile)
    }

    /**
     * 按文件实际格式解码：加密信封先解密再解码，明文 JSON 直接解码（此时忽略 [password]）。
     *
     * 导出端只在密码非空时才写信封，所以信封配空密码必然解不开：提前报
     * [ProfileError.PASSWORD_REQUIRED]，既省一次白跑的 PBKDF2，也不会误报成「密码错误」。
     */
    fun decodeFile(text: String, password: CharArray, currentSchema: Int): ProfileDecode {
        if (!ProfileCipher.isEnvelope(text)) return decode(text, currentSchema)
        if (password.isEmpty()) return ProfileDecode.Failed(ProfileError.PASSWORD_REQUIRED)

        val plaintext = when (val decrypted = ProfileCipher.decrypt(text, password)) {
            is ProfileDecrypt.Failed -> return ProfileDecode.Failed(decrypted.error)
            is ProfileDecrypt.Ok -> decrypted.plaintext
        }
        return decode(plaintext, currentSchema)
    }
}
