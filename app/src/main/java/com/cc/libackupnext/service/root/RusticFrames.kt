package com.cc.libackupnext.service.root

import java.nio.ByteBuffer

/**
 * 主进程与 `:root` 之间的共享内存帧协议（rustic / rclone 共用）。
 *
 * 两边各映射同一块匿名共享内存，谁也不用序列化整块 buffer，只读写自己那一段。
 * 帧格式是「大端 i32 长度 + UTF-8 JSON」，必须和 Rust 侧一致，改动要同步
 * `rustic_server` / `rclone_bridge` 的解析代码。
 *
 * 每个通道有自己的名字和容量，两块内存互不相干，同名不会互相干扰。
 */

/** 一块共享内存通道。 */
internal class NativeChannel(val name: String, val size: Int)

/** 请求 / 响应区：快照列表要一次塞进 512KB 的响应里，总量留了点余量。 */
internal const val RUSTIC_BUFFER_SIZE = 576 * 1024

internal const val RUSTIC_SHARED_MEMORY_NAME = "libackup-rustic"

/** rustic 的通道。 */
internal val RUSTIC_CHANNEL = NativeChannel(RUSTIC_SHARED_MEMORY_NAME, RUSTIC_BUFFER_SIZE)

/**
 * rclone 的通道。
 *
 * 只用请求 / 响应区。容量和 rustic 一致 —— native 侧对缓冲区大小有下限假设，
 * 这里不图省那 64KB。
 */
internal val RCLONE_CHANNEL = NativeChannel("libackup-rclone", RUSTIC_BUFFER_SIZE)

// 进度区已经不在这块共享内存里了：主进程单独建一块只放 stage 槽的内存
// （布局见 service/progress/ProgressSlotReader），随 AIDL 传给 :root。
// 这里只剩请求 / 响应区。

/**
 * 把一段 JSON 写进 [buffer] 的 [offset] 处。
 *
 * 前 4 字节是大端长度，后面是 UTF-8 正文 —— ByteBuffer 默认大端，Rust 侧按大端解析。
 */
internal fun writeFrameAt(buffer: ByteBuffer, offset: Int, json: String) {
    val bytes = json.toByteArray(Charsets.UTF_8)
    require(offset + 4 + bytes.size <= buffer.capacity()) { "请求数据过长" }

    buffer.putInt(offset, bytes.size)
    val dup = buffer.duplicate()
    dup.position(offset + 4)
    dup.put(bytes)
}

/** 帧里是 UTF-8 JSON 文本；原样返回，由调用方按需要解析成 DTO。 */
internal fun readFrameAt(buffer: ByteBuffer, offset: Int): String {
    val length = buffer.getInt(offset)
    require(length in 0..(buffer.capacity() - offset - 4)) { "数据长度非法: $length" }

    val bytes = ByteArray(length)
    val dup = buffer.duplicate()
    dup.position(offset + 4)
    dup.get(bytes)
    return String(bytes, Charsets.UTF_8)
}
