package com.example.data.sync

// Re-deploy trigger
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import com.example.BuildConfig
import com.example.data.local.KapterkaDao
import com.example.data.model.InventoryItem
import com.example.data.model.OperationRecord
import com.example.data.model.OperationType
import com.example.data.model.RequisitionRequest
import com.example.data.model.RequestStatus
import com.example.data.model.StockRecord
import com.example.data.model.SyncTombstone
import com.example.data.model.WarehousePoint
import com.example.data.model.isReturnOperation
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

data class SyncState(
    val isSyncing: Boolean = false,
    val lastSyncTime: Long = 0L,
    val isOnline: Boolean = true,
    val connectedDevicesCount: Int = 1,
    val syncMessage: String = "Готов к синхронизации",
    val isPaused: Boolean = false
)

private const val SYNC_PREFS = "kapterka_sync_prefs"
private const val KEY_PAUSED = "sync_paused"
const val PAUSED_MESSAGE = "Синхронизация приостановлена"

/** True while the user has paused cloud sync (the unit key is kept). */
fun isSyncPaused(context: Context): Boolean =
    context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE).getBoolean(KEY_PAUSED, false)

class FirebaseSyncManager(
    private val context: Context,
    private val dao: KapterkaDao,
    private val scope: CoroutineScope
) {
    private val TAG = "KapterkaSync"
    private val cloudBuildEnabled: Boolean
        get() = !BuildConfig.IS_NEXT_SAFE_TEST

    /** User paused sync: the key stays, nothing is sent to or read from the cloud. */
    val isPaused: Boolean
        get() = isSyncPaused(context)

    @Volatile
    private var entitlementAllowsSync: Boolean = true

    private val productionCloudEnabled: Boolean
        get() = cloudBuildEnabled && !isPaused && entitlementAllowsSync

    private fun disabledSyncReason(): String = when {
        !cloudBuildEnabled -> "NEXT-SAFE: рабочее облако изолировано"
        isPaused -> PAUSED_MESSAGE
        !entitlementAllowsSync -> "Синхронизация доступна в PRO"
        else -> "Синхронизация отключена"
    }

    fun setEntitlementAllowed(allowed: Boolean) {
        if (entitlementAllowsSync == allowed) return
        entitlementAllowsSync = allowed
        if (!allowed) {
            stopSync()
            _syncState.value = SyncState(
                isOnline = false,
                syncMessage = if (isPaused) PAUSED_MESSAGE else "Синхронизация доступна в PRO",
                isPaused = isPaused
            )
        }
    }

    private val firestore: FirebaseFirestore
        by lazy { FirebaseFirestore.getInstance() }

    private val _syncState = MutableStateFlow(SyncState(isPaused = isSyncPaused(context)))
    val syncState: StateFlow<SyncState> = _syncState.asStateFlow()

    private val _syncEvents = kotlinx.coroutines.flow.MutableSharedFlow<String>()
    val syncEvents: kotlinx.coroutines.flow.SharedFlow<String> = _syncEvents

    private val deviceId: String by lazy {
        val prefs = context.getSharedPreferences("kapterka_sync_prefs", Context.MODE_PRIVATE)
        var id = prefs.getString("device_uuid", null)
        if (id == null) {
            id = SyncIdentityGenerator.newDeviceId()
            prefs.edit().putString("device_uuid", id).apply()
        }
        id
    }

    private var activeUnitKey: String = ""
    @Volatile private var lastConfiguredUnitKey: String = ""
    @Volatile private var lastUnitName: String = ""
    @Volatile private var hasPendingLocalChanges: Boolean = false
    @Volatile private var networkWasLost: Boolean = false
    @Volatile private var lastAutoReconnectSyncMs: Long = 0L
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var reconnectDebounceJob: Job? = null
    private var connectJob: Job? = null
    private var accessRetryJob: Job? = null
    private var lastCallsign: String = ""
    /** Last failed server round-trip; keeps the status honest until the next success. */
    @Volatile private var lastCloudError: String? = null
    private val unitAccess: UnitAccessService by lazy { UnitAccessService() }
    private val listeners = CopyOnWriteArrayList<ListenerRegistration>()
    private var presenceHeartbeatJob: Job? = null
    private val reconcileMutex = Mutex()
    private val reqUpdatedAt = ConcurrentHashMap<String, Long>()
    private val knownReqStatuses = ConcurrentHashMap<String, RequestStatus>()

    private fun getPersistedReqUpdatedAt(reqId: String): Long {
        reqUpdatedAt[reqId]?.let { if (it > 0L) return it }
        val saved = context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE)
            .getLong("req_upd_$reqId", 0L)
        if (saved > 0L) reqUpdatedAt[reqId] = saved
        return saved
    }

    private fun persistReqUpdatedAt(reqId: String, ts: Long) {
        reqUpdatedAt[reqId] = ts
        context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE)
            .edit().putLong("req_upd_$reqId", ts).apply()
    }

    private fun clearPersistedReqUpdatedAt(reqId: String) {
        reqUpdatedAt.remove(reqId)
        context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE)
            .edit().remove("req_upd_$reqId").apply()
    }

    private fun clearAllPersistedReqUpdatedAt() {
        reqUpdatedAt.clear()
        val sp = context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE)
        val editor = sp.edit()
        for (key in sp.all.keys) {
            if (key.startsWith("req_upd_")) editor.remove(key)
        }
        editor.apply()
    }

    /** Ensures this device is registered as a unit member before cloud backup reads/writes. */
    suspend fun ensureCloudMembershipForBackup(unitKey: String) {
        val cleanKey = unitKey.trim()
        check(cleanKey.isNotEmpty()) { "Сначала подключите общий учёт (код подразделения)" }
        check(cloudBuildEnabled) { disabledSyncReason() }
        val access = unitAccess.ensureMembership(cleanKey, fighterId(), lastCallsign, deviceId)
        if (access is UnitAccessResult.Denied) {
            throw IllegalStateException(access.reason)
        }
    }

    private companion object {
        const val ACTIVE_DEVICE_WINDOW_MS = 15 * 60 * 1000L
        const val PRESENCE_HEARTBEAT_MS = 5 * 60 * 1000L
        const val ACCESS_RETRY_MS = 60 * 1000L
        const val CLOUD_READ_TIMEOUT_MS = 25_000L
        const val CLOUD_WRITE_TIMEOUT_MS = 15_000L
        const val RECONNECT_DEBOUNCE_MS = 2_000L
        const val RECONNECT_MIN_INTERVAL_MS = 5_000L
        const val TOMBSTONE_POINT = "warehouse_point"
        const val TOMBSTONE_ITEM = "inventory_item"
        const val TOMBSTONE_STOCK = "stock_record"
        const val TOMBSTONE_OPERATION = "operation"
        const val TOMBSTONE_REQUISITION = "requisition"
    }

    /**
     * Tombstone timestamps are monotonic per entity. An older/offline device must
     * never overwrite a newer deletion marker already stored in Firestore.
     */
    private suspend fun publishTombstoneIfNewer(tombstone: SyncTombstone) {
        val cleanKey = tombstone.unitKey.trim()
        if (cleanKey.isBlank() || !productionCloudEnabled) return

        val ref = firestore.collection("units").document(cleanKey)
            .collection("sync_tombstones").document(tombstone.id)

        executeCloudWrite(cleanKey, "tombstone/${tombstone.id}") {
            firestore.runTransaction { transaction ->
                val current = transaction.get(ref)
                val cloudDeletedAt = current.getLong("deletedAt") ?: 0L
                if (tombstone.deletedAt >= cloudDeletedAt) {
                    transaction.set(
                        ref,
                        hashMapOf(
                            "id" to tombstone.id,
                            "unitKey" to cleanKey,
                            "entityType" to tombstone.entityType,
                            "entityId" to tombstone.entityId,
                            "deletedAt" to tombstone.deletedAt,
                            "deviceId" to deviceId
                        ),
                        SetOptions.merge()
                    )
                }
            }.await()
        }
    }

    suspend fun prepareDeletionTombstone(
        unitKey: String,
        entityType: String,
        entityId: String
    ): SyncTombstone = withContext(Dispatchers.IO) {
        val cleanKey = unitKey.trim()
        val tombstone = SyncTombstone.create(cleanKey, entityType, entityId)
        dao.upsertSyncTombstone(tombstone)
        if (cleanKey.isNotBlank() && productionCloudEnabled) {
            try {
                publishTombstoneIfNewer(tombstone)
            } catch (e: Exception) {
                Log.w(TAG, "Tombstone saved locally; cloud publish deferred", e)
            }
        }
        tombstone
    }

    suspend fun clearDeletionTombstone(
        unitKey: String,
        entityType: String,
        entityId: String
    ) = withContext(Dispatchers.IO) {
        val cleanKey = unitKey.trim()
        if (entityId.isBlank()) return@withContext
        val tombstoneId = SyncTombstone.create(cleanKey, entityType, entityId, 1L).id
        dao.deleteSyncTombstoneById(tombstoneId)
        if (cleanKey.isNotBlank() && productionCloudEnabled) {
            try {
                executeCloudWrite(cleanKey, "clear_tombstone/$tombstoneId") {
                    firestore.collection("units").document(cleanKey)
                        .collection("sync_tombstones").document(tombstoneId)
                        .delete().await()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Deferred cloud tombstone cleanup for $tombstoneId", e)
            }
        }
    }

    private suspend fun applyTombstone(tombstone: SyncTombstone) {
        when (tombstone.entityType) {
            TOMBSTONE_POINT -> {
                if (tombstone.entityId != "base_sklad") {
                    dao.deleteStockForPoint(tombstone.entityId)
                    dao.deletePoint(tombstone.entityId)
                }
            }
            TOMBSTONE_ITEM -> {
                dao.deleteStockForItem(tombstone.entityId)
                dao.deleteItem(tombstone.entityId)
            }
            TOMBSTONE_STOCK -> {
                val parts = tombstone.entityId.split(":::", limit = 2)
                if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                    val current = dao.getStockItem(parts[0], parts[1])
                    if (current == null || !shouldAcceptStockRecord(tombstone.unitKey, current)) {
                        dao.deleteStockRecord(parts[0], parts[1])
                    }
                }
            }
            TOMBSTONE_OPERATION -> dao.deleteOperation(tombstone.entityId)
            TOMBSTONE_REQUISITION -> dao.deleteRequisition(tombstone.entityId)
        }
    }

    private suspend fun isTombstoned(
        unitKey: String,
        entityType: String,
        entityId: String
    ): Boolean {
        if (unitKey.isBlank() || entityId.isBlank()) return false
        val id = SyncTombstone.create(unitKey, entityType, entityId, 1L).id
        return dao.getSyncTombstoneById(id) != null
    }

    /**
     * Stock records use a stable point+item identity, so a later legitimate stock
     * recreation must be able to supersede an older deletion marker.
     *
     * Parent point/item tombstones always win. For a stock tombstone, the newer
     * timestamp wins deterministically. A newer stock revision clears the stale
     * tombstone locally and best-effort in Firestore so other devices can converge.
     */
    private suspend fun shouldAcceptStockRecord(
        unitKey: String,
        stock: StockRecord
    ): Boolean {
        val cleanKey = unitKey.trim()
        if (cleanKey.isBlank() || stock.pointId.isBlank() || stock.itemId.isBlank()) return false

        if (isTombstoned(cleanKey, TOMBSTONE_POINT, stock.pointId) ||
            isTombstoned(cleanKey, TOMBSTONE_ITEM, stock.itemId)
        ) {
            return false
        }

        val entityId = "${stock.pointId}:::${stock.itemId}"
        val tombstoneId = SyncTombstone.create(
            cleanKey,
            TOMBSTONE_STOCK,
            entityId,
            1L
        ).id
        val tombstone = dao.getSyncTombstoneById(tombstoneId) ?: return true

        if (!tombstone.isSupersededBy(stock.lastUpdated)) {
            return false
        }

        dao.deleteSyncTombstoneById(tombstone.id)
        if (productionCloudEnabled) {
            try {
                firestore.collection("units").document(cleanKey)
                    .collection("sync_tombstones").document(tombstone.id)
                    .delete().await()
            } catch (e: Exception) {
                // Local resolution is authoritative for this device. A later sync
                // retries the same timestamp comparison if the stale cloud marker remains.
                Log.w(TAG, "Failed clearing superseded stock tombstone in cloud", e)
            }
        }
        Log.i(TAG, "Superseded stale stock tombstone: ${tombstone.id}")
        return true
    }

    /**
     * Merge one cloud stock row without destroying a newer offline edit.
     * Tombstones are checked first; then lastUpdated decides the winner.
     */
    private suspend fun mergeCloudStockRecord(
        unitKey: String,
        cloudStock: StockRecord
    ): Boolean {
        if (!shouldAcceptStockRecord(unitKey, cloudStock)) return false

        val local = dao.getStockItem(cloudStock.pointId, cloudStock.itemId)
        if (StockConflictResolver.cloudMayReplaceLocal(local, cloudStock)) {
            dao.insertOrUpdateStock(cloudStock)
            return true
        }

        // Local row is newer: preserve it and converge cloud toward the latest value.
        if (local != null && productionCloudEnabled) {
            try {
                val docId = "${local.pointId}___${local.itemId}"
                firestore.collection("units").document(unitKey)
                    .collection("stock_records").document(docId).set(
                        hashMapOf(
                            "pointId" to local.pointId,
                            "itemId" to local.itemId,
                            "quantity" to local.quantity,
                            "incomeTotal" to local.incomeTotal,
                            "expenseTotal" to local.expenseTotal,
                            "lastUpdated" to local.lastUpdated
                        ),
                        SetOptions.merge()
                    ).await()
                Log.i(
                    TAG,
                    "Preserved newer local stock and republished it: ${local.pointId}:::${local.itemId}"
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed republishing newer local stock; local value preserved", e)
            }
        }
        return false
    }

    /**
     * Merge one cloud requisition without reverting newer local status updates.
     * Tombstones win first; then RequisitionConflictResolver picks the authoritative revision.
     */
    private suspend fun mergeCloudRequisition(
        unitKey: String,
        cloudReq: RequisitionRequest,
        cloudUpdatedAt: Long
    ): Boolean {
        if (isTombstoned(unitKey, TOMBSTONE_REQUISITION, cloudReq.id)) return false

        val local = dao.getAllRequisitions().first().firstOrNull { it.id == cloudReq.id }
        val localUpdatedAt = getPersistedReqUpdatedAt(cloudReq.id)
        if (RequisitionConflictResolver.cloudMayReplaceLocal(local, cloudReq, localUpdatedAt, cloudUpdatedAt)) {
            dao.insertRequisition(cloudReq)
            persistReqUpdatedAt(cloudReq.id, maxOf(cloudUpdatedAt, cloudReq.timestamp))
            return true
        }

        // Local requisition is newer / further along in workflow: preserve and republish to cloud.
        if (local != null && productionCloudEnabled) {
            pushRequisitionNow(unitKey, local, maxOf(localUpdatedAt, System.currentTimeMillis()))
        }
        return false
    }

    /**
     * Ensures membership before any Firestore write/delete and retries once on PERMISSION_DENIED
     * so brand-new devices or freshly reconnected phones never silently drop operations or requisitions.
     */
    private suspend fun executeCloudWrite(
        unitKey: String,
        label: String,
        successMessage: String? = null,
        block: suspend () -> Unit
    ): Boolean {
        val cleanKey = unitKey.trim()
        if (!productionCloudEnabled || cleanKey.isEmpty()) return false
        return try {
            val access = runCatching {
                unitAccess.ensureMembership(cleanKey, fighterId(), lastCallsign, deviceId)
            }.getOrNull()
            if (access is UnitAccessResult.Denied) {
                _syncState.value = _syncState.value.copy(
                    isOnline = false,
                    syncMessage = access.reason
                )
                return false
            }
            val completed = withTimeoutOrNull(CLOUD_WRITE_TIMEOUT_MS) {
                block()
                true
            } ?: false
            if (!completed) {
                hasPendingLocalChanges = true
                _syncState.value = _syncState.value.copy(
                    isOnline = false,
                    syncMessage = "Офлайн — отправим при появлении сети"
                )
                Log.w(TAG, "Cloud write timed out ($label); queued for reconnect sync")
                return false
            }
            lastCloudError = null
            _syncState.value = _syncState.value.copy(
                lastSyncTime = System.currentTimeMillis(),
                isOnline = true,
                syncMessage = successMessage ?: _syncState.value.syncMessage
            )
            true
        } catch (e: FirebaseFirestoreException) {
            hasPendingLocalChanges = true
            if (e.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) {
                unitAccess.invalidateMembership(cleanKey)
                val retryAccess = runCatching {
                    unitAccess.ensureMembership(cleanKey, fighterId(), lastCallsign, deviceId)
                }.getOrNull()
                if (retryAccess is UnitAccessResult.Member) {
                    val retried = runCatching {
                        withTimeoutOrNull(CLOUD_WRITE_TIMEOUT_MS) { block(); true } ?: false
                    }.getOrDefault(false)
                    if (retried) {
                        lastCloudError = null
                        _syncState.value = _syncState.value.copy(
                            lastSyncTime = System.currentTimeMillis(),
                            isOnline = true,
                            syncMessage = successMessage ?: _syncState.value.syncMessage
                        )
                        return true
                    }
                }
                onAccessDenied(cleanKey)
            }
            Log.w(TAG, "Cloud write failed ($label): ${e.code}", e)
            false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            hasPendingLocalChanges = true
            Log.w(TAG, "Cloud write failed ($label)", e)
            false
        }
    }

    private suspend fun pushRequisitionNow(
        unitKey: String,
        r: RequisitionRequest,
        updatedAt: Long = System.currentTimeMillis()
    ): Boolean {
        val cleanKey = unitKey.trim()
        if (cleanKey.isEmpty()) return false
        persistReqUpdatedAt(r.id, updatedAt)
        knownReqStatuses[r.id] = r.status
        return executeCloudWrite(cleanKey, "requisition/${r.id}", "Заявка синхронизирована") {
            firestore.collection("units").document(cleanKey)
                .collection("requisitions").document(r.id).set(
                    hashMapOf(
                        "id" to r.id,
                        "pointName" to r.pointName,
                        "applicantName" to r.applicantName,
                        "status" to r.status.name,
                        "comment" to r.comment,
                        "timestamp" to r.timestamp,
                        "updatedAt" to updatedAt,
                        "updatedByDeviceId" to deviceId,
                        "itemsSummary" to r.itemsSummary,
                        "itemsJson" to r.itemsJson
                    ),
                    SetOptions.merge()
                ).await()
        }
    }

    private fun handleListenerError(unitKey: String, listenerName: String, e: FirebaseFirestoreException?) {
        if (e == null) return
        if (e.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) {
            unitAccess.invalidateMembership(unitKey)
            onAccessDenied(unitKey)
        } else {
            Log.w(TAG, "Snapshot listener '$listenerName' error: ${e.code}", e)
        }
    }

    private suspend fun syncTombstones(unitKey: String) {
        if (unitKey.isBlank()) return
        val unitRef = firestore.collection("units").document(unitKey)

        for (local in dao.getSyncTombstonesForUnit(unitKey)) {
            try {
                publishTombstoneIfNewer(local)
            } catch (e: Exception) {
                Log.w(TAG, "Failed publishing local tombstone", e)
            }
        }

        val cloud = withTimeout(CLOUD_READ_TIMEOUT_MS) {
            unitRef.collection("sync_tombstones").get(Source.SERVER).await()
        }
        for (doc in cloud.documents) {
            val type = doc.getString("entityType").orEmpty()
            val entityId = doc.getString("entityId").orEmpty()
            val deletedAt = doc.getLong("deletedAt") ?: 0L
            if (type.isBlank() || entityId.isBlank() || deletedAt <= 0L) continue

            val tombstone = SyncTombstone.create(
                unitKey = unitKey,
                entityType = type,
                entityId = entityId,
                deletedAt = deletedAt
            )
            val existing = dao.getSyncTombstoneById(tombstone.id)
            val authoritative = if (existing == null || tombstone.deletedAt > existing.deletedAt) {
                dao.upsertSyncTombstone(tombstone)
                tombstone
            } else {
                existing
            }
            applyTombstone(authoritative)
        }

    }

    fun startSyncForUnit(unitKey: String, callsign: String, unitName: String) {
        if (!productionCloudEnabled) {
            stopSync()
            _syncState.value = SyncState(
                isSyncing = false,
                isOnline = false,
                connectedDevicesCount = 1,
                syncMessage = disabledSyncReason(),
                isPaused = isPaused
            )
            return
        }
        val cleanKey = unitKey.trim()
        if (cleanKey.isEmpty()) return

        lastConfiguredUnitKey = cleanKey
        lastCallsign = callsign
        lastUnitName = unitName
        ensureNetworkMonitorRegistered()

        if (activeUnitKey == cleanKey && listeners.isNotEmpty()) {
            // Already listening for this unit, just send presence ping
            sendPresencePing(cleanKey, callsign, unitName)
            return
        }
        if (activeUnitKey == cleanKey && connectJob?.isActive == true) {
            // Membership check for this unit is already in flight.
            return
        }

        stopSync()
        activeUnitKey = cleanKey
        _syncState.value = _syncState.value.copy(
            isSyncing = true,
            syncMessage = "Подключение к общему складу..."
        )

        lastCallsign = callsign
        connectJob = scope.launch {
            // Register this device as a unit member first. Firestore rules (strict
            // phase) admit only members; during the transition phase an
            // unreachable server does not block legacy sync.
            val access = unitAccess.ensureMembership(cleanKey, fighterId(), callsign, deviceId)
            if (activeUnitKey != cleanKey) return@launch
            if (access is UnitAccessResult.Denied) {
                _syncState.value = _syncState.value.copy(
                    isSyncing = false,
                    isOnline = false,
                    syncMessage = access.reason
                )
                return@launch
            }
            registerUnitListeners(cleanKey)
            sendPresencePing(cleanKey, callsign, unitName)
            startPresenceHeartbeat(cleanKey, callsign, unitName)
            val cloudError = lastCloudError
            _syncState.value = _syncState.value.copy(
                isSyncing = false,
                isOnline = cloudError == null,
                syncMessage = cloudError ?: "Синхронизация активна"
            )
        }
    }

    /** Human-readable reason for a failed cloud call. */
    private fun cloudErrorText(e: Exception): String {
        if (e is TimeoutCancellationException) {
            return "Нет связи с облаком (таймаут ответа сервера). Проверьте интернет и повторите."
        }
        val code = (e as? FirebaseFirestoreException)?.code
        return when (code) {
            FirebaseFirestoreException.Code.UNAVAILABLE, FirebaseFirestoreException.Code.DEADLINE_EXCEEDED ->
                "Нет связи с облаком (сервер Google Firebase недоступен с этого телефона). " +
                    "Проверьте интернет, режим полёта, VPN или блокировщик рекламы."
            FirebaseFirestoreException.Code.PERMISSION_DENIED ->
                "Облако отказало в доступе к общему складу."
            else -> "Ошибка облака: ${e.javaClass.simpleName}${code?.let { " ($it)" } ?: ""}"
        }
    }

    private fun fighterId(): String =
        context.getSharedPreferences("kapterka_fighter_license_prefs", Context.MODE_PRIVATE)
            .getString("fighter_personal_id", null).orEmpty()

    /** Firestore refused access: the device is not (yet) a member of this unit. */
    private fun onAccessDenied(unitKey: String) {
        if (activeUnitKey != unitKey) return
        _syncState.value = _syncState.value.copy(
            isSyncing = false,
            isOnline = false,
            syncMessage = "Нет доступа к общему складу. Проверьте код и интернет — повторим автоматически."
        )
        if (accessRetryJob?.isActive == true) return
        accessRetryJob = scope.launch {
            // Denied listeners are dead: re-join, then re-attach them.
            while (isActive && activeUnitKey == unitKey) {
                delay(ACCESS_RETRY_MS)
                val access = unitAccess.ensureMembership(unitKey, fighterId(), lastCallsign, deviceId)
                if (access is UnitAccessResult.Member && activeUnitKey == unitKey) {
                    for (l in listeners) runCatching { l.remove() }
                    listeners.clear()
                    registerUnitListeners(unitKey)
                    _syncState.value = _syncState.value.copy(
                        isSyncing = false,
                        isOnline = true,
                        syncMessage = "Синхронизация активна"
                    )
                    break
                }
            }
        }
    }

    private fun registerUnitListeners(unitKey: String) {
        val db = firestore
        val unitRef = db.collection("units").document(unitKey)

        val tombstoneReg = unitRef.collection("sync_tombstones").addSnapshotListener { snap, e ->
            handleListenerError(unitKey, "sync_tombstones", e)
            if (e != null || snap == null) return@addSnapshotListener
            scope.launch(Dispatchers.IO) {
                for (dc in snap.documentChanges) {
                    if (dc.type == DocumentChange.Type.REMOVED) continue
                    val type = dc.document.getString("entityType").orEmpty()
                    val entityId = dc.document.getString("entityId").orEmpty()
                    val deletedAt = dc.document.getLong("deletedAt") ?: 0L
                    if (type.isBlank() || entityId.isBlank() || deletedAt <= 0L) continue
                    val tombstone = SyncTombstone.create(unitKey, type, entityId, deletedAt)
                    val existing = dao.getSyncTombstoneById(tombstone.id)
                    val authoritative = if (existing == null || tombstone.deletedAt > existing.deletedAt) {
                        dao.upsertSyncTombstone(tombstone)
                        tombstone
                    } else {
                        existing
                    }
                    applyTombstone(authoritative)
                }
            }
        }
        listeners.add(tombstoneReg)

        val pointsReg = unitRef.collection("warehouse_points").addSnapshotListener { snap, e ->
            handleListenerError(unitKey, "warehouse_points", e)
            if (e != null || snap == null) return@addSnapshotListener
            scope.launch(Dispatchers.IO) {
                for (dc in snap.documentChanges) {
                    val p = WarehousePoint(
                        id = dc.document.id,
                        name = dc.document.getString("name") ?: "",
                        description = dc.document.getString("description") ?: "",
                        isBase = dc.document.getBoolean("isBase") ?: false,
                        orderIndex = dc.document.getLong("orderIndex")?.toInt() ?: 0,
                        createdAt = dc.document.getLong("createdAt") ?: 0L
                    )
                    if (dc.type != DocumentChange.Type.REMOVED &&
                        !isTombstoned(unitKey, TOMBSTONE_POINT, p.id)
                    ) {
                        dao.insertPoint(p)
                    }
                }
            }
        }
        listeners.add(pointsReg)

        val itemsReg = unitRef.collection("inventory_items").addSnapshotListener { snap, e ->
            handleListenerError(unitKey, "inventory_items", e)
            if (e != null || snap == null) return@addSnapshotListener
            scope.launch(Dispatchers.IO) {
                for (dc in snap.documentChanges) {
                    val item = InventoryItem(
                        id = dc.document.id,
                        name = dc.document.getString("name") ?: "",
                        serviceCategory = dc.document.getString("serviceCategory") ?: "",
                        subType = dc.document.getString("subType") ?: "",
                        unit = dc.document.getString("unit") ?: "шт.",
                        categoryClass = dc.document.getString("categoryClass") ?: "Кат. 1",
                        standardCode = dc.document.getString("standardCode") ?: "",
                        isCustom = dc.document.getBoolean("isCustom") ?: false
                    )
                    if (dc.type != DocumentChange.Type.REMOVED &&
                        !isTombstoned(unitKey, TOMBSTONE_ITEM, item.id)
                    ) {
                        dao.insertItem(item)
                    }
                }
            }
        }
        listeners.add(itemsReg)

        val stockReg = unitRef.collection("stock_records").addSnapshotListener { snap, e ->
            handleListenerError(unitKey, "stock_records", e)
            if (e != null || snap == null) return@addSnapshotListener
            scope.launch(Dispatchers.IO) {
                for (dc in snap.documentChanges) {
                    val docId = dc.document.id
                    val parts = if (docId.contains("___")) docId.split("___") else emptyList()
                    val pId = dc.document.getString("pointId") ?: if (parts.size >= 2) parts[0] else ""
                    val iId = dc.document.getString("itemId") ?: if (parts.size >= 2) parts[1] else ""

                    if (dc.type != DocumentChange.Type.REMOVED) {
                        val s = StockRecord(
                            pointId = pId,
                            itemId = iId,
                            quantity = dc.document.getLong("quantity")?.toInt() ?: 0,
                            incomeTotal = dc.document.getLong("incomeTotal")?.toInt() ?: 0,
                            expenseTotal = dc.document.getLong("expenseTotal")?.toInt() ?: 0,
                            lastUpdated = dc.document.getLong("lastUpdated") ?: 0L
                        )
                        if (s.pointId.isNotBlank() && s.itemId.isNotBlank()) {
                            mergeCloudStockRecord(unitKey, s)
                        }
                    }
                }
            }
        }
        listeners.add(stockReg)

        var isFirstOpLoad = true
        val opReg = unitRef.collection("operation_records").addSnapshotListener { snap, e ->
            handleListenerError(unitKey, "operation_records", e)
            if (e != null || snap == null) return@addSnapshotListener
            scope.launch(Dispatchers.IO) {
                for (dc in snap.documentChanges) {
                    val opTypeStr = dc.document.getString("type") ?: "INCOME"
                    val type = try { OperationType.valueOf(opTypeStr) } catch (ex: Exception) { OperationType.INCOME }
                    val op = OperationRecord(
                        id = dc.document.id,
                        type = type,
                        fromPointName = dc.document.getString("fromPointName") ?: "",
                        toPointName = dc.document.getString("toPointName") ?: "",
                        docNumber = dc.document.getString("docNumber") ?: "",
                        responsiblePerson = dc.document.getString("responsiblePerson") ?: "",
                        comment = dc.document.getString("comment") ?: "",
                        timestamp = dc.document.getLong("timestamp") ?: 0L,
                        itemsSummary = dc.document.getString("itemsSummary") ?: "",
                        itemsJson = dc.document.getString("itemsJson") ?: ""
                    )
                    val updatedByDeviceId = dc.document.getString("updatedByDeviceId").orEmpty()
                    if (dc.type != DocumentChange.Type.REMOVED &&
                        !isTombstoned(unitKey, TOMBSTONE_OPERATION, op.id)
                    ) {
                        dao.insertOperation(op)
                        extractAndRegisterItemsFromOperation(unitKey, op)
                        if (!isFirstOpLoad && dc.type == DocumentChange.Type.ADDED && updatedByDeviceId != deviceId) {
                            val typeName = when {
                                op.isReturnOperation() -> "↩️ Возврат на «${op.toPointName.ifBlank { "склад" }}»"
                                op.type == OperationType.INCOME -> "📥 Поставка на «${op.toPointName.ifBlank { "склад" }}»"
                                op.type == OperationType.TRANSFER -> "🔄 Перемещение: ${op.fromPointName.ifBlank { "Склад" }} ➔ ${op.toPointName}"
                                op.type == OperationType.ISSUE -> "🎯 Выдача на «${op.toPointName}»"
                                else -> "🗑️ Списание на «${op.fromPointName.ifBlank { op.toPointName }}»"
                            }
                            val docPart = if (op.docNumber.isNotBlank() &&
                                !op.docNumber.trim().equals("документ", ignoreCase = true) &&
                                !op.docNumber.trim().equals(com.example.data.model.RETURN_DOC_MARKER, ignoreCase = true)
                            ) " • № ${op.docNumber}" else ""
                            val summaryPart = if (op.itemsSummary.isNotBlank()) ": ${op.itemsSummary}" else ""
                            _syncEvents.emit("Синхронизация: $typeName$docPart$summaryPart")
                        }
                    }
                }
                if (!isFirstOpLoad && snap.documentChanges.isNotEmpty()) {
                    _syncState.value = _syncState.value.copy(
                        isOnline = true,
                        lastSyncTime = System.currentTimeMillis()
                    )
                }
                isFirstOpLoad = false
            }
        }
        listeners.add(opReg)

        var isFirstReqLoad = true
        val reqReg = unitRef.collection("requisitions").addSnapshotListener { snap, e ->
            handleListenerError(unitKey, "requisitions", e)
            if (e != null || snap == null) return@addSnapshotListener
            scope.launch(Dispatchers.IO) {
                for (dc in snap.documentChanges) {
                    val statusStr = dc.document.getString("status") ?: "PENDING"
                    val status = try { RequestStatus.valueOf(statusStr) } catch (ex: Exception) { RequestStatus.PENDING }
                    val timestamp = dc.document.getLong("timestamp") ?: 0L
                    val cloudUpdatedAt = dc.document.getLong("updatedAt") ?: timestamp
                    val updatedByDeviceId = dc.document.getString("updatedByDeviceId").orEmpty()
                    val req = RequisitionRequest(
                        id = dc.document.id,
                        pointName = dc.document.getString("pointName") ?: "",
                        applicantName = dc.document.getString("applicantName") ?: "",
                        status = status,
                        comment = dc.document.getString("comment") ?: "",
                        timestamp = timestamp,
                        itemsSummary = dc.document.getString("itemsSummary") ?: "",
                        itemsJson = dc.document.getString("itemsJson") ?: ""
                    )
                    if (dc.type != DocumentChange.Type.REMOVED &&
                        !isTombstoned(unitKey, TOMBSTONE_REQUISITION, req.id)
                    ) {
                        val prevStatus = knownReqStatuses[req.id]
                        val accepted = mergeCloudRequisition(unitKey, req, cloudUpdatedAt)
                        if (accepted) {
                            knownReqStatuses[req.id] = req.status
                            if (!isFirstReqLoad && updatedByDeviceId != deviceId) {
                                val who = req.applicantName.ifBlank { "получатель" }
                                val where = req.pointName.ifBlank { "склад" }
                                val summary = req.itemsSummary.ifBlank { "откройте раздел «Заявки»" }
                                if (dc.type == DocumentChange.Type.ADDED && prevStatus == null) {
                                    _syncEvents.emit("📋 Новая заявка от $who ($where): $summary")
                                } else if (prevStatus != null && prevStatus != req.status) {
                                    _syncEvents.emit("📋 Заявка «$who» ($where) → ${req.status.titleRu}")
                                }
                            }
                        }
                    }
                }
                if (!isFirstReqLoad && snap.documentChanges.isNotEmpty()) {
                    _syncState.value = _syncState.value.copy(
                        isOnline = true,
                        lastSyncTime = System.currentTimeMillis()
                    )
                }
                isFirstReqLoad = false
            }
        }
        listeners.add(reqReg)

        val presReg = unitRef.collection("devices").addSnapshotListener { snap, e ->
            handleListenerError(unitKey, "devices", e)
            if (e != null || snap == null) return@addSnapshotListener
            val now = System.currentTimeMillis()
            val activeDevices = snap.documents.count { doc ->
                val lastSeen = doc.getLong("timestampMillis") ?: 0L
                lastSeen > 0L && (now - lastSeen) <= ACTIVE_DEVICE_WINDOW_MS
            }
            _syncState.value = _syncState.value.copy(connectedDevicesCount = activeDevices.coerceAtLeast(1))
        }
        listeners.add(presReg)
    }

    private fun startPresenceHeartbeat(unitKey: String, callsign: String, unitName: String) {
        presenceHeartbeatJob?.cancel()
        presenceHeartbeatJob = scope.launch(Dispatchers.IO) {
            while (isActive && activeUnitKey == unitKey) {
                delay(PRESENCE_HEARTBEAT_MS)
                if (isActive && activeUnitKey == unitKey) {
                    sendPresencePing(unitKey, callsign, unitName)
                }
            }
        }
    }

    private fun sendPresencePing(unitKey: String, callsign: String, unitName: String) {
        val db = firestore
        val unitRef = db.collection("units").document(unitKey)
        val data = hashMapOf(
            "deviceId" to deviceId,
            "callsign" to callsign,
            "unitName" to unitName,
            "deviceModel" to (Build.MANUFACTURER + " " + Build.MODEL),
            "timestamp" to FieldValue.serverTimestamp(),
            "timestampMillis" to System.currentTimeMillis()
        )
        unitRef.collection("devices").document(deviceId).set(data, SetOptions.merge())
        val uData = hashMapOf<String, Any>(
            "unitName" to unitName,
            "lastActivity" to FieldValue.serverTimestamp()
        )
        unitRef.set(uData, SetOptions.merge())
    }

    suspend fun pushAllLocalData(unitKey: String) {
        if (!productionCloudEnabled) {
            _syncState.value = _syncState.value.copy(
                isSyncing = false,
                isOnline = false,
                syncMessage = disabledSyncReason(),
                isPaused = isPaused
            )
            return
        }
        if (unitKey.isEmpty()) return
        val db = firestore
        _syncState.value = _syncState.value.copy(isSyncing = true, syncMessage = "Отправка локальных данных в облако...")
        try {
            dao.getAllPoints().first().forEach { p -> pushWarehousePointAsync(unitKey, p) }
            dao.getAllItems().first().forEach { i -> pushInventoryItemAsync(unitKey, i) }
            dao.getAllStockRecords().first().forEach { s -> pushStockRecordAsync(unitKey, s) }
            dao.getAllOperations().first().forEach { o -> pushOperationAsync(unitKey, o, emptyList()) }
            dao.getAllRequisitions().first().forEach { r -> pushRequisitionAsync(unitKey, r) }

            _syncState.value = _syncState.value.copy(isSyncing = false, syncMessage = "Синхронизация завершена")
        } catch (e: Exception) {
            _syncState.value = _syncState.value.copy(isSyncing = false, syncMessage = "Ошибка синхронизации")
        }
    }

    private fun ensureNetworkMonitorRegistered() {
        if (!cloudBuildEnabled || networkCallback != null) return
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) {
                networkWasLost = true
                if (lastConfiguredUnitKey.isNotBlank() && productionCloudEnabled) {
                    _syncState.value = _syncState.value.copy(
                        isOnline = false,
                        syncMessage = "Нет сети — данные сохраняются на телефоне"
                    )
                }
            }

            override fun onAvailable(network: Network) {
                scheduleReconnectSync()
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val hasInternet = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                if (hasInternet) {
                    scheduleReconnectSync()
                }
            }
        }
        val registered = runCatching {
            cm.registerDefaultNetworkCallback(callback)
        }.isSuccess
        if (registered) {
            networkCallback = callback
        }
    }

    private fun scheduleReconnectSync() {
        val shouldSync = SyncReconcilePolicy.shouldTriggerReconnectSync(
            isPaused = isPaused,
            entitlementAllowed = entitlementAllowsSync,
            configuredUnitKey = lastConfiguredUnitKey,
            wasOfflineOrDisconnected = networkWasLost || !_syncState.value.isOnline,
            hasPendingWrites = hasPendingLocalChanges,
            nowMs = System.currentTimeMillis(),
            lastReconnectSyncMs = lastAutoReconnectSyncMs,
            minIntervalMs = RECONNECT_MIN_INTERVAL_MS
        )
        if (!shouldSync) return
        reconnectDebounceJob?.cancel()
        reconnectDebounceJob = scope.launch(Dispatchers.IO) {
            delay(RECONNECT_DEBOUNCE_MS)
            val unitKey = lastConfiguredUnitKey.trim()
            if (!productionCloudEnabled || unitKey.isEmpty()) return@launch
            lastAutoReconnectSyncMs = System.currentTimeMillis()
            Log.i(TAG, "Network restored; running automatic reconcile for [$unitKey]")
            syncAndReconcileAll(unitKey, lastCallsign, lastUnitName)
        }
    }

    suspend fun syncAndReconcileAll(
        unitKey: String,
        callsign: String,
        unitName: String,
        hasLocalUnitData: Boolean = true
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        reconcileMutex.withLock {
        if (!productionCloudEnabled) {
            val reason = disabledSyncReason()
            _syncState.value = SyncState(
                isSyncing = false,
                isOnline = false,
                connectedDevicesCount = 1,
                syncMessage = reason,
                isPaused = isPaused
            )
            return@withLock Pair(false, reason)
        }
        val cleanKey = unitKey.trim()
        if (cleanKey.isEmpty()) return@withLock Pair(false, "Не указан код общего склада")
        if (activeUnitKey.isNotBlank() && activeUnitKey != cleanKey) {
            stopSync()
        }
        lastConfiguredUnitKey = cleanKey
        lastCallsign = callsign
        lastUnitName = unitName
        ensureNetworkMonitorRegistered()

        _syncState.value = _syncState.value.copy(isSyncing = true, syncMessage = "Синхронизация базы [$cleanKey]...")
        try {
            // Ensure device membership before Firestore reads (required for strict.rules).
            val access = runCatching {
                unitAccess.ensureMembership(cleanKey, fighterId(), callsign, deviceId)
            }.getOrNull()
            if (access is UnitAccessResult.Denied) {
                _syncState.value = _syncState.value.copy(
                    isSyncing = false,
                    isOnline = false,
                    syncMessage = access.reason
                )
                return@withLock Pair(false, access.reason)
            }

            val db = firestore
            val unitRef = db.collection("units").document(cleanKey)

            try {
                syncTombstones(cleanKey)
            } catch (e: CancellationException) {
                if (e !is TimeoutCancellationException) throw e
                Log.w(TAG, "Tombstone sync timed out, continuing", e)
            } catch (e: Exception) {
                // Deletion markers are best-effort; they must not block the rest of sync.
                Log.w(TAG, "Tombstone sync failed, continuing", e)
            }

            // Fetch all five collections from the server before mutating Room so we know
            // whether this unit already has cloud data or is being initialized for the first time.
            val cloudStocksSnap = withTimeout(CLOUD_READ_TIMEOUT_MS) {
                unitRef.collection("stock_records").get(Source.SERVER).await()
            }
            val cloudPointsSnap = withTimeout(CLOUD_READ_TIMEOUT_MS) {
                unitRef.collection("warehouse_points").get(Source.SERVER).await()
            }
            val cloudOpsSnap = withTimeout(CLOUD_READ_TIMEOUT_MS) {
                unitRef.collection("operation_records").get(Source.SERVER).await()
            }
            val cloudReqSnap = withTimeout(CLOUD_READ_TIMEOUT_MS) {
                unitRef.collection("requisitions").get(Source.SERVER).await()
            }
            val cloudItemsSnap = withTimeout(CLOUD_READ_TIMEOUT_MS) {
                unitRef.collection("inventory_items").get(Source.SERVER).await()
            }
            val cloudHadAnyData = !cloudPointsSnap.isEmpty ||
                !cloudStocksSnap.isEmpty ||
                !cloudOpsSnap.isEmpty ||
                !cloudReqSnap.isEmpty ||
                !cloudItemsSnap.isEmpty

            val stockPointIds = cloudStocksSnap.documents.mapNotNull { it.getString("pointId") }.filter { it.isNotBlank() }.toSet()

            // 2. Reconcile Warehouse Points
            val localPointsBefore = dao.getAllPoints().first()
            val localStocksBefore = dao.getAllStockRecords().first()
            val localStockPointIds = localStocksBefore.map { it.pointId }.toSet()
            val starterPointIds = com.example.data.local.InitialData.getAllStarterPointIds()
            val defaultPointsMap = com.example.data.local.InitialData.getDefaultPoints().associateBy { it.id }
            val existingPointsMap = mutableMapOf<String, WarehousePoint>()

            for (doc in cloudPointsSnap.documents) {
                val p = WarehousePoint(
                    id = doc.id,
                    name = doc.getString("name") ?: "",
                    description = doc.getString("description") ?: "",
                    isBase = doc.getBoolean("isBase") ?: false,
                    orderIndex = doc.getLong("orderIndex")?.toInt() ?: 0,
                    createdAt = doc.getLong("createdAt") ?: 0L
                )
                if (p.name.isNotBlank() && !isTombstoned(cleanKey, TOMBSTONE_POINT, p.id)) {
                    existingPointsMap[p.id] = p
                }
            }
            val cloudPointIds = existingPointsMap.keys.toSet()

            // Drop unused starter points locally when a clean phone joins an existing cloud unit.
            val staleStarterIds = SyncReconcilePolicy.starterPointsToPruneOnJoin(
                localPointIds = localPointsBefore.map { it.id },
                cloudPointIds = cloudPointIds,
                hasLocalWorkingData = hasLocalUnitData,
                cloudHadPoints = cloudPointIds.isNotEmpty(),
                starterPointIds = starterPointIds
            )
            for (staleId in staleStarterIds) {
                dao.deletePoint(staleId)
            }

            // A broken/incomplete cloud snapshot must never trigger destructive cleanup.
            // Orphaned cloud stock is logged and ignored until explicit tombstone semantics exist.
            val orphanedPointIds = stockPointIds.filter { !existingPointsMap.containsKey(it) && it != "base_sklad" }
            if (orphanedPointIds.isNotEmpty()) {
                Log.w(
                    TAG,
                    "Cloud contains stock for missing points; preserving local/cloud data: " +
                        orphanedPointIds.joinToString()
                )
            }

            // Always ensure the root base warehouse exists (only base_sklad is protected).
            // Prefer the device's existing local base_sklad so Civilian/Empty "Основной склад"
            // is never overwritten with military "Базовый склад (КЗ)" on first cloud sync.
            val pushedPointIds = mutableSetOf<String>()
            if (!existingPointsMap.containsKey("base_sklad")) {
                val base = localPointsBefore.firstOrNull { it.id == "base_sklad" }
                    ?: defaultPointsMap["base_sklad"]
                    ?: WarehousePoint(
                        id = "base_sklad",
                        name = "Основной склад",
                        description = "Центральный склад хранения",
                        isBase = true
                    )
                existingPointsMap["base_sklad"] = base
                if (SyncReconcilePolicy.shouldPushLocalPointToCloud(
                        pointId = base.id,
                        cloudPointIds = cloudPointIds,
                        cloudHadAnyData = cloudHadAnyData,
                        localStockPointIds = localStockPointIds,
                        starterPointIds = starterPointIds
                    )
                ) {
                    pushedPointIds.add(base.id)
                    pushWarehousePointAsync(cleanKey, base)
                }
            }

            // Safety rule for next-safe:
            // absence in a cloud snapshot is NOT proof that a local point was intentionally deleted.
            // Merge cloud points locally without deleting existing local points.
            dao.insertPoints(existingPointsMap.values.toList())

            // 3. Reconcile Stock Records
            // Conflict-safe merge: tombstones protect deletions and lastUpdated protects
            // newer offline local changes from stale cloud snapshots.
            if (!cloudStocksSnap.isEmpty) {
                val cloudStockKeys = mutableSetOf<String>()
                val recordsToInsert = mutableListOf<StockRecord>()

                for (doc in cloudStocksSnap.documents) {
                    val ptId = doc.getString("pointId") ?: ""
                    val itemId = doc.getString("itemId") ?: ""
                    val qty = doc.getLong("quantity")?.toInt() ?: 0
                    val inc = doc.getLong("incomeTotal")?.toInt() ?: 0
                    val exp = doc.getLong("expenseTotal")?.toInt() ?: 0
                    val updated = doc.getLong("lastUpdated") ?: 0L

                    if (ptId.isNotBlank() && itemId.isNotBlank()) {
                        // Do not re-insert stocks belonging to points that no longer exist in cloud
                        val cloudStock = StockRecord(
                            pointId = ptId,
                            itemId = itemId,
                            quantity = qty,
                            incomeTotal = inc,
                            expenseTotal = exp,
                            lastUpdated = updated
                        )
                        if (existingPointsMap.containsKey(ptId) || ptId == "base_sklad") {
                            cloudStockKeys.add("${ptId}:::${itemId}")
                            recordsToInsert.add(cloudStock)
                        }
                    }
                }

                // Never delete local stock merely because a cloud snapshot does not contain it.
                // Cloud rows also cannot overwrite a newer offline local edit.
                for (s in recordsToInsert) {
                    if (mergeCloudStockRecord(cleanKey, s)) {
                        ensureLocalItemForStock(s.itemId)
                    }
                }
            } else {
                // Empty cloud must never erase local stock.
                // Keep local records until an explicit, verifiable deletion model exists.
                Log.i(TAG, "Cloud stock is empty; preserving local stock in next-safe mode")
            }

            // 4. Reconcile Operation Records
            // Merge cloud history locally. Do not delete local history by absence alone.
            for (doc in cloudOpsSnap.documents) {
                val opTypeStr = doc.getString("type") ?: "INCOME"
                val type = try { OperationType.valueOf(opTypeStr) } catch (ex: Exception) { OperationType.INCOME }
                val op = OperationRecord(
                    id = doc.id,
                    type = type,
                    fromPointName = doc.getString("fromPointName") ?: "",
                    toPointName = doc.getString("toPointName") ?: "",
                    docNumber = doc.getString("docNumber") ?: "",
                    responsiblePerson = doc.getString("responsiblePerson") ?: "",
                    comment = doc.getString("comment") ?: "",
                    timestamp = doc.getLong("timestamp") ?: 0L,
                    itemsSummary = doc.getString("itemsSummary") ?: "",
                    itemsJson = doc.getString("itemsJson") ?: ""
                )
                if (!isTombstoned(cleanKey, TOMBSTONE_OPERATION, op.id)) {
                    dao.insertOperation(op)
                    extractAndRegisterItemsFromOperation(cleanKey, op)
                }
            }

            // 5. Reconcile Requisitions
            // Merge cloud requisitions locally without reverting newer local statuses.
            for (doc in cloudReqSnap.documents) {
                val statusStr = doc.getString("status") ?: "PENDING"
                val status = try { RequestStatus.valueOf(statusStr) } catch (ex: Exception) { RequestStatus.PENDING }
                val timestamp = doc.getLong("timestamp") ?: 0L
                val cloudUpdatedAt = doc.getLong("updatedAt") ?: timestamp
                val req = RequisitionRequest(
                    id = doc.id,
                    pointName = doc.getString("pointName") ?: "",
                    applicantName = doc.getString("applicantName") ?: "",
                    status = status,
                    comment = doc.getString("comment") ?: "",
                    timestamp = timestamp,
                    itemsSummary = doc.getString("itemsSummary") ?: "",
                    itemsJson = doc.getString("itemsJson") ?: ""
                )
                if (!isTombstoned(cleanKey, TOMBSTONE_REQUISITION, req.id)) {
                    val accepted = mergeCloudRequisition(cleanKey, req, cloudUpdatedAt)
                    if (accepted) {
                        knownReqStatuses[req.id] = req.status
                    }
                }
            }

            // 6. Reconcile Custom Items
            val cloudItemIds = mutableSetOf<String>()
            for (doc in cloudItemsSnap.documents) {
                cloudItemIds.add(doc.id)
                val item = InventoryItem(
                    id = doc.id,
                    name = doc.getString("name") ?: "",
                    serviceCategory = doc.getString("serviceCategory") ?: "",
                    subType = doc.getString("subType") ?: "",
                    unit = doc.getString("unit") ?: "шт.",
                    categoryClass = doc.getString("categoryClass") ?: "Кат. 1",
                    standardCode = doc.getString("standardCode") ?: "",
                    isCustom = doc.getBoolean("isCustom") ?: false
                )
                if (!isTombstoned(cleanKey, TOMBSTONE_ITEM, item.id)) {
                    dao.insertItem(item)
                }
            }

            // 6b. Push any offline/paused local rows that are still absent from cloud
            val cloudOpIds = cloudOpsSnap.documents.map { it.id }.toSet()
            val cloudReqIds = cloudReqSnap.documents.map { it.id }.toSet()
            val cloudStockIds = cloudStocksSnap.documents.map { doc ->
                val p = doc.getString("pointId") ?: doc.id.substringBefore("___", "")
                val i = doc.getString("itemId") ?: doc.id.substringAfter("___", "")
                "${p}:::${i}"
            }.toSet()

            for (pt in dao.getAllPoints().first()) {
                if (pt.id !in pushedPointIds &&
                    !isTombstoned(cleanKey, TOMBSTONE_POINT, pt.id) &&
                    SyncReconcilePolicy.shouldPushLocalPointToCloud(
                        pointId = pt.id,
                        cloudPointIds = cloudPointIds,
                        cloudHadAnyData = cloudHadAnyData,
                        localStockPointIds = localStockPointIds,
                        starterPointIds = starterPointIds
                    )
                ) {
                    pushWarehousePointAsync(cleanKey, pt)
                }
            }
            for (item in dao.getAllItems().first()) {
                if (item.isCustom && item.id !in cloudItemIds && !isTombstoned(cleanKey, TOMBSTONE_ITEM, item.id)) {
                    pushInventoryItemAsync(cleanKey, item)
                }
            }
            for (st in dao.getAllStockRecords().first()) {
                val key = "${st.pointId}:::${st.itemId}"
                if (key !in cloudStockIds && shouldAcceptStockRecord(cleanKey, st)) {
                    pushStockRecordAsync(cleanKey, st)
                }
            }
            for (op in dao.getAllOperations().first()) {
                if (op.id !in cloudOpIds && !isTombstoned(cleanKey, TOMBSTONE_OPERATION, op.id)) {
                    pushOperationAsync(cleanKey, op, emptyList())
                }
            }
            var allPendingPushed = true
            for (req in dao.getAllRequisitions().first()) {
                if (req.id !in cloudReqIds && !isTombstoned(cleanKey, TOMBSTONE_REQUISITION, req.id)) {
                    val persistedTs = getPersistedReqUpdatedAt(req.id)
                    val reqTs = if (persistedTs > 0L) persistedTs else req.timestamp.coerceAtLeast(System.currentTimeMillis())
                    if (!pushRequisitionNow(cleanKey, req, reqTs)) {
                        allPendingPushed = false
                    }
                }
            }

            lastCloudError = null
            networkWasLost = false
            hasPendingLocalChanges = !allPendingPushed
            // 7. Connect and register realtime snapshot listeners
            startSyncForUnit(cleanKey, callsign, unitName)

            _syncState.value = _syncState.value.copy(
                isSyncing = false,
                isOnline = true,
                lastSyncTime = System.currentTimeMillis(),
                syncMessage = "Синхронизировано [$cleanKey]"
            )
            Pair(true, "База синхронизирована с каналом [$cleanKey]")
        } catch (e: CancellationException) {
            if (e !is TimeoutCancellationException) throw e
            Log.e(TAG, "Timeout in syncAndReconcileAll", e)
            lastCloudError = cloudErrorText(e)
            _syncState.value = _syncState.value.copy(
                isSyncing = false,
                isOnline = false,
                syncMessage = cloudErrorText(e)
            )
            startSyncForUnit(cleanKey, callsign, unitName)
            Pair(false, cloudErrorText(e))
        } catch (e: Exception) {
            Log.e(TAG, "Error in syncAndReconcileAll", e)
            lastCloudError = cloudErrorText(e)
            _syncState.value = _syncState.value.copy(
                isSyncing = false,
                isOnline = false,
                syncMessage = cloudErrorText(e)
            )
            // A failed full reconcile must not leave the device offline: realtime
            // listeners still deliver every change from other devices.
            startSyncForUnit(cleanKey, callsign, unitName)
            Pair(false, cloudErrorText(e))
        }
        }
    }

    /**
     * "Сделать этот телефон эталоном": the cloud becomes an exact copy of this
     * device. Cloud rows missing here are removed together with an explicit
     * tombstone, so every other 3.6+ device deletes them too.
     */
    suspend fun publishLocalAsReference(unitKey: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        reconcileMutex.withLock {
        val cleanKey = unitKey.trim()
        if (cleanKey.isEmpty()) {
            return@withLock Pair(false, "Синхронизация недоступна: не указан ключ подразделения")
        }
        if (!productionCloudEnabled) {
            return@withLock Pair(false, disabledSyncReason())
        }
        try {
            val access = runCatching {
                unitAccess.ensureMembership(cleanKey, fighterId(), lastCallsign, deviceId)
            }.getOrNull()
            if (access is UnitAccessResult.Denied) {
                return@withLock Pair(false, access.reason)
            }
            val unitRef = firestore.collection("units").document(cleanKey)
            val allLocalItems = dao.getAllItems().first()
            val points = dao.getAllPoints().first()
            val stocks = dao.getAllStockRecords().first()
            val operations = dao.getAllOperations().first()
            val requisitions = dao.getAllRequisitions().first()
            val customItems = allLocalItems.filter { it.isCustom }

            val localPointIds = points.map { it.id }.toSet()
            val localStockIds = stocks.map { "${it.pointId}___${it.itemId}" }.toSet()
            val localStockEntityIds = stocks.map { "${it.pointId}:::${it.itemId}" }.toSet()
            val localOpIds = operations.map { it.id }.toSet()
            val localReqIds = requisitions.map { it.id }.toSet()
            val localItemIds = allLocalItems.map { it.id }.toSet()

            fun isAliveOnReference(entityType: String, entityId: String): Boolean = when (entityType) {
                TOMBSTONE_POINT -> entityId in localPointIds
                TOMBSTONE_ITEM -> entityId in localItemIds
                TOMBSTONE_STOCK -> entityId in localStockEntityIds
                TOMBSTONE_OPERATION -> entityId in localOpIds
                TOMBSTONE_REQUISITION -> entityId in localReqIds
                else -> false
            }

            // Clear stale tombstones for entities that exist on this reference phone
            // (e.g. after restoring from a backup following a clear) so next sync won't wipe them.
            for (localTombstone in dao.getSyncTombstonesForUnit(cleanKey)) {
                if (isAliveOnReference(localTombstone.entityType, localTombstone.entityId)) {
                    dao.deleteSyncTombstoneById(localTombstone.id)
                }
            }
            for (doc in unitRef.collection("sync_tombstones").get(Source.SERVER).await().documents) {
                val type = doc.getString("entityType").orEmpty()
                val entityId = doc.getString("entityId").orEmpty()
                if (type.isNotBlank() && entityId.isNotBlank() && isAliveOnReference(type, entityId)) {
                    dao.deleteSyncTombstoneById(doc.id)
                    doc.reference.delete().await()
                }
            }

            var removed = 0
            for (doc in unitRef.collection("warehouse_points").get(Source.SERVER).await().documents) {
                if (doc.id != "base_sklad" && doc.id !in localPointIds) {
                    prepareDeletionTombstone(cleanKey, TOMBSTONE_POINT, doc.id)
                    doc.reference.delete().await()
                    removed++
                }
            }
            for (doc in unitRef.collection("stock_records").get(Source.SERVER).await().documents) {
                if (doc.id !in localStockIds) {
                    val pointId = doc.getString("pointId") ?: doc.id.substringBefore("___")
                    val itemId = doc.getString("itemId") ?: doc.id.substringAfter("___")
                    prepareDeletionTombstone(cleanKey, TOMBSTONE_STOCK, "$pointId:::$itemId")
                    doc.reference.delete().await()
                    removed++
                }
            }
            for (doc in unitRef.collection("operation_records").get(Source.SERVER).await().documents) {
                if (doc.id !in localOpIds) {
                    prepareDeletionTombstone(cleanKey, TOMBSTONE_OPERATION, doc.id)
                    doc.reference.delete().await()
                    removed++
                }
            }
            for (doc in unitRef.collection("requisitions").get(Source.SERVER).await().documents) {
                if (doc.id !in localReqIds) {
                    prepareDeletionTombstone(cleanKey, TOMBSTONE_REQUISITION, doc.id)
                    doc.reference.delete().await()
                    removed++
                }
            }
            for (doc in unitRef.collection("inventory_items").get(Source.SERVER).await().documents) {
                if (doc.id !in localItemIds && (doc.getBoolean("isCustom") ?: false)) {
                    prepareDeletionTombstone(cleanKey, TOMBSTONE_ITEM, doc.id)
                    doc.reference.delete().await()
                    removed++
                }
            }

            // Await every write directly before waiting on pending writes so errors
            // cannot be silently dropped in detached coroutines.
            for (p in points) {
                unitRef.collection("warehouse_points").document(p.id).set(
                    hashMapOf(
                        "id" to p.id,
                        "name" to p.name,
                        "description" to p.description,
                        "isBase" to p.isBase,
                        "orderIndex" to p.orderIndex,
                        "createdAt" to p.createdAt
                    ),
                    SetOptions.merge()
                ).await()
            }
            for (item in customItems) {
                unitRef.collection("inventory_items").document(item.id).set(
                    hashMapOf(
                        "id" to item.id,
                        "name" to item.name,
                        "serviceCategory" to item.serviceCategory,
                        "subType" to item.subType,
                        "unit" to item.unit,
                        "categoryClass" to item.categoryClass,
                        "standardCode" to item.standardCode,
                        "isCustom" to item.isCustom
                    ),
                    SetOptions.merge()
                ).await()
            }
            for (s in stocks) {
                val docId = "${s.pointId}___${s.itemId}"
                unitRef.collection("stock_records").document(docId).set(
                    hashMapOf(
                        "pointId" to s.pointId,
                        "itemId" to s.itemId,
                        "quantity" to s.quantity,
                        "incomeTotal" to s.incomeTotal,
                        "expenseTotal" to s.expenseTotal,
                        "lastUpdated" to s.lastUpdated
                    ),
                    SetOptions.merge()
                ).await()
            }
            for (op in operations) {
                unitRef.collection("operation_records").document(op.id).set(
                    hashMapOf(
                        "id" to op.id,
                        "type" to op.type.name,
                        "fromPointName" to op.fromPointName,
                        "toPointName" to op.toPointName,
                        "docNumber" to op.docNumber,
                        "responsiblePerson" to op.responsiblePerson,
                        "comment" to op.comment,
                        "timestamp" to op.timestamp,
                        "updatedByDeviceId" to deviceId,
                        "itemsSummary" to op.itemsSummary,
                        "itemsJson" to op.itemsJson
                    ),
                    SetOptions.merge()
                ).await()
            }
            for (req in requisitions) {
                val updatedAt = maxOf(getPersistedReqUpdatedAt(req.id), req.timestamp, System.currentTimeMillis())
                persistReqUpdatedAt(req.id, updatedAt)
                knownReqStatuses[req.id] = req.status
                unitRef.collection("requisitions").document(req.id).set(
                    hashMapOf(
                        "id" to req.id,
                        "pointName" to req.pointName,
                        "applicantName" to req.applicantName,
                        "status" to req.status.name,
                        "comment" to req.comment,
                        "timestamp" to req.timestamp,
                        "updatedAt" to updatedAt,
                        "updatedByDeviceId" to deviceId,
                        "itemsSummary" to req.itemsSummary,
                        "itemsJson" to req.itemsJson
                    ),
                    SetOptions.merge()
                ).await()
            }

            // Confirm the server really received everything before reporting success.
            val delivered = withTimeoutOrNull(60_000) { firestore.waitForPendingWrites().await(); true } ?: false
            if (!delivered) {
                return@withLock Pair(
                    false,
                    "Данные поставлены в очередь, но сервер пока не подтвердил приём. " +
                        "Не закрывайте приложение и повторите через минуту при хорошем интернете."
                )
            }
            lastCloudError = null
            _syncState.value = _syncState.value.copy(
                lastSyncTime = System.currentTimeMillis(),
                isOnline = true,
                syncMessage = "Облако обновлено по этому телефону"
            )
            Pair(
                true,
                "Готово: облако = этот телефон. Складов: ${points.size}, остатков: ${stocks.size}, " +
                    "операций: ${operations.size}, заявок: ${requisitions.size}. Удалено устаревших записей: $removed."
            )
        } catch (e: Exception) {
            Log.e(TAG, "publishLocalAsReference failed", e)
            Pair(false, "Облако НЕ обновлено. " + cloudErrorText(e))
        }
        }
    }

    /**
     * "Загрузить данные из облака": this device becomes an exact copy of the
     * cloud. Local rows that the cloud no longer has are removed.
     */
    suspend fun replaceLocalWithCloud(
        unitKey: String,
        callsign: String = lastCallsign,
        unitName: String = lastUnitName
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        reconcileMutex.withLock {
        val cleanKey = unitKey.trim()
        if (cleanKey.isEmpty()) {
            return@withLock Pair(false, "Синхронизация недоступна: не указан ключ подразделения")
        }
        if (!productionCloudEnabled) {
            return@withLock Pair(false, disabledSyncReason())
        }
        if (activeUnitKey.isNotBlank() && activeUnitKey != cleanKey) {
            stopSync()
        }
        lastConfiguredUnitKey = cleanKey
        lastCallsign = callsign
        lastUnitName = unitName
        ensureNetworkMonitorRegistered()
        try {
            val access = runCatching {
                unitAccess.ensureMembership(cleanKey, fighterId(), callsign, deviceId)
            }.getOrNull()
            if (access is UnitAccessResult.Denied) {
                return@withLock Pair(false, access.reason)
            }
            val unitRef = firestore.collection("units").document(cleanKey)
            // Read everything first: nothing local is touched unless the whole
            // cloud snapshot arrived.
            val cloudPoints = withTimeout(CLOUD_READ_TIMEOUT_MS) {
                unitRef.collection("warehouse_points").get(Source.SERVER).await().documents
            }
            val cloudStocks = withTimeout(CLOUD_READ_TIMEOUT_MS) {
                unitRef.collection("stock_records").get(Source.SERVER).await().documents
            }
            val cloudOps = withTimeout(CLOUD_READ_TIMEOUT_MS) {
                unitRef.collection("operation_records").get(Source.SERVER).await().documents
            }
            val cloudReqs = withTimeout(CLOUD_READ_TIMEOUT_MS) {
                unitRef.collection("requisitions").get(Source.SERVER).await().documents
            }
            val cloudItems = withTimeout(CLOUD_READ_TIMEOUT_MS) {
                unitRef.collection("inventory_items").get(Source.SERVER).await().documents
            }
            val cloudTombstones = withTimeout(CLOUD_READ_TIMEOUT_MS) {
                unitRef.collection("sync_tombstones").get(Source.SERVER).await().documents
            }

            val points = cloudPoints.mapNotNull { doc ->
                val name = doc.getString("name").orEmpty()
                if (name.isBlank()) null else WarehousePoint(
                    id = doc.id,
                    name = name,
                    description = doc.getString("description") ?: "",
                    isBase = doc.getBoolean("isBase") ?: false,
                    orderIndex = doc.getLong("orderIndex")?.toInt() ?: 0,
                    createdAt = doc.getLong("createdAt") ?: 0L
                )
            }
            val stocks = cloudStocks.mapNotNull { doc ->
                val pointId = doc.getString("pointId") ?: doc.id.substringBefore("___", "")
                val itemId = doc.getString("itemId") ?: doc.id.substringAfter("___", "")
                if (pointId.isBlank() || itemId.isBlank()) null else StockRecord(
                    pointId = pointId,
                    itemId = itemId,
                    quantity = doc.getLong("quantity")?.toInt() ?: 0,
                    incomeTotal = doc.getLong("incomeTotal")?.toInt() ?: 0,
                    expenseTotal = doc.getLong("expenseTotal")?.toInt() ?: 0,
                    lastUpdated = doc.getLong("lastUpdated") ?: 0L
                )
            }
            val operations = cloudOps.map { doc ->
                OperationRecord(
                    id = doc.id,
                    type = runCatching { OperationType.valueOf(doc.getString("type") ?: "INCOME") }
                        .getOrDefault(OperationType.INCOME),
                    fromPointName = doc.getString("fromPointName") ?: "",
                    toPointName = doc.getString("toPointName") ?: "",
                    docNumber = doc.getString("docNumber") ?: "",
                    responsiblePerson = doc.getString("responsiblePerson") ?: "",
                    comment = doc.getString("comment") ?: "",
                    timestamp = doc.getLong("timestamp") ?: 0L,
                    itemsSummary = doc.getString("itemsSummary") ?: "",
                    itemsJson = doc.getString("itemsJson") ?: ""
                )
            }
            val reqEntries = cloudReqs.map { doc ->
                val timestamp = doc.getLong("timestamp") ?: 0L
                val updatedAt = doc.getLong("updatedAt") ?: timestamp
                RequisitionRequest(
                    id = doc.id,
                    pointName = doc.getString("pointName") ?: "",
                    applicantName = doc.getString("applicantName") ?: "",
                    status = runCatching { RequestStatus.valueOf(doc.getString("status") ?: "PENDING") }
                        .getOrDefault(RequestStatus.PENDING),
                    comment = doc.getString("comment") ?: "",
                    timestamp = timestamp,
                    itemsSummary = doc.getString("itemsSummary") ?: "",
                    itemsJson = doc.getString("itemsJson") ?: ""
                ) to updatedAt
            }
            val requisitions = reqEntries.map { it.first }
            val items = cloudItems.map { doc ->
                InventoryItem(
                    id = doc.id,
                    name = doc.getString("name") ?: "",
                    serviceCategory = doc.getString("serviceCategory") ?: "",
                    subType = doc.getString("subType") ?: "",
                    unit = doc.getString("unit") ?: "шт.",
                    categoryClass = doc.getString("categoryClass") ?: "Кат. 1",
                    standardCode = doc.getString("standardCode") ?: "",
                    isCustom = doc.getBoolean("isCustom") ?: false
                )
            }.filter { it.name.isNotBlank() }

            val cloudPointIds = points.map { it.id }.toSet()
            val cloudStockKeys = stocks.map { "${it.pointId}:::${it.itemId}" }.toSet()
            val cloudOpIds = operations.map { it.id }.toSet()
            val cloudReqIds = requisitions.map { it.id }.toSet()
            val cloudItemIds = items.map { it.id }.toSet()

            // Replace local tombstones for this unit with current cloud tombstones
            // (ignoring any tombstone whose entity is alive in the fetched cloud snapshot).
            for (localT in dao.getSyncTombstonesForUnit(cleanKey)) {
                dao.deleteSyncTombstoneById(localT.id)
            }
            for (doc in cloudTombstones) {
                val type = doc.getString("entityType").orEmpty()
                val entityId = doc.getString("entityId").orEmpty()
                val deletedAt = doc.getLong("deletedAt") ?: 0L
                if (type.isBlank() || entityId.isBlank() || deletedAt <= 0L) continue
                val aliveInCloud = when (type) {
                    TOMBSTONE_POINT -> entityId in cloudPointIds
                    TOMBSTONE_ITEM -> entityId in cloudItemIds
                    TOMBSTONE_STOCK -> entityId in cloudStockKeys
                    TOMBSTONE_OPERATION -> entityId in cloudOpIds
                    TOMBSTONE_REQUISITION -> entityId in cloudReqIds
                    else -> false
                }
                if (!aliveInCloud) {
                    dao.upsertSyncTombstone(SyncTombstone.create(cleanKey, type, entityId, deletedAt))
                }
            }

            for (p in dao.getAllPoints().first()) {
                if (p.id != "base_sklad" && p.id !in cloudPointIds) {
                    dao.deleteStockForPoint(p.id)
                    dao.deletePoint(p.id)
                }
            }
            for (st in dao.getAllStockRecords().first()) {
                if ("${st.pointId}:::${st.itemId}" !in cloudStockKeys) dao.deleteStockRecord(st.pointId, st.itemId)
            }
            for (op in dao.getAllOperations().first()) {
                if (op.id !in cloudOpIds) dao.deleteOperation(op.id)
            }
            for (r in dao.getAllRequisitions().first()) {
                if (r.id !in cloudReqIds) dao.deleteRequisition(r.id)
            }
            for (item in dao.getAllItems().first()) {
                if (item.isCustom && item.id !in cloudItemIds) {
                    dao.deleteStockForItem(item.id)
                    dao.deleteItem(item.id)
                }
            }

            dao.insertPoints(points)
            items.forEach { dao.insertItem(it) }
            dao.insertOrUpdateStockList(stocks)
            stocks.forEach { ensureLocalItemForStock(it.itemId) }
            operations.forEach { op ->
                dao.insertOperation(op)
                extractAndRegisterItemsFromOperationLocally(op)
            }
            knownReqStatuses.clear()
            clearAllPersistedReqUpdatedAt()
            reqEntries.forEach { (req, updatedAt) ->
                dao.insertRequisition(req)
                knownReqStatuses[req.id] = req.status
                persistReqUpdatedAt(req.id, maxOf(updatedAt, req.timestamp))
            }

            lastCloudError = null
            networkWasLost = false
            hasPendingLocalChanges = false
            startSyncForUnit(cleanKey, callsign, unitName)
            _syncState.value = _syncState.value.copy(
                lastSyncTime = System.currentTimeMillis(),
                isOnline = true,
                syncMessage = "Телефон загружен из облака"
            )
            Pair(
                true,
                "Готово: телефон = облако. Складов: ${points.size}, остатков: ${stocks.size}, операций: ${operations.size}, заявок: ${requisitions.size}."
            )
        } catch (e: CancellationException) {
            if (e !is TimeoutCancellationException) throw e
            Log.e(TAG, "replaceLocalWithCloud timed out", e)
            Pair(false, "Данные на телефоне не изменены. " + cloudErrorText(e))
        } catch (e: Exception) {
            Log.e(TAG, "replaceLocalWithCloud failed", e)
            Pair(false, "Данные на телефоне не изменены. " + cloudErrorText(e))
        }
        }
    }

    fun pushOperationAsync(unitKey: String, op: OperationRecord, updatedStocks: List<StockRecord>) {
        val cleanKey = unitKey.trim()
        if (!productionCloudEnabled || cleanKey.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            executeCloudWrite(cleanKey, "operation/${op.id}", "Операция синхронизирована") {
                val unitRef = firestore.collection("units").document(cleanKey)
                unitRef.collection("operation_records").document(op.id).set(
                    hashMapOf(
                        "id" to op.id,
                        "type" to op.type.name,
                        "fromPointName" to op.fromPointName,
                        "toPointName" to op.toPointName,
                        "docNumber" to op.docNumber,
                        "responsiblePerson" to op.responsiblePerson,
                        "comment" to op.comment,
                        "timestamp" to op.timestamp,
                        "updatedByDeviceId" to deviceId,
                        "itemsSummary" to op.itemsSummary,
                        "itemsJson" to op.itemsJson
                    ),
                    SetOptions.merge()
                ).await()

                for (s in updatedStocks) {
                    if (!shouldAcceptStockRecord(cleanKey, s)) {
                        Log.w(TAG, "Skipped stock push blocked by a newer tombstone: ${s.pointId}:::${s.itemId}")
                        continue
                    }
                    val docId = "${s.pointId}___${s.itemId}"
                    unitRef.collection("stock_records").document(docId).set(
                        hashMapOf(
                            "pointId" to s.pointId,
                            "itemId" to s.itemId,
                            "quantity" to s.quantity,
                            "incomeTotal" to s.incomeTotal,
                            "expenseTotal" to s.expenseTotal,
                            "lastUpdated" to s.lastUpdated
                        ),
                        SetOptions.merge()
                    ).await()
                }

                if (op.itemsJson.isNotBlank()) {
                    try {
                        val entries = parseOperationItems(op.itemsJson)
                        val starterCatalog = com.example.data.local.InitialData.getCivilianItems() +
                            com.example.data.local.InitialData.getDefaultItems()
                        for (entry in entries) {
                            if (entry.itemId.isNotBlank()) {
                                val localItem = dao.getItemById(entry.itemId)
                                val defaultMatch = starterCatalog.find { it.id == entry.itemId }
                                val fallbackName = formatFallbackItemName(entry.itemId)
                                val resolvedName = if (entry.itemName.isNotBlank()) entry.itemName else fallbackName
                                val resolvedUnit = if (entry.unit.isNotBlank()) entry.unit else "шт."
                                val resolvedCatClass = if (entry.categoryClass.isNotBlank()) entry.categoryClass else "Кат. 1"
                                val itemToPush = localItem ?: defaultMatch ?: InventoryItem(
                                    id = entry.itemId,
                                    name = resolvedName,
                                    serviceCategory = resolveServiceCategory(entry.itemId, resolvedName),
                                    subType = "Снабжение",
                                    unit = resolvedUnit,
                                    categoryClass = resolvedCatClass,
                                    isCustom = true
                                )
                                unitRef.collection("inventory_items").document(itemToPush.id).set(
                                    hashMapOf(
                                        "id" to itemToPush.id,
                                        "name" to itemToPush.name,
                                        "serviceCategory" to itemToPush.serviceCategory,
                                        "subType" to itemToPush.subType,
                                        "unit" to itemToPush.unit,
                                        "categoryClass" to itemToPush.categoryClass,
                                        "standardCode" to itemToPush.standardCode,
                                        "isCustom" to itemToPush.isCustom
                                    ),
                                    SetOptions.merge()
                                ).await()
                            }
                        }
                    } catch (ie: Exception) {
                        Log.w(TAG, "Failed pushing op items to cloud inventory_items", ie)
                    }
                }
            }
        }
    }

    fun pushStockRecordAsync(unitKey: String, s: StockRecord) {
        val cleanKey = unitKey.trim()
        if (!productionCloudEnabled || cleanKey.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            if (!shouldAcceptStockRecord(cleanKey, s)) {
                Log.w(TAG, "Skipped stock push blocked by a newer tombstone: ${s.pointId}:::${s.itemId}")
                return@launch
            }
            val docId = "${s.pointId}___${s.itemId}"
            executeCloudWrite(cleanKey, "stock/$docId") {
                firestore.collection("units").document(cleanKey)
                    .collection("stock_records").document(docId).set(
                        hashMapOf(
                            "pointId" to s.pointId,
                            "itemId" to s.itemId,
                            "quantity" to s.quantity,
                            "incomeTotal" to s.incomeTotal,
                            "expenseTotal" to s.expenseTotal,
                            "lastUpdated" to s.lastUpdated
                        ),
                        SetOptions.merge()
                    ).await()
            }
        }
    }

    fun pushRequisitionAsync(unitKey: String, r: RequisitionRequest) {
        val cleanKey = unitKey.trim()
        if (!productionCloudEnabled || cleanKey.isEmpty()) return
        val now = System.currentTimeMillis()
        persistReqUpdatedAt(r.id, now)
        knownReqStatuses[r.id] = r.status
        scope.launch(Dispatchers.IO) {
            pushRequisitionNow(cleanKey, r, now)
        }
    }

    fun deleteRequisitionAsync(unitKey: String, reqId: String) {
        val cleanKey = unitKey.trim()
        knownReqStatuses.remove(reqId)
        clearPersistedReqUpdatedAt(reqId)
        if (!productionCloudEnabled || cleanKey.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            executeCloudWrite(cleanKey, "delete_requisition/$reqId") {
                firestore.collection("units").document(cleanKey)
                    .collection("requisitions").document(reqId).delete().await()
            }
        }
    }

    fun deleteOperationAsync(unitKey: String, opId: String) {
        val cleanKey = unitKey.trim()
        if (!productionCloudEnabled || cleanKey.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            executeCloudWrite(cleanKey, "delete_operation/$opId") {
                firestore.collection("units").document(cleanKey)
                    .collection("operation_records").document(opId).delete().await()
            }
        }
    }

    fun pushWarehousePointAsync(unitKey: String, p: WarehousePoint) {
        val cleanKey = unitKey.trim()
        if (!productionCloudEnabled || cleanKey.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            executeCloudWrite(cleanKey, "point/${p.id}") {
                firestore.collection("units").document(cleanKey)
                    .collection("warehouse_points").document(p.id).set(
                        hashMapOf(
                            "id" to p.id,
                            "name" to p.name,
                            "description" to p.description,
                            "isBase" to p.isBase,
                            "orderIndex" to p.orderIndex,
                            "createdAt" to p.createdAt
                        ),
                        SetOptions.merge()
                    ).await()
            }
        }
    }

    fun deleteWarehousePointAsync(unitKey: String, pointId: String) {
        val cleanKey = unitKey.trim()
        if (!productionCloudEnabled || cleanKey.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            executeCloudWrite(cleanKey, "delete_point/$pointId") {
                val unitRef = firestore.collection("units").document(cleanKey)
                // Delete warehouse point document in cloud with await
                unitRef.collection("warehouse_points").document(pointId).delete().await()

                // Delete all stock_records for this point in cloud with await
                val stocksSnap = unitRef.collection("stock_records")
                    .whereEqualTo("pointId", pointId)
                    .get().await()
                for (doc in stocksSnap.documents) {
                    try {
                        doc.reference.delete().await()
                    } catch (de: Exception) {
                        Log.w(TAG, "Error deleting stock doc ${doc.id}", de)
                    }
                }
            }
        }
    }

    fun pushInventoryItemAsync(unitKey: String, item: InventoryItem) {
        val cleanKey = unitKey.trim()
        if (!productionCloudEnabled || cleanKey.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            executeCloudWrite(cleanKey, "item/${item.id}") {
                firestore.collection("units").document(cleanKey)
                    .collection("inventory_items").document(item.id).set(
                        hashMapOf(
                            "id" to item.id,
                            "name" to item.name,
                            "serviceCategory" to item.serviceCategory,
                            "subType" to item.subType,
                            "unit" to item.unit,
                            "categoryClass" to item.categoryClass,
                            "standardCode" to item.standardCode,
                            "isCustom" to item.isCustom
                        ),
                        SetOptions.merge()
                    ).await()
            }
        }
    }

    fun deleteInventoryItemAsync(unitKey: String, itemId: String) {
        val cleanKey = unitKey.trim()
        if (!productionCloudEnabled || cleanKey.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            executeCloudWrite(cleanKey, "delete_item/$itemId") {
                val unitRef = firestore.collection("units").document(cleanKey)
                unitRef.collection("inventory_items").document(itemId).delete().await()
                val stocksSnap = unitRef.collection("stock_records")
                    .whereEqualTo("itemId", itemId)
                    .get().await()
                for (doc in stocksSnap.documents) {
                    try {
                        doc.reference.delete().await()
                    } catch (de: Exception) {
                        Log.w(TAG, "Error deleting stock doc ${doc.id}", de)
                    }
                }
            }
        }
    }

    fun resolveServiceCategory(itemId: String, nameHint: String = ""): String {
        val civilianMatch = com.example.data.local.InitialData.getCivilianItems().firstOrNull { it.id == itemId }
        if (civilianMatch != null) return civilianMatch.serviceCategory
        val lowerName = nameHint.lowercase()
        return when {
            itemId.startsWith("civ_") -> "Основное"
            itemId.startsWith("rav_") || lowerName.contains("мина") || lowerName.contains("снаряд") || lowerName.contains("выстрел") || lowerName.contains("взрыватель") || lowerName.contains("патрон") -> "Служба РАВ"
            itemId.startsWith("auto_") || lowerName.contains("уаз") || lowerName.contains("фильтр") || lowerName.contains("масло") || lowerName.contains("ремень") || lowerName.contains("колодк") -> "Автомобильная и БТ служба"
            itemId.startsWith("gsm_") || lowerName.contains("дизель") || lowerName.contains("бензин") || lowerName.contains("топливо") -> "Служба ГСМ"
            itemId.startsWith("rhbz_") || lowerName.contains("противогаз") || lowerName.contains("впхр") || lowerName.contains("л-1") -> "Служба РХБЗ"
            itemId.startsWith("med_") || lowerName.contains("жгут") || lowerName.contains("бинт") || lowerName.contains("аптечк") || lowerName.contains("промедол") || lowerName.contains("нефопам") -> "Медицинская служба"
            itemId.startsWith("vesh_") || lowerName.contains("бронежилет") || lowerName.contains("шлем") || lowerName.contains("маскхалат") || lowerName.contains("форма") -> "Вещевая служба и СИБЗ"
            itemId.startsWith("ing_") || lowerName.contains("мон-") || lowerName.contains("пмн-") || lowerName.contains("тротил") -> "Инженерная служба"
            itemId.startsWith("prod_") || lowerName.contains("ирп") || lowerName.contains("вода") || lowerName.contains("тушенк") -> "Продовольственная служба"
            itemId.startsWith("bpla_") || lowerName.contains("мавик") || lowerName.contains("fpv") || lowerName.contains("дрон") -> "Служба БПЛА и робототехники"
            itemId.startsWith("svyaz_") || lowerName.contains("радио") || lowerName.contains("антенн") || lowerName.contains("рэб") -> "Служба связи и РЭБ"
            else -> "Общее"
        }
    }

    fun formatFallbackItemName(itemId: String): String {
        return when (itemId) {
            "auto_01" -> "Комплект фильтров УАЗ Патриот Пикап"
            "auto_02" -> "Масло моторное 10W-40 (Канистра 5л)"
            "auto_03" -> "Антифриз G12 (Канистра 5л)"
            "auto_04" -> "Ремень генератора УАЗ Патриот"
            "auto_05" -> "Колодки тормозные передние УАЗ"
            "auto_06" -> "Свечи зажигания ЗМЗ-409 (комплект 4 шт.)"
            "auto_07" -> "Трос буксировочный динамический 12т"
            "auto_08" -> "Домкрат реечный (Хайджек)"
            "auto_09" -> "Набор автоинструмента (82 предм.)"
            "auto_10" -> "Канистра металлическая 20л"
            "auto_11" -> "Аккумулятор автомобильный 6СТ-75"
            "auto_12" -> "Шина повышенной проходимости УАЗ"
            "rav_27" -> "Мина 120-мм дымовая Д-843А"
            "rav_28" -> "Мина 120-мм осветительная С-843"
            "rav_29" -> "Мина 82-мм дымовая Д-832ДУ"
            "rav_30" -> "Мина 82-мм осветительная С-832С"
            "rav_31" -> "Порох минометный (метательный заряд) НБЛ-35"
            "rav_32" -> "Заряд дальнобойный минометный"
            else -> "Имущество ($itemId)"
        }
    }

    private suspend fun ensureItemExists(unitKey: String, itemId: String, nameHint: String? = null, unitHint: String? = null, catClassHint: String? = null) {
        if (itemId.isBlank()) return
        val existing = dao.getItemById(itemId)
        if (existing != null) {
            // If existing item has a generic fallback name and we now have a real nameHint, update it!
            if (!nameHint.isNullOrBlank() && (existing.name.startsWith("Имущество (") || existing.name.isBlank())) {
                val nonNullName: String = nameHint
                val updated = existing.copy(
                    name = nonNullName,
                    serviceCategory = resolveServiceCategory(itemId, nonNullName),
                    unit = if (!unitHint.isNullOrBlank()) unitHint else existing.unit,
                    categoryClass = if (!catClassHint.isNullOrBlank()) catClassHint else existing.categoryClass
                )
                dao.insertItem(updated)
                if (unitKey.isNotBlank()) {
                    pushInventoryItemAsync(unitKey, updated)
                }
            }
            return
        }

        val defaultMatch = (com.example.data.local.InitialData.getCivilianItems() +
            com.example.data.local.InitialData.getDefaultItems()).find { it.id == itemId }
        val itemToInsert = defaultMatch ?: InventoryItem(
            id = itemId,
            name = nameHint?.ifBlank { null } ?: formatFallbackItemName(itemId),
            serviceCategory = resolveServiceCategory(itemId, nameHint ?: ""),
            subType = "Снабжение",
            unit = unitHint?.ifBlank { null } ?: (if (itemId.startsWith("vesh_") || itemId.startsWith("auto_")) "компл." else if (itemId.startsWith("gsm_")) "л." else if (itemId.startsWith("prod_")) "кг." else "шт."),
            categoryClass = catClassHint?.ifBlank { null } ?: "Кат. 1",
            isCustom = true
        )
        dao.insertItem(itemToInsert)
        if (unitKey.isNotBlank()) {
            pushInventoryItemAsync(unitKey, itemToInsert)
        }
    }

    data class ParsedItemEntry(
        val itemId: String,
        val itemName: String,
        val unit: String,
        val categoryClass: String
    )

    private fun parseOperationItems(json: String): List<ParsedItemEntry> {
        if (json.isBlank()) return emptyList()
        return try {
            val list = mutableListOf<ParsedItemEntry>()
            val arr = org.json.JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    ParsedItemEntry(
                        itemId = obj.optString("itemId", ""),
                        itemName = obj.optString("itemName", ""),
                        unit = obj.optString("unit", "шт."),
                        categoryClass = obj.optString("categoryClass", "Кат. 1")
                    )
                )
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun ensureLocalItemForStock(itemId: String) {
        if (itemId.isBlank() || dao.getItemById(itemId) != null) return
        val defaultMatch = (com.example.data.local.InitialData.getCivilianItems() +
            com.example.data.local.InitialData.getDefaultItems()).find { it.id == itemId }
        if (defaultMatch != null) {
            dao.insertItem(defaultMatch)
        }
    }

    private suspend fun extractAndRegisterItemsFromOperationLocally(op: OperationRecord) {
        if (op.itemsJson.isBlank()) return
        try {
            val entries = parseOperationItems(op.itemsJson)
            for (entry in entries) {
                if (entry.itemId.isNotBlank()) {
                    ensureItemExists(
                        unitKey = "",
                        itemId = entry.itemId,
                        nameHint = entry.itemName,
                        unitHint = entry.unit,
                        catClassHint = entry.categoryClass
                    )
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error extracting local items from op.itemsJson", e)
        }
    }

    private suspend fun extractAndRegisterItemsFromOperation(unitKey: String, op: OperationRecord) {
        if (op.itemsJson.isBlank()) return
        try {
            val entries = parseOperationItems(op.itemsJson)
            for (entry in entries) {
                if (entry.itemId.isNotBlank()) {
                    ensureItemExists(
                        unitKey = unitKey,
                        itemId = entry.itemId,
                        nameHint = entry.itemName,
                        unitHint = entry.unit,
                        catClassHint = entry.categoryClass
                    )
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error extracting items from op.itemsJson", e)
        }
    }

    /** Pause keeps the unit key and local data; resuming starts a normal reconcile. */
    fun setPaused(paused: Boolean) {
        context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_PAUSED, paused).apply()
        stopSync()
        _syncState.value = if (paused) {
            SyncState(isOnline = false, syncMessage = PAUSED_MESSAGE, isPaused = true)
        } else {
            SyncState()
        }
    }

    fun shutdown() {
        reconnectDebounceJob?.cancel()
        reconnectDebounceJob = null
        networkCallback?.let { cb ->
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            runCatching { cm?.unregisterNetworkCallback(cb) }
        }
        networkCallback = null
        stopSync()
    }

    fun stopSync() {
        activeUnitKey = ""
        connectJob?.cancel()
        connectJob = null
        accessRetryJob?.cancel()
        accessRetryJob = null
        presenceHeartbeatJob?.cancel()
        presenceHeartbeatJob = null
        for (l in listeners) {
            try {
                l.remove()
            } catch (_: Exception) {}
        }
        listeners.clear()
    }

    fun clearCloudDataAsync(unitKey: String) {
        val cleanKey = unitKey.trim()
        if (!productionCloudEnabled || cleanKey.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            executeCloudWrite(cleanKey, "clear_cloud_data") {
                val unitRef = firestore.collection("units").document(cleanKey)
                val collectionsToClear = listOf("stock_records", "operation_records", "requisitions")
                for (col in collectionsToClear) {
                    val snapshot = unitRef.collection(col).get().await()
                    for (doc in snapshot.documents) {
                        doc.reference.delete().await()
                    }
                }
            }
        }
    }

    /**
     * Removes everything this unit stored in the cloud: all synced collections, the device
     * list and the cloud backup (it lives in the unit document). Membership records are
     * server-only and are not touched.
     */
    suspend fun deleteUnitCloudData(unitKey: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            check(cloudBuildEnabled) { "Облако недоступно в этой сборке" }
            val cleanKey = unitKey.trim()
            check(cleanKey.isNotEmpty()) { "Ключ подразделения не задан" }
            val access = unitAccess.ensureMembership(cleanKey, fighterId(), lastCallsign, deviceId)
            if (access is UnitAccessResult.Denied) {
                throw IllegalStateException(access.reason)
            }
            val unitRef = firestore.collection("units").document(cleanKey)
            val collections = listOf(
                "warehouse_points", "inventory_items", "stock_records", "operation_records",
                "requisitions", "devices", "sync_tombstones"
            )
            for (col in collections) {
                val snapshot = unitRef.collection(col).get().await()
                for (doc in snapshot.documents) {
                    doc.reference.delete().await()
                }
            }
            // Transition rules allow deleting the unit document. Strict rules do not (only the
            // server creates/removes it), so fall back to dropping the cloud backup field.
            try {
                unitRef.delete().await()
            } catch (e: FirebaseFirestoreException) {
                if (e.code != FirebaseFirestoreException.Code.PERMISSION_DENIED) throw e
                try {
                    unitRef.update("cloudBackup", FieldValue.delete()).await()
                } catch (e2: FirebaseFirestoreException) {
                    if (e2.code != FirebaseFirestoreException.Code.NOT_FOUND) throw e2
                }
            }
            Unit
        }
    }
}
