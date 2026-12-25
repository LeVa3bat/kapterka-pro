package com.example.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.local.KapterkaDatabase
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
import com.example.data.repository.KapterkaRepository
import com.example.util.TacticalNotificationHelper
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID

class KapterkaViewModel(application: Application) : AndroidViewModel(application) {
    


    private val repository: KapterkaRepository
    private val backupManager: com.example.data.backup.BackupManager

    val userProfile: StateFlow<UserProfile?>
    val allPoints: StateFlow<List<WarehousePoint>>
    val allOperations: StateFlow<List<OperationRecord>>
    val allRequisitions: StateFlow<List<RequisitionRequest>>
    val allCatalogItems: StateFlow<List<InventoryItem>>
    val allStockRecords: StateFlow<List<StockRecord>>
    val syncState: StateFlow<com.example.data.sync.SyncState>

    // License & Payments
    private val licenseManager: com.example.data.license.LicenseManager
    val licenseStatus: StateFlow<com.example.data.license.FighterLicenseStatus>
    val yooKassaService: com.example.data.payment.YooKassaPaymentService

    // Registry of all fighters across units (Developer Mode)
    val fighterRegistryManager: com.example.data.admin.FighterRegistryManager
    val allFighters: StateFlow<List<com.example.data.admin.FighterAdminRecord>>
    private val adminBackendService = com.example.data.admin.AdminBackendService()
    private var adminSessionToken: String = ""

    private val prefs = application.getSharedPreferences("kapterka_app_prefs", android.content.Context.MODE_PRIVATE)

    // Path A Workspace Profile (CIVILIAN / EMPTY / legacy MILITARY compatibility)
    private val _workspaceProfileMode = MutableStateFlow(
        run {
            val savedCode = prefs.getString("workspace_profile_mode", null)
            val chosen = prefs.getBoolean("workspace_profile_chosen", false)
            if (savedCode == null && !chosen) com.example.data.model.WorkspaceProfileMode.CIVILIAN
            else com.example.data.model.WorkspaceProfileMode.fromCode(savedCode)
        }
    )
    val workspaceProfileMode: StateFlow<com.example.data.model.WorkspaceProfileMode> = _workspaceProfileMode.asStateFlow()

    private val _needsProfileSelection = MutableStateFlow(!prefs.getBoolean("workspace_profile_chosen", false))
    val needsProfileSelection: StateFlow<Boolean> = _needsProfileSelection.asStateFlow()

    private val _showProfilePickerOverlay = MutableStateFlow(false)
    val showProfilePickerOverlay: StateFlow<Boolean> = _showProfilePickerOverlay.asStateFlow()

    private val _paymentAwaitingConfirmation = MutableStateFlow(false)
    val paymentAwaitingConfirmation: StateFlow<Boolean> = _paymentAwaitingConfirmation.asStateFlow()

    private val _paymentCreatingInProgress = MutableStateFlow(false)
    val paymentCreatingInProgress: StateFlow<Boolean> = _paymentCreatingInProgress.asStateFlow()

    fun openProfileSelectionScreen() {
        _showProfilePickerOverlay.value = true
    }

    fun closeProfileSelectionScreen() {
        _showProfilePickerOverlay.value = false
    }

    private var lastResumeSyncAtMs: Long = 0L

    fun onAppResumed() {
        licenseManager.refreshLicenseStatus()
        if (lastPaymentId.isNotBlank() &&
            prefs.getString("last_activated_yookassa_payment_id", "") != lastPaymentId
        ) {
            confirmPaymentAndActivateLicense(showProgress = false)
        }
        val prof = userProfile.value
        val now = System.currentTimeMillis()
        if (prof?.isLoggedIn == true &&
            prof.unitKey.isNotBlank() &&
            !syncState.value.isPaused &&
            (now - lastResumeSyncAtMs) >= 20_000L
        ) {
            lastResumeSyncAtMs = now
            viewModelScope.launch {
                runCatching { repository.triggerCloudSync() }
            }
        }
    }

    private val _availableCategories = MutableStateFlow<List<String>>(loadCategoriesFromPrefs(_workspaceProfileMode.value))
    val availableCategories: StateFlow<List<String>> = _availableCategories.asStateFlow()

    private fun loadCategoriesFromPrefs(mode: com.example.data.model.WorkspaceProfileMode): List<String> {
        val orderedJson = prefs.getString("saved_categories_ordered", null)
        if (orderedJson != null) {
            return runCatching {
                val arr = org.json.JSONArray(orderedJson)
                buildList {
                    for (i in 0 until arr.length()) {
                        val value = arr.optString(i).trim()
                        if (value.isNotEmpty() && value !in this) add(value)
                    }
                }
            }.getOrElse { com.example.data.local.InitialData.getCategoriesFor(mode) }
        }
        val legacySaved = prefs.getStringSet("saved_categories", null)
        val defaultOrder = com.example.data.local.InitialData.getCategoriesFor(mode)
        return if (legacySaved != null && legacySaved.isNotEmpty()) {
            val list = defaultOrder.toMutableList()
            legacySaved.filter { it !in defaultOrder }.forEach { list.add(it) }
            list
        } else {
            defaultOrder
        }
    }

    private fun saveCategoriesToPrefs(list: List<String>) {
        val clean = list.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val arr = org.json.JSONArray()
        clean.forEach { arr.put(it) }
        prefs.edit()
            .putString("saved_categories_ordered", arr.toString())
            .putStringSet("saved_categories", clean.toSet())
            .apply()
        _availableCategories.value = clean
    }

    fun selectStarterProfile(mode: com.example.data.model.WorkspaceProfileMode) {
        viewModelScope.launch {
            _workspaceProfileMode.value = mode
            _needsProfileSelection.value = false
            prefs.edit()
                .putString("workspace_profile_mode", mode.code)
                .putBoolean("workspace_profile_chosen", true)
                .apply()

            val applied = repository.applyStarterProfile(mode)
            if (applied) {
                saveCategoriesToPrefs(com.example.data.local.InitialData.getCategoriesFor(mode))
                _selectedCategory.value = "Все виды"
                _selectedPointId.value = "base_sklad"
                val msg = when (mode) {
                    com.example.data.model.WorkspaceProfileMode.CIVILIAN ->
                        "Профиль «Мастерская / Склад» готов: загружен справочник и бланки М-11 / МБ-7"
                    com.example.data.model.WorkspaceProfileMode.MILITARY ->
                        "Профиль «Воинский учёт» готов: службы, точки и Формы № 8 / № 18"
                    com.example.data.model.WorkspaceProfileMode.EMPTY ->
                        "Создан чистый «Основной склад» — добавляйте свои категории и позиции"
                }
                _toastEvent.emit(msg)
            } else {
                _toastEvent.emit("Режим «${mode.titleRu}» включён без изменения существующих данных")
            }
        }
    }

    fun switchWorkspaceProfileMode(mode: com.example.data.model.WorkspaceProfileMode) {
        reconfigureWorkspaceProfile(mode, updateWarehousesAndCatalog = false)
    }

