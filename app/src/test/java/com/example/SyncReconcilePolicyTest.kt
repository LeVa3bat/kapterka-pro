package com.example

import com.example.data.model.InventoryItem
import com.example.data.model.WarehousePoint
import com.example.data.model.WorkspaceProfileMode
import com.example.data.sync.SyncReconcilePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncReconcilePolicyTest {

    private val starterPoints = setOf("base_sklad", "point_1", "med_sklad", "civ_brigade_1", "civ_mobile")

    @Test
    fun secondPhoneDoesNotPushUnusedStarterPointsToExistingCloud() {
        assertFalse(
            SyncReconcilePolicy.shouldPushLocalPointToCloud(
                pointId = "civ_brigade_1",
                cloudPointIds = setOf("base_sklad", "custom_1"),
                cloudHadAnyData = true,
                localStockPointIds = emptySet(),
                starterPointIds = starterPoints
            )
        )
        assertFalse(
            SyncReconcilePolicy.shouldPushLocalPointToCloud(
                pointId = "civ_mobile",
                cloudPointIds = setOf("base_sklad"),
                cloudHadAnyData = true,
                localStockPointIds = emptySet(),
                starterPointIds = starterPoints
            )
        )
    }

    @Test
    fun freshEmptyCloudReceivesStarterPoints() {
        assertTrue(
            SyncReconcilePolicy.shouldPushLocalPointToCloud(
                pointId = "civ_brigade_1",
                cloudPointIds = emptySet(),
                cloudHadAnyData = false,
                localStockPointIds = emptySet(),
                starterPointIds = starterPoints
            )
        )
    }

    @Test
    fun customPointsAndStockedStarterPointsAlwaysPush() {
        assertTrue(
            SyncReconcilePolicy.shouldPushLocalPointToCloud(
                pointId = "custom_warehouse_42",
                cloudPointIds = setOf("base_sklad"),
                cloudHadAnyData = true,
                localStockPointIds = emptySet(),
                starterPointIds = starterPoints
            )
        )
        assertTrue(
            SyncReconcilePolicy.shouldPushLocalPointToCloud(
                pointId = "civ_brigade_1",
                cloudPointIds = setOf("base_sklad"),
                cloudHadAnyData = true,
                localStockPointIds = setOf("civ_brigade_1"),
                starterPointIds = starterPoints
            )
        )
        assertFalse(
            SyncReconcilePolicy.shouldPushLocalPointToCloud(
                pointId = "custom_warehouse_42",
                cloudPointIds = setOf("base_sklad", "custom_warehouse_42"),
                cloudHadAnyData = true,
                localStockPointIds = setOf("custom_warehouse_42"),
                starterPointIds = starterPoints
            )
        )
    }

    @Test
    fun starterPointsArePrunedLocallyOnlyOnCleanJoinWhenCloudHasPoints() {
        val pruned = SyncReconcilePolicy.starterPointsToPruneOnJoin(
            localPointIds = listOf("base_sklad", "civ_brigade_1", "civ_mobile", "custom_local"),
            cloudPointIds = setOf("base_sklad", "point_1"),
            hasLocalWorkingData = false,
            cloudHadPoints = true,
            starterPointIds = starterPoints
        )
        assertEquals(listOf("civ_brigade_1", "civ_mobile"), pruned)

        assertTrue(
            SyncReconcilePolicy.starterPointsToPruneOnJoin(
                localPointIds = listOf("base_sklad", "civ_brigade_1"),
                cloudPointIds = setOf("base_sklad", "point_1"),
                hasLocalWorkingData = true,
                cloudHadPoints = true,
                starterPointIds = starterPoints
            ).isEmpty()
        )
        assertTrue(
            SyncReconcilePolicy.starterPointsToPruneOnJoin(
                localPointIds = listOf("base_sklad", "civ_brigade_1"),
                cloudPointIds = emptySet(),
                hasLocalWorkingData = false,
                cloudHadPoints = false,
                starterPointIds = starterPoints
            ).isEmpty()
        )
    }

    @Test
    fun detectProfileModeMatchesCloudContents() {
        val milPoint = WarehousePoint("point_1", "Передовая точка", "", isBase = false)
        val baseMil = WarehousePoint("base_sklad", "Базовый склад (КЗ)", "", isBase = true)
        val civPoint = WarehousePoint("civ_brigade_1", "Цех №1", "", isBase = false)
        val customBase = WarehousePoint("base_sklad", "Мой склад", "", isBase = true)
        val milItem = InventoryItem("rav_w_01", "АК-12", "Служба РАВ", "Автоматы", "шт.", "Кат. 2")
        val civItem = InventoryItem("civ_et_01", "Перфоратор", "Электроинструмент", "Инструмент", "шт.", "Новый")

        assertEquals(WorkspaceProfileMode.MILITARY, SyncReconcilePolicy.detectProfileModeFromCloud(listOf(milPoint), emptyList()))
        assertEquals(WorkspaceProfileMode.MILITARY, SyncReconcilePolicy.detectProfileModeFromCloud(listOf(baseMil), emptyList()))
        assertEquals(WorkspaceProfileMode.MILITARY, SyncReconcilePolicy.detectProfileModeFromCloud(emptyList(), listOf(milItem)))
        assertEquals(WorkspaceProfileMode.CIVILIAN, SyncReconcilePolicy.detectProfileModeFromCloud(listOf(civPoint), emptyList()))
        assertEquals(WorkspaceProfileMode.CIVILIAN, SyncReconcilePolicy.detectProfileModeFromCloud(emptyList(), listOf(civItem)))
        assertEquals(WorkspaceProfileMode.EMPTY, SyncReconcilePolicy.detectProfileModeFromCloud(listOf(customBase), emptyList()))
        assertNull(SyncReconcilePolicy.detectProfileModeFromCloud(emptyList(), emptyList()))
    }

    @Test
    fun reconnectSyncRespectsStateFlagsAndDebounceInterval() {
        assertTrue(
            SyncReconcilePolicy.shouldTriggerReconnectSync(
                isPaused = false,
                entitlementAllowed = true,
                configuredUnitKey = "kapt_abc123",
                wasOfflineOrDisconnected = true,
                hasPendingWrites = false,
                nowMs = 20_000L,
                lastReconnectSyncMs = 10_000L
            )
        )
        assertTrue(
            SyncReconcilePolicy.shouldTriggerReconnectSync(
                isPaused = false,
                entitlementAllowed = true,
                configuredUnitKey = "kapt_abc123",
                wasOfflineOrDisconnected = false,
                hasPendingWrites = true,
                nowMs = 20_000L,
                lastReconnectSyncMs = 10_000L
            )
        )
        assertFalse(
            SyncReconcilePolicy.shouldTriggerReconnectSync(
                isPaused = true,
                entitlementAllowed = true,
                configuredUnitKey = "kapt_abc123",
                wasOfflineOrDisconnected = true,
                hasPendingWrites = true,
                nowMs = 20_000L,
                lastReconnectSyncMs = 0L
            )
        )
        assertFalse(
            SyncReconcilePolicy.shouldTriggerReconnectSync(
                isPaused = false,
                entitlementAllowed = false,
                configuredUnitKey = "kapt_abc123",
                wasOfflineOrDisconnected = true,
                hasPendingWrites = true,
                nowMs = 20_000L,
                lastReconnectSyncMs = 0L
            )
        )
        assertFalse(
            SyncReconcilePolicy.shouldTriggerReconnectSync(
                isPaused = false,
                entitlementAllowed = true,
                configuredUnitKey = "   ",
                wasOfflineOrDisconnected = true,
                hasPendingWrites = true,
                nowMs = 20_000L,
                lastReconnectSyncMs = 0L
            )
        )
        assertFalse(
            SyncReconcilePolicy.shouldTriggerReconnectSync(
                isPaused = false,
                entitlementAllowed = true,
                configuredUnitKey = "kapt_abc123",
                wasOfflineOrDisconnected = false,
                hasPendingWrites = false,
                nowMs = 20_000L,
                lastReconnectSyncMs = 0L
            )
        )
        assertFalse(
            SyncReconcilePolicy.shouldTriggerReconnectSync(
                isPaused = false,
                entitlementAllowed = true,
                configuredUnitKey = "kapt_abc123",
                wasOfflineOrDisconnected = true,
                hasPendingWrites = true,
                nowMs = 12_000L,
                lastReconnectSyncMs = 10_000L,
                minIntervalMs = 5_000L
            )
        )
    }
}
