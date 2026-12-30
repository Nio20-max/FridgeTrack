package de.fridgetrack.app.data

import android.content.Context
import android.content.SharedPreferences
import de.fridgetrack.app.model.AppSettings
import de.fridgetrack.app.model.CategorySpend
import de.fridgetrack.app.model.ConnectionMode
import de.fridgetrack.app.model.InventoryItem
import de.fridgetrack.app.model.MealPlanEntry
import de.fridgetrack.app.model.MealType
import de.fridgetrack.app.model.Receipt
import de.fridgetrack.app.model.Recipe
import de.fridgetrack.app.model.RecipeDraft
import de.fridgetrack.app.model.ScanEvent
import de.fridgetrack.app.model.ScanMode
import de.fridgetrack.app.model.ShoppingItem
import de.fridgetrack.app.model.StorageLocation
import de.fridgetrack.app.ocr.ReceiptParser
import de.fridgetrack.app.ocr.RecipeTextParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Collections
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

data class FridgeUiState(
    val connectionMode: ConnectionMode = ConnectionMode.CHECKING,
    val settings: AppSettings = AppSettings(),
    val authRequired: Boolean = false,
    val loginEndpoint: String = "/api/auth/login",
    val sessionExpired: Boolean = false,
    val inventory: List<InventoryItem> = emptyList(),
    val scanMode: ScanMode = ScanMode.REIN,
    val scanHistory: List<ScanEvent> = emptyList(),
    val shoppingList: List<ShoppingItem> = emptyList(),
    val recipes: List<Recipe> = emptyList(),
    val mealPlan: List<MealPlanEntry> = emptyList(),
    val receipts: List<Receipt> = emptyList(),
    val statusMessage: String? = null,
    val backgroundBanner: String? = null
) {
    val monthlySpendEur: Double
        get() = receipts.sumOf { it.totalEur }

    val averageReceiptEur: Double
        get() = if (receipts.isEmpty()) 0.0 else monthlySpendEur / receipts.size

    val categoryBreakdown: List<CategorySpend>
        get() = receipts
            .flatMap { it.items }
            .groupBy { it.category }
            .map { (cat, items) -> CategorySpend(cat, items.sumOf { it.priceEur }) }
            .sortedByDescending { it.amountEur }
}

