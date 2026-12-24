package com.example

import android.os.Bundle
import android.content.Intent
import android.widget.Toast
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.core.tween
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Widgets
import androidx.compose.material.icons.outlined.AssignmentTurnedIn
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material.icons.outlined.ReceiptLong
import androidx.compose.material.icons.outlined.SpaceDashboard
import androidx.compose.material.icons.rounded.Widgets
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded.AssignmentTurnedIn
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.ReceiptLong
import androidx.compose.material.icons.rounded.SpaceDashboard
import com.example.ui.components.BottomTab
import com.example.ui.components.ModernBottomBar
import androidx.compose.material.icons.filled.Assignment
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Inventory
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.license.FreeTierDecision
import com.example.data.license.FreeTierPolicy
import com.example.data.model.WarehousePoint
import com.example.ui.components.AddCustomItemDialog
import com.example.ui.components.AddPointDialog
import com.example.ui.components.DeveloperAccessPromptDialog
import com.example.ui.components.CommandCenterDialog
import com.example.ui.components.DeveloperAdminDialog
import com.example.ui.components.DeveloperDiagnosticsSnapshot
import com.example.ui.components.EditPointDialog
import com.example.ui.components.ExcelReportPreviewDialog
import com.example.ui.components.ExpenditureOperationDialog
import com.example.ui.components.IncomeOperationDialog
import com.example.ui.components.IssueOperationDialog
import com.example.ui.components.PersonalLicenseDialog
import com.example.ui.components.ReturnOperationDialog
import com.example.ui.components.TransferOperationDialog
import com.example.ui.components.UnitKeySyncDialog
import com.example.ui.components.UserManualDialog
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.example.util.TacticalNotificationHelper
import com.example.ui.screens.AuthScreen
import com.example.ui.screens.HistoryScreen
import com.example.ui.screens.InventoryCatalogScreen
import com.example.ui.screens.MainDashboardScreen
import com.example.ui.screens.MoreSettingsScreen
import com.example.ui.screens.RequestsScreen
import com.example.ui.screens.SplashScreen
import com.example.ui.theme.MyApplicationTheme
import com.example.ui.theme.SageGreenBright
import com.example.ui.theme.SageGreenDark
import androidx.compose.material.icons.filled.Inventory2
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.RuleFolder
import androidx.compose.material.icons.filled.SpaceDashboard
import androidx.compose.material.icons.filled.Tune
import com.example.ui.theme.SageGreenPrimary
import com.example.ui.theme.TacticalBg
import com.example.ui.theme.TacticalBorder
import com.example.ui.theme.TacticalBorderSubtle
import com.example.ui.theme.TacticalGold
import com.example.ui.theme.TacticalSurface
import com.example.ui.theme.TacticalSurfaceLight
import com.example.ui.theme.TacticalTextMuted
import com.example.ui.theme.TacticalTextPrimary
import com.example.ui.viewmodel.KapterkaViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

enum class AppDestination(
    val title: String,
    val icon: ImageVector,
    val selectedIcon: ImageVector,
    val tag: String
) {
    HOME("Главная", Icons.Outlined.SpaceDashboard, Icons.Rounded.SpaceDashboard, "nav_home"),
    HISTORY("Операции", Icons.Outlined.ReceiptLong, Icons.Rounded.ReceiptLong, "nav_history"),
    REQUESTS("Заявки", Icons.Outlined.AssignmentTurnedIn, Icons.Rounded.AssignmentTurnedIn, "nav_requests"),
    CATALOG("Имущество", Icons.Outlined.Inventory2, Icons.Rounded.Inventory2, "nav_catalog"),
    MORE("Ещё", Icons.Outlined.Widgets, Icons.Rounded.Widgets, "nav_more")
}

class MainActivity : ComponentActivity() {

