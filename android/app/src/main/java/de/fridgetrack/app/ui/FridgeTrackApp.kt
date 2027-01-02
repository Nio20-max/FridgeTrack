package de.fridgetrack.app.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Kitchen
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RestaurantMenu
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import de.fridgetrack.app.R
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import de.fridgetrack.app.BuildConfig
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import de.fridgetrack.app.data.FridgeApiClient
import de.fridgetrack.app.data.FridgeRepository
import de.fridgetrack.app.data.describeConnectionError
import de.fridgetrack.app.model.ConnectionMode
import de.fridgetrack.app.model.ThemeMode
import de.fridgetrack.app.ui.screens.AusgabenScreen
import de.fridgetrack.app.ui.screens.EinkaufScreen
import de.fridgetrack.app.ui.screens.EssensplanScreen
import de.fridgetrack.app.ui.screens.KuehlschrankScreen
import de.fridgetrack.app.ui.screens.LoginScreen
import de.fridgetrack.app.ui.screens.RezepteScreen
import de.fridgetrack.app.ui.screens.ScannenScreen
import de.fridgetrack.app.ui.theme.FridgeColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File

/** Compares dotted numeric version names (e.g. 2.5.1 > 2.5.0) for diagnostic messages. */
private fun isNewerVersionName(candidate: String, current: String): Boolean {
    fun parts(v: String) = Regex("\\d+").findAll(v).map { it.value.toIntOrNull() ?: 0 }.toList()
    val a = parts(candidate)
    val b = parts(current)
    if (a.isEmpty() || b.isEmpty()) return false
    for (i in 0 until maxOf(a.size, b.size)) {
        val x = a.getOrElse(i) { 0 }
        val y = b.getOrElse(i) { 0 }
        if (x != y) return x > y
    }
    return false
}