class FridgeRepository(
    context: Context? = null,
    private val apiClient: FridgeApiClient = FridgeApiClient()
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val prefs: SharedPreferences? = context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val tokenCipher: TokenCipher? = prefs?.let { TokenCipher(it) }

    private val _uiState = MutableStateFlow(
        FridgeUiState(settings = loadSettings())
    )
    val uiState: StateFlow<FridgeUiState> = _uiState.asStateFlow()

    init {
        apiClient.setAllowLanCleartext(_uiState.value.settings.allowLanCleartext)
    }

    private var importJobPolling = false

    // Per-item in-flight guard for shopping quantity PUTs; prevents out-of-order writes on rapid taps.
    private val shoppingQtyPending = Collections.synchronizedSet(mutableSetOf<String>())

    init {
        refreshConnection()
    }

    private fun loadSettings(): AppSettings {
        val p = prefs ?: return AppSettings()
        val defaults = AppSettings()
        return AppSettings(
            serverUrl = p.getString(KEY_SERVER_URL, defaults.serverUrl) ?: defaults.serverUrl,
            apiToken = tokenCipher?.loadToken().orEmpty(),
            allowLanCleartext = p.getBoolean(KEY_ALLOW_LAN_CLEARTEXT, defaults.allowLanCleartext),
            serverConfigured = p.getBoolean(KEY_SERVER_CONFIGURED, false)
        )
    }

    private fun saveSettings(settings: AppSettings) {
        val p = prefs ?: return
        p.edit()
            .putString(KEY_SERVER_URL, settings.serverUrl)
            .putBoolean(KEY_ALLOW_LAN_CLEARTEXT, settings.allowLanCleartext)
            .putBoolean(KEY_SERVER_CONFIGURED, settings.serverConfigured)
            .apply()
        if (settings.apiToken.isBlank()) {
            tokenCipher?.clearToken()
            // Ensure no legacy plaintext token survives.
            p.edit().remove(KEY_API_TOKEN).apply()
        } else {
            tokenCipher?.saveToken(settings.apiToken)
        }
    }

    private fun currentBase(): Pair<String, String> {
        val s = _uiState.value.settings
        return s.serverUrl to s.apiToken
    }

    private fun isLive(): Boolean = _uiState.value.connectionMode == ConnectionMode.LIVE

    fun refreshConnection() {
        _uiState.update { it.copy(connectionMode = ConnectionMode.CHECKING) }
        scope.launch {
            val (base, token) = currentBase()
            // Probe auth config first, defaulting to no-auth on any failure so
            // self-hosted / legacy backends never see a login screen.
            val authConfig = apiClient.getAuthConfig(base, token).getOrDefault(
                FridgeApiClient.AuthConfig(authRequired = false)
            )
            val authRequired = authConfig.authRequired
            val loginEndpoint = authConfig.loginEndpoint
            _uiState.update {
                it.copy(
                    authRequired = authRequired,
                    loginEndpoint = loginEndpoint
                )
            }
            if (authRequired && token.isBlank()) {
                _uiState.update { it.copy(connectionMode = ConnectionMode.OFFLINE, sessionExpired = false) }
                return@launch
            }
            val healthResult = apiClient.get(base, token, "/api/health")
            if (healthResult.isSuccess) {
                val inv = apiClient.fetchInventory(base, token)
                val shop = apiClient.get(base, token, "/api/shopping")
                val rec = apiClient.fetchRecipes(base, token)
                val plan = apiClient.fetchMealPlan(base, token)
                val rcpts = apiClient.fetchReceipts(base, token)
                val unauthorized = isUnauthorized(healthResult.exceptionOrNull())
                    || isUnauthorized(shop.exceptionOrNull())
                    || isUnauthorized(plan.exceptionOrNull())
                if (unauthorized && authRequired) {
                    _uiState.update {
                        it.copy(
                            connectionMode = ConnectionMode.OFFLINE,
                            sessionExpired = true,
                            settings = it.settings.copy(apiToken = "")
                        )
                    }
                    saveSettings(_uiState.value.settings)
                    return@launch
                }
                val errors = buildList {
                    if (inv == null) add("Bestand")
                    if (shop.isFailure) add("Einkaufsliste")
                    if (rec == null) add("Rezepte")
                    if (plan.isFailure) add("Essensplan")
                    if (rcpts == null) add("Bons")
                }
                _uiState.update { state ->
                    val updatedInv = inv ?: state.inventory
                    state.copy(
                        connectionMode = ConnectionMode.LIVE,
                        sessionExpired = false,
                        inventory = updatedInv,
                        shoppingList = shop.getOrNull()?.let { apiClient.parseShopping(it) } ?: state.shoppingList,
                        recipes = syncRecipeStock(rec ?: state.recipes, updatedInv),
                        mealPlan = plan.getOrNull() ?: state.mealPlan,
                        receipts = rcpts ?: state.receipts
                    )
                }
                if (errors.isNotEmpty()) {
                    setStatus("Backend-Fehler beim Laden: ${errors.joinToString(", ")}")
                }
            } else {
                _uiState.update { it.copy(connectionMode = ConnectionMode.OFFLINE) }
            }
        }
    }

    private fun isUnauthorized(error: Throwable?): Boolean =
        error?.message?.startsWith("HTTP 401") == true

    /** Persists a login session token and reloads backend data. */
    fun setSessionToken(token: String) {
        val trimmed = token.trim()
        updateSettings(_uiState.value.settings.copy(apiToken = trimmed))
    }

    /**
     * Revokes the current session on the backend (when authenticated) and clears
     * the locally stored token. Local credentials are removed even if the
     * server is unreachable, so a lost device never keeps a usable token.
     */
    fun logout(onComplete: (Result<Unit>) -> Unit = {}) {
        val (base, token) = currentBase()
        val shouldRevoke = _uiState.value.authRequired && token.isNotBlank()
        scope.launch {
            val result = if (shouldRevoke) {
                apiClient.post(base, token, "/api/auth/logout", org.json.JSONObject()).map { }
            } else {
                Result.success(Unit)
            }
            val cleared = _uiState.value.settings.copy(apiToken = "")
            saveSettings(cleared)
            _uiState.update {
                it.copy(
                    settings = cleared,
                    sessionExpired = true,
                    connectionMode = ConnectionMode.OFFLINE,
                    statusMessage = null
                )
            }
            onComplete(result)
        }
    }

    fun updateSettings(newSettings: AppSettings) {
        saveSettings(newSettings)
        apiClient.setAllowLanCleartext(newSettings.allowLanCleartext)
        _uiState.update { it.copy(settings = newSettings, sessionExpired = false) }
        refreshConnection()
    }

    fun clearStatusMessage() {
        _uiState.update { it.copy(statusMessage = null) }
    }

    private fun setStatus(message: String) {
        val unauthorized = message.contains("HTTP 401") && _uiState.value.authRequired
        _uiState.update {
            if (unauthorized) {
                it.copy(
                    statusMessage = message,
                    sessionExpired = true,
                    settings = it.settings.copy(apiToken = "")
                )
            } else {
                it.copy(statusMessage = message)
            }
        }
        if (unauthorized) saveSettings(_uiState.value.settings)
    }

    // -----------------------------------------------------------------------
    // Inventory
    // -----------------------------------------------------------------------

    fun adjustInventoryQuantity(itemId: String, delta: Int) {
        val item = _uiState.value.inventory.firstOrNull { it.id == itemId } ?: return
        _uiState.update { state ->
            val updated = state.inventory.mapNotNull { itm ->
                if (itm.id != itemId) itm
                else {
                    val newQty = itm.quantity + delta
                    if (newQty <= 0) null else itm.copy(quantity = newQty)
                }
            }
            state.copy(
                inventory = updated,
                recipes = syncRecipeStock(state.recipes, updated)
            )
        }
        if (isLive()) {
            val (base, token) = currentBase()
            scope.launch {
                if (itemId.toIntOrNull() != null) {
                    val res = apiClient.post(
                        base, token, "/api/items/$itemId/adjust",
                        org.json.JSONObject().apply {
                            put("delta", delta)
                            put("auto_add_to_shopping", false)
                        }
                    )
                    res.onFailure { setStatus("Menge konnte nicht gespeichert werden: ${it.message ?: "Unbekannter Fehler"}") }
                }
            }
        }
    }

    fun addInventoryItem(
        name: String,
        category: String,
        location: StorageLocation,
        quantity: Int,
        unit: String,
        daysUntilExpiry: Int,
        isFavorite: Boolean = false,
        minQuantity: Int = 0
    ) {
        if (name.isBlank()) return
        val newItem = InventoryItem(
            id = "inv-${UUID.randomUUID().toString().take(8)}",
            name = name.trim(),
            category = category.ifBlank { "Sonstiges" },
            location = location,
            quantity = quantity.coerceAtLeast(1),
            unit = unit.ifBlank { "Stk" },
            daysUntilExpiry = daysUntilExpiry,
            isFavorite = isFavorite,
            minQuantity = minQuantity.coerceAtLeast(0)
        )
        _uiState.update { state ->
            val updated = listOf(newItem) + state.inventory
            state.copy(
                inventory = updated,
                recipes = syncRecipeStock(state.recipes, updated),
                statusMessage = "${newItem.name} hinzugefügt"
            )
        }
        if (isLive()) {
            val (base, token) = currentBase()
            scope.launch {
                apiClient.createItem(
                    base, token, newItem,
                    expiryDate = LocalDatePlus(newItem.daysUntilExpiry)
                ).onFailure { setStatus("Artikel konnte nicht gespeichert werden: ${it.message ?: "Unbekannter Fehler"}") }
                refreshConnection()
            }
        }
    }

    private fun LocalDatePlus(days: Int): String =
        java.time.LocalDate.now().plusDays(days.toLong()).toString()

    // -----------------------------------------------------------------------
    // Scanning (no demo barcode catalogue)
    // -----------------------------------------------------------------------

    fun setScanMode(mode: ScanMode) {
        _uiState.update { it.copy(scanMode = mode) }
    }

    fun handleScannedCode(rawCode: String, source: String) {
        val code = rawCode.trim()
        if (code.isBlank()) return

        when (code.uppercase()) {
            "FRIDGE:MODE:IN" -> {
                _uiState.update { it.copy(scanMode = ScanMode.REIN, statusMessage = "Scan-Modus auf REIN gewechselt") }
                return
            }
            "FRIDGE:MODE:OUT" -> {
                _uiState.update { it.copy(scanMode = ScanMode.RAUS, statusMessage = "Scan-Modus auf RAUS gewechselt") }
                return
            }
        }

        val currentMode = _uiState.value.scanMode
        if (isLive()) {
            val (base, token) = currentBase()
            scope.launch {
                val scan = apiClient.postScan(base, token, code, currentMode)
                if (scan.isSuccess) {
                    val result = scan.getOrThrow()
                    val freshInventory = apiClient.fetchInventory(base, token)
                    applyServerScanResult(code, source, currentMode, result, freshInventory)
                } else {
                    val err = scan.exceptionOrNull()?.message.orEmpty()
                    if (err.startsWith("HTTP 404")) {
                        setStatus("Kein Artikel für Barcode $code im Bestand")
                        return@launch
                    }
                    // Server unreachable: switch to offline so the user can rename immediately.
                    _uiState.update { it.copy(connectionMode = ConnectionMode.OFFLINE) }
                    applyLocalScan(code, source, currentMode, offline = true)
                }
            }
            return
        }

        applyLocalScan(code, source, currentMode, offline = _uiState.value.connectionMode == ConnectionMode.OFFLINE)
    }

    private fun applyServerScanResult(
        code: String,
        source: String,
        currentMode: ScanMode,
        result: FridgeApiClient.ScanResult,
        freshInventory: List<InventoryItem>?
    ) {
        val inventory = freshInventory
        val matched = inventory?.firstOrNull { it.barcode == code }
        val resolvedName = result.name.ifBlank { matched?.name ?: "Artikel $code" }
        val isUnknown = resolvedName.equals("Artikel $code", ignoreCase = true) ||
            resolvedName.startsWith("Artikel ($code)") ||
            resolvedName.equals("Unbekannter Artikel", ignoreCase = true)
        val event = ScanEvent(
            id = "scan-${UUID.randomUUID().toString().take(8)}",
            code = code,
            itemName = resolvedName,
            mode = currentMode,
            timestampLabel = "Gerade eben (${LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))})",
            source = source,
            itemId = result.itemId ?: matched?.id,
            unknownProduct = isUnknown
        )
        val statusText = result.message.ifBlank {
            val actionLabel = when (result.action) {
                "incremented" -> "eingebucht (Menge erhöht)"
                "removed", "decremented" -> "ausgebucht"
                else -> if (currentMode == ScanMode.REIN) "eingebucht" else "ausgebucht"
            }
            "$resolvedName $actionLabel"
        }
        _uiState.update { state ->
            val updatedInv = inventory ?: state.inventory
            state.copy(
                connectionMode = ConnectionMode.LIVE,
                inventory = updatedInv,
                scanHistory = listOf(event) + state.scanHistory.take(19),
                recipes = syncRecipeStock(state.recipes, updatedInv),
                statusMessage = statusText
            )
        }
    }

    private fun applyLocalScan(
        code: String,
        source: String,
        currentMode: ScanMode,
        offline: Boolean
    ) {
        val existing = _uiState.value.inventory.firstOrNull { it.barcode == code }
        val resolvedName = existing?.name ?: "Artikel $code"
        val resolvedCategory = existing?.category ?: "Sonstiges"
        val isUnknown = existing == null
        val timeLabel = "Gerade eben (${LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))})"
        val localId = "inv-${UUID.randomUUID().toString().take(8)}"

        val event = ScanEvent(
            id = "scan-${UUID.randomUUID().toString().take(8)}",
            code = code,
            itemName = resolvedName,
            mode = currentMode,
            timestampLabel = timeLabel,
            source = source,
            itemId = existing?.id ?: localId.takeIf { currentMode == ScanMode.REIN },
            unknownProduct = isUnknown
        )

        _uiState.update { state ->
            val updatedInventory = if (currentMode == ScanMode.REIN) {
                if (existing != null) {
                    state.inventory.map {
                        if (it.id == existing.id) it.copy(quantity = it.quantity + 1) else it
                    }
                } else {
                    listOf(
                        InventoryItem(
                            id = localId,
                            name = resolvedName,
                            category = resolvedCategory,
                            location = StorageLocation.KUEHLSCHRANK,
                            quantity = 1,
                            unit = "Stk",
                            daysUntilExpiry = 7,
                            barcode = code
                        )
                    ) + state.inventory
                }
            } else {
                if (existing != null) {
                    state.inventory.mapNotNull {
                        if (it.id != existing.id) it
                        else if (it.quantity <= 1) null else it.copy(quantity = it.quantity - 1)
                    }
                } else state.inventory
            }

            val actionLabel = if (currentMode == ScanMode.REIN) "eingebucht" else "ausgebucht"
            val statusText = if (offline) {
                "Server nicht erreichbar – lokal $actionLabel. Artikel kann jetzt umbenannt werden."
            } else {
                "$resolvedName $actionLabel"
            }
            state.copy(
                inventory = updatedInventory,
                scanHistory = listOf(event) + state.scanHistory.take(19),
                recipes = syncRecipeStock(state.recipes, updatedInventory),
                statusMessage = statusText
            )
        }
    }

    fun renameItem(id: String, newName: String, onResult: (Result<Unit>) -> Unit = {}) {
        updateItem(id, newName, expiryDate = null, updateExpiry = false, onResult = onResult)
    }

    fun toggleFavorite(itemId: String, onResult: (Result<Unit>) -> Unit = {}) {
        val current = _uiState.value.inventory.firstOrNull { it.id == itemId } ?: return
        val nextFavorite = !current.isFavorite
        _uiState.update { state ->
            state.copy(
                inventory = state.inventory.map {
                    if (it.id == itemId) it.copy(isFavorite = nextFavorite) else it
                },
                statusMessage = if (nextFavorite) "${current.name} als Favorit markiert" else "Favorit für ${current.name} entfernt"
            )
        }
        persistItemFlags(itemId, current.name, isFavorite = nextFavorite, onResult = onResult)
    }

    private fun persistItemFlags(
        itemId: String,
        name: String,
        isFavorite: Boolean? = null,
        minQuantity: Int? = null,
        onResult: (Result<Unit>) -> Unit = {}
    ) {
        val numericId = itemId.toLongOrNull()
        if (isLive() && numericId != null) {
            val (base, token) = currentBase()
            scope.launch {
                val res = apiClient.updateItem(
                    base, token, numericId, name,
                    isFavorite = isFavorite,
                    minQuantity = minQuantity
                )
                res.onFailure { setStatus("Artikel konnte nicht aktualisiert werden: ${it.message ?: "Unbekannter Fehler"}") }
                onResult(res.map { })
            }
        } else {
            onResult(Result.success(Unit))
        }
    }

    /**
     * Updates an item's name, (optionally) its expiry date, favorite flag and minimum stock.
     * @param expiryDate ISO YYYY-MM-DD, or null to clear the date when [updateExpiry] is true.
     */
    fun updateItem(
        id: String,
        name: String,
        expiryDate: String?,
        updateExpiry: Boolean = true,
        isFavorite: Boolean? = null,
        minQuantity: Int? = null,
        onResult: (Result<Unit>) -> Unit = {}
    ) {
        val trimmed = name.trim()
        if (trimmed.isBlank()) {
            onResult(Result.failure(IllegalArgumentException("Bitte einen Namen eingeben")))
            return
        }
        val normalizedDate = if (updateExpiry) expiryDate?.trim()?.takeIf { it.isNotBlank() } else null
        val newDays = if (updateExpiry) {
            if (normalizedDate == null) 30 else runCatching {
                ChronoUnit.DAYS.between(LocalDate.now(), LocalDate.parse(normalizedDate.take(10))).toInt()
            }.getOrNull()
        } else null
        val item = _uiState.value.inventory.firstOrNull { it.id == id }
        _uiState.update { state ->
            val updatedInventory = state.inventory.map {
                if (it.id == id) it.copy(
                    name = trimmed,
                    daysUntilExpiry = newDays ?: it.daysUntilExpiry,
                    isFavorite = isFavorite ?: it.isFavorite,
                    minQuantity = minQuantity?.coerceAtLeast(0) ?: it.minQuantity
                ) else it
            }
            state.copy(
                inventory = updatedInventory,
                scanHistory = state.scanHistory.map { ev ->
                    if (ev.itemId == id || (item != null && ev.code == item.barcode)) {
                        ev.copy(itemName = trimmed, unknownProduct = false)
                    } else ev
                },
                statusMessage = if (updateExpiry) "Artikel aktualisiert" else "Umbenannt in $trimmed"
            )
        }
        val numericId = id.toLongOrNull()
        if (isLive() && numericId != null) {
            val (base, token) = currentBase()
            scope.launch {
                val res = apiClient.updateItem(
                    base, token, numericId, trimmed,
                    expiryDate = normalizedDate,
                    clearExpiryDate = updateExpiry && normalizedDate == null,
                    isFavorite = isFavorite,
                    minQuantity = minQuantity
                )
                res.onFailure { setStatus("Artikel konnte nicht aktualisiert werden: ${it.message ?: "Unbekannter Fehler"}") }
                refreshConnection()
                onResult(res.map { })
            }
        } else {
            onResult(Result.success(Unit))
        }
    }

    // -----------------------------------------------------------------------
    // Shopping list
    // -----------------------------------------------------------------------

    fun toggleShoppingItem(itemId: String) {
        val item = _uiState.value.shoppingList.firstOrNull { it.id == itemId } ?: return
        _uiState.update { state ->
            state.copy(
                shoppingList = state.shoppingList.map {
                    if (it.id == itemId) it.copy(checked = !it.checked) else it
                }
            )
        }
        if (isLive() && itemId.toIntOrNull() != null) {
            val (base, token) = currentBase()
            scope.launch {
                apiClient.put(
                    base, token, "/api/shopping/$itemId",
                    org.json.JSONObject().apply { put("checked", !item.checked) }
                ).onFailure { setStatus("Einkaufsliste konnte nicht aktualisiert werden: ${it.message ?: "Unbekannter Fehler"}") }
            }
        }
    }

    fun adjustShoppingQuantity(itemId: String, delta: Int) {
        val newQuantity = synchronized(shoppingQtyPending) {
            if (!shoppingQtyPending.add(itemId)) return
            val item = _uiState.value.shoppingList.firstOrNull { it.id == itemId }
                ?: run {
                    shoppingQtyPending.remove(itemId)
                    return@synchronized null
                }
            val next = (item.quantity + delta).coerceAtLeast(1)
            if (next == item.quantity) {
                shoppingQtyPending.remove(itemId)
                return@synchronized null
            }
            _uiState.update { state ->
                state.copy(
                    shoppingList = state.shoppingList.map {
                        if (it.id == itemId) it.copy(quantity = next) else it
                    }
                )
            }
            next
        } ?: return
        if (isLive() && itemId.toIntOrNull() != null) {
            val (base, token) = currentBase()
            scope.launch {
                try {
                    apiClient.updateShoppingQuantity(base, token, itemId, newQuantity)
                        .onFailure {
                            setStatus("Menge konnte nicht gespeichert werden: ${it.message ?: "Unbekannter Fehler"}")
                            refreshConnection()
                        }
                } finally {
                    shoppingQtyPending.remove(itemId)
                }
            }
        } else {
            shoppingQtyPending.remove(itemId)
        }
    }

    fun addShoppingItem(name: String, category: String = "Sonstiges", quantity: Int = 1, unit: String = "Stk") {
        if (name.isBlank()) return
        val newItem = ShoppingItem(
            id = "shop-${UUID.randomUUID().toString().take(8)}",
            name = name.trim(),
            category = category,
            quantity = quantity.coerceAtLeast(1),
            unit = unit,
            checked = false
        )
        _uiState.update { state ->
            state.copy(
                shoppingList = listOf(newItem) + state.shoppingList,
                statusMessage = "${newItem.name} auf Einkaufsliste"
            )
        }
        if (isLive()) {
            val (base, token) = currentBase()
            scope.launch {
                apiClient.postShoppingItem(base, token, newItem)
                    .onFailure { setStatus("Artikel konnte nicht auf die Liste gesetzt werden: ${it.message ?: "Unbekannter Fehler"}") }
                refreshConnection()
            }
        }
    }

    fun removeShoppingItem(itemId: String) {
        _uiState.update { state ->
            state.copy(shoppingList = state.shoppingList.filterNot { it.id == itemId })
        }
        if (isLive() && itemId.toIntOrNull() != null) {
            val (base, token) = currentBase()
            scope.launch {
                apiClient.delete(base, token, "/api/shopping/$itemId")
                    .onFailure { setStatus("Artikel konnte nicht entfernt werden: ${it.message ?: "Unbekannter Fehler"}") }
            }
        }
    }

    fun completeShoppingTrip() {
        val checkedItems = _uiState.value.shoppingList.filter { it.checked }
        if (checkedItems.isEmpty()) {
            setStatus("Bitte zuerst abgehakte Artikel auswählen")
            return
        }
        val newInventoryItems = checkedItems.map { shopItem ->
            InventoryItem(
                id = "inv-${UUID.randomUUID().toString().take(8)}",
                name = shopItem.name,
                category = shopItem.category,
                location = StorageLocation.KUEHLSCHRANK,
                quantity = shopItem.quantity,
                unit = shopItem.unit,
                daysUntilExpiry = 7
            )
        }
        _uiState.update { state ->
            val updatedInventory = newInventoryItems + state.inventory
            state.copy(
                inventory = updatedInventory,
                shoppingList = state.shoppingList.filterNot { it.checked },
                recipes = syncRecipeStock(state.recipes, updatedInventory),
                statusMessage = "${checkedItems.size} Artikel in den Kühlschrank übernommen"
            )
        }
        if (isLive()) {
            val (base, token) = currentBase()
            scope.launch {
                apiClient.post(base, token, "/api/shopping/checkout", org.json.JSONObject())
                    .onFailure { setStatus("Einkauf konnte nicht übernommen werden: ${it.message ?: "Unbekannter Fehler"}") }
                refreshConnection()
            }
        }
    }

    // -----------------------------------------------------------------------
    // Recipes (v2)
    // -----------------------------------------------------------------------

    fun addMissingRecipeIngredients(recipeId: String, servings: Int = 2) {
        val recipe = _uiState.value.recipes.firstOrNull { it.id == recipeId } ?: return
        val scale = servings.toDouble() / recipe.servings.coerceAtLeast(1).toDouble()
        val missing = recipe.missingIngredients
        if (missing.isEmpty()) {
            setStatus("Alle Zutaten bereits vorrätig!")
            return
        }
        val existingNames = _uiState.value.shoppingList.map { it.name.lowercase() }.toSet()
        val toAdd = missing.filter { it.name.lowercase() !in existingNames }.map { ing ->
            val scaledQty = (ing.quantity * scale)
            ShoppingItem(
                id = "shop-${UUID.randomUUID().toString().take(8)}",
                name = ing.name,
                category = "Rezept-Zutat",
                quantity = scaledQty.toInt().coerceAtLeast(1),
                unit = FridgeApiClient.formatAmount(scaledQty, ing.unit),
                checked = false
            )
        }
        _uiState.update { state ->
            state.copy(
                shoppingList = toAdd + state.shoppingList,
                statusMessage = if (toAdd.isEmpty()) {
                    "Fehlende Zutaten stehen bereits auf der Liste"
                } else {
                    "${toAdd.size} fehlende Zutat(en) für $servings Personen auf die Liste gesetzt"
                }
            )
        }
        if (isLive()) {
            val (base, token) = currentBase()
            scope.launch {
                apiClient.addMissingRecipeIngredients(base, token, recipeId, servings)
                    .onFailure { setStatus("Zutaten konnten nicht gespeichert werden: ${it.message ?: "Unbekannter Fehler"}") }
                refreshConnection()
            }
        }
    }

    fun markRecipeCooked(recipeId: String, servings: Int = 2) {
        val recipe = _uiState.value.recipes.firstOrNull { it.id == recipeId } ?: return
        val scale = servings.toDouble() / recipe.servings.coerceAtLeast(1).toDouble()
        val consumed = recipe.ingredients.map { it.name.lowercase() to (it.quantity * scale).toInt().coerceAtLeast(1) }
        _uiState.update { state ->
            val updatedInventory = state.inventory.mapNotNull { inv ->
                val match = consumed.firstOrNull { (name, _) ->
                    inv.name.lowercase().contains(name) || name.contains(inv.name.lowercase())
                }
                if (match == null) inv
                else if (inv.quantity <= match.second) null
                else inv.copy(quantity = inv.quantity - match.second)
            }
            state.copy(
                inventory = updatedInventory,
                recipes = syncRecipeStock(state.recipes, updatedInventory),
                statusMessage = "${recipe.title} für $servings Personen als gekocht verbucht"
            )
        }
        if (isLive()) {
            val (base, token) = currentBase()
            scope.launch {
                apiClient.cookRecipe(base, token, recipeId, servings)
                    .onFailure { setStatus("Rezept konnte nicht verbucht werden: ${it.message ?: "Unbekannter Fehler"}") }
                refreshConnection()
            }
        }
    }

    fun createRecipe(draft: RecipeDraft, onResult: (Result<String>) -> Unit = {}) {
        if (draft.title.isBlank()) {
            onResult(Result.failure(IllegalArgumentException("Bitte einen Rezeptnamen eingeben")))
            return
        }
        val localId = "rec-${UUID.randomUUID().toString().take(8)}"
        val localRecipe = Recipe(
            id = localId,
            title = draft.title.trim(),
            durationMinutes = draft.prepMinutes + draft.cookMinutes,
            servings = draft.servings.coerceAtLeast(1),
            ingredients = draft.ingredients,
            instructions = draft.instructions,
            description = draft.description
        )
        _uiState.update { state ->
            state.copy(
                recipes = listOf(syncSingleRecipeStock(localRecipe, state.inventory)) + state.recipes,
                statusMessage = "${localRecipe.title} gespeichert"
            )
        }
        if (isLive()) {
            val (base, token) = currentBase()
            scope.launch {
                val res = apiClient.createRecipe(base, token, draft)
                res.onFailure { setStatus("Rezept konnte nicht gespeichert werden: ${it.message ?: "Unbekannter Fehler"}") }
                refreshConnection()
                onResult(res.map { it.id })
            }
        } else {
            onResult(Result.success(localId))
        }
    }

    fun updateRecipe(id: String, draft: RecipeDraft, onResult: (Result<Unit>) -> Unit = {}) {
        if (draft.title.isBlank()) {
            onResult(Result.failure(IllegalArgumentException("Bitte einen Rezeptnamen eingeben")))
            return
        }
        _uiState.update { state ->
            val updated = state.recipes.map { r ->
                if (r.id != id) r else syncSingleRecipeStock(
                    r.copy(
                        title = draft.title.trim(),
                        durationMinutes = draft.prepMinutes + draft.cookMinutes,
                        servings = draft.servings.coerceAtLeast(1),
                        ingredients = draft.ingredients,
                        instructions = draft.instructions,
                        description = draft.description
                    ),
                    state.inventory
                )
            }
            state.copy(recipes = updated, statusMessage = "${draft.title.trim()} aktualisiert")
        }
        if (isLive()) {
            val (base, token) = currentBase()
            scope.launch {
                val res = apiClient.updateRecipe(base, token, id, draft)
                res.onFailure { setStatus("Rezept konnte nicht aktualisiert werden: ${it.message ?: "Unbekannter Fehler"}") }
                refreshConnection()
                onResult(res.map { })
            }
        } else {
            onResult(Result.success(Unit))
        }
    }

    fun deleteRecipe(recipeId: String) {
        val title = _uiState.value.recipes.firstOrNull { it.id == recipeId }?.title.orEmpty()
        _uiState.update { state ->
            state.copy(
                recipes = state.recipes.filterNot { it.id == recipeId },
                mealPlan = state.mealPlan.filterNot { it.recipeId == recipeId },
                statusMessage = "$title gelöscht"
            )
        }
        if (isLive()) {
            val (base, token) = currentBase()
            scope.launch {
                apiClient.deleteRecipe(base, token, recipeId)
                    .onFailure { setStatus("Rezept konnte nicht gelöscht werden: ${it.message ?: "Unbekannter Fehler"}") }
                refreshConnection()
            }
        }
    }

    fun importRecipe(url: String, onResult: (Result<RecipeDraft>) -> Unit) {
        if (url.isBlank()) {
            onResult(Result.failure(IllegalArgumentException("Bitte eine URL eingeben")))
            return
        }
        val (base, token) = currentBase()
        scope.launch {
            onResult(apiClient.importRecipe(base, token, url))
        }
    }

    /**
     * Parses OCR text from a recipe photo via POST /api/recipes/parse-text,
     * falling back to the local Kotlin parser when offline or the endpoint fails.
     */
    fun importRecipeFromText(rawText: String, onResult: (Result<RecipeDraft>) -> Unit) {
        if (rawText.isBlank()) {
            onResult(Result.failure(IllegalArgumentException("Kein Text auf dem Foto erkannt")))
            return
        }
        if (!isLive()) {
            onResult(Result.success(RecipeTextParser.parse(rawText)))
            return
        }
        val (base, token) = currentBase()
        scope.launch {
            val remote = apiClient.parseRecipeText(base, token, rawText)
            onResult(remote.onFailure { RecipeTextParser.parse(rawText) })
        }
    }

    fun clearBackgroundBanner() {
        _uiState.update { it.copy(backgroundBanner = null) }
    }

    /**
     * Submits a recipe URL (e.g. Instagram Reel, Chefkoch, TikTok) to the backend's
     * background import job, shows a non-blocking banner and polls every 3 seconds
     * until the job finishes; on success it refreshes recipes and reports the name.
     */
    fun submitBackgroundRecipeImport(url: String) {
        val trimmed = url.trim()
        if (trimmed.isBlank()) {
            setStatus("Bitte eine Rezept-URL eingeben")
            return
        }
        if (!isLive()) {
            setStatus("Hintergrund-Import benötigt eine Verbindung zum Backend")
            return
        }
        if (importJobPolling) {
            setStatus("Ein Rezept wird bereits im Hintergrund importiert…")
            return
        }
        importJobPolling = true
        _uiState.update { it.copy(backgroundBanner = "Rezept wird im Hintergrund extrahiert…") }
        val (base, token) = currentBase()
        scope.launch {
            try {
                val submitted = apiClient.postRecipeImportAsync(base, token, trimmed)
                if (submitted.isFailure) {
                    setStatus("Import konnte nicht gestartet werden: ${submitted.exceptionOrNull()?.message ?: "Unbekannter Fehler"}")
                    return@launch
                }
                val jobId = submitted.getOrThrow().id
                if (jobId <= 0) {
                    setStatus("Import konnte nicht gestartet werden: keine Job-ID erhalten")
                    return@launch
                }
                var attempts = 0
                while (attempts < 120) {
                    delay(3000)
                    attempts++
                    val poll = apiClient.fetchImportJob(base, token, jobId)
                    if (poll.isFailure) {
                        setStatus("Import-Status konnte nicht geprüft werden: ${poll.exceptionOrNull()?.message ?: "Unbekannter Fehler"}")
                        return@launch
                    }
                    val job = poll.getOrThrow()
                    when {
                        job.isDone -> {
                            refreshConnection()
                            val name = job.recipeName.ifBlank { "Rezept" }
                            _uiState.update { it.copy(backgroundBanner = null, statusMessage = "Rezept importiert: $name") }
                            return@launch
                        }
                        job.isFailed -> {
                            val detail = job.error.ifBlank { "Unbekannter Fehler" }
                            _uiState.update { it.copy(backgroundBanner = null, statusMessage = "Rezept-Import fehlgeschlagen: $detail") }
                            return@launch
                        }
                    }
                }
                _uiState.update {
                    it.copy(
                        backgroundBanner = null,
                        statusMessage = "Rezept-Import dauert länger als erwartet – bitte später erneut prüfen"
                    )
                }
            } finally {
                importJobPolling = false
            }
        }
    }

    // -----------------------------------------------------------------------
    // Meal plan (v2)
    // -----------------------------------------------------------------------

    fun addMealPlanEntry(entry: MealPlanEntry) {
        val local = entry.copy(id = entry.id.ifBlank { "plan-${UUID.randomUUID().toString().take(8)}" })
        _uiState.update { state ->
            state.copy(
                mealPlan = state.mealPlan + local,
                statusMessage = "${local.mealType.label} für ${local.date} geplant"
            )
        }
        if (isLive()) {
            val (base, token) = currentBase()
            scope.launch {
                apiClient.createMealPlanEntry(base, token, local)
                    .onFailure { setStatus("Mahlzeit konnte nicht gespeichert werden: ${it.message ?: "Unbekannter Fehler"}") }
                refreshConnection()
            }
        }
    }

    fun deleteMealPlanEntry(entryId: String) {
        _uiState.update { state ->
            state.copy(
                mealPlan = state.mealPlan.filterNot { it.id == entryId },
                statusMessage = "Mahlzeit entfernt"
            )
        }
        if (isLive() && entryId.toIntOrNull() != null) {
            val (base, token) = currentBase()
            scope.launch {
                apiClient.deleteMealPlanEntry(base, token, entryId)
                    .onFailure { setStatus("Mahlzeit konnte nicht gelöscht werden: ${it.message ?: "Unbekannter Fehler"}") }
                refreshConnection()
            }
        }
    }

    fun createWeeklyShoppingList() {
        if (_uiState.value.mealPlan.isEmpty()) {
            setStatus("Bitte zuerst Mahlzeiten für die Woche planen")
            return
        }
        if (isLive()) {
            val (base, token) = currentBase()
            scope.launch {
                val res = apiClient.mealPlanToShopping(base, token)
                if (res.isSuccess) {
                    setStatus("Wocheneinkauf erstellt")
                    refreshConnection()
                } else {
                    setStatus("Wocheneinkauf konnte nicht erstellt werden")
                }
            }
        } else {
            // Offline: collect missing ingredients for all recipes referenced in the meal plan
            val plannedRecipeIds = _uiState.value.mealPlan.mapNotNull { it.recipeId }.toSet()
            val plannedRecipes = _uiState.value.recipes.filter { it.id in plannedRecipeIds }
            val missingNames = plannedRecipes
                .flatMap { it.missingIngredients.map { ing -> ing.name.lowercase() } }
                .toSet()
            val existingNames = _uiState.value.shoppingList.map { it.name.lowercase() }.toSet()
            val toAdd = (missingNames - existingNames).map { name ->
                ShoppingItem(
                    id = "shop-${UUID.randomUUID().toString().take(8)}",
                    name = name.replaceFirstChar { it.uppercase() },
                    category = "Wocheneinkauf",
                    quantity = 1,
                    unit = "Stk"
                )
            }
            _uiState.update { state ->
                state.copy(
                    shoppingList = toAdd + state.shoppingList,
                    statusMessage = if (toAdd.isEmpty()) "Alles für den Wochenplan ist vorrätig"
                    else "${toAdd.size} Artikel für den Wochenplan auf die Liste gesetzt"
                )
            }
        }
    }

    // -----------------------------------------------------------------------
    // Receipts
    // -----------------------------------------------------------------------

    fun importReceiptFromText(rawText: String) {
        val parsed = ReceiptParser.parseReceiptText(rawText)
        _uiState.update { state ->
            state.copy(
                receipts = listOf(parsed) + state.receipts,
                statusMessage = "Bon von ${parsed.store} (${String.format(Locale.GERMANY, "%.2f €", parsed.totalEur)}) erfasst"
            )
        }
        if (isLive()) {
            val (base, token) = currentBase()
            scope.launch {
                val res = apiClient.post(
                    base, token, "/api/receipts",
                    org.json.JSONObject().apply {
                        put("store", parsed.store)
                        put("receipt_date", runCatching {
                            LocalDate.parse(parsed.dateLabel, DateTimeFormatter.ofPattern("dd.MM.yyyy")).toString()
                        }.getOrElse { LocalDate.now().toString() })
                        put("total_cents", (parsed.totalEur * 100).roundToInt())
                        put("raw_text", "")
                        put("items", org.json.JSONArray().apply {
                            parsed.items.forEach { item ->
                                put(org.json.JSONObject().apply {
                                    put("name", item.name)
                                    put("category", item.category)
                                    put("price_cents", (item.priceEur * 100).roundToInt())
                                    put("quantity", 1)
                                })
                            }
                        })
                    }
                )
                res.onFailure { setStatus("Bon konnte nicht gespeichert werden: ${it.message ?: "Unbekannter Fehler"}") }
                refreshConnection()
            }
        }
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    private fun syncRecipeStock(recipes: List<Recipe>, inventory: List<InventoryItem>): List<Recipe> =
        recipes.map { syncSingleRecipeStock(it, inventory) }

    private fun syncSingleRecipeStock(recipe: Recipe, inventory: List<InventoryItem>): Recipe {
        val invNames = inventory.map { it.name.lowercase() }
        return recipe.copy(
            ingredients = recipe.ingredients.map { ing ->
                val ingLower = ing.name.lowercase()
                val available = invNames.any { it.contains(ingLower) || ingLower.contains(it) }
                ing.copy(inStock = available)
            }
        )
    }

    companion object {
        const val PREFS_NAME = "fridgetrack_prefs"
        const val KEY_SERVER_URL = "server_url"
        const val KEY_API_TOKEN = "api_token"
        const val KEY_ALLOW_LAN_CLEARTEXT = "allow_lan_cleartext"
        const val KEY_SERVER_CONFIGURED = "server_configured"
    }
}
