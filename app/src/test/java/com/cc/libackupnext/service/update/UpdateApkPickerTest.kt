package com.cc.libackupnext.service.update

import com.cc.libackupnext.data.json.GithubAssetDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdateApkPickerTest {

    private val assets = listOf(
        GithubAssetDto(name = "LiBackupNext-1.7.6-x86_64.apk.sha256", downloadUrl = "https://example/x86.sha256"),
        GithubAssetDto(name = "LiBackupNext-1.7.6-x86_64.apk", downloadUrl = "https://example/x86.apk"),
        GithubAssetDto(name = "LiBackupNext-1.7.6-arm64.apk", downloadUrl = "https://example/arm64.apk"),
        GithubAssetDto(name = "LiBackupNext-1.7.6-arm64.apk.sha256", downloadUrl = "https://example/arm64.sha256")
    )

    @Test
    fun arm64_device_picks_arm64_apk() {
        assertEquals(
            "https://example/arm64.apk",
            pickDownloadUrl(assets, listOf("arm64-v8a", "armeabi-v7a"))
        )
    }

    @Test
    fun x86_64_device_picks_x86_64_apk() {
        assertEquals(
            "https://example/x86.apk",
            pickDownloadUrl(assets, listOf("x86_64", "arm64-v8a"))
        )
    }

    @Test
    fun legacy_single_apk_falls_back_to_any_apk() {
        val legacy = listOf(
            GithubAssetDto(name = "LiBackupNext-1.7.5.apk.sha256", downloadUrl = "https://example/legacy.sha256"),
            GithubAssetDto(name = "LiBackupNext-1.7.5.apk", downloadUrl = "https://example/legacy.apk")
        )
        assertEquals(
            "https://example/legacy.apk",
            pickDownloadUrl(legacy, listOf("x86_64"))
        )
    }

    @Test
    fun missing_matching_abi_falls_back_to_other_apk() {
        val onlyArm64 = listOf(
            GithubAssetDto(name = "LiBackupNext-1.7.6-arm64.apk", downloadUrl = "https://example/arm64.apk")
        )
        assertEquals(
            "https://example/arm64.apk",
            pickDownloadUrl(onlyArm64, listOf("x86_64"))
        )
    }

    @Test
    fun only_sha256_assets_returns_null() {
        val onlyHash = listOf(
            GithubAssetDto(name = "LiBackupNext-1.7.6-arm64.apk.sha256", downloadUrl = "https://example/a.sha256")
        )
        assertNull(pickDownloadUrl(onlyHash, listOf("arm64-v8a")))
    }
}
