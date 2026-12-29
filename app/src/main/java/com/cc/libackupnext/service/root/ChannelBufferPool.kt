package com.cc.libackupnext.service.root

import java.util.ArrayDeque

/**
 * 有界常驻缓冲区池：最多常驻 [maxPooled] 块，借出期间归调用方独占，归还后复用。
 * 槽位全忙时临时创建一块用完即销毁，不排队阻塞长任务；创建/销毁由调用方注入，池随宿主进程存活。
 */
internal class ChannelBufferPool<T>(
    private val maxPooled: Int,
    private val create: () -> T,
    private val dispose: (T) -> Unit,
) {
    private val lock = Any()
    private val idle = ArrayDeque<T>()
    private var pooledCount = 0

    init {
        require(maxPooled > 0) { "maxPooled must be positive" }
    }

    fun <R> withBuffer(block: (T) -> R): R {
        val slot = borrow()
        return try {
            block(slot.value)
        } finally {
            release(slot)
        }
    }

    private fun borrow(): Borrowed<T> {
        synchronized(lock) {
            val cached = idle.pollLast()
            if (cached != null) return Borrowed(cached, pooled = true)
            if (pooledCount < maxPooled) {
                pooledCount++
                try {
                    return Borrowed(create(), pooled = true)
                } catch (t: Throwable) {
                    pooledCount--
                    throw t
                }
            }
        }
        return Borrowed(create(), pooled = false)
    }

    private fun release(slot: Borrowed<T>) {
        if (!slot.pooled) {
            runCatching { dispose(slot.value) }
            return
        }
        synchronized(lock) { idle.addLast(slot.value) }
    }

    private class Borrowed<T>(val value: T, val pooled: Boolean)
}
