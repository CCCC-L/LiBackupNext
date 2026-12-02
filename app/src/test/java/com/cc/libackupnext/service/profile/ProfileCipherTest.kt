package com.cc.libackupnext.service.profile

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 配置文件加解密的测试：纯 JVM，不碰 Android。
 *
 * 这里验的是「密码错了会不会被当成文件坏了」这类判断，
 * 以及密文里确实看不到明文。
 */
class ProfileCipherTest {

    private val password = "correct horse".toCharArray()

    private val json = Json { ignoreUnknownKeys = true }

    private fun encrypt(text: String) = ProfileCipher.encrypt(text, password)

    private fun assertFailed(expected: ProfileError, result: ProfileDecrypt) {
        assertTrue("应当失败：$result", result is ProfileDecrypt.Failed)
        assertEquals(expected, (result as ProfileDecrypt.Failed).error)
    }

    /** 改掉某个字段的第一个字符，模拟文件被改过。 */
    private fun tamper(text: String, key: String): String {
        val marker = "\"$key\":\""
        val start = text.indexOf(marker) + marker.length
        val replacement = if (text[start] == 'A') 'B' else 'A'
        return text.substring(0, start) + replacement + text.substring(start + 1)
    }

    // ==================== 正常路径 ====================

    @Test
    fun `加密再解密，内容一模一样`() {
        val plain = """{"schema":128,"repos":[{"password":"s3cret"}]}"""
        val result = ProfileCipher.decrypt(encrypt(plain), password)

        assertTrue(result is ProfileDecrypt.Ok)
        assertEquals(plain, (result as ProfileDecrypt.Ok).plaintext)
    }

    @Test
    fun `密文里看不到明文`() {
        val text = encrypt("""{"repoPassword":"s3cret-value"}""")

        assertFalse(text.contains("s3cret"))
        assertFalse(text.contains("repoPassword"))
    }

    @Test
    fun `同一份明文加密两次，密文不同`() {
        // 随机盐 + 随机 IV：否则相同配置会产出相同密文，能被人一眼看出「这两个人配置一样」
        val plain = """{"schema":128}"""
        assertNotEquals(encrypt(plain), encrypt(plain))
    }

    @Test
    fun `信封里带的是本应用的标记`() {
        assertTrue(encrypt("{}").contains("\"format\":\"LiBackupNext-profile\""))
    }

    // ==================== 拒绝 ====================

    @Test
    fun `密码不对时报密码错误`() {
        val text = encrypt("""{"schema":128}""")
        assertFailed(
            ProfileError.WRONG_PASSWORD,
            ProfileCipher.decrypt(text, "wrong password".toCharArray())
        )
    }

    @Test
    fun `密文被改过时报密码错误，而不是解出乱码`() {
        // GCM 的认证标签会兜住这种情况，这正是选 GCM 不选 CBC 的理由
        val text = tamper(encrypt("""{"schema":128}"""), "payload")
        assertFailed(ProfileError.WRONG_PASSWORD, ProfileCipher.decrypt(text, password))
    }

    @Test
    fun `IV 被改过也解不开`() {
        val text = tamper(encrypt("""{"schema":128}"""), "iv")
        assertFailed(ProfileError.WRONG_PASSWORD, ProfileCipher.decrypt(text, password))
    }

    @Test
    fun `选的不是配置文件时说清楚`() {
        listOf("", "   ", "随便一段文字", """{"hello":1}""").forEach { text ->
            assertFailed(ProfileError.NOT_PROFILE, ProfileCipher.decrypt(text, password))
        }
    }

    @Test
    fun `信封版本比当前新时拒绝`() {
        val text = encrypt("{}").replace("\"version\":1", "\"version\":9")
        assertFailed(ProfileError.TOO_NEW, ProfileCipher.decrypt(text, password))
    }

    @Test
    fun `载荷不是合法 base64 时判为不完整`() {
        val text = encrypt("{}").replace("\"payload\":\"", "\"payload\":\"@@@@")
        assertFailed(ProfileError.INCOMPLETE, ProfileCipher.decrypt(text, password))
    }

    // ==================== 和 SecretKeyFactory 对拍 ====================

    /**
     * 手写的 PBKDF2 必须和 `SecretKeyFactory("PBKDF2WithHmacSHA256")` 派生出一模一样的密钥。
     *
     * 这条测试是「换实现不改格式」的保证：早期版本用 SecretKeyFactory 导出的文件，
     * 换成 Mac 实现之后仍然解得开。用中文密码一并验，确认 char[] -> byte[] 的编码一致。
     */
    @Test
    fun `手写 PBKDF2 与 JCE 派生同一个密钥`() {
        listOf("ascii-password", "中文密码也要一样").forEach { raw ->
            val chars = raw.toCharArray()
            val plain = """{"schema":128,"v":"$raw"}"""
            val text = ProfileCipher.encrypt(plain, chars)

            val envelope = json.decodeFromString(ProfileCipher.Envelope.serializer(), text)
            val salt = Base64.getDecoder().decode(envelope.salt)
            val iv = Base64.getDecoder().decode(envelope.iv)
            val payload = Base64.getDecoder().decode(envelope.payload)

            val spec = PBEKeySpec(chars, salt, envelope.iterations, 256)
            val jceKey = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec).encoded
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(jceKey, "AES"),
                GCMParameterSpec(128, iv)
            )

            assertEquals(plain, String(cipher.doFinal(payload), Charsets.UTF_8))
        }
    }
}