    fun reconfigureWorkspaceProfile(
        mode: com.example.data.model.WorkspaceProfileMode,
        updateWarehousesAndCatalog: Boolean
    ) {
        viewModelScope.launch {
            _workspaceProfileMode.value = mode
            _needsProfileSelection.value = false
            _showProfilePickerOverlay.value = false
            prefs.edit()
                .putString("workspace_profile_mode", mode.code)
                .putBoolean("workspace_profile_chosen", true)
                .apply()

            val (reconfigured, hadUserData) = repository.reconfigureProfile(mode, updateWarehousesAndCatalog)

            val profileDefaults = com.example.data.local.InitialData.getCategoriesFor(mode)
            if (reconfigured) {
                saveCategoriesToPrefs(profileDefaults)
                _inventorySearchQuery.value = ""
                _historyFilterType.value = null
                _historySearchQuery.value = ""

                val curProf = userProfile.value
                val defaultUnitNames = setOf("1-е Подразделение", "Основной склад", "Базовый склад", "Базовый склад (КЗ)")
                if (curProf != null && (curProf.unitName.isBlank() || curProf.unitName in defaultUnitNames)) {
                    val newUnitName = if (mode.isMilitary) "1-е Подразделение" else "Основной склад"
                    if (curProf.unitName != newUnitName) {
                        repository.saveUserProfile(curProf.copy(unitName = newUnitName), syncNow = false)
                    }
                }
            } else {
                val stockItemIds = repository.allStockRecords.first()
                    .filter { it.quantity > 0 || it.incomeTotal > 0 || it.expenseTotal > 0 }
                    .map { it.itemId }
                    .toSet()
                val activeItemCategories = repository.allItems.first()
                    .filter { it.isCustom || it.id in stockItemIds }
                    .map { it.serviceCategory.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                saveCategoriesToPrefs((profileDefaults + activeItemCategories).distinct())
            }
            _selectedCategory.value = "Все виды"
            val updatedPoints = repository.allPoints.first()
            _selectedPointId.value = updatedPoints.firstOrNull { it.isBase }?.id
                ?: updatedPoints.firstOrNull()?.id
                ?: "base_sklad"

            val msg = when {
                reconfigured && !hadUserData -> when (mode) {
                    com.example.data.model.WorkspaceProfileMode.CIVILIAN ->
                        "Профиль изменён: «Гражданский склад» — загружены 3 склада, 64 позиции и бланки М-11 / МБ-7"
                    com.example.data.model.WorkspaceProfileMode.MILITARY ->
                        "Профиль изменён: «Воинский учёт» — службы МТО, точки и Формы № 8 / № 18"
                    com.example.data.model.WorkspaceProfileMode.EMPTY ->
                        "Профиль изменён: «Пустой склад» — чистый «Основной склад» без лишних позиций"
                }
                reconfigured && hadUserData ->
                    "Профиль «${mode.titleRu}» применён: склады и справочник заменены, старые операции, остатки и заявки сброшены."
                else ->
                    "Профиль учёта и бланков: ${mode.titleRu} (склады и операции сохранены)"
            }
            _toastEvent.emit(msg)
        }
    }

    fun importTemplateCatalog(mode: com.example.data.model.WorkspaceProfileMode) {
        viewModelScope.launch {
            val added = repository.seedTemplateCatalog(mode)
            val mergedCategories = (_availableCategories.value + com.example.data.local.InitialData.getCategoriesFor(mode)).distinct()
            saveCategoriesToPrefs(mergedCategories)
            _toastEvent.emit(
                if (added > 0) "Добавлено типовых позиций: $added (существующие не затронуты)"
                else "Все позиции выбранного шаблона уже есть в справочнике"
            )
        }
    }

    fun addCategory(categoryName: String) {
        val clean = categoryName.trim()
        if (clean.isEmpty()) return
        val current = _availableCategories.value.toMutableList()
        if (!current.contains(clean)) {
            current.add(clean)
            saveCategoriesToPrefs(current)
            viewModelScope.launch {
                _toastEvent.emit("Категория «$clean» добавлена")
            }
        }
    }

    fun deleteCategory(categoryName: String, deleteItems: Boolean = true) {
        val current = _availableCategories.value.toMutableList()
        current.remove(categoryName)
        saveCategoriesToPrefs(current)
        if (_selectedCategory.value == categoryName) {
            _selectedCategory.value = "Все виды"
        }
        viewModelScope.launch {
            repository.deleteCategory(categoryName, deleteItems)
            _toastEvent.emit("Категория «$categoryName» удалена")
        }
    }

    fun resetCategoriesToDefault() {
        val defaults = com.example.data.local.InitialData.getCategoriesFor(_workspaceProfileMode.value)
        saveCategoriesToPrefs(defaults)
        viewModelScope.launch {
            _toastEvent.emit(
                if (defaults.isEmpty()) "Список категорий очищен для свободного склада"
                else "Базовые категории профиля восстановлены"
            )
        }
    }

    // Theme Mode (Light / Dark)
    private val _isDarkTheme = MutableStateFlow(prefs.getBoolean("is_dark_theme", true))
    val isDarkTheme: StateFlow<Boolean> = _isDarkTheme.asStateFlow()

    fun toggleTheme() {
        val newTheme = !_isDarkTheme.value
        _isDarkTheme.value = newTheme
        prefs.edit().putBoolean("is_dark_theme", newTheme).apply()
    }

    fun setDarkTheme(enabled: Boolean) {
        _isDarkTheme.value = enabled
        prefs.edit().putBoolean("is_dark_theme", enabled).apply()
    }

    // Selected state on Main Dashboard
    private val _selectedPointId = MutableStateFlow<String>("base_sklad")
    val selectedPointId: StateFlow<String> = _selectedPointId.asStateFlow()

    private val _selectedCategory = MutableStateFlow<String>("Все виды")
    val selectedCategory: StateFlow<String> = _selectedCategory.asStateFlow()

    private val _inventorySearchQuery = MutableStateFlow<String>("")
    val inventorySearchQuery: StateFlow<String> = _inventorySearchQuery.asStateFlow()

    // History filter
    private val _historyFilterType = MutableStateFlow<OperationType?>(null)
    val historyFilterType: StateFlow<OperationType?> = _historyFilterType.asStateFlow()

    private val _historySearchQuery = MutableStateFlow<String>("")
    val historySearchQuery: StateFlow<String> = _historySearchQuery.asStateFlow()

    // Combined Items With Stock StateFlow
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val itemsWithStock: StateFlow<List<ItemWithStock>>

    // UI Message Events
    private val _toastEvent = MutableSharedFlow<String>()
    val toastEvent: SharedFlow<String> = _toastEvent.asSharedFlow()

    init {
        val database = KapterkaDatabase.getDatabase(application, viewModelScope)
        val syncManager = com.example.data.sync.FirebaseSyncManager(application, database.kapterkaDao(), viewModelScope)
        repository = KapterkaRepository(database.kapterkaDao(), syncManager)
        backupManager = com.example.data.backup.BackupManager(
            application,
            database.kapterkaDao()
        ) { key -> syncManager.ensureCloudMembershipForBackup(key) }

        repository.syncEvents?.let { eventsFlow ->
            viewModelScope.launch {
                eventsFlow.collect { eventMsg ->
                    _toastEvent.emit(eventMsg)
                    try {
                        val ringtoneUri = android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_NOTIFICATION)
                        val ringtone = android.media.RingtoneManager.getRingtone(application.applicationContext, ringtoneUri)
                        ringtone?.play()
                    } catch (e: Throwable) {
                        android.util.Log.w("KapterkaViewModel", "Ringtone play ignored: ${e.message}")
                    }
                }
            }
        }

        licenseManager = com.example.data.license.LicenseManager(application, database.kapterkaDao(), viewModelScope)
        licenseStatus = licenseManager.licenseStatus
        yooKassaService = com.example.data.payment.YooKassaPaymentService(application)

        fighterRegistryManager = com.example.data.admin.FighterRegistryManager(application, viewModelScope)
        allFighters = fighterRegistryManager.fighters

        syncState = (repository.syncState ?: MutableStateFlow(com.example.data.sync.SyncState()))
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), com.example.data.sync.SyncState())

        userProfile = repository.userProfile
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

        allPoints = repository.allPoints
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

        allOperations = repository.allOperations
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

        allRequisitions = repository.allRequisitions
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

        allCatalogItems = repository.allItems
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

        // Keep local category list in sync when custom items arrive from another phone via cloud sync.
        viewModelScope.launch {
            repository.allItems.collect { items ->
                val syncedCustomCats = items
                    .filter { it.isCustom && it.serviceCategory.isNotBlank() && it.serviceCategory != "Все виды" }
                    .map { it.serviceCategory.trim() }
                    .distinct()
                if (syncedCustomCats.isNotEmpty()) {
                    val current = _availableCategories.value
                    val missing = syncedCustomCats.filter { it !in current }
                    if (missing.isNotEmpty()) {
                        saveCategoriesToPrefs(current + missing)
                    }
                }
            }
        }

        allStockRecords = repository.allStockRecords
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

        itemsWithStock = combine(
            _selectedPointId,
            _selectedCategory,
            _inventorySearchQuery,
            allCatalogItems
        ) { ptId, cat, query, items ->
            Quadruple(ptId, cat, query, items)
        }.flatMapLatest { (ptId, cat, query, items) ->
            repository.getStockForPoint(ptId).combine(MutableStateFlow(items)) { stocks, catalog ->
                val stockMap = stocks.associateBy { it.itemId }
                val cleanQuery = query.trim().lowercase()

                catalog
                    .filter { item ->
                        if (cat == "Все виды") true
                        else item.serviceCategory == cat
                    }
                    .filter { item ->
                        if (cleanQuery.isEmpty()) true
                        else item.name.lowercase().contains(cleanQuery) ||
                                item.subType.lowercase().contains(cleanQuery) ||
                                item.serviceCategory.lowercase().contains(cleanQuery)
                    }
                    .map { item ->
                        val st = stockMap[item.id]
                        ItemWithStock(
                            item = item,
                            quantity = st?.quantity ?: 0,
                            incomeTotal = st?.incomeTotal ?: 0,
                            expenseTotal = st?.expenseTotal ?: 0
                        )
                    }
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

        val initialStatus = licenseManager.licenseStatus.value
        repository.setCloudSyncEntitlementAllowed(initialStatus.isProActive || initialStatus.isDemoActive)

        viewModelScope.launch {
            val savedProf = repository.userProfile.first()
            val hasAccess = (savedProf?.isProActive == true) ||
                licenseManager.licenseStatus.value.let { it.isProActive || it.isDemoActive }
            repository.setCloudSyncEntitlementAllowed(hasAccess)

            val profileAlreadyChosen = prefs.getBoolean("workspace_profile_chosen", false)
            if (!profileAlreadyChosen) {
                val isExistingInstall = repository.hasExistingInstallData()
                if (isExistingInstall) {
                    // Existing v3.x installation upgrading in place: preserve data untouched.
                    _workspaceProfileMode.value = com.example.data.model.WorkspaceProfileMode.MILITARY
                    _needsProfileSelection.value = false
                    prefs.edit()
                        .putString("workspace_profile_mode", com.example.data.model.WorkspaceProfileMode.MILITARY.code)
                        .putBoolean("workspace_profile_chosen", true)
                        .apply()
                    repository.ensureInitialized(com.example.data.model.WorkspaceProfileMode.MILITARY)
                } else {
                    // Brand-new install: initialize base empty profile without forcing military catalog yet.
                    repository.ensureInitialized(com.example.data.model.WorkspaceProfileMode.EMPTY)
                }
            } else {
                repository.ensureInitialized(_workspaceProfileMode.value)
            }

            backupManager.autoBackupIfDue()
            if (hasAccess) {
                backupManager.cloudBackupIfDue()
            }
            if (savedProf?.isLoggedIn == true && savedProf.email.isNotBlank()) {
                val cloudRecord = fighterRegistryManager.lookupFighter(
                    email = savedProf.email,
                    callsign = savedProf.callsign,
                    fighterId = licenseManager.getFighterPersonalId()
                )
                if (cloudRecord != null) {
                    licenseManager.syncServerDemoStartTime(cloudRecord.registeredAtMillis)
                }
            }
        }
    }

    fun selectPoint(pointId: String) {
        _selectedPointId.value = pointId
    }

    fun selectCategory(category: String) {
        _selectedCategory.value = category
    }

    fun setInventorySearchQuery(query: String) {
        _inventorySearchQuery.value = query
    }

    fun setHistoryFilterType(type: OperationType?) {
        _historyFilterType.value = type
    }

    fun setHistorySearchQuery(query: String) {
        _historySearchQuery.value = query
    }

    // Helper to get base warehouse stock summary
    private fun getBaseStockSummary(): String {
        return itemsWithStock.value
            .filter { it.quantity > 0 }
            .take(4)
            .joinToString(", ") { "${it.item.name}: ${it.quantity} ${it.item.unit}" }
    }

    // Operations Handlers
    fun recordIncome(
        toPointId: String,
        toPointName: String,
        supplier: String,
        items: List<OperationItemEntry>,
        comment: String
    ) {
        viewModelScope.launch {
            val isMil = _workspaceProfileMode.value.isMilitary
            val actor = userProfile.value?.callsign?.ifBlank { null } ?: if (isMil) "Старшина подразделения" else "Кладовщик"
            repository.recordIncome(toPointId, toPointName, supplier, items, comment, actor, isMilitary = isMil)
            val summary = items.joinToString(", ") { "${it.itemName} (${it.quantity} ${it.unit})" }
            val src = supplier.ifBlank { if (isMil) "Служба снабжения / Тыл" else "Поставщик" }
            TacticalNotificationHelper.notifyIncome(
                context = getApplication(),
                toPoint = toPointName,
                supplier = src,
                itemsSummary = summary,
                baseWarehouseStockSummary = getBaseStockSummary()
            )
            if (isMil) {
                _toastEvent.emit("📥 ПРИВЕЗЛИ на $toPointName\nОткуда: $src\nПринято: $summary")
            } else {
                _toastEvent.emit("📥 ПРИХОД на «$toPointName»\nПоставщик: $src\nПринято: $summary")
            }
        }
    }

    fun recordReturn(
        toPointId: String,
        toPointName: String,
        returnedBy: String,
        items: List<OperationItemEntry>,
        comment: String
    ) {
        viewModelScope.launch {
            val actor = userProfile.value?.callsign?.ifBlank { null } ?: "Кладовщик"
            val sender = returnedBy.trim().ifBlank { "Сотрудник / объект" }
            repository.recordReturn(toPointId, toPointName, sender, items, comment, actor)
            val summary = items.joinToString(", ") { "${it.itemName} (${it.quantity} ${it.unit})" }
            _toastEvent.emit("↩️ ВОЗВРАТ на «$toPointName»\nОт кого: $sender\nПринято обратно: $summary")
        }
    }

    fun recordTransfer(
        fromPointId: String,
        fromPointName: String,
        toPointId: String,
        toPointName: String,
        items: List<OperationItemEntry>,
        comment: String
    ) {
        viewModelScope.launch {
            val isMil = _workspaceProfileMode.value.isMilitary
            val actor = userProfile.value?.callsign?.ifBlank { null } ?: if (isMil) "Старшина подразделения" else "Кладовщик"
            repository.recordTransfer(fromPointId, fromPointName, toPointId, toPointName, items, comment, actor)
            val summary = items.joinToString(", ") { "${it.itemName} (${it.quantity} ${it.unit})" }
            TacticalNotificationHelper.notifyTransfer(
                context = getApplication(),
                fromPoint = fromPointName,
                toPoint = toPointName,
                itemsSummary = summary,
                baseWarehouseStockSummary = getBaseStockSummary()
            )
            _toastEvent.emit("🔄 ПЕРЕМЕЩЕНИЕ:\nМаршрут: $fromPointName ➔ $toPointName\nПередано: $summary")
        }
    }

    fun recordIssue(
        fromPointId: String,
        fromPointName: String,
        toPointId: String,
        toPointName: String,
        items: List<OperationItemEntry>,
        comment: String
    ) {
        viewModelScope.launch {
            val isMil = _workspaceProfileMode.value.isMilitary
            val actor = userProfile.value?.callsign?.ifBlank { null } ?: if (isMil) "Старшина подразделения" else "Кладовщик"
            val summary = items.joinToString(", ") { "${it.itemName} (${it.quantity} ${it.unit})" }
            if (toPointId.isBlank()) {
                val recipient = toPointName.ifBlank { "Выдано на руки" }
                repository.recordIssueToPerson(fromPointId, fromPointName, recipient, items, comment, actor)
                TacticalNotificationHelper.notifyIssue(
                    context = getApplication(),
                    fromPoint = fromPointName,
                    toPoint = recipient,
                    itemsSummary = summary,
                    baseWarehouseStockSummary = getBaseStockSummary()
                )
                _toastEvent.emit("⬆️ ВЫДАНО НА РУКИ:\n$fromPointName ➔ $recipient\nВыдано: $summary")
            } else {
                repository.recordIssue(fromPointId, fromPointName, toPointId, toPointName, items, comment, actor)
                TacticalNotificationHelper.notifyIssue(
                    context = getApplication(),
                    fromPoint = fromPointName,
                    toPoint = toPointName,
                    itemsSummary = summary,
                    baseWarehouseStockSummary = getBaseStockSummary()
                )
                if (isMil) {
                    _toastEvent.emit("⬆️ ПОДНЯЛИ (ВЫДАНО):\nМаршрут: $fromPointName ➔ $toPointName\nВыдано: $summary")
                } else {
                    _toastEvent.emit("⬆️ ВЫДАНО на участок / склад:\nМаршрут: $fromPointName ➔ $toPointName\nВыдано: $summary")
                }
            }
        }
    }

    fun recordExpenditure(
        fromPointId: String,
        pointName: String,
        docNumber: String,
        responsiblePerson: String,
        items: List<OperationItemEntry>,
        comment: String
    ) {
        viewModelScope.launch {
            val isMil = _workspaceProfileMode.value.isMilitary
            repository.recordExpenditure(fromPointId, pointName, docNumber, responsiblePerson, items, comment, isMilitary = isMil)
            val summary = items.joinToString(", ") { "${it.itemName} (${it.quantity} ${it.unit})" }
            TacticalNotificationHelper.notifyExpenditure(
                context = getApplication(),
                pointName = pointName,
                docNumber = docNumber,
                itemsSummary = summary,
                reason = comment
            )
            val docLabel = if (docNumber.isNotBlank()) " (Акт № $docNumber)" else ""
            if (isMil) {
                _toastEvent.emit("💥 РАСХОД (Ф. 8)$docLabel:\nТочка: $pointName\nСписано: $summary")
            } else {
                _toastEvent.emit("🗑️ СПИСАНИЕ (МБ-8)$docLabel:\nСклад: $pointName\nСписано: $summary")
            }
        }
    }

    // Points
    fun addWarehousePoint(name: String, description: String) {
        viewModelScope.launch {
            repository.addWarehousePoint(name, description)
            _toastEvent.emit("Точка «$name» добавлена в журнал")
        }
    }

    fun updateWarehousePoint(point: WarehousePoint) {
        viewModelScope.launch {
            repository.updateWarehousePoint(point)
            _toastEvent.emit("Точка «${point.name}» обновлена")
        }
    }

    fun deleteWarehousePoint(pointId: String) {
        viewModelScope.launch {
            repository.deleteWarehousePoint(pointId)
            _toastEvent.emit("Точка удалена")
        }
    }

    fun reorderWarehousePoints(orderedPoints: List<WarehousePoint>) {
        viewModelScope.launch {
            repository.reorderWarehousePoints(orderedPoints)
            _toastEvent.emit("Порядок складов и точек сохранён")
        }
    }

    // Custom Nomenclature Item
    fun addCustomItem(name: String, serviceCategory: String, subType: String, unit: String) {
        val cleanCategory = serviceCategory.trim().ifBlank { "Основное" }
        val currentCats = _availableCategories.value
        if (cleanCategory !in currentCats) {
            saveCategoriesToPrefs(currentCats + cleanCategory)
        }
        viewModelScope.launch {
            repository.addCustomInventoryItem(name.trim(), cleanCategory, subType.trim(), unit.trim().ifBlank { "шт." })
            _toastEvent.emit("Позиция «${name.trim()}» внесена в номенклатуру")
        }
    }

    // Requisitions
    fun createRequisition(
        pointName: String,
        applicantName: String,
        items: List<RequisitionItemEntry>,
        comment: String
    ) {
        viewModelScope.launch {
            val req = repository.createRequisition(pointName, applicantName, items, comment)
            TacticalNotificationHelper.notifyRequisitionStatus(
                context = getApplication(),
                req = req,
                status = RequestStatus.PENDING
            )
            val hasCloudKey = !userProfile.value?.unitKey.isNullOrBlank() && !syncState.value.isPaused
            _toastEvent.emit(
                if (hasCloudKey) "Заявка создана и отправлена на все подключённые телефоны"
                else "Заявка успешно отправлена на комплектацию"
            )
        }
    }

    fun updateRequisitionStatus(req: RequisitionRequest, newStatus: RequestStatus) {
        viewModelScope.launch {
            repository.updateRequisitionStatus(req.id, newStatus)
            TacticalNotificationHelper.notifyRequisitionStatus(
                context = getApplication(),
                req = req,
                status = newStatus
            )
            _toastEvent.emit("Статус заявки изменен на: ${newStatus.titleRu}")
        }
    }

    /**
     * Issues a collected requisition: stock leaves the requisition's warehouse
     * (to another point if the recipient is a point, otherwise to the person),
     * the operation appears in the journal, and the request becomes ISSUED.
     * Positions not found in the catalogue are reported and skipped.
     */
    fun issueRequisition(req: RequisitionRequest) {
        viewModelScope.launch {
            val points = allPoints.value
            val source = points.firstOrNull { it.name == req.pointName } ?: points.firstOrNull { it.isBase }
            if (source == null) {
                _toastEvent.emit("Не удалось выдать: склад «${req.pointName}» не найден")
                return@launch
            }
            val isMil = _workspaceProfileMode.value.isMilitary
            val catalog = allCatalogItems.value
            val wanted = parseRequisitionItems(req.itemsJson).ifEmpty {
                emptyList()
            }
            val matched = wanted.mapNotNull { w ->
                if (w.itemName.isBlank()) return@mapNotNull null
                val item = catalog.firstOrNull { it.name.equals(w.itemName, ignoreCase = true) }
                    ?: repository.ensureCatalogItemByName(w.itemName, w.unit, isMil)
                OperationItemEntry(
                    item.id,
                    item.name,
                    item.unit.ifBlank { w.unit.ifBlank { "шт." } },
                    w.quantity.coerceAtLeast(1),
                    item.categoryClass.ifBlank { "Кат. 1" }
                )
            }
            if (matched.isEmpty()) {
                _toastEvent.emit("Не удалось выдать: в заявке не указаны позиции для списания.")
                return@launch
            }
            val actor = userProfile.value?.callsign?.ifBlank { null }
                ?: if (isMil) "Старшина подразделения" else "Кладовщик"
            val comment = "По заявке от ${req.applicantName}" + if (req.comment.isNotBlank()) " • ${req.comment}" else ""
            val target = points.firstOrNull { it.name == req.applicantName && it.id != source.id }
            if (target != null) {
                repository.recordIssue(source.id, source.name, target.id, target.name, matched, comment, actor)
            } else {
                repository.recordIssueToPerson(source.id, source.name, req.applicantName, matched, comment, actor)
            }
            repository.updateRequisitionStatus(req.id, RequestStatus.ISSUED)
            TacticalNotificationHelper.notifyRequisitionStatus(getApplication(), req, RequestStatus.ISSUED)
            _toastEvent.emit(
                "Заявка выдана: ${matched.size} поз. со склада «${source.name}» → ${req.applicantName}"
            )
        }
    }

    fun deleteRequisition(reqId: String) {
        viewModelScope.launch {
            repository.deleteRequisition(reqId)
            _toastEvent.emit("Заявка удалена")
        }
    }

    // Catalog Item CRUD & Stock Adjust
    fun updateCatalogItem(item: InventoryItem) {
        viewModelScope.launch {
            repository.updateInventoryItem(item)
            _toastEvent.emit("Позиция «${item.name}» успешно обновлена")
        }
    }

    fun deleteCatalogItem(itemId: String, itemName: String) {
        viewModelScope.launch {
            repository.deleteInventoryItem(itemId)
            _toastEvent.emit("Позиция «$itemName» удалена из номенклатуры")
        }
    }

    fun adjustPointStock(
        pointId: String,
        pointName: String,
        itemId: String,
        itemName: String,
        unit: String,
        newQuantity: Int,
        comment: String
    ) {
        viewModelScope.launch {
            val actor = userProfile.value?.callsign?.ifBlank { null }
                ?: if (_workspaceProfileMode.value.isMilitary) "Старшина подразделения" else "Кладовщик"
            val delta = repository.setStockAbsoluteQuantity(
                pointId, pointName, itemId, itemName, unit, newQuantity, comment, actor
            )
            val message = when {
                delta == 0 -> "Остаток «$itemName» на «$pointName» не изменился"
                delta > 0 -> "Остаток «$itemName» на «$pointName» скорректирован: +$delta $unit (приход)"
                else -> "Остаток «$itemName» на «$pointName» скорректирован: $delta $unit (расход)"
            }
            _toastEvent.emit(message)
        }
    }

    // User Profile / Settings / Auth
    private val emailVerification = com.example.data.auth.EmailVerificationService()

    suspend fun sendEmailCode(email: String): com.example.data.auth.EmailCodeResult =
        emailVerification.sendCode(email, licenseManager.getFighterPersonalId())

    suspend fun verifyEmailCode(profile: UserProfile, code: String): com.example.data.auth.EmailCodeResult =
        emailVerification.verifyCode(
            email = profile.email,
            fighterId = licenseManager.getFighterPersonalId(),
            code = code,
            callsign = profile.callsign,
            unitName = profile.unitName,
            unitKey = profile.unitKey
        )

    fun registerOrLoginProfile(profile: UserProfile, isNewRegistration: Boolean = false) {
        viewModelScope.launch {
            var resolvedKey = profile.unitKey.trim()
            var resolvedUnitName = profile.unitName.trim()

            // 1. Проверяем облачный реестр бойцов по email, позывному или id устройства, чтобы не потерять ключ подразделения
            val cloudRecord = fighterRegistryManager.lookupFighter(
                email = profile.email,
                callsign = profile.callsign,
                fighterId = licenseManager.getFighterPersonalId()
            )

            if (cloudRecord != null) {
                licenseManager.syncServerDemoStartTime(cloudRecord.registeredAtMillis)
                if (resolvedKey.isBlank() && cloudRecord.unitKey.isNotBlank()) {
                    resolvedKey = cloudRecord.unitKey
                }
                if (resolvedUnitName.isBlank() || resolvedUnitName == "1-е Подразделение") {
                    resolvedUnitName = cloudRecord.unitName.ifBlank { resolvedUnitName }
                }
            }

            // Если ключ всё ещё пустой, пробуем достать ранее сохраненный из перманентного хранилища
            if (resolvedKey.isBlank()) {
                resolvedKey = licenseManager.getSavedUnitKeyFromVault() ?: ""
            }

            if (resolvedUnitName.isBlank()) {
                resolvedUnitName = if (_workspaceProfileMode.value.isMilitary) "1-е Подразделение" else "Основной склад"
            }

            val current = userProfile.value ?: UserProfile()
            val oldKey = current.unitKey.trim()
            val isUnitSwitch = oldKey.isNotBlank() &&
                resolvedKey.isNotBlank() &&
                !oldKey.equals(resolvedKey, ignoreCase = true)

            if (isUnitSwitch && repository.hasLocalUnitData()) {
                _toastEvent.emit(
                    if (_workspaceProfileMode.value.isMilitary) {
                        "Ключ подразделения не изменён: на телефоне есть рабочие данные. Автоматическая очистка запрещена для защиты остатков и истории."
                    } else {
                        "Код общего склада не изменён: на телефоне есть рабочие данные. Автоматическая очистка запрещена для защиты остатков и истории."
                    }
                )
                return@launch
            }

            // Persist a unit key only after the switch is proven safe.
            val hadLocalDataBefore = repository.hasLocalUnitData()
            licenseManager.saveUnitKeyToVault(resolvedKey)

            val updatedProfile = profile.copy(
                unitKey = resolvedKey,
                unitName = resolvedUnitName,
                isLoggedIn = true
            )
            repository.saveUserProfile(updatedProfile, syncNow = false)

            // 2. Пытаемся автоматически подтянуть ранее оплаченную лицензию из облака
            val (restored, restoreMsg) = licenseManager.restoreLicenseFromCloud(
                email = updatedProfile.email,
                callsign = updatedProfile.callsign,
                unitKey = resolvedKey
            )

            val curLicense = licenseManager.licenseStatus.value
            fighterRegistryManager.registerOrUpdateFighter(
                fighterId = licenseManager.getFighterPersonalId(),
                callsign = updatedProfile.callsign,
                unitName = resolvedUnitName,
                unitKey = resolvedKey,
                email = updatedProfile.email,
                licenseKey = curLicense.licenseKey.ifEmpty { curLicense.lastSavedKey },
                isProActive = curLicense.isProActive,
                expiresAt = if (curLicense.isProActive) System.currentTimeMillis() + (curLicense.daysRemaining.toLong() * 86400000L) else 0L,
                role = if (_workspaceProfileMode.value.isMilitary) "Старшина подразделения" else "Кладовщик",
                onServerRegisteredAt = { regAt -> licenseManager.syncServerDemoStartTime(regAt) }
            )

            if (restored) {
                _toastEvent.emit("Вход выполнен! Ключ: $resolvedKey. $restoreMsg")
            } else {
                _toastEvent.emit(
                    if (_workspaceProfileMode.value.isMilitary) "Вход выполнен! Подразделение: $resolvedUnitName"
                    else "Вход выполнен! Склад: $resolvedUnitName"
                )
            }
            val (syncOk, _) = if (isUnitSwitch) {
                repository.switchUnitKeyAndSync(updatedProfile, hadLocalDataBefore)
            } else {
                repository.triggerCloudSync(hasLocalDataOverride = hadLocalDataBefore)
            }
            if (!hadLocalDataBefore && resolvedKey.isNotBlank() && syncOk && _needsProfileSelection.value) {
                val pts = repository.allPoints.first()
                val items = repository.allItems.first()
                val hasWorking = repository.hasLocalUnitData()
                val onlyBlankEmptyBase = pts.size == 1 &&
                    pts[0].id == "base_sklad" &&
                    pts[0].name == "Основной склад" &&
                    pts[0].description == "Основное место хранения"
                if (hasWorking || (pts.isNotEmpty() && !onlyBlankEmptyBase) || items.isNotEmpty()) {
                    val detected = com.example.data.sync.SyncReconcilePolicy.detectProfileModeFromCloud(pts, items)
                    if (detected != null) {
                        _workspaceProfileMode.value = detected
                        _needsProfileSelection.value = false
                        prefs.edit()
                            .putString("workspace_profile_mode", detected.code)
                            .putBoolean("workspace_profile_chosen", true)
                            .apply()
                        val cats = (com.example.data.local.InitialData.getCategoriesFor(detected) +
                            items.map { it.serviceCategory.trim() }.filter { it.isNotEmpty() }).distinct()
                        saveCategoriesToPrefs(cats)
                        _selectedPointId.value = pts.firstOrNull { it.isBase }?.id
                            ?: pts.firstOrNull()?.id
                            ?: "base_sklad"
                    }
                }
            }
            
            // Отправляем уведомление разработчику в Telegram
            com.example.data.notification.TelegramNotifier.notifyRegistration(
                callsign = updatedProfile.callsign,
                unitName = resolvedUnitName,
                unitKey = resolvedKey,
                email = updatedProfile.email
            )
        }
    }

    fun updateUnitKey(newKey: String) {
        val clean = newKey.trim()
        if (clean.isBlank()) return
        viewModelScope.launch {
            val current = userProfile.value ?: UserProfile()
            val oldKey = current.unitKey.trim()
            if (oldKey.equals(clean, ignoreCase = true)) {
                _toastEvent.emit(if (_workspaceProfileMode.value.isMilitary) "Ключ подразделения уже используется" else "Код общего склада уже используется")
                return@launch
            }
            if (oldKey.isNotBlank() && repository.hasLocalUnitData()) {
                _toastEvent.emit(
                    "Смена ключа заблокирована: на телефоне есть остатки, история, заявки " +
                        "или пользовательские данные. Ничего не удалено."
                )
                return@launch
            }

            val hadLocalData = repository.hasLocalUnitData()
            licenseManager.saveUnitKeyToVault(clean)
            val updated = current.copy(unitKey = clean)
            repository.saveUserProfile(updated, syncNow = false)
            
            val curLicense = licenseManager.licenseStatus.value
            fighterRegistryManager.registerOrUpdateFighter(
                fighterId = licenseManager.getFighterPersonalId(),
                callsign = updated.callsign,
                unitName = updated.unitName,
                unitKey = updated.unitKey,
                email = updated.email,
                licenseKey = curLicense.licenseKey.ifEmpty { curLicense.lastSavedKey },
                isProActive = curLicense.isProActive,
                expiresAt = if (curLicense.isProActive) System.currentTimeMillis() + (curLicense.daysRemaining.toLong() * 86400000L) else 0L,
                role = if (_workspaceProfileMode.value.isMilitary) "Старшина подразделения" else "Кладовщик"
            )
            
            val (ok, msg) = repository.switchUnitKeyAndSync(updated, hadLocalData)
            if (ok) {
                val points = repository.allPoints.first()
                if (points.isNotEmpty() && points.none { it.id == _selectedPointId.value }) {
                    _selectedPointId.value = points.firstOrNull { it.isBase }?.id ?: points.first().id
                }
            }
            _toastEvent.emit(msg)
        }
    }

    fun updateProfile(profile: UserProfile) {
        viewModelScope.launch {
            val current = userProfile.value ?: UserProfile()
            val oldKey = current.unitKey.trim()
            val requestedKey = profile.unitKey.trim().ifBlank { oldKey }
            val wantsUnitSwitch = oldKey.isNotBlank() &&
                requestedKey.isNotBlank() &&
                !oldKey.equals(requestedKey, ignoreCase = true)

            val safeProfile = if (wantsUnitSwitch && repository.hasLocalUnitData()) {
                _toastEvent.emit(
                    if (_workspaceProfileMode.value.isMilitary) {
                        "Профиль сохранён без смены ключа подразделения: локальные складские данные защищены."
                    } else {
                        "Профиль сохранён без смены кода склада: локальные складские данные защищены."
                    }
                )
                profile.copy(unitKey = current.unitKey)
            } else {
                if (requestedKey.isNotBlank()) licenseManager.saveUnitKeyToVault(requestedKey)
                profile.copy(unitKey = requestedKey)
            }

            repository.saveUserProfile(safeProfile)
            val curLicense = licenseManager.licenseStatus.value
            fighterRegistryManager.registerOrUpdateFighter(
                fighterId = licenseManager.getFighterPersonalId(),
                callsign = safeProfile.callsign,
                unitName = safeProfile.unitName,
                unitKey = safeProfile.unitKey,
                email = safeProfile.email,
                licenseKey = curLicense.licenseKey.ifEmpty { curLicense.lastSavedKey },
                isProActive = curLicense.isProActive,
                expiresAt = if (curLicense.isProActive) System.currentTimeMillis() + (curLicense.daysRemaining.toLong() * 86400000L) else 0L,
                onServerRegisteredAt = { regAt -> licenseManager.syncServerDemoStartTime(regAt) }
            )
            _toastEvent.emit("Настройки профиля сохранены")
        }
    }

    fun restoreLicenseFromCloud(customEmail: String? = null, customCallsign: String? = null) {
        viewModelScope.launch {
            val prof = userProfile.value
            val emailToUse = customEmail?.ifBlank { prof?.email.orEmpty() } ?: prof?.email.orEmpty()
            val callsignToUse = customCallsign?.ifBlank { prof?.callsign.orEmpty() } ?: prof?.callsign.orEmpty()
            val unitKeyToUse = prof?.unitKey.orEmpty()

            _toastEvent.emit("Поиск оплаченной лицензии в облачной базе...")
            val (success, msg) = licenseManager.restoreLicenseFromCloud(emailToUse, callsignToUse, unitKeyToUse)
            if (success) {
                val curProfile = userProfile.value ?: UserProfile()
                val daysLeft = licenseManager.licenseStatus.value.daysRemaining.coerceAtLeast(1)
                repository.saveUserProfile(
                    curProfile.copy(
                        isProActive = true,
                        proDaysLeft = daysLeft,
                        demoDaysLeft = 0
                    ),
                    syncNow = false
                )
            }
            _toastEvent.emit(msg)
        }
    }

    @Deprecated("PRO activation is server-authoritative in next-safe")
    fun activateProSubscription() {
        viewModelScope.launch {
            _toastEvent.emit(
                "Локальная активация PRO отключена. Лицензия активируется только после подтверждения сервера."
            )
        }
    }

    /** Pauses cloud sync: the key and data stay, the phone works locally until resumed. */
    fun pauseSync() {
        repository.pauseSync()
        viewModelScope.launch {
            _toastEvent.emit("Синхронизация приостановлена. Данные хранятся только на этом телефоне")
        }
    }

    fun resumeSync() {
        viewModelScope.launch {
            val (_, msg) = repository.resumeSync()
            _toastEvent.emit(msg)
        }
    }

    /** Deletes this unit's data from the cloud and pauses sync (the key is kept). */
    fun deleteCloudDataAndPauseSync() {
        viewModelScope.launch {
            _toastEvent.emit("Удаляю данные из облака...")
            val result = repository.deleteCloudData()
            if (result.isSuccess) {
                repository.pauseSync()
                _toastEvent.emit("Данные удалены из облака. Синхронизация приостановлена")
            } else {
                _toastEvent.emit("Не удалось удалить данные из облака. Проверьте связь и повторите")
            }
        }
    }

    fun regenerateUnitKey() {
        val newKey = com.example.data.sync.SyncIdentityGenerator.newUnitKey()
        viewModelScope.launch {
            val current = userProfile.value ?: UserProfile()
            val isMil = _workspaceProfileMode.value.isMilitary
            if (current.unitKey.isNotBlank() && repository.hasLocalUnitData()) {
                _toastEvent.emit(
                    if (isMil) "Новый ключ не создан: на телефоне есть данные текущего подразделения. Ничего не удалено."
                    else "Новый ключ не создан: на телефоне есть данные текущего склада. Ничего не удалено."
                )
                return@launch
            }
            licenseManager.saveUnitKeyToVault(newKey)
            repository.saveUserProfile(current.copy(unitKey = newKey))
            _toastEvent.emit(if (isMil) "Новый ключ подразделения: $newKey" else "Новый ключ общего склада: $newKey")
        }
    }

    /** This phone becomes the reference: the cloud is overwritten with its data. */
    fun makeThisPhoneReference() {
        viewModelScope.launch {
            _toastEvent.emit("Отправляю данные этого телефона в облако...")
            val (_, msg) = repository.publishLocalAsCloudReference()
            _toastEvent.emit(msg)
        }
    }

    /** This phone is overwritten with the data stored in the cloud. */
    fun loadEverythingFromCloud() {
        viewModelScope.launch {
            _toastEvent.emit(
                if (_workspaceProfileMode.value.isMilitary) "Загружаю данные подразделения из облака..."
                else "Загружаю данные склада из облака..."
            )
            val (ok, msg) = repository.replaceLocalWithCloud()
            if (ok) {
                val points = repository.allPoints.first()
                if (points.isNotEmpty() && points.none { it.id == _selectedPointId.value }) {
                    _selectedPointId.value = points.firstOrNull { it.isBase }?.id ?: points.first().id
                }
            }
            _toastEvent.emit(msg)
        }
    }

    fun syncEntitlementWithCloud(allowed: Boolean) {
        repository.setCloudSyncEntitlementAllowed(allowed)
        if (allowed && !userProfile.value?.unitKey.isNullOrBlank()) {
            viewModelScope.launch {
                repository.triggerCloudSync()
            }
        }
    }

    fun simulateCloudSync() {
        viewModelScope.launch {
            _toastEvent.emit("Запуск онлайн-синхронизации базы...")
            val (_, msg) = repository.triggerCloudSync()
            _toastEvent.emit(msg)
        }
    }

    fun backupSuggestedName(): String = backupManager.suggestedFileName()

    fun saveBackupTo(uri: android.net.Uri) {
        viewModelScope.launch {
            backupManager.exportTo(uri)
                .onSuccess { _toastEvent.emit("Копия сохранена (операций: $it)") }
                .onFailure { _toastEvent.emit("Не удалось сохранить копию: ${it.message}") }
        }
    }

    fun restoreBackupFrom(uri: android.net.Uri) {
        viewModelScope.launch {
            backupManager.restoreFrom(uri)
                .onSuccess {
                    _toastEvent.emit("Данные восстановлены из копии (операций: $it)")
                    publishRestoredToCloud()
                }
                .onFailure { _toastEvent.emit("Не удалось восстановить: ${it.message}") }
        }
    }

    /**
     * После восстановления облако подразделения становится равным этому телефону,
     * иначе синхронизация вернёт более новые данные и откат «не удержится».
     */
    private suspend fun publishRestoredToCloud() {
        if (userProfile.value?.unitKey.isNullOrBlank()) return
        val (_, msg) = repository.publishLocalAsCloudReference()
        _toastEvent.emit(msg)
    }

    fun lastAutoBackupAt(): Long = backupManager.lastAutoBackupAt

    fun lastCloudBackupAt(): Long = backupManager.lastCloudBackupAt

    fun saveBackupToCloud() {
        viewModelScope.launch {
            _toastEvent.emit("Отправляем копию в облако...")
            backupManager.uploadToCloud()
                .onSuccess {
                    _toastEvent.emit(
                        if (_workspaceProfileMode.value.isMilitary) "Копия сохранена в облаке подразделения"
                        else "Копия сохранена в облаке"
                    )
                }
                .onFailure { _toastEvent.emit("Не удалось сохранить в облаке: ${it.message ?: "проверьте интернет"}") }
        }
    }

    fun restoreBackupFromCloud() {
        viewModelScope.launch {
            _toastEvent.emit("Загружаем копию из облака...")
            backupManager.restoreFromCloud()
                .onSuccess { (ops, at) ->
                    val date = java.text.SimpleDateFormat("dd.MM.yyyy HH:mm", java.util.Locale.getDefault()).format(java.util.Date(at))
                    _toastEvent.emit("Восстановлено из облака: копия от $date (операций: $ops)")
                    publishRestoredToCloud()
                }
                .onFailure { _toastEvent.emit("Не удалось восстановить из облака: ${it.message ?: "проверьте интернет"}") }
        }
    }

    fun clearAllData() {
        viewModelScope.launch {
            repository.clearAllData()
            _toastEvent.emit("Все операции и остатки успешно удалены")
        }
    }


    // Excel exports
    fun getForm8ExcelText(): String {
        val ops = allOperations.value
        val unit = userProfile.value?.unitName ?: "1-е Подразделение"
        return repository.generateForm8ExcelText(ops, unit)
    }

    fun getForm18ExcelText(): String {
        val ops = allOperations.value
        val unit = userProfile.value?.unitName ?: "1-е Подразделение"
        return repository.generateForm18ExcelText(ops, unit)
    }

    fun parseOperationItems(json: String): List<OperationItemEntry> {
        return repository.parseOperationItems(json)
    }

    fun parseRequisitionItems(json: String): List<RequisitionItemEntry> {
        return repository.parseRequisitionItems(json)
    }

    // --- LICENSE & YOOKASSA ACTIONS ---
    private var lastPaymentId: String = prefs.getString("last_yookassa_payment_id", "").orEmpty()
    private var paymentPollingJob: kotlinx.coroutines.Job? = null
    private var paymentActivationInProgress = false

    private val _issuedPaymentKey = MutableStateFlow<String?>(null)
    val issuedPaymentKey: StateFlow<String?> = _issuedPaymentKey.asStateFlow()

    init {
        _paymentAwaitingConfirmation.value = hasPendingUnactivatedPayment()
        startPaymentPolling()
    }

    private fun hasPendingUnactivatedPayment(): Boolean =
        lastPaymentId.isNotBlank() &&
            prefs.getString("last_activated_yookassa_payment_id", "") != lastPaymentId

    private fun clearPendingPaymentMetadata() {
        prefs.edit()
            .remove("last_yookassa_confirmation_url")
            .remove("last_yookassa_plan_days")
            .remove("last_yookassa_email")
            .apply()
    }

    private fun clearPendingPaymentCompletely() {
        paymentPollingJob?.cancel()
        lastPaymentId = ""
        _paymentAwaitingConfirmation.value = false
        prefs.edit()
            .remove("last_yookassa_payment_id")
            .remove("last_yookassa_confirmation_url")
            .remove("last_yookassa_plan_days")
            .remove("last_yookassa_email")
            .apply()
    }

    private fun startPaymentPolling() {
        val paymentId = lastPaymentId
        if (paymentId.isBlank() || paymentPollingJob?.isActive == true ||
            prefs.getString("last_activated_yookassa_payment_id", "") == paymentId) return

        paymentPollingJob = viewModelScope.launch {
            repeat(60) {
                kotlinx.coroutines.delay(3500)
                if (lastPaymentId != paymentId ||
                    prefs.getString("last_activated_yookassa_payment_id", "") == paymentId) return@launch
                confirmPaymentAndActivateLicense(showProgress = false)
            }
        }
    }

    fun clearIssuedPaymentKey() {
        _issuedPaymentKey.value = null
        _paymentAwaitingConfirmation.value = hasPendingUnactivatedPayment()
        _paymentCreatingInProgress.value = false
    }

    fun resetPendingPaymentSelection() {
        _issuedPaymentKey.value = null
        _paymentAwaitingConfirmation.value = false
        _paymentCreatingInProgress.value = false
        clearPendingPaymentMetadata()
    }

    fun startYooKassaPayment(planDays: Int = 30, customEmail: String? = null) {
        if (_paymentCreatingInProgress.value) return
        _paymentCreatingInProgress.value = true
        viewModelScope.launch {
            try {
                val profile = userProfile.value
                val isMil = _workspaceProfileMode.value.isMilitary
                val callsign = profile?.callsign?.ifBlank { if (isMil) "Боец" else "Пользователь" } ?: if (isMil) "Боец" else "Пользователь"
                val candidateEmail = customEmail?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                    ?: profile?.email?.trim()?.lowercase().orEmpty()

                if (candidateEmail.isBlank() || !android.util.Patterns.EMAIL_ADDRESS.matcher(candidateEmail).matches()) {
                    _paymentAwaitingConfirmation.value = hasPendingUnactivatedPayment()
                    _toastEvent.emit("Для оплаты укажите корректный Email (например: user@mail.ru) — туда придёт ключ лицензии.")
                    return@launch
                }

                // Persist newly provided email directly into profile so user doesn't have to leave the payment dialog
                if (profile != null && !profile.email.trim().equals(candidateEmail, ignoreCase = true)) {
                    repository.saveUserProfile(profile.copy(email = candidateEmail), syncNow = false)
                }
                val email = candidateEmail

                val plan = com.example.data.payment.ProPlanOption.fromDays(planDays)
                val existingUrl = prefs.getString("last_yookassa_confirmation_url", "").orEmpty()
                val existingEmail = prefs.getString("last_yookassa_email", "").orEmpty()
                if (_paymentAwaitingConfirmation.value &&
                    hasPendingUnactivatedPayment() &&
                    existingEmail.equals(email, ignoreCase = true) &&
                    com.example.data.payment.YooKassaPaymentService.isSafePaymentConfirmationUrl(existingUrl)
                ) {
                    startPaymentPolling()
                    val reopened = yooKassaService.openPaymentUrl(existingUrl)
                    _toastEvent.emit(
                        if (reopened) "Повторно открываем текущий счёт ЮKassa..."
                        else "Не удалось открыть браузер для оплаты. Проверьте наличие браузера на телефоне."
                    )
                    return@launch
                }

                _toastEvent.emit("Формирование счета ЮKassa на ${plan.title}...")
                val fighterId = licenseManager.getFighterPersonalId()
                val result = yooKassaService.createPayment(
                    fighterCallsign = callsign,
                    fighterEmail = email,
                    fighterId = fighterId,
                    planDays = plan.days
                )
                if (result.success && result.confirmationUrl.isNotEmpty()) {
                    lastPaymentId = result.paymentId
                    prefs.edit()
                        .putString("last_yookassa_payment_id", result.paymentId)
                        .putString("last_yookassa_confirmation_url", result.confirmationUrl)
                        .putInt("last_yookassa_plan_days", plan.days)
                        .putString("last_yookassa_email", email)
                        .apply()
                    _paymentAwaitingConfirmation.value = true
                    paymentPollingJob?.cancel()
                    startPaymentPolling()
                    val opened = yooKassaService.openPaymentUrl(result.confirmationUrl)
                    if (opened) {
                        _toastEvent.emit("Переход к оплате ЮKassa (СБП/Карта)...")
                    } else {
                        _toastEvent.emit("Не удалось открыть браузер для оплаты. Проверьте наличие браузера на телефоне.")
                    }

                    // Уведомление в Telegram
                    val amount = if (plan == com.example.data.payment.ProPlanOption.DAYS_30) {
                        yooKassaService.getConfig().priceRubles
                    } else {
                        plan.priceRubles
                    }
                    com.example.data.notification.TelegramNotifier.notifyPaymentStarted(
                        callsign = callsign,
                        email = email,
                        amountRub = amount
                    )
                } else {
                    _paymentAwaitingConfirmation.value = hasPendingUnactivatedPayment()
                    _toastEvent.emit(result.errorMessage ?: "Не удалось создать счет ЮKassa")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                android.util.Log.e("KapterkaViewModel", "startYooKassaPayment failed", t)
                _paymentAwaitingConfirmation.value = hasPendingUnactivatedPayment()
                _toastEvent.emit("Не удалось открыть оплату. Проверьте интернет и попробуйте снова.")
            } finally {
                _paymentCreatingInProgress.value = false
            }
        }
    }

    fun confirmPaymentAndActivateLicense() {
        confirmPaymentAndActivateLicense(showProgress = true)
    }

    private fun confirmPaymentAndActivateLicense(showProgress: Boolean) {
        if (paymentActivationInProgress) return
        paymentActivationInProgress = true

        viewModelScope.launch {
            var keepPolling = true
            try {
                val profile = userProfile.filterNotNull().first()
                val isMil = _workspaceProfileMode.value.isMilitary
                val callsign = profile.callsign.ifBlank { if (isMil) "Боец" else "Пользователь" }
                val email = profile.email.trim()
                val unitName = profile.unitName.ifBlank { if (isMil) "Подразделение" else "Основной склад" }
                val unitKey = profile.unitKey.trim()

                val paymentIdToVerify = if (lastPaymentId.isNotBlank()) {
                    lastPaymentId
                } else {
                    prefs.getString("last_yookassa_payment_id", "") ?: ""
                }

                if (paymentIdToVerify.isBlank()) {
                    keepPolling = false
                    if (showProgress) _toastEvent.emit("Счёт на оплату ещё не был сформирован. Сначала нажмите «Оплатить через ЮKassa / СБП».")
                    return@launch
                }

                val alreadyActivatedPaymentId = prefs.getString("last_activated_yookassa_payment_id", "") ?: ""
                if (alreadyActivatedPaymentId == paymentIdToVerify) {
                    keepPolling = false
                    licenseManager.refreshLicenseStatus()
                    if (showProgress) _toastEvent.emit("Лицензия по этому платежу уже активирована.")
                    return@launch
                }

                if (showProgress) _toastEvent.emit("Проверка статуса оплаты в ЮKassa...")

                val verification = yooKassaService.verifyPaymentLicense(
                    paymentId = paymentIdToVerify,
                    fighterId = licenseManager.getFighterPersonalId()
                )
                // A newer checkout must keep its own polling and payment identity.
                if (lastPaymentId != paymentIdToVerify) return@launch
                if (!verification.isReadyForActivation()) {
                    if (verification.success && verification.status in setOf("canceled", "expired")) {
                        keepPolling = false
                        clearPendingPaymentCompletely()
                    }
                    val msg = verification.errorMessage ?: "Платёж ещё не подтверждён сервером."
                    if (showProgress) _toastEvent.emit("❌ ЛИЦЕНЗИЯ НЕ АКТИВИРОВАНА!\n$msg")
                    return@launch
                }

                val newKey = verification.licenseKey
                val activated = licenseManager.activateServerVerifiedLicense(
                    licenseKey = newKey,
                    expiresAt = verification.expiresAt,
                    paymentId = paymentIdToVerify
                )
                if (!activated) {
                    if (showProgress) _toastEvent.emit("❌ Сервер подтвердил оплату, но данные лицензии не прошли проверку.")
                    return@launch
                }
                keepPolling = false
                _paymentAwaitingConfirmation.value = false
                if (lastPaymentId == paymentIdToVerify) paymentPollingJob?.cancel()

                val daysLeft = ((verification.expiresAt - System.currentTimeMillis()) / 86400000L)
                    .toInt()
                    .coerceAtLeast(1)

                _issuedPaymentKey.value = newKey
                prefs.edit()
                    .putString("last_activated_yookassa_payment_id", paymentIdToVerify)
                    .remove("last_yookassa_confirmation_url")
                    .remove("last_yookassa_plan_days")
                    .remove("last_yookassa_email")
                    .apply()

                // Локальный профиль отражает только уже подтверждённую сервером лицензию.
                repository.saveUserProfile(
                    profile.copy(isProActive = true, proDaysLeft = daysLeft, demoDaysLeft = 0),
                    syncNow = false
                )

                // Заносим пользователя в реестр без фиктивного unit key.
                fighterRegistryManager.registerOrUpdateFighter(
                    fighterId = licenseManager.getFighterPersonalId(),
                    callsign = callsign,
                    unitName = unitName,
                    unitKey = unitKey,
                    email = email,
                    licenseKey = newKey,
                    isProActive = true,
                    expiresAt = verification.expiresAt
                )

                com.example.data.notification.TelegramNotifier.notifyPaymentConfirmed(
                    callsign = callsign,
                    email = email,
                    licenseKey = newKey,
                    days = daysLeft
                )

                // The backend queues the purchase email independently of app activation.
                _toastEvent.emit("🎉 Оплата подтверждена! Лицензия PRO активирована ($daysLeft дн.).")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("KapterkaViewModel", "Payment activation will be retried", e)
                if (showProgress) _toastEvent.emit("Не удалось завершить проверку оплаты. Проверка продолжится автоматически.")
            } finally {
                paymentActivationInProgress = false
                if (showProgress && keepPolling) startPaymentPolling()
            }
        }
    }

    fun resendLicenseKeyToEmail(customEmail: String? = null) {
        viewModelScope.launch {
            val profile = userProfile.value
            val email = customEmail?.ifBlank { null } ?: profile?.email ?: ""
            val key = _issuedPaymentKey.value ?: licenseStatus.value.licenseKey.ifEmpty { licenseStatus.value.lastSavedKey }
            val callsign = profile?.callsign?.ifBlank { null } ?: if (_workspaceProfileMode.value.isMilitary) "Боец" else "Пользователь"
            if (email.isNotBlank() && key.isNotBlank()) {
                val daysLeft = licenseStatus.value.daysRemaining.coerceAtLeast(1)
                val sent = com.example.data.notification.EmailDeliveryService.sendLicenseKeyEmail(
                    context = getApplication(),
                    recipientEmail = email,
                    callsign = callsign,
                    licenseKey = key,
                    days = daysLeft
                )
                _toastEvent.emit(
                    if (sent) "✉️ Лицензионный ключ отправлен на $email"
                    else "Не удалось отправить письмо. Проверьте Email и повторите позже."
                )
            } else {
                _toastEvent.emit("Укажите email для отправки ключа")
            }
        }
    }

    fun activateLicenseKey(enteredKey: String) {
        viewModelScope.launch {
            val profile = userProfile.value
            val callsign = profile?.callsign?.ifBlank { null } ?: if (_workspaceProfileMode.value.isMilitary) "Боец" else "Пользователь"
            val (success, message) = licenseManager.activateKeyManually(enteredKey, callsign)
            if (success) {
                val curProfile = userProfile.value ?: UserProfile()
                val currentLicense = licenseManager.licenseStatus.value
                val daysLeft = currentLicense.daysRemaining.coerceAtLeast(1)
                val activeKey = currentLicense.licenseKey.ifBlank { enteredKey.trim().uppercase() }

                repository.saveUserProfile(
                    curProfile.copy(
                        isProActive = true,
                        proDaysLeft = daysLeft,
                        demoDaysLeft = 0
                    ),
                    syncNow = false
                )
                fighterRegistryManager.registerOrUpdateFighter(
                    fighterId = licenseManager.getFighterPersonalId(),
                    callsign = callsign,
                    unitName = curProfile.unitName,
                    unitKey = curProfile.unitKey,
                    email = curProfile.email,
                    licenseKey = activeKey,
                    isProActive = true,
                    expiresAt = System.currentTimeMillis() + daysLeft.toLong() * 86400000L
                )

                // Уведомление в Telegram
                com.example.data.notification.TelegramNotifier.notifyKeyActivated(
                    callsign = callsign,
                    licenseKey = activeKey,
                    days = daysLeft
                )
            }
            _toastEvent.emit(message)
        }
    }

    /**
     * Восстанавливает лицензию по ранее сохраненному ключу на этом устройстве
     */
    fun restoreSavedLicenseOnDevice() {
        viewModelScope.launch {
            val (success, msg) = licenseManager.restoreSavedLicense()
            if (success) {
                val curProfile = userProfile.value ?: UserProfile()
                val daysLeft = licenseManager.licenseStatus.value.daysRemaining.coerceAtLeast(1)
                repository.saveUserProfile(
                    curProfile.copy(
                        isProActive = true,
                        proDaysLeft = daysLeft,
                        demoDaysLeft = 0
                    ),
                    syncNow = false
                )
            }
            _toastEvent.emit(msg)
        }
    }

    /**
     * Сброс / отзыв лицензии (для повторного тестирования оплаты)
     */
    fun resetLicense() {
        viewModelScope.launch {
            _issuedPaymentKey.value = null
            clearPendingPaymentCompletely()
            licenseManager.resetLicense()
            val curProfile = userProfile.value ?: UserProfile()
            repository.saveUserProfile(curProfile.copy(isProActive = false, proDaysLeft = 0), syncNow = false)
            licenseManager.refreshLicenseStatus()
            val demoLeft = licenseManager.licenseStatus.value.demoDaysLeft
            _toastEvent.emit(
                if (demoLeft > 0) "Лицензия сброшена. Остаток демо-периода: $demoLeft дн."
                else "Лицензия сброшена. Демо-период уже завершён."
            )
        }
    }

    // --- DEVELOPER BACKDOOR ACTIONS ---

    suspend fun authenticateDeveloper(secret: String): Pair<Boolean, String> {
        val result = adminBackendService.authenticate(secret)
        adminSessionToken = if (result.success) result.token else ""
        if (result.success) {
            val registry = adminBackendService.listFighters(adminSessionToken)
            if (registry.success) {
                fighterRegistryManager.replaceCachedFighters(registry.fighters)
            }
        }
        return Pair(
            result.success,
            if (result.success) "Доступ подтверждён сервером." else result.errorMessage
        )
    }

    fun deleteFighterFromRegistry(fighterId: String) {
        viewModelScope.launch {
            val result = adminBackendService.deleteFighter(adminSessionToken, fighterId)
            if (result.success) {
                fighterRegistryManager.removeCachedFighter(fighterId)
                _toastEvent.emit("Запись пользователя удалена из реестра. Лицензии и складские данные сохранены.")
            } else {
                if (result.errorMessage.contains("сессия", ignoreCase = true)) adminSessionToken = ""
                _toastEvent.emit(result.errorMessage)
            }
        }
    }

    fun grantLicenseFromDevMenu(fighterId: String, days: Int = 30) {
        viewModelScope.launch {
            val result = adminBackendService.grantLicense(adminSessionToken, fighterId, days)
            if (result.success) {
                val registry = adminBackendService.listFighters(adminSessionToken)
                if (registry.success) {
                    fighterRegistryManager.replaceCachedFighters(registry.fighters)
                }
                _toastEvent.emit("Лицензия обновлена: ${result.licenseKey} (+$days дн.)")
            } else {
                if (result.errorMessage.contains("сессия", ignoreCase = true)) adminSessionToken = ""
                _toastEvent.emit(result.errorMessage)
            }
        }
    }

    private val _commandCenter = MutableStateFlow<com.example.data.admin.CommandCenterStats?>(null)
    val commandCenter: StateFlow<com.example.data.admin.CommandCenterStats?> = _commandCenter.asStateFlow()
    private val _commandCenterError = MutableStateFlow("")
    val commandCenterError: StateFlow<String> = _commandCenterError.asStateFlow()

    fun refreshCommandCenter() {
        viewModelScope.launch {
            val result = adminBackendService.commandCenterStats(adminSessionToken)
            if (result.success) {
                _commandCenter.value = result.stats
                _commandCenterError.value = ""
            } else {
                if (result.errorMessage.contains("сессия", ignoreCase = true)) adminSessionToken = ""
                _commandCenterError.value = result.errorMessage
            }
        }
    }

    fun refreshFightersRegistry() {
        viewModelScope.launch {
            val result = adminBackendService.listFighters(adminSessionToken)
            if (result.success) {
                fighterRegistryManager.replaceCachedFighters(result.fighters)
                _toastEvent.emit("Реестр бойцов обновлен")
            } else {
                if (result.errorMessage.contains("сессия", ignoreCase = true)) {
                    adminSessionToken = ""
                }
                _toastEvent.emit(result.errorMessage)
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        repository.shutdownSync()
    }

    fun saveYooKassaSettings(shopId: String, secretKey: String, isTestMode: Boolean, priceRubles: Int) {
        yooKassaService.saveConfig(shopId, secretKey, isTestMode, priceRubles)
        viewModelScope.launch {
            _toastEvent.emit("Настройки ЮKassa сохранены (ShopID: $shopId)")
        }
    }
}

private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