    private val viewModel: KapterkaViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        
        // Catch any unhandled thread errors for emulator diagnostic logging
        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            android.util.Log.e("KapterkaApp", "FATAL CRASH on thread ${thread.name}: ${throwable.message}", throwable)
            prevHandler?.uncaughtException(thread, throwable)
        }

        try {
            enableEdgeToEdge()
        } catch (e: Throwable) {
            android.util.Log.w("MainActivity", "enableEdgeToEdge skipped: ${e.message}")
        }

        try {
            // KapterkaApplication owns Firebase initialization. Keep this fallback
            // only for production builds; NEXT-SAFE test APKs must never connect
            // to the production Firebase project.
            if (!BuildConfig.IS_NEXT_SAFE_TEST &&
                com.google.firebase.FirebaseApp.getApps(this).isEmpty()
            ) {
                val options = com.google.firebase.FirebaseOptions.Builder()
                    .setApplicationId("1:946233715306:android:d2502913c49c0b985c7813")
                    .setApiKey("AIzaSyAYyoG42TuQJFLxN0KnFIePZx-gAtizw0Q")
                    .setProjectId("kapterka-pro")
                    .setDatabaseUrl("https://kapterka-pro-default-rtdb.europe-west1.firebasedatabase.app")
                    .setStorageBucket("kapterka-pro.firebasestorage.app")
                    .setGcmSenderId("946233715306")
                    .build()
                com.google.firebase.FirebaseApp.initializeApp(this, options)
            }
        } catch (e: Throwable) {
            android.util.Log.e("MainActivity", "Firebase init error: ${e.message}", e)
        }

        try {
            TacticalNotificationHelper.createNotificationChannel(this)
        } catch (e: Throwable) {
            android.util.Log.w("MainActivity", "Notification channel skipped: ${e.message}")
        }

        setContent {
            val isDarkTheme by viewModel.isDarkTheme.collectAsState()
            MyApplicationTheme(darkTheme = isDarkTheme) {
                KapterkaAppRoot(viewModel = viewModel, isDarkTheme = isDarkTheme)
            }
        }

        handlePaymentReturn(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handlePaymentReturn(intent)
    }

    private fun handlePaymentReturn(sourceIntent: Intent?) {
        val data = sourceIntent?.data ?: return
        if (data.scheme == BuildConfig.PAYMENT_CALLBACK_SCHEME && data.host == "payment_success") {
            viewModel.confirmPaymentAndActivateLicense()
        }
    }
}

