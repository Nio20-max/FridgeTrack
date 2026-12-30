package de.fridgetrack.app.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.Kitchen
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.RestaurantMenu
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.foundation.layout.size
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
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
import de.fridgetrack.app.model.ConnectionMode
import de.fridgetrack.app.model.ThemeMode
import de.fridgetrack.app.ui.components.ServerSettingsDialog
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
                    if (state.connectionMode == ConnectionMode.OFFLINE) {
                        TextButton(onClick = { showSettingsDialog = true }) {
                            Text(
                                text = "Offline",
                                style = MaterialTheme.typography.labelMedium,
                                color = FridgeColors.AmberSoonOnContainer
                            )
                        }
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
            FloatingActionButton(
                onClick = { navController.navigate("scannen") },
                containerColor = FridgeColors.TealFresh,
                contentColor = androidx.compose.ui.graphics.Color.White,
                shape = androidx.compose.foundation.shape.RoundedCornerShape(20.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.QrCodeScanner,
                    contentDescription = "Scannen"
                )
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
            if (!state.settings.serverConfigured && state.connectionMode == ConnectionMode.OFFLINE) {
                Card(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = FridgeColors.TealFreshContainer)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.onboarding_server_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = FridgeColors.TealFreshOnContainer
                        )
                        Text(
                            text = stringResource(R.string.onboarding_server_body),
                            style = MaterialTheme.typography.bodyMedium,
                            color = FridgeColors.TealFreshOnContainer
                        )
                        Button(
                            onClick = { showSettingsDialog = true },
                            colors = ButtonDefaults.buttonColors(containerColor = FridgeColors.TealFresh)
                        ) {
                            Text(stringResource(R.string.onboarding_server_action))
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
            currentSettings = state.settings,
            connectionMode = state.connectionMode,
            themeMode = themeMode,
            onThemeModeChange = onThemeModeChange,
            onDismiss = { showSettingsDialog = false },
            onSave = repo::updateSettings
        )
    }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsDialog(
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

    fun openLegalUrl(urlRes: Int) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(context.getString(urlRes))).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    fun checkForUpdates() {
        updateStatus = "Suche nach Updates…"
        availableRelease = null
        scope.launch {
            val result = apiClient.checkLatestApp(currentSettings.serverUrl, currentSettings.apiToken)
                .recoverCatching { apiClient.checkLatestAppFromGitHub().getOrThrow() }
            result.onSuccess { release ->
                availableRelease = release
                updateStatus = if (release.versionCode > BuildConfig.VERSION_CODE) {
                    "Update verfügbar: v${release.versionName.ifBlank { release.versionCode.toString() }}"
                } else {
                    "App ist aktuell"
                }
            }.onFailure { err ->
                updateStatus = "Update-Prüfung fehlgeschlagen: ${err.message ?: "Unbekannter Fehler"}"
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
        val destFile = File(context.cacheDir, "updates/FridgeTrack.apk")
        updateStatus = "Lade Update herunter…"
        updateProgress = 0
        scope.launch {
            apiClient.downloadApk(apkUrl, destFile, release.sha256) { pct -> updateProgress = pct }
                .onSuccess {
                    updateProgress = null
                    updateStatus = "Installation wird gestartet…"
                    val uri = FileProvider.getUriForFile(
                        context,
                        "${context.packageName}.fileprovider",
                        it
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
                    updateStatus = "Download fehlgeschlagen: ${err.message ?: "Unbekannter Fehler"}"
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
                Text(
                    text = when (connectionMode) {
                        ConnectionMode.LIVE -> "Status: Mit Backend verbunden"
                        ConnectionMode.CHECKING -> "Status: Verbindung wird geprüft…"
                        ConnectionMode.OFFLINE -> "Status: Offline (Server nicht erreichbar)"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                ServerSettingsFields(currentSettings = currentSettings, onSave = onSave)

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
                if (release != null && release.versionCode > BuildConfig.VERSION_CODE && release.apkUrl.isNotBlank()) {
                    Button(
                        onClick = { downloadAndInstall(release) },
                        colors = ButtonDefaults.buttonColors(containerColor = FridgeColors.TealFresh),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Update herunterladen & installieren")
                    }
                    if (release.changelog.isNotBlank()) {
                        Text(
                            text = release.changelog,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                HorizontalDivider(color = FridgeColors.CardBorder)
                Text(
                    text = stringResource(R.string.legal_self_hosted_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = { openLegalUrl(R.string.legal_privacy_url) }) {
                        Text(
                            text = stringResource(R.string.legal_privacy_label),
                            style = MaterialTheme.typography.labelSmall,
                            color = FridgeColors.TealFresh,
                            textDecoration = TextDecoration.Underline
                        )
                    }
                    Text(
                        text = "·",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    TextButton(onClick = { openLegalUrl(R.string.legal_imprint_url) }) {
                        Text(
                            text = stringResource(R.string.legal_imprint_label),
                            style = MaterialTheme.typography.labelSmall,
                            color = FridgeColors.TealFresh,
                            textDecoration = TextDecoration.Underline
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
    currentSettings: de.fridgetrack.app.model.AppSettings,
    onSave: (de.fridgetrack.app.model.AppSettings) -> Unit
) {
    var serverUrl by remember(currentSettings) { mutableStateOf(currentSettings.serverUrl) }
    var apiToken by remember(currentSettings) { mutableStateOf(currentSettings.apiToken) }
    var allowLanCleartext by remember(currentSettings) {
        mutableStateOf(currentSettings.allowLanCleartext)
    }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val probeClient = remember(allowLanCleartext) { FridgeApiClient(allowLanCleartext) }

    fun saveAndTest() {
        if (testing) return
        val url = serverUrl.trim().ifBlank { "http://localhost:8790" }
        val parsed = runCatching { url.toHttpUrlOrNull() }.getOrNull()
        if (parsed == null ||
            (parsed.scheme != "http" && parsed.scheme != "https") ||
            parsed.host.isBlank()
        ) {
            testResult = "❌ " + context.getString(R.string.settings_test_invalid_url)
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
        testResult = context.getString(R.string.settings_testing)
        scope.launch {
            val result = probeClient.get(url, apiToken.trim(), "/api/health")
            testing = false
            testResult = result.fold(
                onSuccess = { "✓ " + context.getString(R.string.settings_test_success, url) },
                onFailure = { err -> "❌ " + describeConnectionError(context, err, allowLanCleartext, url) }
            )
        }
    }

    Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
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
            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = { saveAndTest() },
                enabled = !testing,
                colors = ButtonDefaults.buttonColors(containerColor = FridgeColors.TealFresh)
            ) {
                Text(stringResource(R.string.settings_testing).takeIf { testing } ?: "Speichern & Testen")
            }
            if (testing) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = FridgeColors.TealFresh
                )
            }
        }
        val result = testResult
        if (result != null) {
            Text(
                text = result,
                style = MaterialTheme.typography.bodySmall,
                color = if (testing || result.startsWith("✓")) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.error
                }
            )
        }
    }
}

private fun describeConnectionError(
    context: android.content.Context,
    error: Throwable,
    allowLanCleartext: Boolean,
    url: String
): String {
    val message = error.message.orEmpty()
    return when {
        message.startsWith("HTTP 401") -> context.getString(R.string.settings_test_unauthorized)
        message.contains("Klartext", ignoreCase = true) ||
            message.contains("HTTPS", ignoreCase = true) ||
            message.contains("unsicher", ignoreCase = true) -> {
            if (allowLanCleartext) {
                context.getString(R.string.settings_test_cleartext_blocked) + " " + message
            } else {
                context.getString(R.string.settings_test_cleartext_blocked)
            }
        }
        error is java.net.SocketTimeoutException ||
            message.contains("timeout", ignoreCase = true) ||
            message.contains("TIMEOUT", ignoreCase = true) ||
            error is java.io.InterruptedIOException -> {
            context.getString(R.string.settings_test_timeout)
        }
        message.startsWith("HTTP ") -> {
            val code = message.removePrefix("HTTP ").substringBefore(':').toIntOrNull()
            if (code != null) {
                context.getString(R.string.settings_test_http_error, code, message.substringAfter(':', "").trim().take(160))
            } else {
                context.getString(R.string.settings_test_network_error, message)
            }
        }
        message.contains("Ungültige", ignoreCase = true) -> context.getString(R.string.settings_test_invalid_url)
        else -> context.getString(R.string.settings_test_network_error, message)
    }
}
