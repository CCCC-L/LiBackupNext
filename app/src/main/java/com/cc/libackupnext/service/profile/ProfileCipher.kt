package com.cc.libackupnext.service.profile

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** 解密结果：要么是明文，要么是失败原因。 */
sealed interface ProfileDecrypt {

    data class Ok(val plaintext: String) : ProfileDecrypt

    data class Failed(val error: ProfileError) : ProfileDecrypt
}

/**
 * 配置文件的加解密。
 *
 * 文件里装着仓库密码，填了密码就**整份加密**，不挑几个字段部分加密 ——
 * 部分加密除了让实现变复杂，什么也保护不了。密码留空时由调用方直接写明文。
 *
 * 结构是「明文信封 + 密文载荷」：
 * ```
 * { format, version, kdf, iterations, salt, iv, payload }
 * ```
 * 信封只放解密必需的东西（盐、IV、迭代次数），没有任何业务内容；
 * 载荷是 AES-256-GCM 的密文，末尾带认证标签。
 */
object ProfileCipher {

    /** 信封上的标记：区分「加密信封」「明文配置」和「不是本应用的文件」。 */
    private const val FORMAT = "LiBackupNext-profile"

    /** 信封版本。将来换算法时加一，读取端只拒绝比自己新的。 */
    private const val VERSION = 1

    private const val KDF_LABEL = "PBKDF2-SHA256"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    /**
     * PBKDF2 迭代次数：**速度与暴力破解成本的旋钮**，只影响新导出的文件。
     * 读取时以信封里记的 `iterations` 为准，所以改这个值不影响已经导出的文件。
     */
    private const val ITERATIONS = 10_000

    /** 读文件时接受的迭代次数范围：防止有人塞个 20 亿进来把解密拖死。 */
    private const val MIN_ITERATIONS = 10_000
    private const val MAX_ITERATIONS = 2_000_000

    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val KEY_BITS = 256

    private val EnvelopeJson = Json { ignoreUnknownKeys = true }

    /**
     * 复用同一个随机源。
     *
     * `SecureRandom()` 每次 new 都要走一遍 provider 查找和播种，几毫秒白花；
     * 它本身是线程安全的，一个实例够用。
     */
    private val random by lazy { SecureRandom() }

    @Serializable
    internal data class Envelope(
        val format: String,
        val version: Int,
        val kdf: String,
        val iterations: Int,
        val salt: String,
        val iv: String,
        val payload: String
    )

    /**
     * @param password 由调用方持有并在用完后清零，这里不清（调用方可能还要复用）。
     */
    fun encrypt(plaintext: String, password: CharArray): String {
        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.ENCRYPT_MODE,
            deriveKey(password, salt, ITERATIONS),
            GCMParameterSpec(TAG_BITS, iv)
        )
        val payload = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))

        val envelope = Envelope(
            format = FORMAT,
            version = VERSION,
            kdf = KDF_LABEL,
            iterations = ITERATIONS,
            salt = encode(salt),
            iv = encode(iv),
            payload = encode(payload)
        )
        return EnvelopeJson.encodeToString(Envelope.serializer(), envelope)
    }

    /** 是不是加密信封：只认信封上的 `format` 标记，明文配置 JSON 没有这个键。 */
    fun isEnvelope(text: String): Boolean {
        val obj = runCatching { EnvelopeJson.parseToJsonElement(text) }.getOrNull() as? JsonObject
            ?: return false
        return (obj["format"] as? JsonPrimitive)?.contentOrNull == FORMAT
    }

    fun decrypt(text: String, password: CharArray): ProfileDecrypt {
        if (text.isBlank()) return ProfileDecrypt.Failed(ProfileError.NOT_PROFILE)

        val envelope = runCatching {
            EnvelopeJson.decodeFromString(Envelope.serializer(), text)
        }.getOrNull() ?: return ProfileDecrypt.Failed(ProfileError.NOT_PROFILE)

        if (envelope.format != FORMAT) return ProfileDecrypt.Failed(ProfileError.NOT_PROFILE)
        if (envelope.version > VERSION) return ProfileDecrypt.Failed(ProfileError.TOO_NEW)

        val salt = decode(envelope.salt) ?: return ProfileDecrypt.Failed(ProfileError.INCOMPLETE)
        val iv = decode(envelope.iv) ?: return ProfileDecrypt.Failed(ProfileError.INCOMPLETE)
        val payload = decode(envelope.payload)
            ?: return ProfileDecrypt.Failed(ProfileError.INCOMPLETE)

        val iterations = envelope.iterations.coerceIn(MIN_ITERATIONS, MAX_ITERATIONS)
        val plain = runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                deriveKey(password, salt, iterations),
                GCMParameterSpec(TAG_BITS, iv)
            )
            cipher.doFinal(payload)
        }.getOrNull() ?: return ProfileDecrypt.Failed(ProfileError.WRONG_PASSWORD)

        return ProfileDecrypt.Ok(String(plain, Charsets.UTF_8))
    }

    private fun deriveKey(password: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val raw = pbkdf2(
            password = String(password).toByteArray(Charsets.UTF_8),
            salt = salt,
            iterations = iterations,
            keyBytes = KEY_BITS / 8
        )
        return SecretKeySpec(raw, "AES")
    }

    /**
     * PBKDF2-HMAC-SHA256。
     */
    private fun pbkdf2(
        password: ByteArray,
        salt: ByteArray,
        iterations: Int,
        keyBytes: Int
    ): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password, "HmacSHA256"))

        val hLen = mac.macLength
        val blocks = (keyBytes + hLen - 1) / hLen
        val out = ByteArray(blocks * hLen)
        val index = ByteArray(4)

        for (block in 1..blocks) {
            index[0] = (block ushr 24).toByte()
            index[1] = (block ushr 16).toByte()
            index[2] = (block ushr 8).toByte()
            index[3] = block.toByte()

            mac.update(salt)
            mac.update(index)
            var u = mac.doFinal()
            val t = u.copyOf()

            for (round in 2..iterations) {
                u = mac.doFinal(u)
                for (i in t.indices) {
                    t[i] = (t[i].toInt() xor u[i].toInt()).toByte()
                }
            }
            System.arraycopy(t, 0, out, (block - 1) * hLen, hLen)
        }
        return out.copyOf(keyBytes)
    }

    private fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun decode(text: String): ByteArray? =
        runCatching { Base64.getDecoder().decode(text) }.getOrNull()
}