enum class FridgeTab(
    val route: String,
    val label: String,
    val icon: ImageVector
) {
    KUEHLSCHRANK("kuehlschrank", "Kühlschrank", Icons.Default.Kitchen),
    PLAN("plan", "Plan", Icons.Default.CalendarMonth),
    REZEPTE("rezepte", "Rezepte", Icons.Default.RestaurantMenu),
    EINKAUF("einkauf", "Einkauf", Icons.Default.ShoppingCart),
    AUSGABEN("ausgaben", "Ausgaben", Icons.Default.ReceiptLong)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FridgeTrackApp(
    repository: FridgeRepository? = null,
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    onThemeModeChange: (ThemeMode) -> Unit = {}
) {
    val appContext = LocalContext.current.applicationContext
    val repo = repository ?: remember(appContext) { FridgeRepository(appContext) }
    val state by repo.uiState.collectAsStateWithLifecycle()
    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route ?: FridgeTab.KUEHLSCHRANK.route
    val snackbarHostState = remember { androidx.compose.material3.SnackbarHostState() }
    var showSettingsDialog by remember { mutableStateOf(false) }
    var onboardingDismissed by remember { mutableStateOf(false) }
    val apiClient = remember { FridgeApiClient() }
    val needsLogin = state.authRequired &&
        (state.settings.apiToken.isBlank() || state.sessionExpired)

    LaunchedEffect(state.statusMessage) {
        val msg = state.statusMessage
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            repo.clearStatusMessage()
        }
    }

    LaunchedEffect(state.settings.allowLanCleartext) {
        apiClient.setAllowLanCleartext(state.settings.allowLanCleartext)
    }
    apiClient.setAllowLanCleartext(state.settings.allowLanCleartext)

    if (needsLogin) {
        LoginScreen(
            settings = state.settings,
            loginEndpoint = state.loginEndpoint,
            apiClient = apiClient,
            onLoginSuccess = { token -> repo.setSessionToken(token) },
            onOpenServerSettings = { showSettingsDialog = true }
        )
    } else {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "FridgeTrack",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                },
                actions = {
                    when (state.connectionMode) {
                        ConnectionMode.CHECKING -> {
                            AssistChip(
                                onClick = { showSettingsDialog = true },
                                label = {
                                    Text(
                                        text = "Verbinde…",
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                },
                                leadingIcon = {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(14.dp),
                                        strokeWidth = 2.dp,
                                        color = FridgeColors.TealFresh
                                    )
                                },
                                colors = AssistChipDefaults.assistChipColors(
                                    containerColor = FridgeColors.TealFreshContainer,
                                    labelColor = FridgeColors.TealFreshOnContainer
                                )
                            )
                        }
                        ConnectionMode.OFFLINE -> {
                            val serverConfigured = state.settings.serverConfigured
                            AssistChip(
                                onClick = {
                                    if (serverConfigured) repo.refreshConnection()
                                    else showSettingsDialog = true
                                },
                                label = {
                                    Text(
                                        text = if (serverConfigured) "Server nicht erreichbar" else "Offline – Server einrichten",
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = if (serverConfigured) Icons.Default.Refresh else Icons.Default.CloudOff,
                                        contentDescription = if (serverConfigured) "Erneut verbinden" else null,
                                        modifier = Modifier.size(14.dp)
                                    )
                                },
                                colors = AssistChipDefaults.assistChipColors(
                                    containerColor = FridgeColors.AmberSoonContainer,
                                    labelColor = FridgeColors.AmberSoonOnContainer,
                                    leadingIconContentColor = FridgeColors.AmberSoonOnContainer
                                )
                            )
                        }
                        ConnectionMode.LIVE -> Unit
                    }
                    IconButton(onClick = { showSettingsDialog = true }) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = "Server-Einstellungen"
                        )
                    }
                    if (state.authRequired || state.settings.apiToken.isNotBlank()) {
                        IconButton(onClick = { repo.logout() }) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.Logout,
                                contentDescription = "Abmelden"
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        floatingActionButton = {
            if (currentRoute != "scannen") {
                FloatingActionButton(
                    onClick = {
                        navController.navigate("scannen") { launchSingleTop = true }
                    },
                    containerColor = FridgeColors.TealFresh,
                    contentColor = FridgeColors.onAccent,
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(20.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.QrCodeScanner,
                        contentDescription = "Scannen"
                    )
                }
            }
        },
        bottomBar = {
            NavigationBar(
                containerColor = MaterialTheme.colorScheme.surface,
                tonalElevation = 0.dp
            ) {
                FridgeTab.entries.forEach { tab ->
                    val selected = currentRoute == tab.route
                    NavigationBarItem(
                        selected = selected,
                        onClick = {
                            navController.navigate(tab.route) {
                                popUpTo(navController.graph.findStartDestination().id) {
                                    saveState = true
                                }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                        label = { Text(tab.label, maxLines = 1, style = MaterialTheme.typography.labelSmall) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = FridgeColors.TealFreshOnContainer,
                            selectedTextColor = FridgeColors.TealFresh,
                            indicatorColor = FridgeColors.TealFreshContainer,
                            unselectedIconColor = FridgeColors.InkMuted,
                            unselectedTextColor = FridgeColors.InkMuted
                        )
                    )
                }
            }
        }
    ) { innerPadding ->
        Column(modifier = Modifier.padding(innerPadding).fillMaxSize()) {
            if (state.pendingOfflineOps > 0) {
                Surface(color = FridgeColors.AmberSoonContainer, modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(
                                R.string.offline_pending_ops,
                                state.pendingOfflineOps
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = FridgeColors.AmberSoonOnContainer,
                            modifier = Modifier.weight(1f)
                        )
                        if (state.connectionMode == ConnectionMode.OFFLINE && state.settings.serverConfigured) {
                            TextButton(onClick = { repo.refreshConnection() }) {
                                Text("Erneut synchronisieren", color = FridgeColors.AmberSoonOnContainer)
                            }
                        }
                    }
                }
            }
            val banner = state.backgroundBanner
            if (!banner.isNullOrBlank()) {
                androidx.compose.material3.LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = FridgeColors.TealFresh
                )
                Surface(color = FridgeColors.TealFreshContainer, modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = banner,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = FridgeColors.TealFreshOnContainer,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { repo.clearBackgroundBanner() }) {
                            Text("Ausblenden", color = FridgeColors.TealFreshOnContainer)
                        }
                    }
                }
            }
            Box(modifier = Modifier.fillMaxSize()) {
            NavHost(
                navController = navController,
                startDestination = FridgeTab.KUEHLSCHRANK.route,
                modifier = Modifier.fillMaxSize()
            ) {
                composable(FridgeTab.KUEHLSCHRANK.route) {
                    KuehlschrankScreen(
                        inventory = state.inventory,
                        onAdjustQuantity = repo::adjustInventoryQuantity,
                        onAddItem = repo::addInventoryItem,
                        onRenameItem = { id, name -> repo.renameItem(id, name) },
                        onUpdateItem = { id, name, expiryDate, isFavorite, minQuantity ->
                            repo.updateItem(
                                id = id,
                                name = name,
                                expiryDate = expiryDate,
                                isFavorite = isFavorite,
                                minQuantity = minQuantity
                            )
                        },
                        onToggleFavorite = repo::toggleFavorite
                    )
                }
                composable(FridgeTab.PLAN.route) {
                    EssensplanScreen(
                        mealPlan = state.mealPlan,
                        recipes = state.recipes,
                        onAddEntry = repo::addMealPlanEntry,
                        onDeleteEntry = repo::deleteMealPlanEntry,
                        onCreateWeeklyShopping = repo::createWeeklyShoppingList
                    )
                }
                composable(FridgeTab.REZEPTE.route) {
                    RezepteScreen(
                        recipes = state.recipes,
                        onCreateRecipe = repo::createRecipe,
                        onUpdateRecipe = repo::updateRecipe,
                        onDeleteRecipe = repo::deleteRecipe,
                        onImportRecipe = repo::importRecipe,
                        onImportBackground = repo::submitBackgroundRecipeImport,
                        onImportRecipeFromText = repo::importRecipeFromText,
                        onAddMissingToShoppingList = repo::addMissingRecipeIngredients,
                        onMarkCooked = repo::markRecipeCooked
                    )
                }
                composable(FridgeTab.EINKAUF.route) {
                    EinkaufScreen(
                        shoppingList = state.shoppingList,
                        onToggleItem = repo::toggleShoppingItem,
                        onAdjustQuantity = repo::adjustShoppingQuantity,
                        onAddItem = { name -> repo.addShoppingItem(name) },
                        onRemoveItem = repo::removeShoppingItem,
                        onCompleteTrip = repo::completeShoppingTrip
                    )
                }
                composable(FridgeTab.AUSGABEN.route) {
                    AusgabenScreen(
                        monthlySpendEur = state.monthlySpendEur,
                        averageReceiptEur = state.averageReceiptEur,
                        categoryBreakdown = state.categoryBreakdown,
                        receipts = state.receipts,
                        onImportReceiptText = repo::importReceiptFromText
                    )
                }
                composable("scannen") {
                    ScannenScreen(
                        scanMode = state.scanMode,
                        scanHistory = state.scanHistory,
                        inventory = state.inventory,
                        onScanModeChange = repo::setScanMode,
                        onCodeScanned = repo::handleScannedCode,
                        onRenameItem = { id, name -> repo.renameItem(id, name) }
                    )
                }
            }
            }
        }
    }

    if (showSettingsDialog) {
        SettingsDialog(
            repository = repo,
            currentSettings = state.settings,
            connectionMode = state.connectionMode,
            themeMode = themeMode,
            onThemeModeChange = onThemeModeChange,
            onDismiss = { showSettingsDialog = false },
            onSave = repo::updateSettings
        )
    }

    val showOnboarding = !state.settings.serverConfigured &&
        state.connectionMode == ConnectionMode.OFFLINE &&
        currentRoute == FridgeTab.KUEHLSCHRANK.route &&
        !onboardingDismissed &&
        !showSettingsDialog

    if (showOnboarding) {
        AlertDialog(
            onDismissRequest = { onboardingDismissed = true },
            icon = {
                Icon(
                    imageVector = Icons.Default.Dns,
                    contentDescription = null,
                    tint = FridgeColors.TealFresh
                )
            },
            title = {
                Text(
                    text = stringResource(R.string.onboarding_server_title),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = stringResource(R.string.onboarding_server_setup_prompt),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.onboarding_server_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = stringResource(R.string.onboarding_server_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = FridgeColors.TealFresh
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onboardingDismissed = true
                        showSettingsDialog = true
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = FridgeColors.TealFresh,
                        contentColor = FridgeColors.onAccent
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.onboarding_server_action))
                }
            },
            dismissButton = {
                TextButton(onClick = { onboardingDismissed = true }) {
                    Text(stringResource(R.string.onboarding_server_later_warning))
                }
            }
        )
    }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsDialog(
    repository: FridgeRepository,
    currentSettings: de.fridgetrack.app.model.AppSettings,
    connectionMode: ConnectionMode,
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit,
    onDismiss: () -> Unit,
    onSave: (de.fridgetrack.app.model.AppSettings) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val apiClient = remember(currentSettings.allowLanCleartext) {
        FridgeApiClient(currentSettings.allowLanCleartext)
    }

    var updateStatus by remember { mutableStateOf<String?>(null) }
    var availableRelease by remember { mutableStateOf<FridgeApiClient.AppRelease?>(null) }
    var updateProgress by remember { mutableStateOf<Int?>(null) }
    var isDownloading by remember { mutableStateOf(false) }

    fun checkForUpdates() {
        updateStatus = "Suche nach Updates…"
        availableRelease = null
        scope.launch {
            val backend = apiClient.checkLatestApp(currentSettings.serverUrl, currentSettings.apiToken)
            val backendError = backend.exceptionOrNull()
            val result = if (backend.isSuccess) {
                backend
            } else {
                apiClient.checkLatestAppFromGitHub()
            }
            val source = if (backendError == null) "Backend" else "GitHub (direkt)"
            result.onSuccess { release ->
                availableRelease = release
                val prefix = "[$source] "
                updateStatus = when {
                    release.sha256.isBlank() ->
                        "${prefix}Kein SHA-256-Prüfwert im Release vorhanden – Installation aus Sicherheitsgründen deaktiviert. Bitte Release mit Asset-Digest veröffentlichen."
                    release.versionCode > BuildConfig.VERSION_CODE ->
                        "${prefix}Update verfügbar: v${release.versionName.ifBlank { release.versionCode.toString() }}"
                    isNewerVersionName(release.versionName, BuildConfig.VERSION_NAME) ->
                        "${prefix}App ist aktuell (Build ${BuildConfig.VERSION_CODE}), aber v${release.versionName} hat eine höhere Versionsnummer – versionCode wurde vergessen zu erhöhen."
                    else ->
                        "${prefix}App ist aktuell"
                }
            }.onFailure { err ->
                val detail = describeConnectionError(err)
                val isRateLimit = "403" in detail || "429" in detail ||
                    "rate limit" in detail.lowercase()
                val reason = if (isRateLimit) {
                    "GitHub-Rate-Limit erreicht (HTTP 403/429) – bitte später erneut versuchen"
                } else {
                    detail
                }
                val origin = if (backendError == null) "Backend" else "Backend + GitHub (direkt)"
                updateStatus = "Update-Prüfung fehlgeschlagen ($origin): $reason"
            }
        }
    }

    fun downloadAndInstall(release: FridgeApiClient.AppRelease) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            updateStatus = "Bitte erlaube „Installation unbekannter Apps“ für FridgeTrack in den Android-Einstellungen und versuche es erneut."
            val settingsIntent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(settingsIntent) }
                .onFailure { err -> updateStatus = "Einstellungen konnten nicht geöffnet werden: ${err.message}" }
            return
        }
        val apkUrl = apiClient.resolveApkUrl(currentSettings.serverUrl, release.apkUrl)
        if (apkUrl.isBlank()) {
            updateStatus = "Keine sichere HTTPS-APK-URL für das Update vorhanden"
            return
        }
        if (release.sha256.isBlank()) {
            updateStatus = "Kein SHA-256-Prüfwert im Release vorhanden – Installation abgebrochen. Bitte Release mit Asset-Digest veröffentlichen."
            return
        }
        if (isDownloading) return
        isDownloading = true
        val destFile = File(context.cacheDir, "updates/FridgeTrack.apk")
        updateStatus = "Lade Update herunter…"
        updateProgress = 0
        scope.launch {
            apiClient.downloadApk(apkUrl, destFile, release.sha256) { pct -> updateProgress = pct }
                .onSuccess { file ->
                    updateProgress = null
                    isDownloading = false
                    // Refuse APKs signed with a different certificate (e.g. F-Droid builds):
                    // Android would reject the install as INSTALL_FAILED_UPDATE_INCOMPATIBLE.
                    if (!FridgeApiClient.verifyApkSigningCertificate(context, file)) {
                        runCatching { file.delete() }
                        updateStatus = "Signatur stimmt nicht mit der installierten App überein – ggf. aus F-Droid installiert"
                        return@onSuccess
                    }
                    updateStatus = "Installation wird gestartet…"
                    val uri = FileProvider.getUriForFile(
                        context,
                        "${context.packageName}.fileprovider",
                        file
                    )
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    runCatching { context.startActivity(intent) }
                        .onFailure { err -> updateStatus = "Installation konnte nicht gestartet werden: ${err.message}" }
                }
                .onFailure { err ->
                    updateProgress = null
                    isDownloading = false
                    updateStatus = "Download fehlgeschlagen: ${describeConnectionError(err)}"
                }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Einstellungen",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(
                modifier = androidx.compose.ui.Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = when (connectionMode) {
                            ConnectionMode.LIVE -> "Status: Mit Backend verbunden"
                            ConnectionMode.CHECKING -> "Status: Verbindung wird geprüft…"
                            ConnectionMode.OFFLINE -> if (currentSettings.serverConfigured) {
                                "Status: Server nicht erreichbar"
                            } else {
                                "Status: Offline – Server einrichten"
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    if (connectionMode == ConnectionMode.OFFLINE) {
                        TextButton(onClick = { repository.refreshConnection() }) {
                            Text("Erneut verbinden", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
                ServerSettingsFields(
                    repository = repository,
                    currentSettings = currentSettings,
                    onSave = onSave
                )

                HorizontalDivider(color = FridgeColors.CardBorder)
                Text(
                    text = "Erscheinungsbild",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(6.dp)
                ) {
                    ThemeMode.entries.forEach { mode ->
                        androidx.compose.material3.FilterChip(
                            selected = themeMode == mode,
                            onClick = { onThemeModeChange(mode) },
                            label = { Text(mode.label, style = MaterialTheme.typography.labelSmall) },
                            modifier = Modifier.weight(1f),
                            colors = androidx.compose.material3.FilterChipDefaults.filterChipColors(
                                selectedContainerColor = FridgeColors.TealFreshContainer,
                                selectedLabelColor = FridgeColors.TealFreshOnContainer
                            )
                        )
                    }
                }

                HorizontalDivider(color = FridgeColors.CardBorder)
                Text(
                    text = "App-Version: v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE})",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold
                )
                TextButton(
                    onClick = { checkForUpdates() },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Nach Updates suchen")
                }
                val status = updateStatus
                if (status != null) {
                    Text(
                        text = if (updateProgress != null) "$status ($updateProgress%)" else status,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                val release = availableRelease
                if (release != null && release.versionCode > BuildConfig.VERSION_CODE &&
                    release.apkUrl.isNotBlank() && release.sha256.isNotBlank()
                ) {
                    Button(
                        onClick = { downloadAndInstall(release) },
                        enabled = !isDownloading,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = FridgeColors.TealFresh,
                            contentColor = FridgeColors.onAccent
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (isDownloading) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = FridgeColors.onAccent
                            )
                        } else {
                            Text("Update herunterladen & installieren")
                        }
                    }
                    if (release.changelog.isNotBlank()) {
                        Text(
                            text = release.changelog,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Schließen") }
        }
    )
}

@Composable
private fun ServerSettingsFields(
    repository: FridgeRepository,
    currentSettings: de.fridgetrack.app.model.AppSettings,
    onSave: (de.fridgetrack.app.model.AppSettings) -> Unit
) {
    var serverUrl by remember(currentSettings) { mutableStateOf(currentSettings.serverUrl) }
    var apiToken by remember(currentSettings) { mutableStateOf(currentSettings.apiToken) }
    var allowLanCleartext by remember(currentSettings) {
        mutableStateOf(currentSettings.allowLanCleartext)
    }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<de.fridgetrack.app.data.ConnectionProbeResult?>(null) }
    val scope = rememberCoroutineScope()

    fun saveAndTest() {
        if (testing) return
        val url = serverUrl.trim().ifBlank { "http://localhost:8790" }
        val parsed = runCatching { url.toHttpUrlOrNull() }.getOrNull()
        if (parsed == null ||
            (parsed.scheme != "http" && parsed.scheme != "https") ||
            parsed.host.isBlank()
        ) {
            testResult = de.fridgetrack.app.data.ConnectionProbeResult(
                de.fridgetrack.app.data.ConnectionProbeStatus.INVALID_URL
            )
            return
        }
        val nextSettings = currentSettings.copy(
            serverUrl = url,
            apiToken = apiToken.trim(),
            allowLanCleartext = allowLanCleartext,
            serverConfigured = true
        )
        onSave(nextSettings)
        testing = true
        testResult = null
        scope.launch {
            // Explicit connection probe via the repository's auth-config + health check.
            val result = repository.probeConnection(nextSettings)
            testing = false
            testResult = result
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        androidx.compose.material3.OutlinedTextField(
            value = serverUrl,
            onValueChange = { serverUrl = it },
            label = { Text("Backend-URL") },
            placeholder = { Text(stringResource(R.string.settings_server_url_placeholder)) },
            singleLine = true,
            enabled = !testing,
            modifier = androidx.compose.ui.Modifier.fillMaxWidth()
        )
        androidx.compose.material3.OutlinedTextField(
            value = apiToken,
            onValueChange = { apiToken = it },
            label = { Text("API-Token (optional)") },
            singleLine = true,
            enabled = !testing,
            modifier = androidx.compose.ui.Modifier.fillMaxWidth()
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.settings_lan_cleartext_toggle),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f)
            )
            Switch(
                checked = allowLanCleartext,
                onCheckedChange = { allowLanCleartext = it },
                enabled = !testing
            )
        }
        Text(
            text = stringResource(R.string.settings_lan_cleartext_warning),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = { saveAndTest() },
                enabled = !testing,
                colors = ButtonDefaults.buttonColors(
                    containerColor = FridgeColors.TealFresh,
                    contentColor = FridgeColors.onAccent
                )
            ) {
                Text("Speichern & Testen")
            }
            if (testing) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = FridgeColors.TealFresh
                )
            }
        }
        if (testing) {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth(),
                color = FridgeColors.TealFresh
            )
            Text(
                text = stringResource(R.string.settings_testing),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        val result = testResult
        if (result != null && !testing) {
            val isSuccess = result.status == de.fridgetrack.app.data.ConnectionProbeStatus.CONNECTED
            Text(
                text = if (isSuccess) result.message else "❌ ${result.message}",
                style = MaterialTheme.typography.bodySmall,
                color = if (isSuccess) FridgeColors.TealFresh else MaterialTheme.colorScheme.error
            )
            if (!isSuccess) {
                TextButton(onClick = { saveAndTest() }) {
                    Text("Erneut versuchen")
                }
            }
        }
    }
}
