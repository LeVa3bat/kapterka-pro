package com.example.data.repository

import com.example.data.local.InitialData
import com.example.data.local.KapterkaDao
import com.example.data.model.InventoryItem
import com.example.data.model.ItemWithStock
import com.example.data.model.OperationItemEntry
import com.example.data.model.OperationRecord
import com.example.data.model.OperationType
import com.example.data.model.RequisitionItemEntry
import com.example.data.model.RequisitionRequest
import com.example.data.model.RequestStatus
import com.example.data.model.StockRecord
import com.example.data.model.UserProfile
import com.example.data.model.WarehousePoint
import com.example.data.sync.FirebaseSyncManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class KapterkaRepository(
    private val dao: KapterkaDao,
    private val syncManager: FirebaseSyncManager? = null
) {

    val userProfile: Flow<UserProfile?> = dao.getUserProfile()
    val allPoints: Flow<List<WarehousePoint>> = dao.getAllPoints()
    val allItems: Flow<List<InventoryItem>> = dao.getAllItems()
    val allOperations: Flow<List<OperationRecord>> = dao.getAllOperations()
    val allRequisitions: Flow<List<RequisitionRequest>> = dao.getAllRequisitions()
    val allStockRecords: Flow<List<StockRecord>> = dao.getAllStockRecords()
    
    val syncEvents: kotlinx.coroutines.flow.SharedFlow<String>? = syncManager?.syncEvents

    private suspend fun getCurrentUnitKey(): String {
        return dao.getUserProfile().first()?.unitKey?.trim().orEmpty()
    }

    fun getStockForPoint(pointId: String): Flow<List<StockRecord>> = dao.getStockForPoint(pointId)

    fun getItemsWithStockForPoint(pointId: String): Flow<List<ItemWithStock>> {
        return combine(dao.getAllItems(), dao.getStockForPoint(pointId)) { items, stocks ->
            val stockMap = stocks.associateBy { it.itemId }
            items.map { item ->
                val stock = stockMap[item.id]
                ItemWithStock(
                    item = item,
                    quantity = stock?.quantity ?: 0,
                    incomeTotal = stock?.incomeTotal ?: 0,
                    expenseTotal = stock?.expenseTotal ?: 0
                )
            }
        }
    }

    suspend fun ensureInitialized(
        profileMode: com.example.data.model.WorkspaceProfileMode = com.example.data.model.WorkspaceProfileMode.MILITARY
    ) {
        val currentProfile = dao.getUserProfile().first()
        val activeProfile = if (currentProfile == null) {
            val defaultProfile = UserProfile(
                id = 1,
                callsign = "",
                unitName = "",
                unitKey = "",
                email = "",
                isLoggedIn = false,
                isProActive = false,
                demoDaysLeft = 14,
                proDaysLeft = 30,
                isOnline = true,
                onlineCount = 1
            )
            dao.saveUserProfile(defaultProfile)
            defaultProfile
        } else {
            currentProfile
        }

        // Add starter items and default warehouses locally FIRST so poor network never blocks startup.
        // In EMPTY mode nothing is ever forced into the user's catalog.
        val starterItems = InitialData.getItemsFor(profileMode)
        if (starterItems.isNotEmpty()) {
            dao.insertItemsIfMissing(starterItems)
        }

        val currentPoints = dao.getAllPoints().first()
        if (currentPoints.isEmpty()) {
            val defaults = InitialData.getPointsFor(profileMode)
            dao.insertPoints(defaults)
        }

        // Launch online synchronization for this unit if unitKey is configured
        if (activeProfile.unitKey.isNotBlank()) {
            syncManager?.syncAndReconcileAll(activeProfile.unitKey, activeProfile.callsign, activeProfile.unitName)
        }
    }

    /**
     * Applies the chosen starter profile on first launch ONLY when there is no working unit data yet.
     * Existing installations upgrading from 3.x are never modified.
     */
    suspend fun applyStarterProfile(mode: com.example.data.model.WorkspaceProfileMode): Boolean {
        if (hasLocalUnitData()) return false
        dao.clearAllItems()
        dao.clearAllPoints()
        val starterPoints = InitialData.getPointsFor(mode)
        val starterItems = InitialData.getItemsFor(mode)
        if (starterPoints.isNotEmpty()) {
            dao.insertPoints(starterPoints)
        }
        if (starterItems.isNotEmpty()) {
            dao.insertItemsIfMissing(starterItems)
        }
        val prof = dao.getUserProfile().first()
        if (prof != null && prof.unitKey.isNotBlank()) {
            syncManager?.syncAndReconcileAll(prof.unitKey, prof.callsign, prof.unitName, hasLocalUnitData = false)
        }
        return true
    }

    /**
     * Explicit user-triggered profile change from Settings -> «Профиль и склады».
     * - When [updateWarehousesAndCatalog] = false, switches only UI labels & Excel report forms
     *   without modifying existing warehouses, catalog, stocks, operations, or requisitions.
     * - When [updateWarehousesAndCatalog] = true, resets old operations, stock balances, and
     *   requisitions (writing deletion tombstones so cloud sync cannot resurrect stale records)
     *   and replaces warehouses & catalog cleanly with the newly selected profile's starter set.
     */
    suspend fun reconfigureProfile(
        mode: com.example.data.model.WorkspaceProfileMode,
        updateWarehousesAndCatalog: Boolean
    ): Pair<Boolean, Boolean> {
        val hadData = hasLocalUnitData()
        if (!updateWarehousesAndCatalog) return Pair(false, hadData)

        val unitKey = getCurrentUnitKey()
        val oldStocks = dao.getAllStockRecords().first()
        val oldOps = dao.getAllOperations().first()
        val oldReqs = dao.getAllRequisitions().first()
        val oldPoints = dao.getAllPoints().first()
        val oldItems = dao.getAllItems().first()

        val targetPoints = InitialData.getPointsFor(mode)
        val targetPointIds = targetPoints.map { it.id }.toSet()
        val targetStarterItems = InitialData.getItemsFor(mode)
        val targetStarterItemIds = targetStarterItems.map { it.id }.toSet()

        // 1. Persist explicit deletion tombstones before clearing so cloud sync / connected phones
        //    never resurrect stale operations, stock balances, requisitions, or removed warehouses/items.
        for (stock in oldStocks) {
            syncManager?.prepareDeletionTombstone(
                unitKey,
                "stock_record",
                "${stock.pointId}:::${stock.itemId}"
            )
        }
        for (op in oldOps) {
            syncManager?.prepareDeletionTombstone(unitKey, "operation", op.id)
        }
        for (req in oldReqs) {
            syncManager?.prepareDeletionTombstone(unitKey, "requisition", req.id)
        }
        for (pt in oldPoints) {
            if (pt.id !in targetPointIds && pt.id != "base_sklad") {
                syncManager?.prepareDeletionTombstone(unitKey, "warehouse_point", pt.id)
            }
        }
        for (item in oldItems) {
            if (item.id !in targetStarterItemIds) {
                syncManager?.prepareDeletionTombstone(unitKey, "inventory_item", item.id)
            }
        }

        // 2. Clear any stale tombstones on the newly selected profile's starter points & items
        //    (e.g. if the user previously switched away from this profile and is now switching back).
        for (pt in targetPoints) {
            syncManager?.clearDeletionTombstone(unitKey, "warehouse_point", pt.id)
        }
        for (item in targetStarterItems) {
            syncManager?.clearDeletionTombstone(unitKey, "inventory_item", item.id)
        }

        // 3. Atomically reset operations, stocks, requisitions, warehouses, and catalog in Room.
        dao.resetWorkspaceProfileData(targetPoints, targetStarterItems)

        // 4. Synchronize cloud collections if connected to a shared unit/warehouse channel.
        if (unitKey.isNotBlank()) {
            syncManager?.clearCloudDataAsync(unitKey)
            for (pt in oldPoints) {
                if (pt.id !in targetPointIds && pt.id != "base_sklad") {
                    syncManager?.deleteWarehousePointAsync(unitKey, pt.id)
                }
            }
            for (item in oldItems) {
                if (item.id !in targetStarterItemIds) {
                    syncManager?.deleteInventoryItemAsync(unitKey, item.id)
                }
            }
            for (targetPt in targetPoints) {
                syncManager?.pushWarehousePointAsync(unitKey, targetPt)
            }
        }

        return Pair(true, hadData)
    }

    /**
     * Non-destructive template import: adds missing starter positions without overwriting existing rows.
     */
    suspend fun seedTemplateCatalog(mode: com.example.data.model.WorkspaceProfileMode): Int {
        val items = InitialData.getItemsFor(mode)
        if (items.isEmpty()) return 0
        val before = dao.getAllItems().first().map { it.id }.toSet()
        dao.insertItemsIfMissing(items)
        val after = dao.getAllItems().first().map { it.id }.toSet()
        return (after - before).size
    }

    suspend fun hasExistingInstallData(): Boolean {
        val profile = dao.getUserProfile().first()
        if (profile?.isLoggedIn == true) return true
        return hasLocalUnitData()
    }
    


    suspend fun deleteCategory(categoryName: String, deleteItems: Boolean = false) {
        if (deleteItems) {
            val itemsToDelete = dao.getItemsByCategory(categoryName).first()
            val unitKey = getCurrentUnitKey()
            for (item in itemsToDelete) {
                syncManager?.prepareDeletionTombstone(unitKey, "inventory_item", item.id)
            }
            dao.deleteItemsByCategory(categoryName)
            for (item in itemsToDelete) {
                dao.deleteStockForItem(item.id)
                syncManager?.deleteInventoryItemAsync(unitKey, item.id)
            }
        }
    }

    val syncState: kotlinx.coroutines.flow.StateFlow<com.example.data.sync.SyncState> = syncManager?.syncState ?: kotlinx.coroutines.flow.MutableStateFlow(com.example.data.sync.SyncState())

    suspend fun publishLocalAsCloudReference(): Pair<Boolean, String> {
        val p = dao.getUserProfile().first() ?: return Pair(false, "Профиль не найден")
        return syncManager?.publishLocalAsReference(p.unitKey) ?: Pair(false, "Синхронизация отключена")
    }

    suspend fun replaceLocalWithCloud(): Pair<Boolean, String> {
        val p = dao.getUserProfile().first() ?: return Pair(false, "Профиль не найден")
        return syncManager?.replaceLocalWithCloud(p.unitKey, p.callsign, p.unitName) ?: Pair(false, "Синхронизация отключена")
    }

    suspend fun triggerCloudSync(hasLocalDataOverride: Boolean? = null): Pair<Boolean, String> {
        val p = dao.getUserProfile().first() ?: return Pair(false, "Профиль не найден")
        val hasLocal = hasLocalDataOverride ?: hasLocalUnitData()
        return syncManager?.syncAndReconcileAll(p.unitKey, p.callsign, p.unitName, hasLocalUnitData = hasLocal)
            ?: Pair(false, "Синхронизация отключена")
    }

    suspend fun switchUnitKeyAndSync(profile: UserProfile, hasLocalUnitData: Boolean): Pair<Boolean, String> {
        syncManager?.stopSync()
        dao.saveUserProfile(profile)
        return syncManager?.syncAndReconcileAll(profile.unitKey, profile.callsign, profile.unitName, hasLocalUnitData = hasLocalUnitData)
            ?: Pair(false, "Синхронизация отключена")
    }

    fun shutdownSync() {
        syncManager?.shutdown()
    }

    suspend fun clearAllData() {
        val unitKey = getCurrentUnitKey()

        // Full reset is an explicit synchronized deletion, not an inference from absence.
        // Persist tombstones first so another device cannot resurrect stale rows later.
        val stocks = dao.getAllStockRecords().first()
        val operations = dao.getAllOperations().first()
        val requisitions = dao.getAllRequisitions().first()

        for (stock in stocks) {
            syncManager?.prepareDeletionTombstone(
                unitKey,
                "stock_record",
                "${stock.pointId}:::${stock.itemId}"
            )
        }
        for (operation in operations) {
            syncManager?.prepareDeletionTombstone(unitKey, "operation", operation.id)
        }
        for (requisition in requisitions) {
            syncManager?.prepareDeletionTombstone(unitKey, "requisition", requisition.id)
        }

        dao.clearAllStockRecords()
        dao.clearAllOperations()
        dao.clearAllRequisitions()

        // Physical cloud cleanup is best-effort; tombstones remain authoritative even
        // if the network disappears before this asynchronous cleanup completes.
        syncManager?.clearCloudDataAsync(unitKey)
    }

    suspend fun clearLocalUnitData() {
        dao.clearAllStockRecords()
        dao.clearAllOperations()
        dao.clearAllRequisitions()
    }

    /**
     * A unit-key change is safe only when this installation has no unit-specific
     * working data. Default catalog/points do not count as user data.
     */
    suspend fun hasLocalUnitData(): Boolean {
        if (dao.getAllStockRecords().first().isNotEmpty()) return true
        if (dao.getAllOperations().first().isNotEmpty()) return true
        if (dao.getAllRequisitions().first().isNotEmpty()) return true

        val defaultPointIds = InitialData.getAllStarterPointIds()
        if (dao.getAllPoints().first().any { it.id !in defaultPointIds }) return true

        if (dao.getAllItems().first().any { it.isCustom }) return true
        return false
    }

    suspend fun saveUserProfile(profile: UserProfile, syncNow: Boolean = true) {
        dao.saveUserProfile(profile)
        if (syncNow && profile.unitKey.isNotBlank()) {
            syncManager?.syncAndReconcileAll(profile.unitKey, profile.callsign, profile.unitName)
        }
    }

    /** Pauses cloud sync. The unit key and all data stay as they are. */
    fun pauseSync() {
        syncManager?.setPaused(true)
    }

    /** Resumes cloud sync with the kept key and reconciles right away. */
    suspend fun resumeSync(): Pair<Boolean, String> {
        syncManager?.setPaused(false)
        return triggerCloudSync()
    }

    fun setCloudSyncEntitlementAllowed(allowed: Boolean) {
        syncManager?.setEntitlementAllowed(allowed)
    }

    /** Deletes this unit's data from the cloud. Sync is stopped first so nothing is re-uploaded. */
    suspend fun deleteCloudData(): Result<Unit> {
        val manager = syncManager ?: return Result.failure(IllegalStateException("Облако недоступно"))
        val key = getCurrentUnitKey()
        if (key.isEmpty()) return Result.failure(IllegalStateException("Ключ подразделения не задан"))
        manager.stopSync()
        return manager.deleteUnitCloudData(key)
    }

    suspend fun recordIncome(
        toPointId: String,
        toPointName: String,
        supplier: String,
        items: List<OperationItemEntry>,
        comment: String,
        actor: String,
        isMilitary: Boolean = true
    ) {
        val summary = items.joinToString(", ") { "${it.itemName} - ${it.quantity} ${it.unit}" }
        val itemsJson = serializeOperationItems(items)
        val src = supplier.ifBlank { if (isMilitary) "Служба снабжения / Тыл" else "Поставщик" }
        val dest = toPointName.ifBlank { if (isMilitary) "Базовый склад" else "Основной склад" }
        val op = OperationRecord(java.util.UUID.randomUUID().toString(), OperationType.INCOME, src, dest, "", actor, comment, System.currentTimeMillis(), summary, itemsJson)
        val stagedStocks = linkedMapOf<String, StockRecord>()
        for (item in items) {
            stageAdjustedStock(stagedStocks, toPointId, item.itemId, item.quantity, isIncome = true)
        }
        val updatedStocks = stagedStocks.values.toList()
        dao.commitOperationAndStocks(op, updatedStocks)
        syncManager?.pushOperationAsync(getCurrentUnitKey(), op, updatedStocks)
    }

    /**
     * Records a return of previously issued tools/goods back to a warehouse.
     * Stored as OperationType.INCOME with RETURN_DOC_MARKER so Room v3 and
     * Firestore cross-device sync remain 100% backward compatible.
     */
    suspend fun recordReturn(
        toPointId: String,
        toPointName: String,
        returnedBy: String,
        items: List<OperationItemEntry>,
        comment: String,
        actor: String
    ) {
        val summary = items.joinToString(", ") { "${it.itemName} - ${it.quantity} ${it.unit}" }
        val itemsJson = serializeOperationItems(items)
        val sender = returnedBy.trim().ifBlank { "Сотрудник / объект" }
        val src = "${com.example.data.model.RETURN_FROM_PREFIX}$sender"
        val dest = toPointName.ifBlank { "Основной склад" }
        val op = OperationRecord(
            id = java.util.UUID.randomUUID().toString(),
            type = OperationType.INCOME,
            fromPointName = src,
            toPointName = dest,
            docNumber = com.example.data.model.RETURN_DOC_MARKER,
            responsiblePerson = actor,
            comment = comment,
            timestamp = System.currentTimeMillis(),
            itemsSummary = summary,
            itemsJson = itemsJson
        )
        val stagedStocks = linkedMapOf<String, StockRecord>()
        for (item in items) {
            stageAdjustedStock(stagedStocks, toPointId, item.itemId, item.quantity, isIncome = true)
        }
        val updatedStocks = stagedStocks.values.toList()
        dao.commitOperationAndStocks(op, updatedStocks)
        syncManager?.pushOperationAsync(getCurrentUnitKey(), op, updatedStocks)
    }

    suspend fun recordTransfer(fromPointId: String, fromPointName: String, toPointId: String, toPointName: String, items: List<OperationItemEntry>, comment: String, actor: String) {
        val summary = items.joinToString(", ") { "${it.itemName} - ${it.quantity} ${it.unit}" }
        val itemsJson = serializeOperationItems(items)
        val op = OperationRecord(java.util.UUID.randomUUID().toString(), OperationType.TRANSFER, fromPointName, toPointName, "", actor, comment, System.currentTimeMillis(), summary, itemsJson)
        val stagedStocks = linkedMapOf<String, StockRecord>()
        for (item in items) {
            stageAdjustedStock(stagedStocks, fromPointId, item.itemId, -item.quantity, isIncome = false)
            stageAdjustedStock(stagedStocks, toPointId, item.itemId, item.quantity, isIncome = true)
        }
        val updatedStocks = stagedStocks.values.toList()
        dao.commitOperationAndStocks(op, updatedStocks)
        syncManager?.pushOperationAsync(getCurrentUnitKey(), op, updatedStocks)
    }

    suspend fun recordIssue(fromPointId: String, fromPointName: String, toPointId: String, toPointName: String, items: List<OperationItemEntry>, comment: String, actor: String) {
        val summary = items.joinToString(", ") { "${it.itemName} - ${it.quantity} ${it.unit}" }
        val itemsJson = serializeOperationItems(items)
        val op = OperationRecord(java.util.UUID.randomUUID().toString(), OperationType.ISSUE, fromPointName, toPointName, "", actor, comment, System.currentTimeMillis(), summary, itemsJson)
        val stagedStocks = linkedMapOf<String, StockRecord>()
        for (item in items) {
            stageAdjustedStock(stagedStocks, fromPointId, item.itemId, -item.quantity, isIncome = false)

            // Issue also increases the destination point in the same local transaction.
            stageAdjustedStock(stagedStocks, toPointId, item.itemId, item.quantity, isIncome = true)
        }
        val updatedStocks = stagedStocks.values.toList()
        dao.commitOperationAndStocks(op, updatedStocks)
        syncManager?.pushOperationAsync(getCurrentUnitKey(), op, updatedStocks)
    }

    /**
     * Issue to a person (not a warehouse point): stock leaves [fromPointId]
     * and nothing is added anywhere. Recorded as ISSUE so it lands in the
     * journal and in Form 8 (раздаточная ведомость) with the recipient name.
     */
    suspend fun recordIssueToPerson(fromPointId: String, fromPointName: String, recipient: String, items: List<OperationItemEntry>, comment: String, actor: String) {
        val summary = items.joinToString(", ") { "${it.itemName} - ${it.quantity} ${it.unit}" }
        val itemsJson = serializeOperationItems(items)
        val op = OperationRecord(java.util.UUID.randomUUID().toString(), OperationType.ISSUE, fromPointName, recipient, "", actor, comment, System.currentTimeMillis(), summary, itemsJson)
        val stagedStocks = linkedMapOf<String, StockRecord>()
        for (item in items) {
            stageAdjustedStock(stagedStocks, fromPointId, item.itemId, -item.quantity, isIncome = false)
        }
        val updatedStocks = stagedStocks.values.toList()
        dao.commitOperationAndStocks(op, updatedStocks)
        syncManager?.pushOperationAsync(getCurrentUnitKey(), op, updatedStocks)
    }

    suspend fun recordExpenditure(
        fromPointId: String,
        pointName: String,
        docNumber: String,
        responsiblePerson: String,
        items: List<OperationItemEntry>,
        comment: String,
        isMilitary: Boolean = true
    ) {
        val summary = items.joinToString(", ") { "${it.itemName} - ${it.quantity} ${it.unit}" }
        val itemsJson = serializeOperationItems(items)
        val destLabel = if (isMilitary) "Списание (ф. 8)" else "Списание (МБ-8)"
        val op = OperationRecord(java.util.UUID.randomUUID().toString(), OperationType.EXPENDITURE, pointName, destLabel, docNumber, responsiblePerson, comment, System.currentTimeMillis(), summary, itemsJson)
        val stagedStocks = linkedMapOf<String, StockRecord>()
        for (item in items) {
            stageAdjustedStock(stagedStocks, fromPointId, item.itemId, -item.quantity, isIncome = false)
        }
        val updatedStocks = stagedStocks.values.toList()
        dao.commitOperationAndStocks(op, updatedStocks)
        syncManager?.pushOperationAsync(getCurrentUnitKey(), op, updatedStocks)
    }

    suspend fun addWarehousePoint(name: String, desc: String) {
        val p = WarehousePoint(java.util.UUID.randomUUID().toString(), name, desc)
        dao.insertPoint(p)
        syncManager?.pushWarehousePointAsync(getCurrentUnitKey(), p)
    }

    suspend fun updateWarehousePoint(p: WarehousePoint) {
        dao.updatePoint(p)
        syncManager?.pushWarehousePointAsync(getCurrentUnitKey(), p)
    }

    suspend fun deleteWarehousePoint(id: String) {
        val unitKey = getCurrentUnitKey()
        syncManager?.prepareDeletionTombstone(unitKey, "warehouse_point", id)
        dao.deleteStockForPoint(id)
        dao.deletePoint(id)
        syncManager?.deleteWarehousePointAsync(unitKey, id)
    }

    suspend fun reorderWarehousePoints(orderedPoints: List<WarehousePoint>) {
        val updated = orderedPoints.mapIndexed { index, p ->
            p.copy(orderIndex = index)
        }
        dao.insertPoints(updated)
        val unitKey = getCurrentUnitKey()
        if (unitKey.isNotBlank()) {
            updated.forEach { p ->
                syncManager?.pushWarehousePointAsync(unitKey, p)
            }
        }
    }

    suspend fun addCustomInventoryItem(name: String, category: String, subCategory: String, unit: String) {
        val i = InventoryItem(
            id = java.util.UUID.randomUUID().toString(),
            name = name,
            serviceCategory = category,
            subType = subCategory,
            unit = unit,
            categoryClass = "Кат. 1",
            isCustom = true
        )
        dao.insertItem(i)
        syncManager?.pushInventoryItemAsync(getCurrentUnitKey(), i)
    }

    suspend fun updateInventoryItem(i: InventoryItem) {
        dao.insertItem(i)
        syncManager?.pushInventoryItemAsync(getCurrentUnitKey(), i)
    }

    suspend fun deleteInventoryItem(id: String) {
        val unitKey = getCurrentUnitKey()
        syncManager?.prepareDeletionTombstone(unitKey, "inventory_item", id)
        dao.deleteStockForItem(id)
        dao.deleteItem(id)
        syncManager?.deleteInventoryItemAsync(unitKey, id)
    }

    suspend fun createRequisition(
        pointName: String,
        applicant: String,
        items: List<RequisitionItemEntry>,
        comment: String
    ): RequisitionRequest {
        val summary = items.joinToString(", ") { "${it.itemName} - ${it.quantity} ${it.unit}" }
        val itemsJson = serializeRequisitionItems(items)
        val r = RequisitionRequest(
            java.util.UUID.randomUUID().toString(),
            pointName,
            applicant,
            RequestStatus.PENDING,
            comment,
            System.currentTimeMillis(),
            summary,
            itemsJson
        )
        dao.insertRequisition(r)
        val unitKey = getCurrentUnitKey()
        if (unitKey.isNotBlank()) {
            val catalog = dao.getAllItems().first()
            for (reqItem in items) {
                val matched = catalog.firstOrNull { it.name.equals(reqItem.itemName, ignoreCase = true) }
                if (matched != null) {
                    syncManager?.pushInventoryItemAsync(unitKey, matched)
                }
            }
        }
        syncManager?.pushRequisitionAsync(unitKey, r)
        return r
    }

    suspend fun ensureCatalogItemByName(
        itemName: String,
        unit: String,
        isMilitary: Boolean
    ): InventoryItem {
        val cleanName = itemName.trim()
        val existing = dao.getAllItems().first().firstOrNull { it.name.equals(cleanName, ignoreCase = true) }
        if (existing != null) return existing

        val starterPool = if (isMilitary) {
            InitialData.getDefaultItems() + InitialData.getCivilianItems()
        } else {
            InitialData.getCivilianItems() + InitialData.getDefaultItems()
        }
        val starterMatch = starterPool.firstOrNull { it.name.equals(cleanName, ignoreCase = true) }
        val created = starterMatch ?: InventoryItem(
            id = java.util.UUID.randomUUID().toString(),
            name = cleanName.ifBlank { "Позиция по заявке" },
            serviceCategory = if (isMilitary) "Прочее имущество" else "Основное",
            subType = "По заявке",
            unit = unit.trim().ifBlank { "шт." },
            categoryClass = "Кат. 1",
            isCustom = true
        )
        dao.insertItem(created)
        val unitKey = getCurrentUnitKey()
        if (unitKey.isNotBlank()) {
            syncManager?.pushInventoryItemAsync(unitKey, created)
        }
        return created
    }
    
    suspend fun updateRequisitionStatus(id: String, st: RequestStatus) {
        val r = dao.getAllRequisitions().first().find { it.id == id }
        if (r != null) {
            val updated = r.copy(status = st)
            dao.updateRequisition(updated)
            syncManager?.pushRequisitionAsync(getCurrentUnitKey(), updated)
        }
    }
    suspend fun deleteRequisition(id: String) {
        val unitKey = getCurrentUnitKey()
        syncManager?.prepareDeletionTombstone(unitKey, "requisition", id)
        dao.deleteRequisition(id)
        syncManager?.deleteRequisitionAsync(unitKey, id)
    }

    private suspend fun stageAdjustedStock(
        staged: MutableMap<String, StockRecord>,
        pointId: String,
        itemId: String,
        change: Int,
        isIncome: Boolean
    ): StockRecord {
        val key = "$pointId:::$itemId"
        val current = staged[key] ?: dao.getStockItem(pointId, itemId)
        val now = System.currentTimeMillis()
        val next = if (current != null) {
            current.copy(
                quantity = current.quantity + change,
                incomeTotal = current.incomeTotal + if (isIncome && change > 0) change else 0,
                expenseTotal = current.expenseTotal + if (!isIncome || change < 0) java.lang.Math.abs(change) else 0,
                lastUpdated = now
            )
        } else {
            StockRecord(
                pointId = pointId,
                itemId = itemId,
                quantity = change,
                incomeTotal = if (isIncome && change > 0) change else 0,
                expenseTotal = if (!isIncome || change < 0) java.lang.Math.abs(change) else 0,
                lastUpdated = now
            )
        }
        staged[key] = next
        return next
    }

    suspend fun adjustStockQuantity(pointId: String, itemId: String, change: Int, isIncome: Boolean = true): StockRecord {
        val current = dao.getStockItem(pointId, itemId)
        val newRecord = if (current != null) {
            current.copy(
                quantity = current.quantity + change,
                incomeTotal = current.incomeTotal + if(isIncome && change > 0) change else 0,
                expenseTotal = current.expenseTotal + if(!isIncome || change < 0) java.lang.Math.abs(change) else 0,
                lastUpdated = System.currentTimeMillis()
            )
        } else {
            StockRecord(pointId, itemId, change, if(isIncome && change > 0) change else 0, if(!isIncome || change < 0) java.lang.Math.abs(change) else 0, System.currentTimeMillis())
        }
        dao.insertOrUpdateStock(newRecord)
        syncManager?.pushStockRecordAsync(getCurrentUnitKey(), newRecord)
        return newRecord
    }

    /**
     * Corrects a point's stock to [absoluteQuantity]. Unlike a blind overwrite, this records
     * the difference as a normal INCOME/EXPENDITURE operation (so it shows up in the journal,
     * Form 8/18 reports, and incomeTotal/expenseTotal), same as support tells people to do
     * manually by hand.
     */
    suspend fun setStockAbsoluteQuantity(
        pointId: String,
        pointName: String,
        itemId: String,
        itemName: String,
        unit: String,
        absoluteQuantity: Int,
        comment: String,
        actor: String
    ): Int {
        val current = dao.getStockItem(pointId, itemId)
        val currentQuantity = current?.quantity ?: 0
        val delta = absoluteQuantity - currentQuantity
        if (delta == 0) return 0

        val reason = comment.ifBlank { "Корректировка остатка" }
        val entry = OperationItemEntry(
            itemId = itemId,
            itemName = itemName,
            unit = unit,
            quantity = kotlin.math.abs(delta),
            reason = reason
        )
        val itemsJson = serializeOperationItems(listOf(entry))
        val summary = "$itemName - ${kotlin.math.abs(delta)} $unit"
        val type = if (delta > 0) OperationType.INCOME else OperationType.EXPENDITURE
        val src = if (delta > 0) "Корректировка остатка" else pointName
        val dest = if (delta > 0) pointName else "Корректировка остатка"
        val op = OperationRecord(
            java.util.UUID.randomUUID().toString(),
            type,
            src,
            dest,
            "",
            actor,
            reason,
            System.currentTimeMillis(),
            summary,
            itemsJson
        )

        val stagedStocks = linkedMapOf<String, StockRecord>()
        stageAdjustedStock(stagedStocks, pointId, itemId, delta, isIncome = delta > 0)
        val updatedStocks = stagedStocks.values.toList()
        dao.commitOperationAndStocks(op, updatedStocks)
        syncManager?.pushOperationAsync(getCurrentUnitKey(), op, updatedStocks)
        return delta
    }

    fun generateForm8ExcelText(ops: List<OperationRecord>, unit: String): String = "Отчет"
    fun generateForm18ExcelText(ops: List<OperationRecord>, unit: String): String = "Отчет"
    
    private fun serializeOperationItems(items: List<OperationItemEntry>): String {
        val arr = org.json.JSONArray()
        items.forEach { 
            val obj = org.json.JSONObject()
            obj.put("itemId", it.itemId)
            obj.put("itemName", it.itemName)
            obj.put("unit", it.unit)
            obj.put("quantity", it.quantity)
            obj.put("categoryClass", it.categoryClass)
            obj.put("reason", it.reason)
            arr.put(obj)
        }
        return arr.toString()
    }
    
    fun parseOperationItems(json: String): List<OperationItemEntry> {
        if (json.isBlank()) return emptyList()
        return try {
            val list = mutableListOf<OperationItemEntry>()
            val arr = org.json.JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(OperationItemEntry(
                    itemId = obj.optString("itemId", ""),
                    itemName = obj.optString("itemName", ""),
                    unit = obj.optString("unit", ""),
                    quantity = obj.optInt("quantity", 0),
                    categoryClass = obj.optString("categoryClass", ""),
                    reason = obj.optString("reason", "")
                ))
            }
            list
        } catch (e: Exception) { emptyList() }
    }
    
    private fun serializeRequisitionItems(items: List<RequisitionItemEntry>): String {
        val arr = org.json.JSONArray()
        items.forEach { 
            val obj = org.json.JSONObject()
            obj.put("itemName", it.itemName)
            obj.put("unit", it.unit)
            obj.put("quantity", it.quantity)
            arr.put(obj)
        }
        return arr.toString()
    }

    fun parseRequisitionItems(json: String): List<RequisitionItemEntry> {
        if (json.isBlank()) return emptyList()
        return try {
            val list = mutableListOf<RequisitionItemEntry>()
            val arr = org.json.JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(RequisitionItemEntry(
                    itemName = obj.optString("itemName", ""),
                    unit = obj.optString("unit", ""),
                    quantity = obj.optInt("quantity", 0)
                ))
            }
            list
        } catch (e: Exception) { emptyList() }
    }
}