@Composable
fun KapterkaAppRoot(viewModel: KapterkaViewModel, isDarkTheme: Boolean = false) {
    var isSplashVisible by remember { mutableStateOf(true) }
    var currentDestination by remember { mutableStateOf(AppDestination.HOME) }
    val context = LocalContext.current

    // Request notification permission for Android 13+ only when system notifications are enabled
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        TacticalNotificationHelper.isSystemNotificationEnabled
    ) {
        val permissionLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestPermission()
        ) { _ -> }

        LaunchedEffect(Unit) {
            try {
                permissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            } catch (e: Throwable) {
                android.util.Log.w("MainActivity", "Notification permission request skipped on emulator: ${e.message}")
            }
        }
    }

    // Refresh license status & check pending YooKassa payments whenever returning to the app
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                viewModel.onAppResumed()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // State Collection
    val profile by viewModel.userProfile.collectAsState()
    val points by viewModel.allPoints.collectAsState()
    val selectedPointId by viewModel.selectedPointId.collectAsState()
    val selectedCategory by viewModel.selectedCategory.collectAsState()
    val dashboardSearchQuery by viewModel.inventorySearchQuery.collectAsState()
    val stockRecords by viewModel.allStockRecords.collectAsState()
    val operations by viewModel.allOperations.collectAsState()
    val historyFilterType by viewModel.historyFilterType.collectAsState()
    val historySearchQuery by viewModel.historySearchQuery.collectAsState()
    val requisitions by viewModel.allRequisitions.collectAsState()
    val catalogItems by viewModel.allCatalogItems.collectAsState()
    val availableCategories by viewModel.availableCategories.collectAsState()
    val syncState by viewModel.syncState.collectAsState()
    val licenseStatus by viewModel.licenseStatus.collectAsState()
    val allFighters by viewModel.allFighters.collectAsState()
    val issuedPaymentKey by viewModel.issuedPaymentKey.collectAsState()
    val workspaceProfileMode by viewModel.workspaceProfileMode.collectAsState()
    val needsProfileSelection by viewModel.needsProfileSelection.collectAsState()
    val showProfilePickerOverlay by viewModel.showProfilePickerOverlay.collectAsState()
    val paymentAwaitingConfirmation by viewModel.paymentAwaitingConfirmation.collectAsState()
    val paymentCreatingInProgress by viewModel.paymentCreatingInProgress.collectAsState()

    // Dialog Control States
    var showIncomeDialog by remember { mutableStateOf(false) }
    var showTransferDialog by remember { mutableStateOf(false) }
    var showReturnDialog by remember { mutableStateOf(false) }
    var showIssueDialog by remember { mutableStateOf(false) }
    var showExpenditureDialog by remember { mutableStateOf(false) }
    var showAddPointDialog by remember { mutableStateOf(false) }
    var editingPoint by remember { mutableStateOf<WarehousePoint?>(null) }
    var showAddCustomItemDialog by remember { mutableStateOf(false) }
    var showUnitKeySyncDialog by remember { mutableStateOf(false) }
    var showPaymentProDialog by remember { mutableStateOf(false) }
    var showDevAuthPrompt by remember { mutableStateOf(false) }
    var showDevAdminDialog by remember { mutableStateOf(false) }
    var showCommandCenter by remember { mutableStateOf(false) }
    val commandCenterStats by viewModel.commandCenter.collectAsState()
    val commandCenterError by viewModel.commandCenterError.collectAsState()
    var excelReportInitialTab by remember { mutableIntStateOf(0) }
    var showExcelReportDialog by remember { mutableStateOf(false) }
    var showUserManualDialog by remember { mutableStateOf(false) }

    // Toast Events from ViewModel with rich in-app tactical popup banner
    var inAppToastMessage by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        viewModel.toastEvent.collectLatest { msg ->
            inAppToastMessage = msg
            delay(5000)
            if (inAppToastMessage == msg) {
                inAppToastMessage = null
            }
        }
    }

    // SPLASH SCREEN DISPLAY
    if (isSplashVisible) {
        SplashScreen(
            onInitializationComplete = { isSplashVisible = false }
        )
        return
    }

    // AUTH SCREEN (if not logged in)
    if (profile?.isLoggedIn != true) {
        AuthScreen(
            currentProfile = profile,
            onCompleteAuth = { newProfile ->
                viewModel.registerOrLoginProfile(newProfile)
            },
            onSendEmailCode = { email -> viewModel.sendEmailCode(email) },
            onVerifyEmailCode = { prof, code -> viewModel.verifyEmailCode(prof, code) }
        )
        return
    }

    // PATH A: STARTER PROFILE PICKER (first launch OR reopened explicitly from Settings -> «Изменить профиль и склады»)
    if (needsProfileSelection || showProfilePickerOverlay) {
        val isReconfigure = showProfilePickerOverlay && !needsProfileSelection
        val hasWorkingData = stockRecords.isNotEmpty() || operations.isNotEmpty() || requisitions.isNotEmpty()
        com.example.ui.screens.ProfileSelectionScreen(
            initialSelection = if (isReconfigure) workspaceProfileMode else com.example.data.model.WorkspaceProfileMode.CIVILIAN,
            onConfirmProfile = { mode ->
                viewModel.selectStarterProfile(mode)
                currentDestination = AppDestination.HOME
            },
            isReconfigureMode = isReconfigure,
            hasExistingData = hasWorkingData,
            onCancel = if (isReconfigure) ({ viewModel.closeProfileSelectionScreen() }) else null,
            onConfirmReconfigure = { mode, applyStarterSet ->
                viewModel.reconfigureWorkspaceProfile(mode, applyStarterSet)
                currentDestination = AppDestination.HOME
            }
        )
        return
    }

    val isProOrDemoActive = (profile?.isProActive == true) ||
                            licenseStatus.isProActive ||
                            ((profile?.demoDaysLeft ?: 0) > 0) ||
                            licenseStatus.isDemoActive

    val defaultItemIds = remember { com.example.data.local.InitialData.getAllStarterItemIds() }

    LaunchedEffect(isProOrDemoActive) {
        viewModel.syncEntitlementWithCloud(isProOrDemoActive)
    }

    val showProRequired: (String) -> Unit = { message ->
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        showPaymentProDialog = true
    }

    val checkProAccess: (String, () -> Unit) -> Unit = { actionName, onGranted ->
        if (isProOrDemoActive) {
            onGranted()
        } else {
            val msg = if (licenseStatus.hasExpiredProLicense) {
                "Срок лицензии PRO истёк. Для $actionName продлите PRO (от 290 ₽)."
            } else {
                "Демо-период (14 дней) истёк. Для $actionName требуется лицензия PRO (от 290 ₽)."
            }
            showProRequired(msg)
        }
    }

    // MAIN SCAFFOLD WITH TACTICAL NAVIGATION BAR
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = TacticalBg,
        bottomBar = {
            val pending = requisitions.count { it.status == com.example.data.model.RequestStatus.PENDING }
            ModernBottomBar(
                tabs = AppDestination.values().map {
                    BottomTab(it.title, it.icon, it.selectedIcon, it.tag, if (it == AppDestination.REQUESTS) pending else 0)
                },
                selectedIndex = currentDestination.ordinal,
                onSelect = { currentDestination = AppDestination.values()[it] }
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            // TACTICAL IN-APP POPUP BANNER ("Всплывающее сообщение о проводке")
            AnimatedVisibility(
                visible = inAppToastMessage != null,
                enter = fadeIn() + slideInVertically(
                    androidx.compose.animation.core.spring(dampingRatio = 0.7f, stiffness = androidx.compose.animation.core.Spring.StiffnessMediumLow)
                ) { -it },
                exit = fadeOut() + slideOutVertically { -it },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .zIndex(300f)
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            ) {
                inAppToastMessage?.let { msg ->
                    // Problems get an amber warning style instead of the success check.
                    val isProblem = listOf("не удалось", "ошибк", "нельзя", "нет связи", "отклон", "истек", "истёк", "недоступ", "неверн")
                        .any { msg.contains(it, ignoreCase = true) }
                    val accent = if (isProblem) com.example.ui.theme.TacticalGoldText else SageGreenBright
                    com.example.ui.components.Card3DSurface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { inAppToastMessage = null },
                        cornerRadius = 20.dp,
                        accentBorder = accent,
                        elevated = true
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (isProblem) {
                                LaunchedEffect(msg) { com.example.util.Haptics.warning(context) }
                                Icon(
                                    imageVector = Icons.Rounded.WarningAmber,
                                    contentDescription = null,
                                    tint = accent,
                                    modifier = Modifier.size(34.dp)
                                )
                            } else {
                                com.example.ui.components.AnimatedCheck(
                                    key = msg,
                                    color = SageGreenBright,
                                    size = 38.dp
                                )
                            }
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (isProblem) "ВНИМАНИЕ" else "ГОТОВО",
                                    color = accent,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    letterSpacing = 0.5.sp
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = msg,
                                    color = TacticalTextPrimary,
                                    fontSize = 12.sp,
                                    lineHeight = 16.sp
                                )
                            }
                            IconButton(
                                onClick = { inAppToastMessage = null },
                                modifier = Modifier.size(24.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Закрыть",
                                    tint = TacticalTextMuted,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            }

            // Fixed-size crossfade with a small directional slide. No SizeTransform:
            // animating the container size is what made screens twitch.
            AnimatedContent(
                targetState = currentDestination,
                transitionSpec = {
                    val dir = if (targetState.ordinal > initialState.ordinal) 1 else -1
                    (fadeIn(tween(220, delayMillis = 60)) + slideInHorizontally(tween(260)) { it / 12 * dir }) togetherWith
                        fadeOut(tween(120)) using null
                },
                modifier = Modifier.fillMaxSize(),
                label = "ScreenTransition"
            ) { targetScreen ->
                when (targetScreen) {
                    AppDestination.HOME -> {
                        MainDashboardScreen(
                            profile = profile,
                            syncState = syncState,
                            points = points,
                            catalogItems = catalogItems,
                            stockRecords = stockRecords,
                            operations = operations,
                            availableCategories = availableCategories,
                            selectedCategory = selectedCategory,
                            searchQuery = dashboardSearchQuery,
                            onSelectCategory = { viewModel.selectCategory(it) },
                            onSearchChange = { viewModel.setInventorySearchQuery(it) },
                            onIncomeClick = { showIncomeDialog = true },
                            onTransferClick = {
                                checkProAccess("перемещения между складами") {
                                    showTransferDialog = true
                                }
                            },
                            onIssueClick = { showIssueDialog = true },
                            onExpenditureClick = {
                                checkProAccess(if (workspaceProfileMode.isMilitary) "списания по Форме № 8" else "списания ТМЦ (МБ-8)") {
                                    showExpenditureDialog = true
                                }
                            },
                            onAddPointClick = {
                                checkProAccess("добавления нового склада") {
                                    showAddPointDialog = true
                                }
                            },
                            onEditPointClick = { editingPoint = it },
                            onAddCustomItemClick = {
                                when (val d = FreeTierPolicy.checkCustomItemAdd(isProOrDemoActive, catalogItems, defaultItemIds)) {
                                    is FreeTierDecision.Allowed -> showAddCustomItemDialog = true
                                    is FreeTierDecision.RequirePro -> showProRequired(d.reason)
                                }
                            },
                            onAdjustStock = { pointId, pointName, itemId, itemName, unit, newQty, comment ->
                                when (val d = FreeTierPolicy.checkStockAdjust(isProOrDemoActive, points, stockRecords, pointId, itemId, newQty)) {
                                    is FreeTierDecision.Allowed -> viewModel.adjustPointStock(pointId, pointName, itemId, itemName, unit, newQty, comment)
                                    is FreeTierDecision.RequirePro -> showProRequired(d.reason)
                                }
                            },
                            onSyncClick = {
                                checkProAccess("облачной синхронизации") {
                                    viewModel.simulateCloudSync()
                                }
                            },
                            onSecondPhoneClick = {
                                checkProAccess("подключения второго телефона") {
                                    showUnitKeySyncDialog = true
                                }
                            },
                            onExportClick = {
                                checkProAccess("выгрузки отчетов в Excel") {
                                    excelReportInitialTab = 0
                                    showExcelReportDialog = true
                                }
                            },
                            onBannerClick = { showPaymentProDialog = true },
                            onProfileClick = { currentDestination = AppDestination.MORE },
                            onHelpClick = { showUserManualDialog = true },
                            isDarkTheme = isDarkTheme,
                            onToggleTheme = { viewModel.toggleTheme() },
                            profileMode = workspaceProfileMode,
                            onReorderPoints = { viewModel.reorderWarehousePoints(it) },
                            onDeletePoint = { viewModel.deleteWarehousePoint(it) },
                            onReturnClick = { showReturnDialog = true },
                            pendingRequisitionsCount = requisitions.count { it.status == com.example.data.model.RequestStatus.PENDING },
                            licenseStatus = licenseStatus
                        )
                    }

                    AppDestination.HISTORY -> {
                        HistoryScreen(
                            operations = operations,
                            filterType = historyFilterType,
                            searchQuery = historySearchQuery,
                            catalogItems = catalogItems,
                            availableCategories = availableCategories,
                            onFilterChange = { viewModel.setHistoryFilterType(it) },
                            onSearchChange = { viewModel.setHistorySearchQuery(it) },
                            parseItems = { viewModel.parseOperationItems(it) },
                            profileMode = workspaceProfileMode
                        )
                    }

                    AppDestination.REQUESTS -> {
                        RequestsScreen(
                            profile = profile,
                            points = points,
                            catalogItems = catalogItems,
                            stockRecords = stockRecords,
                            requisitions = requisitions,
                            onCreateRequisition = { pName, applicant, items, comment ->
                                checkProAccess("работы с заявками") {
                                    viewModel.createRequisition(pName, applicant, items, comment)
                                }
                            },
                            onUpdateStatus = { req, nextStatus ->
                                checkProAccess("работы с заявками") {
                                    viewModel.updateRequisitionStatus(req, nextStatus)
                                }
                            },
                            onDeleteRequisition = { viewModel.deleteRequisition(it) },
                            parseItems = { viewModel.parseRequisitionItems(it) },
                            onIssueRequisition = { req ->
                                checkProAccess("выдачи по заявке") {
                                    viewModel.issueRequisition(req)
                                }
                            },
                            profileMode = workspaceProfileMode
                        )
                    }

                    AppDestination.CATALOG -> {
                        InventoryCatalogScreen(
                            items = catalogItems,
                            availableCategories = availableCategories,
                            stockRecords = stockRecords,
                            profileMode = workspaceProfileMode,
                            onAddNewItemClick = {
                                when (val d = FreeTierPolicy.checkCustomItemAdd(isProOrDemoActive, catalogItems, defaultItemIds)) {
                                    is FreeTierDecision.Allowed -> showAddCustomItemDialog = true
                                    is FreeTierDecision.RequirePro -> showProRequired(d.reason)
                                }
                            },
                            onUpdateItem = { viewModel.updateCatalogItem(it) },
                            onDeleteItem = { id, name -> viewModel.deleteCatalogItem(id, name) }
                        )
                    }

                    AppDestination.MORE -> {
                        MoreSettingsScreen(
                            profile = profile,
                            availableCategories = availableCategories,
                            syncState = syncState,
                            backupFileName = viewModel.backupSuggestedName(),
                            lastAutoBackupAt = viewModel.lastAutoBackupAt(),
                            onSaveBackup = { viewModel.saveBackupTo(it) },
                            onRestoreBackup = { viewModel.restoreBackupFrom(it) },
                            lastCloudBackupAt = viewModel.lastCloudBackupAt(),
                            onSaveCloudBackup = {
                                checkProAccess("облачной резервной копии") {
                                    viewModel.saveBackupToCloud()
                                }
                            },
                            onRestoreCloudBackup = {
                                checkProAccess("восстановления копии из облака") {
                                    viewModel.restoreBackupFromCloud()
                                }
                            },
                            onDeleteCategory = { viewModel.deleteCategory(it) },
                            onAddCategory = { viewModel.addCategory(it) },
                            onResetCategories = { viewModel.resetCategoriesToDefault() },
                            onSyncClick = {
                                checkProAccess("облачной синхронизации") {
                                    viewModel.simulateCloudSync()
                                }
                            },
                            onOpenConnectCodeDialog = {
                                checkProAccess("подключения второго телефона") {
                                    showUnitKeySyncDialog = true
                                }
                            },
                            onOpenPaymentPro = { showPaymentProDialog = true },
                            onExportFullConsolidatedClick = {
                                checkProAccess("выгрузки сводной ведомости") {
                                    excelReportInitialTab = 0
                                    showExcelReportDialog = true
                                }
                            },
                            onExportPointSummaryClick = {
                                checkProAccess("выгрузки ведомости остатков") {
                                    excelReportInitialTab = 1.coerceAtMost(points.size)
                                    showExcelReportDialog = true
                                }
                            },
                            onExportForm8Click = {
                                checkProAccess(if (workspaceProfileMode.isMilitary) "выгрузки Формы № 8" else "выгрузки накладной М-11") {
                                    excelReportInitialTab = points.size + 1
                                    showExcelReportDialog = true
                                }
                            },
                            onExportForm18Click = {
                                checkProAccess(if (workspaceProfileMode.isMilitary) "выгрузки Формы № 18" else "выгрузки ведомости МБ-7") {
                                    excelReportInitialTab = points.size + 2
                                    showExcelReportDialog = true
                                }
                            },
                            onLogoutClick = {
                                val current = profile ?: com.example.data.model.UserProfile()
                                // Logging out / changing the profile must not revoke a paid license
                                // or replace the stable fighter identity used for server restore.
                                viewModel.updateProfile(current.copy(isLoggedIn = false))
                            },
                            onUpdateProfile = { updated ->
                                viewModel.updateProfile(updated)
                            },
                            onRestoreLicenseFromCloud = {
                                viewModel.restoreLicenseFromCloud()
                            },
                            onResetDataClick = { viewModel.clearAllData() },
                            onOpenManualClick = { showUserManualDialog = true },
                            onOpenDeveloperBackdoor = { showDevAuthPrompt = true },
                            isDarkTheme = isDarkTheme,
                            onToggleTheme = { viewModel.toggleTheme() },
                            workspaceProfileMode = workspaceProfileMode,
                            onSwitchProfileMode = { viewModel.switchWorkspaceProfileMode(it) },
                            onImportTemplateCatalog = { viewModel.importTemplateCatalog(it) },
                            onOpenProfileSelection = { viewModel.openProfileSelectionScreen() },
                            onExportWriteOffActClick = {
                                checkProAccess(if (workspaceProfileMode.isMilitary) "выгрузки Акта списания" else "выгрузки Акта МБ-8") {
                                    excelReportInitialTab = points.size + 3
                                    showExcelReportDialog = true
                                }
                            },
                            licenseStatus = licenseStatus
                        )
                    }
                }
            }
        }
    }

    // MODAL DIALOGS
    if (showIncomeDialog) {
        IncomeOperationDialog(
            profile = profile,
            points = points,
            catalogItems = catalogItems,
            stockRecords = stockRecords,
            initialPointId = selectedPointId,
            profileMode = workspaceProfileMode,
            onDismiss = { showIncomeDialog = false },
            onConfirm = { toPointId, toPointName, supplier, items, comment ->
                when (val d = FreeTierPolicy.checkIncome(isProOrDemoActive, points, stockRecords, toPointId, items.map { it.itemId })) {
                    is FreeTierDecision.Allowed -> viewModel.recordIncome(toPointId, toPointName, supplier, items, comment)
                    is FreeTierDecision.RequirePro -> showProRequired(d.reason)
                }
            }
        )
    }

    if (showReturnDialog) {
        ReturnOperationDialog(
            points = points,
            catalogItems = catalogItems,
            stockRecords = stockRecords,
            operations = operations,
            initialPointId = selectedPointId,
            profileMode = workspaceProfileMode,
            onDismiss = { showReturnDialog = false },
            onConfirm = { toPointId, toPointName, returnedBy, items, comment ->
                when (val d = FreeTierPolicy.checkIncome(isProOrDemoActive, points, stockRecords, toPointId, items.map { it.itemId })) {
                    is FreeTierDecision.Allowed -> viewModel.recordReturn(toPointId, toPointName, returnedBy, items, comment)
                    is FreeTierDecision.RequirePro -> showProRequired(d.reason)
                }
            }
        )
    }

    if (showTransferDialog) {
        TransferOperationDialog(
            points = points,
            catalogItems = catalogItems,
            stockRecords = stockRecords,
            initialPointId = selectedPointId,
            profileMode = workspaceProfileMode,
            onDismiss = { showTransferDialog = false },
            onConfirm = { fromPointId, fromPointName, toPointId, toPointName, items, comment ->
                viewModel.recordTransfer(fromPointId, fromPointName, toPointId, toPointName, items, comment)
            }
        )
    }

    if (showIssueDialog) {
        IssueOperationDialog(
            points = points,
            catalogItems = catalogItems,
            stockRecords = stockRecords,
            initialPointId = selectedPointId,
            personOnlyMode = !isProOrDemoActive,
            profileMode = workspaceProfileMode,
            onDismiss = { showIssueDialog = false },
            onConfirm = { fromPointId, fromPointName, toPointId, toPointName, items, comment ->
                when (val d = FreeTierPolicy.checkIssue(isProOrDemoActive, points, fromPointId, toPointId)) {
                    is FreeTierDecision.Allowed -> viewModel.recordIssue(fromPointId, fromPointName, toPointId, toPointName, items, comment)
                    is FreeTierDecision.RequirePro -> showProRequired(d.reason)
                }
            }
        )
    }

    if (showExpenditureDialog) {
        ExpenditureOperationDialog(
            profile = profile,
            points = points,
            catalogItems = catalogItems,
            stockRecords = stockRecords,
            initialPointId = selectedPointId,
            profileMode = workspaceProfileMode,
            onDismiss = { showExpenditureDialog = false },
            onConfirm = { fromPointId, pointName, docNumber, responsiblePerson, items, comment ->
                viewModel.recordExpenditure(fromPointId, pointName, docNumber, responsiblePerson, items, comment)
            }
        )
    }

    if (showAddPointDialog) {
        AddPointDialog(
            profileMode = workspaceProfileMode,
            onDismiss = { showAddPointDialog = false },
            onConfirm = { name, desc ->
                viewModel.addWarehousePoint(name, desc)
            }
        )
    }

    editingPoint?.let { pt ->
        EditPointDialog(
            point = pt,
            profileMode = workspaceProfileMode,
            onDismiss = { editingPoint = null },
            onSave = { updated ->
                viewModel.updateWarehousePoint(updated)
            },
            onDelete = { ptId ->
                viewModel.deleteWarehousePoint(ptId)
            }
        )
    }

    if (showAddCustomItemDialog) {
        AddCustomItemDialog(
            availableCategories = availableCategories,
            onDismiss = { showAddCustomItemDialog = false },
            onConfirm = { name, service, subType, unit ->
                when (val d = FreeTierPolicy.checkCustomItemAdd(isProOrDemoActive, catalogItems, defaultItemIds)) {
                    is FreeTierDecision.Allowed -> viewModel.addCustomItem(name, service, subType, unit)
                    is FreeTierDecision.RequirePro -> showProRequired(d.reason)
                }
            }
        )
    }

    if (showUnitKeySyncDialog) {
        UnitKeySyncDialog(
            profile = profile,
            onRegenerateKey = { viewModel.regenerateUnitKey() },
            onUpdateUnitKey = { newKey -> viewModel.updateUnitKey(newKey) },
            onForceSync = { viewModel.simulateCloudSync() },
            onMakeReference = { viewModel.makeThisPhoneReference() },
            onLoadFromCloud = { viewModel.loadEverythingFromCloud() },
            isSyncPaused = syncState.isPaused,
            onPauseSync = { viewModel.pauseSync() },
            onResumeSync = { viewModel.resumeSync() },
            onDeleteCloudData = { viewModel.deleteCloudDataAndPauseSync() },
            onDismiss = { showUnitKeySyncDialog = false },
            profileMode = workspaceProfileMode,
            onEnableCloudSync = {
                viewModel.updateUnitKey(com.example.data.sync.SyncIdentityGenerator.newUnitKey())
            }
        )
    }

    com.example.ui.components.TrialReminderDialog(
        licenseStatus = licenseStatus,
        isProActive = profile?.isProActive == true,
        onOpenPayment = { showPaymentProDialog = true }
    )

    if (showPaymentProDialog) {
        PersonalLicenseDialog(
            profile = profile,
            licenseStatus = licenseStatus,
            yooKassaConfig = viewModel.yooKassaService.getConfig(),
            issuedPaymentKey = issuedPaymentKey,
            paymentAwaitingConfirmation = paymentAwaitingConfirmation,
            paymentCreatingInProgress = paymentCreatingInProgress,
            onResetPendingPayment = { viewModel.resetPendingPaymentSelection() },
            onPayYooKassaClick = { viewModel.startYooKassaPayment() },
            onPayYooKassaPlanClick = { planDays -> viewModel.startYooKassaPayment(planDays) },
            onPayYooKassaWithEmailClick = { planDays, customEmail -> viewModel.startYooKassaPayment(planDays, customEmail) },
            onActivateLicenseKey = { key -> viewModel.activateLicenseKey(key) },
            onTestPaymentConfirm = { viewModel.confirmPaymentAndActivateLicense() },
            onRestoreSavedLicense = { viewModel.restoreSavedLicenseOnDevice() },
            onRestoreFromCloud = { email, callsign -> viewModel.restoreLicenseFromCloud(email, callsign) },
            onSaveYooKassaSettings = { shopId, secretKey, isTest, price ->
                viewModel.saveYooKassaSettings(shopId, secretKey, isTest, price)
            },
            onResendEmailKey = { email ->
                viewModel.resendLicenseKeyToEmail(email)
            },
            onResetLicense = {
                viewModel.resetLicense()
            },
            onDismiss = {
                showPaymentProDialog = false
                viewModel.clearIssuedPaymentKey()
            },
            profileMode = workspaceProfileMode
        )
    }

    if (showDevAuthPrompt) {
        DeveloperAccessPromptDialog(
            onAuthenticate = { secret -> viewModel.authenticateDeveloper(secret) },
            onSuccessAuth = {
                showDevAuthPrompt = false
                showCommandCenter = true
            },
            onDismiss = { showDevAuthPrompt = false }
        )
    }

    if (showCommandCenter) {
        CommandCenterDialog(
            stats = commandCenterStats,
            errorMessage = commandCenterError,
            onRefresh = { viewModel.refreshCommandCenter() },
            onOpenRegistry = {
                showCommandCenter = false
                showDevAdminDialog = true
            },
            onDismiss = { showCommandCenter = false }
        )
    }

    if (showDevAdminDialog) {
        val syncDeviceId = context
            .getSharedPreferences("kapterka_sync_prefs", android.content.Context.MODE_PRIVATE)
            .getString("device_uuid", "")
            .orEmpty()
        val lastSyncText = if (syncState.lastSyncTime > 0L) {
            java.text.SimpleDateFormat("dd.MM.yyyy HH:mm:ss", java.util.Locale.getDefault())
                .format(java.util.Date(syncState.lastSyncTime))
        } else {
            "ещё не было"
        }
        val licenseStateText = when {
            licenseStatus.isProActive -> "PRO • ${licenseStatus.daysRemaining} дн."
            licenseStatus.isDemoActive -> "ДЕМО • ${licenseStatus.demoDaysLeft} дн."
            else -> "Не активна"
        }

        DeveloperAdminDialog(
            fightersList = allFighters,
            diagnostics = DeveloperDiagnosticsSnapshot(
                appVersion = BuildConfig.VERSION_NAME,
                versionCode = BuildConfig.VERSION_CODE,
                applicationId = BuildConfig.APPLICATION_ID,
                databaseVersion = 3,
                androidVersion = "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
                deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
                fighterId = licenseStatus.fighterId,
                syncDeviceId = syncDeviceId,
                callsign = profile?.callsign.orEmpty(),
                unitName = profile?.unitName.orEmpty(),
                unitKey = profile?.unitKey.orEmpty(),
                isLoggedIn = profile?.isLoggedIn == true,
                licenseState = licenseStateText,
                licenseExpires = licenseStatus.expiresAtDateFormatted,
                syncState = syncState.syncMessage,
                isOnline = syncState.isOnline,
                connectedDevices = syncState.connectedDevicesCount,
                lastSync = lastSyncText,
                pointsCount = points.size,
                catalogItemsCount = catalogItems.size,
                stockRecordsCount = stockRecords.size,
                operationsCount = operations.size,
                requisitionsCount = requisitions.size
            ),
            onDeleteFighter = { viewModel.deleteFighterFromRegistry(it) },
            onGrantLicense = { id, days -> viewModel.grantLicenseFromDevMenu(id, days) },
            onRefreshList = { viewModel.refreshFightersRegistry() },
            onForceSync = { viewModel.simulateCloudSync() },
            onDismiss = { showDevAdminDialog = false }
        )
    }

    if (showExcelReportDialog) {
        ExcelReportPreviewDialog(
            operations = operations,
            stockRecords = stockRecords,
            points = points,
            catalogItems = catalogItems,
            requisitions = requisitions,
            unitName = profile?.unitName?.ifBlank { if (workspaceProfileMode.isMilitary) "1-е Подразделение" else "Основной склад" } ?: "Основной склад",
            initialFormIndex = excelReportInitialTab,
            parseItems = { viewModel.parseOperationItems(it) },
            profileMode = workspaceProfileMode,
            responsiblePerson = profile?.callsign.orEmpty(),
            onDismiss = { showExcelReportDialog = false }
        )
    }

    if (showUserManualDialog) {
        UserManualDialog(
            onDismiss = { showUserManualDialog = false },
            profileMode = workspaceProfileMode
        )
    }
}
