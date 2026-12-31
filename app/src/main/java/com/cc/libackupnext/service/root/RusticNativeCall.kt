package com.cc.libackupnext.service.root

import android.os.SharedMemory
import com.cc.libackupnext.data.json.OkResponse
import com.cc.libackupnext.data.json.OperationEnvelope
import com.cc.libackupnext.service.json.parseJson
import com.cc.libackupnext.service.json.toJsonText
import com.cc.libackupnext.util.AppLog
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "RusticServer"

/** 单通道常驻槽上限：覆盖 restore / prune / warmUp 与前台查询并发，各自拿独立槽不串行互等。 */
private const val MAX_POOLED_NATIVE_BUFFERS = 4

private class NativeBufferSlot(val shared: SharedMemory, val buffer: ByteBuffer)

private val nativeBufferPools = ConcurrentHashMap<String, ChannelBufferPool<NativeBufferSlot>>()

/**
 * 按通道复用共享内存槽，避免每次 create/map/close（close 只关 fd，解映射要等 GC）。
 * 每次调用前 writeFrameAt 都会覆盖 offset 0 的帧头与长度，不依赖槽内旧数据。
 */
private fun nativeBufferPool(channel: NativeChannel): ChannelBufferPool<NativeBufferSlot> =
    nativeBufferPools.getOrPut(channel.name) {
        ChannelBufferPool(
            maxPooled = MAX_POOLED_NATIVE_BUFFERS,
            create = {
                val shared = SharedMemory.create(channel.name, channel.size)
                try {
                    NativeBufferSlot(shared, shared.mapReadWrite())
                } catch (t: Throwable) {
                    shared.close()
                    throw t
                }
            },
            dispose = { it.shared.close() },
        )
    }

/** 从请求 JSON 里取主进程透传的操作 id，让两侧日志能串成一条链。 */
internal fun opOf(request: String): String? = runCatching {
    request.parseJson<OperationEnvelope>().op.takeIf { it.isNotBlank() }
}.getOrNull()

/**
 * 失败响应编成 JSON 回给主进程：空串只表示成功，失败必须带上 `reason`，
 * 否则主进程只能靠一段英文猜原因。
 */
internal fun failureJson(response: OkResponse?, fallback: String): String = OkResponse(
    ok = false,
    error = response?.error.orEmpty().ifBlank { fallback },
    reason = response?.reason,
    path = response?.path
).toJsonText()

/**
 * 简单请求：写请求帧 → 调 native → 读响应，成功返回空串、失败返回响应 JSON。
 *
 * @param nativeError native 库未加载成功的错误；非空时不调 native 直接返回
 * @param failText 失败时的文案前缀，例如「修改备注失败」
 * @param channel 走哪个通道的缓冲区池，默认 rustic；rclone 侧传 [RCLONE_CHANNEL]
 */
internal fun runSimpleNative(
    request: String,
    native: (ByteBuffer) -> Int,
    nativeError: String?,
    failText: String = "操作失败",
    channel: NativeChannel = RUSTIC_CHANNEL,
): String = runNativeCall(request, native, nativeError, failText, channel).first

/**
 * 执行 native 请求并解析 [OkResponse]，返回「失败响应 JSON（空串 = 成功） to 响应体」。
 * 调用方需要读取成功响应里附带的标志位（如 [OkResponse.needFixup]）时用本函数。
 */
internal fun runNativeCall(
    request: String,
    native: (ByteBuffer) -> Int,
    nativeError: String?,
    failText: String = "操作失败",
    channel: NativeChannel = RUSTIC_CHANNEL,
): Pair<String, OkResponse?> {
    nativeError?.let { return failureJson(null, it) to null }
    val op = opOf(request)
    val startedAt = System.currentTimeMillis()

    return try {
        nativeBufferPool(channel).withBuffer { slot ->
            val buffer = slot.buffer
            writeFrameAt(buffer, 0, request)

            // 进度不在这里读：Rust 直接写进主进程建的进度区，主进程自己按槽读
            val code = native(buffer)
            val response = runCatching { readFrameAt(buffer, 0).parseJson<OkResponse>() }.getOrNull()
            // 软失败（ok=false）由主进程 BackendMessage.record 记，这里只记调用本身没跑通
            if (code != 0 || response == null) {
                AppLog.w(TAG, "$failText code=$code 耗时=${System.currentTimeMillis() - startedAt}ms", op = op)
            }

            // 响应缺失或解析失败按成功处理（沿用旧 optBoolean("ok", true) 语义）
            if (code == 0 && response?.ok != false) {
                "" to response
            } else {
                failureJson(response, "$failText（code=$code）") to response
            }
        }
    } catch (t: Throwable) {
        AppLog.e(TAG, "${failText}异常", t, op)
        failureJson(null, "${failText}异常：${t.message ?: t.javaClass.simpleName}") to null
    }
}

/**
 * 查询请求：写请求帧 → 调 native → 把响应 JSON 原样返回给主进程解析。
 *
 * @param nativeError native 库未加载成功的错误；非空时不调 native 直接返回
 * @param failText 失败时的文案前缀，例如「查询失败」
 * @param channel 走哪个通道的缓冲区池，默认 rustic；rclone 侧传 [RCLONE_CHANNEL]
 */
internal fun runQueryNative(
    request: String,
    native: (ByteBuffer) -> Int,
    nativeError: String?,
    failText: String = "查询失败",
    channel: NativeChannel = RUSTIC_CHANNEL,
): String {
    nativeError?.let { return OkResponse(ok = false, error = it).toJsonText() }
    val op = opOf(request)
    val startedAt = System.currentTimeMillis()

    return try {
        nativeBufferPool(channel).withBuffer { slot ->
            val buffer = slot.buffer
            writeFrameAt(buffer, 0, request)

            val code = native(buffer)
            val response = runCatching { readFrameAt(buffer, 0) }.getOrNull()
            if (code != 0 || response == null) {
                AppLog.w(TAG, "$failText code=$code 耗时=${System.currentTimeMillis() - startedAt}ms", op = op)
            }

            response ?: OkResponse(ok = false, error = "$failText（code=$code）").toJsonText()
        }
    } catch (t: Throwable) {
        AppLog.e(TAG, "${failText}异常", t, op)
        OkResponse(ok = false, error = "${failText}异常：${t.message ?: t.javaClass.simpleName}").toJsonText()
    }
}
