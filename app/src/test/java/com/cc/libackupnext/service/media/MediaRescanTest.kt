package com.cc.libackupnext.service.media

import org.junit.Assert.assertEquals
import org.junit.Test

class MediaRescanTest {

    @Test
    fun `非存储卷目录跳过的提示与跨用户跳过区分开`() {
        val nonVolume = RescanResult(
            indexed = 0,
            total = 0,
            truncated = false,
            timedOut = false,
            skipReason = RescanResult.SkipReason.NON_VOLUME
        )
        assertEquals("目录不在存储卷内，跳过索引重建", nonVolume.text)

        val crossUser = RescanResult(
            indexed = 0,
            total = 0,
            truncated = false,
            timedOut = false,
            skipReason = RescanResult.SkipReason.CROSS_USER
        )
        assertEquals("目录不在当前用户空间，跳过索引重建", crossUser.text)
    }
}
