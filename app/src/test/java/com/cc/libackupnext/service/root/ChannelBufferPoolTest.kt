package com.cc.libackupnext.service.root

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ChannelBufferPoolTest {

    @Test
    fun `串行调用始终复用同一块且不销毁`() {
        var created = 0
        var disposed = 0
        val pool = ChannelBufferPool(
            maxPooled = 4,
            create = { created++; Any() },
            dispose = { disposed++ },
        )
        val seen = HashSet<Any>()
        repeat(1000) { i ->
            val out = pool.withBuffer { it }
            seen.add(out)
            assertEquals("result-$i", pool.withBuffer { "result-$i" })
        }
        assertEquals(1, created)
        assertEquals(1, seen.size)
        assertEquals(0, disposed)
    }

    @Test
    fun `块内抛异常后槽位仍归还且下次可复用`() {
        var created = 0
        var disposed = 0
        val pool = ChannelBufferPool(
            maxPooled = 2,
            create = { created++; Any() },
            dispose = { disposed++ },
        )
        repeat(50) { index ->
            try {
                pool.withBuffer { _ -> throw IllegalStateException("boom $index") }
                fail("应抛出异常")
            } catch (e: IllegalStateException) {
                assertEquals("boom $index", e.message)
            }
        }
        assertEquals(1, created)
        assertEquals(0, disposed)
        pool.withBuffer {}
        assertEquals(1, created)
    }

    @Test
    fun `并发占用的槽位互不共享且归还后复用`() {
        val maxPooled = 4
        val createdList = CopyOnWriteArrayList<Any>()
        val pool = ChannelBufferPool(
            maxPooled = maxPooled,
            create = { Any().also { createdList.add(it) } },
            dispose = {},
        )
        val active = ConcurrentHashMap<Any, Thread>()
        val inUse = CountDownLatch(maxPooled)
        val release = CountDownLatch(1)
        val threads = (1..maxPooled).map {
            Thread {
                pool.withBuffer { buf ->
                    // 同一槽位绝不能同时被两个线程借走
                    check(active.putIfAbsent(buf, Thread.currentThread()) == null) { "槽位被并发共享" }
                    inUse.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    check(active.remove(buf, Thread.currentThread()))
                }
            }.also { it.start() }
        }
        assertTrue(inUse.await(5, TimeUnit.SECONDS))
        assertEquals(maxPooled, createdList.size)
        assertEquals(maxPooled, createdList.toSet().size)
        release.countDown()
        threads.forEach { it.join(5000) }

        // 全部归还后串行调用不再新建，直接命中池内实例
        val reused = pool.withBuffer { it }
        assertTrue(createdList.contains(reused))
        assertEquals(maxPooled, createdList.size)
    }

    @Test
    fun `长任务占住槽位时短查询不阻塞且池满溢出槽用完即销毁`() {
        val maxPooled = 2
        var created = 0
        val disposed = CopyOnWriteArrayList<Any>()
        val pool = ChannelBufferPool(
            maxPooled = maxPooled,
            create = { created++; Any() },
            dispose = { disposed.add(it) },
        )
        val heldSlots = CopyOnWriteArrayList<Any>()
        val longEntered = CountDownLatch(maxPooled)
        val longRelease = CountDownLatch(1)
        val longThreads = (1..maxPooled).map {
            Thread {
                pool.withBuffer { slot ->
                    heldSlots.add(slot)
                    longEntered.countDown()
                    longRelease.await(5, TimeUnit.SECONDS)
                }
            }.also { it.start() }
        }
        assertTrue(longEntered.await(5, TimeUnit.SECONDS))

        // 两个常驻槽都被长任务占着：短查询必须立即拿到另一块临时槽完成，不排队
        val shortResult = pool.withBuffer { slot ->
            assertFalse(heldSlots.contains(slot))
            assertEquals(0, disposed.size) // 执行期间尚未销毁
            "short-ok"
        }
        assertEquals("short-ok", shortResult)
        assertEquals(3, created)
        assertEquals(1, disposed.size) // 临时槽用完即关，常驻槽不销毁

        // 再模拟溢出槽里抛异常：同样要销毁临时槽且不掩盖异常
        try {
            pool.withBuffer { throw IllegalArgumentException("overflow error") }
            fail("应抛出异常")
        } catch (e: IllegalArgumentException) {
            assertEquals("overflow error", e.message)
        }
        assertEquals(4, created)
        assertEquals(2, disposed.size)

        longRelease.countDown()
        longThreads.forEach { it.join(5000) }

        // 长任务归还后：并发两路仍复用原来的两块常驻槽，不再新建也不销毁
        val usedAfter = ConcurrentHashMap.newKeySet<Any>()
        val inUseAfter = CountDownLatch(2)
        val releaseAfter = CountDownLatch(1)
        val pair = (1..2).map {
            Thread {
                pool.withBuffer { slot ->
                    usedAfter.add(slot)
                    inUseAfter.countDown()
                    releaseAfter.await(2, TimeUnit.SECONDS)
                }
            }.also { it.start() }
        }
        assertTrue(inUseAfter.await(2, TimeUnit.SECONDS))
        releaseAfter.countDown()
        pair.forEach { it.join(3000) }
        assertEquals(2, usedAfter.size)
        assertTrue(heldSlots.containsAll(usedAfter))
        assertEquals(4, created)
        assertEquals(2, disposed.size)
    }

    @Test
    fun `不同池之间互不共享也互不阻塞`() {
        var aCreated = 0
        var bCreated = 0
        val poolA = ChannelBufferPool(maxPooled = 1, create = { aCreated++; Any() }, dispose = {})
        val poolB = ChannelBufferPool(maxPooled = 1, create = { bCreated++; Any() }, dispose = {})

        val aIn = CountDownLatch(1)
        val aRelease = CountDownLatch(1)
        val t = Thread {
            poolA.withBuffer {
                aIn.countDown()
                aRelease.await(5, TimeUnit.SECONDS)
            }
        }.also { it.start() }
        assertTrue(aIn.await(5, TimeUnit.SECONDS))

        val bResult = poolB.withBuffer { "B正常执行" }
        assertEquals("B正常执行", bResult)
        assertEquals(1, aCreated)
        assertEquals(1, bCreated)
        aRelease.countDown()
        t.join(5000)
    }

    @Test
    fun `创建失败回滚计数且不污染后续复用`() {
        var attempts = 0
        var disposed = 0
        val pool = ChannelBufferPool(
            maxPooled = 1,
            create = {
                attempts++
                if (attempts <= 3) throw IllegalStateException("mem alloc fail $attempts")
                Any()
            },
            dispose = { disposed++ },
        )
        repeat(3) { i ->
            try {
                pool.withBuffer { }
                fail("应抛出创建异常")
            } catch (e: IllegalStateException) {
                assertEquals("mem alloc fail ${i + 1}", e.message)
            }
        }
        assertEquals(0, disposed)

        // maxPooled=1，前三次失败若没回滚计数，后面就会误判池已满一直走临时分支
        val first = pool.withBuffer { it }
        val second = pool.withBuffer { it }
        assertSame(first, second)
        assertEquals(4, attempts)
        assertEquals(0, disposed)
    }

    @Test
    fun `溢出临时槽的销毁异常不影响正常返回值`() {
        val latch = CountDownLatch(1)
        val pool = ChannelBufferPool(
            maxPooled = 1,
            create = { Any() },
            dispose = { throw RuntimeException("close fail") },
        )
        val holder = Thread {
            pool.withBuffer { latch.countDown(); Thread.sleep(2000) }
        }.also { it.start() }
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertEquals("ok", pool.withBuffer { "ok" })
        holder.join(3000)
    }
}
