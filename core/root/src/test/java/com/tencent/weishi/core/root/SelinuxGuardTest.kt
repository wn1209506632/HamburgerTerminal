package com.tencent.weishi.core.root

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SelinuxGuard 的纯 JVM 单测（P0-2 安全网）。
 *
 * 不碰 Android framework：marker 存储与 setenforce/getenforce 都由
 * [SelinuxGuard.Store] / [SelinuxGuard.Enforcer] 注入假实现。
 *
 * 覆盖口径（对应验收第 3 条）：
 * - marker 写入（原值 + 时间戳、大小写归一、未知状态拒绝）
 * - marker 读回并恢复原值、成功后清 marker
 * - 恢复失败保留 marker、重试恰好 3 次
 * - 超过 10 分钟的残留 marker 强制回 Enforcing
 */
class SelinuxGuardTest {

    private class FakeStore(var raw: String? = null) : SelinuxGuard.Store {
        var writes = 0
        override fun read(): String? = raw
        override fun write(raw: String?) {
            this.raw = raw
            writes++
        }
    }

    private class FakeEnforcer(
        var state: String? = "Enforcing",
        var failTimes: Int = 0
    ) : SelinuxGuard.Enforcer {
        val setCalls = mutableListOf<String>()

        override fun current(): String? = state

        override fun set(value: String): Boolean {
            setCalls += value
            if (failTimes > 0) {
                failTimes--
                return false
            }
            state = value
            return true
        }
    }

    private fun marker(original: String, ts: Long) = SelinuxGuard.Marker(original, ts).encode()

    // ───────────────── marker 写入 / 读回 ─────────────────

    @Test
    fun markPendingWritesOriginalValueAndTimestamp() {
        val store = FakeStore()
        SelinuxGuard.markPending(store, "Enforcing", 1_000L)

        val decoded = SelinuxGuard.Marker.decode(store.raw)
        assertNotNull(decoded)
        assertEquals("Enforcing", decoded!!.original)
        assertEquals(1_000L, decoded.timestampMs)
        assertEquals(1, store.writes)
    }

    @Test
    fun markPendingNormalizesCase() {
        val store = FakeStore()
        SelinuxGuard.markPending(store, "permissive", 42L)
        assertEquals("Permissive", SelinuxGuard.Marker.decode(store.raw)?.original)
    }

    @Test
    fun markPendingRejectsUnknownState() {
        val store = FakeStore()
        SelinuxGuard.markPending(store, "Disabled", 42L)
        assertNull(store.raw)
        assertEquals(0, store.writes)
    }

    @Test
    fun markerRoundTripsAndOnlyExpiresAfterTenMinutes() {
        val raw = marker("Enforcing", 10_000L)
        assertEquals("Enforcing", SelinuxGuard.Marker.decode(raw)?.original)

        val decoded = SelinuxGuard.Marker.decode(raw)!!
        assertFalse(decoded.isStale(10_000L + SelinuxGuard.STALE_AFTER_MS))
        assertTrue(decoded.isStale(10_000L + SelinuxGuard.STALE_AFTER_MS + 1))
    }

    // ───────────────── 恢复 ─────────────────

    @Test
    fun restoreAndClearRestoresOriginalAndClearsMarker() {
        val store = FakeStore(marker("Enforcing", 1_000L))
        val enforcer = FakeEnforcer(state = "Permissive")

        assertTrue(SelinuxGuard.restoreAndClear(store, enforcer, 2_000L))
        assertEquals(listOf("Enforcing"), enforcer.setCalls)
        assertEquals("Enforcing", enforcer.state)
        assertNull(store.raw)
    }

    @Test
    fun restoreAndClearClearsMarkerWithoutWritingWhenAlreadyRestored() {
        val store = FakeStore(marker("Enforcing", 1_000L))
        val enforcer = FakeEnforcer(state = "Enforcing")

        assertTrue(SelinuxGuard.restoreAndClear(store, enforcer, 2_000L))
        assertTrue(enforcer.setCalls.isEmpty())
        assertNull(store.raw)
    }

    @Test
    fun restoreAndClearIsNoopWithoutMarker() {
        val store = FakeStore(null)
        val enforcer = FakeEnforcer(state = "Permissive")

        assertTrue(SelinuxGuard.restoreAndClear(store, enforcer, 2_000L))
        assertTrue(enforcer.setCalls.isEmpty())
        assertEquals("Permissive", enforcer.state)
    }

    @Test
    fun restoreRetriesThreeTimesAndKeepsMarkerOnFailure() {
        val store = FakeStore(marker("Enforcing", 1_000L))
        val enforcer = FakeEnforcer(state = "Permissive", failTimes = 99)

        assertFalse(SelinuxGuard.restoreAndClear(store, enforcer, 2_000L))
        assertEquals(3, enforcer.setCalls.size)
        assertNotNull(store.raw) // marker 保留，等下次启动继续
    }

    @Test
    fun restoreSucceedsOnThirdAttempt() {
        val store = FakeStore(marker("Enforcing", 1_000L))
        val enforcer = FakeEnforcer(state = "Permissive", failTimes = 2)

        assertTrue(SelinuxGuard.restoreAndClear(store, enforcer, 2_000L))
        assertEquals(3, enforcer.setCalls.size)
        assertNull(store.raw)
    }

    // ───────────────── 超时 / 异常残留 ─────────────────

    @Test
    fun staleMarkerForcesEnforcingInsteadOfRestoringOriginal() {
        val writtenAt = 1_000L
        val store = FakeStore(marker("Permissive", writtenAt))
        val enforcer = FakeEnforcer(state = "Permissive")
        val now = writtenAt + SelinuxGuard.STALE_AFTER_MS + 1

        assertTrue(SelinuxGuard.restoreAndClear(store, enforcer, now))
        assertEquals(listOf("Enforcing"), enforcer.setCalls)
        assertEquals("Enforcing", enforcer.state)
        assertNull(store.raw)
    }

    @Test
    fun corruptMarkerLeavesStateUntouchedAndKeepsMarker() {
        val store = FakeStore("not-a-marker")
        val enforcer = FakeEnforcer(state = "Permissive")

        assertFalse(SelinuxGuard.restoreAndClear(store, enforcer, 2_000L))
        assertTrue(enforcer.setCalls.isEmpty())
        assertEquals("Permissive", enforcer.state)
        assertEquals("not-a-marker", store.raw)
    }

    // ───────────────── 启动自检 ─────────────────

    @Test
    fun recoverIfNeededDoesNothingWithoutMarker() {
        val store = FakeStore(null)
        val enforcer = FakeEnforcer(state = "Enforcing")
        assertFalse(SelinuxGuard.recoverIfNeeded(store, enforcer, 2_000L))
        assertTrue(enforcer.setCalls.isEmpty())
    }

    @Test
    fun recoverIfNeededRestoresAndClearsResidualMarker() {
        val store = FakeStore(marker("Enforcing", 1_000L))
        val enforcer = FakeEnforcer(state = "Permissive")

        assertTrue(SelinuxGuard.recoverIfNeeded(store, enforcer, 2_000L))
        assertEquals(listOf("Enforcing"), enforcer.setCalls)
        assertNull(store.raw)
    }
}
