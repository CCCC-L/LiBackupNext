package com.cc.libackupnext.data.json

import com.cc.libackupnext.data.ShareDir
import kotlinx.serialization.Serializable

/**
 * SharedPreferences 里 share_dirs 清单的 JSON 结构。
 */
@Serializable
data class ShareDirDto(
    val path: String = "",
    val label: String = ""
)

fun ShareDir.toDto(): ShareDirDto = ShareDirDto(path = path, label = label)

fun ShareDirDto.toModel(): ShareDir = ShareDir(path = path, label = label)
