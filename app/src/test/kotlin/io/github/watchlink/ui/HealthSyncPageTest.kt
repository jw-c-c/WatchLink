package io.github.watchlink.ui

import io.github.watchlink.healthsync.HealthSyncConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HealthSyncPageTest {
    @Test
    fun allConfigKeysAreCoveredByHealthSyncPage() {
        val pageKeys = setOf(
            HealthSyncConfig.ENABLED,
            HealthSyncConfig.DEVICE,
            HealthSyncConfig.CLOUD,
            HealthSyncConfig.AUTO,
            HealthSyncConfig.BACKGROUND,
            HealthSyncConfig.MANUAL_OXYGEN,
            HealthSyncConfig.MANUAL_STRESS,
            HealthSyncConfig.AUTO_OXYGEN, HealthSyncConfig.AUTO_STRESS,
            HealthSyncConfig.NATIVE_PANEL,
        )
        assertEquals(HealthSyncConfig.KEYS.toSet(), pageKeys)
        assertEquals(false, HealthSyncConfig.CLOUD_DEFAULT)
    }

    @Test
    fun parseSyncStatusFormatsHeadlineAndOptionalDetail() {
        assertEquals(null to null, parseSyncStatus(null))
        assertEquals(null to null, parseSyncStatus("   "))

        val (okHeadline, okDetail) = parseSyncStatus("同步窗口：完成 2，内容未变 12，未完成 0")
        assertEquals("最近同步：完成 2，未变 12", okHeadline)
        assertNull(okDetail)

        val (warnHeadline, warnDetail) = parseSyncStatus(
            "同步窗口：完成 1，内容未变 5，未完成 2\n2026-12-05：写入 3 条\n2026-12-04：超时"
        )
        assertEquals("最近同步：完成 1，未变 5，未完成 2", warnHeadline)
        assertEquals("2026-12-05：写入 3 条\n2026-12-04：超时", warnDetail)

        val (plainHeadline, plainDetail) = parseSyncStatus("尚未同步")
        assertEquals("尚未同步", plainHeadline)
        assertNull(plainDetail)
    }
}
