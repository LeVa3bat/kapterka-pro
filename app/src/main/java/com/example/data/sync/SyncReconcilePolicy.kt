package com.example.data.sync

import com.example.data.model.InventoryItem
import com.example.data.model.WarehousePoint
import com.example.data.model.WorkspaceProfileMode

/**
 * Pure, unit-testable rules for cloud reconciliation, joining an existing unit,
 * and automatic reconnect synchronization when network access returns.
 */
object SyncReconcilePolicy {

    private val MILITARY_POINT_IDS = setOf("point_1", "med_sklad")
    private val CIVILIAN_POINT_IDS = setOf("civ_brigade_1", "civ_mobile")
    private val MILITARY_ITEM_PREFIXES = listOf(
        "rav_", "gsm_", "vesh_", "bpla_", "reb_",
        "med_", "auto_", "ing_", "prod_", "rhbz_"
    )

    /**
     * Decides whether a local warehouse point absent from the cloud snapshot should
     * be uploaded. Starter points from a newly joined second phone must not pollute
     * an already-populated cloud warehouse unless they hold local stock.
     */
    fun shouldPushLocalPointToCloud(
        pointId: String,
        cloudPointIds: Set<String>,
        cloudHadAnyData: Boolean,
        localStockPointIds: Set<String>,
        starterPointIds: Set<String>
    ): Boolean {
        if (pointId in cloudPointIds) return false
        if (pointId !in starterPointIds) return true
        if (!cloudHadAnyData) return true
        return pointId in localStockPointIds
    }

    /**
     * Starter points to drop locally when a clean device joins an existing cloud unit
     * so the phone mirrors the warehouse it connected to without leftover template points.
     */
    fun starterPointsToPruneOnJoin(
        localPointIds: Collection<String>,
        cloudPointIds: Set<String>,
        hasLocalWorkingData: Boolean,
        cloudHadPoints: Boolean,
        starterPointIds: Set<String>
    ): List<String> {
        if (hasLocalWorkingData || !cloudHadPoints) return emptyList()
        return localPointIds.filter { id ->
            id != "base_sklad" && id in starterPointIds && id !in cloudPointIds
        }
    }

    /**
     * Detects the workspace profile represented by the cloud snapshot so a fresh device
     * joining via unit key automatically selects matching labels and categories.
     */
    fun detectProfileModeFromCloud(
        cloudPoints: List<WarehousePoint>,
        cloudItems: List<InventoryItem>
    ): WorkspaceProfileMode? {
        val hasMilitaryPoint = cloudPoints.any { p ->
            p.id in MILITARY_POINT_IDS ||
                (p.id == "base_sklad" && (
                    p.name.contains("КЗ", ignoreCase = true) ||
                        p.name.contains("Базовый склад", ignoreCase = true)
                    ))
        }
        val hasMilitaryItem = cloudItems.any { item ->
            MILITARY_ITEM_PREFIXES.any { prefix -> item.id.startsWith(prefix) }
        }
        if (hasMilitaryPoint || hasMilitaryItem) return WorkspaceProfileMode.MILITARY

        val hasCivilianPoint = cloudPoints.any { it.id in CIVILIAN_POINT_IDS }
        val hasCivilianItem = cloudItems.any { it.id.startsWith("civ_") }
        if (hasCivilianPoint || hasCivilianItem) return WorkspaceProfileMode.CIVILIAN

        if (cloudPoints.isNotEmpty()) return WorkspaceProfileMode.EMPTY
        return null
    }

    /**
     * Decides whether regaining connectivity should trigger a full cloud reconciliation.
     */
    fun shouldTriggerReconnectSync(
        isPaused: Boolean,
        entitlementAllowed: Boolean,
        configuredUnitKey: String,
        wasOfflineOrDisconnected: Boolean,
        hasPendingWrites: Boolean,
        nowMs: Long,
        lastReconnectSyncMs: Long,
        minIntervalMs: Long = 5_000L
    ): Boolean {
        if (isPaused || !entitlementAllowed || configuredUnitKey.isBlank()) return false
        if (!wasOfflineOrDisconnected && !hasPendingWrites) return false
        return (nowMs - lastReconnectSyncMs) >= minIntervalMs
    }
}
