package de.fridgetrack.app.data

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import de.fridgetrack.app.model.AppSettings
import de.fridgetrack.app.model.CategorySpend
import de.fridgetrack.app.model.ConnectionMode
import de.fridgetrack.app.model.InventoryItem
import de.fridgetrack.app.model.MealPlanEntry
import de.fridgetrack.app.model.MealType
import de.fridgetrack.app.model.Receipt
import de.fridgetrack.app.model.ReceiptLineItem
import de.fridgetrack.app.model.Recipe
import de.fridgetrack.app.model.RecipeDraft
import de.fridgetrack.app.model.RecipeIngredient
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
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Collections
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

enum class ConnectionProbeStatus {
    CONNECTED,
    INVALID_URL,
    CLEARTEXT_BLOCKED,
    UNAUTHORIZED,
    FAILED
}

data class ConnectionProbeResult(
    val status: ConnectionProbeStatus,
    val detail: String? = null
) {
    /** Short, actionable German message for the settings dialog. */
    val message: String
        get() = when (status) {
            ConnectionProbeStatus.CONNECTED -> "Verbunden ✓"
            ConnectionProbeStatus.INVALID_URL -> "Ungültige URL"
            ConnectionProbeStatus.CLEARTEXT_BLOCKED ->
                "Klartext für entfernte Hosts blockiert – LAN-Klartext aktivieren oder HTTPS nutzen"
            ConnectionProbeStatus.UNAUTHORIZED -> "Anmeldung erforderlich/401"
            ConnectionProbeStatus.FAILED -> "Verbindung fehlgeschlagen"
        }
}

/**
 * A single durable offline mutation. Operations are stored in an ordered JSON array
 * on device and replayed FIFO once the backend is reachable again.
 */
data class PendingOp(
    val id: String = UUID.randomUUID().toString(),
    val kind: String,
    val payload: JSONObject
)

/** Maps low-level transport/HTTP errors to concise, actionable German sentences. */
fun describeConnectionError(error: Throwable?): String {
    val msg = error?.message.orEmpty()
    return when {
        msg.contains("Ungültige Backend-URL") ||
            msg.contains("Ungültige Anfrage-URL") ||
            msg.contains("Nicht unterstütztes Protokoll") ->
            "Ungültige Server-URL – bitte vollständige Adresse mit http:// oder https:// eingeben."
        msg.contains("Klartext") || msg.contains("Unsichere") ->
            "Klartext-HTTP blockiert: HTTPS verwenden oder „LAN-Klartext erlauben“ aktivieren (nur lokale IPs/*.local)."
        msg.contains("Timeout") || msg.contains("timeout") || msg.contains("Zeitüberschreitung") ->
            "Zeitüberschreitung: Server nicht erreichbar. Adresse, Netzwerk und Firewall prüfen."
        msg.startsWith("HTTP 401") ->
            "Zugang verweigert (401): API-Token bzw. Zugangsdaten prüfen."
        msg.startsWith("HTTP 403") ->
            "Zugriff verweigert (403): Berechtigungen auf dem Server prüfen."
        msg.startsWith("HTTP ") ->
            "Server antwortete mit einem Fehler (${msg.substringBefore(':')}). Bitte Server-Logs prüfen."
        msg.isBlank() || msg.contains("Failed to connect") || msg.contains("Socket") ||
            msg.contains("Unable to resolve") || msg.contains("connect") ->
            "Server nicht erreichbar. Adresse, Netzwerk und Firewall prüfen."
        else -> "Verbindung fehlgeschlagen. Bitte Server-Adresse und Netzwerk prüfen."
    }
}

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
    val backgroundBanner: String? = null,
    /** Number of locally persisted, not-yet-synchronized mutations. */
    val pendingOfflineOps: Int = 0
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
    val apiClient: FridgeApiClient = FridgeApiClient()
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val prefs: SharedPreferences? = context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val tokenCipher: TokenCipher? = prefs?.let { TokenCipher(it) }
    private val outboxFile: File? = context?.let { File(it.filesDir, OUTBOX_FILE_NAME) }
    private val snapshotFile: File? = context?.let { File(it.filesDir, SNAPSHOT_FILE_NAME) }
    private val outboxLock = Any()
    private var pendingOps: MutableList<PendingOp> = mutableListOf()
    /** localId -> serverId for IDs assigned by the backend during outbox replay. */
    private var idMap: MutableMap<String, String> = linkedMapOf()
    /** Monotonic counter bumped whenever authoritative state is fetched; guards stale rollbacks. */
    private var stateGeneration = 0
    private var replaying = false

    private val _uiState = MutableStateFlow(
        FridgeUiState(settings = loadSettings())
    )
    val uiState: StateFlow<FridgeUiState> = _uiState.asStateFlow()

    init {
        apiClient.setAllowLanCleartext(_uiState.value.settings.allowLanCleartext)
        loadPendingOps()
    }

    private var importJobPolling = false

    // Per-item in-flight guard for shopping quantity PUTs; prevents out-of-order writes on rapid taps.
    private val shoppingQtyPending = Collections.synchronizedSet(mutableSetOf<String>())

    init {
        context?.let { registerNetworkCallback(it) }
        loadCachedSnapshot()
        refreshConnection()
    }

    // -----------------------------------------------------------------------
    // Durable local outbox (offline mutations survive app restart)
    // -----------------------------------------------------------------------

    /**
     * Loads the outbox and its localId -> serverId map. A corrupt file is quarantined
     * (never truncated in place) so the user is warned and the broken copy is preserved.
     */
    private fun loadPendingOps() {
        val loaded: Pair<List<PendingOp>, Map<String, String>>
        var corruptWarning: String? = null
        synchronized(outboxLock) {
            val file = outboxFile
            if (file == null || !file.exists()) {
                loaded = emptyList<PendingOp>() to emptyMap()
            } else {
                val text = runCatching { file.readText() }.getOrNull()
                val isLegacyArray = text?.trim()?.startsWith("[") == true
                val root = text?.let { raw ->
                    runCatching { if (isLegacyArray) null else JSONObject(raw) }.getOrNull()
                }
                val legacyArr = text?.let { raw ->
                    runCatching { if (isLegacyArray) JSONArray(raw) else null }.getOrNull()
                }
                if (text == null || (root == null && legacyArr == null)) {
                    corruptWarning = quarantineOutbox(file)
                    loaded = emptyList<PendingOp>() to emptyMap()
                } else {
                    val obj = root
                    val opsArr: JSONArray = obj?.optJSONArray("ops") ?: legacyArr
                        ?: runCatching { JSONArray(obj?.toString().orEmpty()) }.getOrDefault(JSONArray())
                    val map = mutableMapOf<String, String>()
                    obj?.optJSONObject("idMap")?.let { idMapJson ->
                        for (key in idMapJson.keys()) {
                            val value = idMapJson.optString(key, "")
                            if (isValidPathId(key) && value.toLongOrNull() != null) map[key] = value
                        }
                    }
                    // Derive additional mappings from already-executed create ops if present.
                    obj?.optJSONArray("executed")?.let { executed ->
                        for (i in 0 until executed.length()) {
                            val e = executed.optJSONObject(i) ?: continue
                            val local = e.optString("localId", "")
                            val server = e.optString("serverId", "")
                            if (isValidPathId(local) && server.toLongOrNull() != null) map[local] = server
                        }
                    }
                    // Remap loaded ops using the persisted ID map.
                    val previousMap = idMap
                    idMap = map
                    val ops = mutableListOf<PendingOp>()
                    var malformed = 0
                    for (i in 0 until opsArr.length()) {
                        val entry = opsArr.optJSONObject(i)
                        val kind = entry?.optString("kind", "").orEmpty()
                        val payload = entry?.optJSONObject("payload")
                        if (entry == null || kind.isBlank() || payload == null || !isValidPathId(entry.optString("id", ""))) {
                            malformed++
                            continue
                        }
                        val remapped = remapPayloadIds(payload)
                        if (remapped == null) {
                            malformed++
                            continue
                        }
                        ops.add(PendingOp(
                            id = entry.optString("id"),
                            kind = kind,
                            payload = remapped
                        ))
                    }
                    idMap = previousMap
                    if (malformed > 0) {
                        corruptWarning = "$malformed beschädigte Einträge in der lokalen Warteschlange übersprungen."
                    }
                    loaded = ops.toList() to map.toMap()
                }
            }
        }
        synchronized(outboxLock) {
            pendingOps = loaded.first.toMutableList()
            idMap = LinkedHashMap(loaded.second)
        }
        _uiState.update { it.copy(pendingOfflineOps = loaded.first.size) }
        corruptWarning?.let { setStatus(it) }
    }

    /** Moves the broken outbox aside without destroying it and returns a German warning. */
    private fun quarantineOutbox(file: File): String {
        val stamp = java.time.Instant.now().toString().replace(':', '-')
        val backup = File(file.parentFile, "pending_ops.corrupt-$stamp.json")
        return runCatching {
            Files.move(file.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING)
            "Lokale Warteschlange beschädigt – gesicherte Kopie abgelegt, nicht synchronisierte Änderungen können verloren sein"
        }.getOrElse { err ->
            "Lokale Warteschlange beschädigt und konnte nicht gesichert werden: ${err.message ?: "Unbekannter Fehler"}"
        }
    }

    /** Atomic write via temp file + Files.move so a crash never truncates the outbox. */
    private fun persistPendingOps(): Boolean {
        val file = outboxFile ?: return true
        val snapshot = synchronized(outboxLock) {
            JSONObject().apply {
                put("ops", JSONArray().apply {
                    pendingOps.forEach { op ->
                        put(JSONObject().apply {
                            put("id", op.id)
                            put("kind", op.kind)
                            put("payload", op.payload)
                        })
                    }
                })
                put("idMap", JSONObject().apply {
                    idMap.forEach { (k, v) -> put(k, v) }
                })
            }.toString(2)
        }
        val ok = runCatching {
            val tmp = File(file.parentFile, "${file.name}.tmp")
            FileOutputStream(tmp).use { it.write(snapshot.toByteArray(Charsets.UTF_8)) }
            runCatching {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
            }.recoverCatching { atomicErr ->
                if (atomicErr is java.nio.file.AtomicMoveNotSupportedException) {
                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                } else throw atomicErr
            }.onFailure { tmp.delete() }
        }
        if (ok.isFailure) {
            setStatus("Lokale Warteschlange konnte nicht gespeichert werden – Änderungen sind nicht dauerhaft gesichert: ${ok.exceptionOrNull()?.message ?: "Unbekannter Fehler"}")
        }
        _uiState.update { it.copy(pendingOfflineOps = pendingOps.size) }
        return ok.isSuccess
    }

    /** Path-ID guard: only pure numeric server IDs or safe local UUID-like IDs are allowed. */
    private fun isValidPathId(id: String): Boolean =
        id.matches(Regex("^[0-9]+$")) || id.matches(Regex("^[A-Za-z0-9_-]{1,64}$"))

    /** Rejects any ID that could inject path segments or query/fragment parameters. */
    private fun rejectUnsafeId(id: String): String? {
        if (id.isBlank()) return null
        if (!isValidPathId(id) || id.contains("..") || id.contains('/') || id.contains('\\') ||
            id.contains('?') || id.contains('#')) {
            setStatus("Ungültige Artikel-/Rezept-ID – Operation abgelehnt")
            return null
        }
        return id
    }

    /** Resolves a possibly local ID through the persisted idMap, validating both sides. */
    private fun resolveId(raw: String): String? {
        val candidate = rejectUnsafeId(raw) ?: return null
        val mapped = synchronized(outboxLock) { idMap[candidate] }
        val finalId = mapped ?: candidate
        return rejectUnsafeId(finalId)
    }

    /** Returns a copy of the payload with all local ID fields replaced by server IDs, or null if unresolvable. */
    private fun remapPayloadIds(p: JSONObject): JSONObject? {
        val out = JSONObject(p.toString())
        val keys = listOf("itemId", "recipeId", "entryId")
        for (key in keys) {
            if (out.has(key) && !out.isNull(key)) {
                val raw = out.optString(key, "")
                if (raw.isNotBlank()) {
                    val resolved = resolveId(raw) ?: return null
                    out.put(key, resolved)
                }
            }
        }
        // For create ops, remap their local placeholder ID too when a mapping already exists.
        for (key in listOf("id", "localId", "localItemId")) {
            if (out.has(key) && !out.isNull(key)) {
                val raw = out.optString(key, "")
                if (raw.isNotBlank()) {
                    val resolved = synchronized(outboxLock) { idMap[raw] } ?: raw
                    if (rejectUnsafeId(resolved) == null) return null
                    if (key != "localId") out.put(key, resolved)
                }
            }
        }
        return out
    }

    /** Records localId -> serverId and rewrites all remaining queued ops accordingly. */
    private fun recordServerId(localId: String?, serverId: String?) {
        if (localId.isNullOrBlank() || serverId.isNullOrBlank()) return
        if (!isValidPathId(localId) || !isValidPathId(serverId)) return
        if (serverId.toLongOrNull() == null) return
        synchronized(outboxLock) {
            if (idMap[localId] == serverId) return
            idMap[localId] = serverId
            val rewritten = mutableListOf<PendingOp>()
            for (op in pendingOps) {
                val mapped = remapPayloadIds(op.payload)
                if (mapped != null) rewritten.add(op.copy(payload = mapped))
            }
            pendingOps.clear()
            pendingOps.addAll(rewritten)
        }
    }

    /** Extracts the server-assigned numeric id from a create response body. */
    private fun extractServerId(body: String): String? {
        val text = body.trim()
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val candidates = buildList {
            add(root)
            root.optJSONObject("item")?.let { add(it) }
            root.optJSONObject("data")?.let { add(it) }
            if (root.has("items")) {
                runCatching { root.optJSONArray("items")?.optJSONObject(0) }.getOrNull()?.let { add(it) }
            }
        }
        for (obj in candidates) {
            val raw = obj.optString("id", "")
            if (raw.toLongOrNull() != null) return raw
        }
        return null
    }

    /** True when an earlier queued op will already create this local item on the server. */
    private fun hasQueuedCreation(localItemId: String): Boolean = synchronized(outboxLock) {
        pendingOps.any { op ->
            (op.kind == "inventory_add" && op.payload.optString("id") == localItemId) ||
                (op.kind == "scan_event" && op.payload.optString("localItemId") == localItemId)
        }
    }

    private fun enqueue(kind: String, payload: JSONObject) {
        val safe = remapPayloadIds(payload) ?: return
        synchronized(outboxLock) {
            pendingOps.add(PendingOp(kind = kind, payload = safe))
        }
        persistPendingOps()
    }

    /** Status for outbox-backed offline edits: persisted on device, pending server sync. */
    private fun localOnlyStatus(successMessage: String): String =
        if (isLive()) successMessage else "$successMessage – lokal gespeichert (nicht synchronisiert)"

    /** Status for in-memory-only actions: explicitly denies any persistence claim. */
    private fun sessionOnlyStatus(successMessage: String): String =
        if (isLive()) successMessage else "$successMessage – nur in dieser Sitzung, nicht gespeichert"

    /** Discards all queued ops with an explicit status so the UI count matches disk. */
    suspend fun clearPendingOpsWithStatus() {
        synchronized(outboxLock) {
            pendingOps.clear()
            idMap.clear()
        }
        if (persistPendingOps()) {
            setStatus("Lokale Warteschlange geleert – nicht synchronisierte Änderungen wurden verworfen")
        }
    }

    /** Replays queued mutations FIFO against the API, dropping only succeeded ops. */
    private suspend fun replayPendingOps() {
        if (replaying || pendingOps.isEmpty() || !isLive()) return
        replaying = true
        try {
            val (base, token) = currentBase()
            val snapshot = synchronized(outboxLock) { pendingOps.toList() }
            var succeeded = 0
            var failed = false
            var discarded = 0
            for (op in snapshot) {
                val remapped = synchronized(outboxLock) { remapPayloadIds(op.payload) }
                if (remapped == null) {
                    synchronized(outboxLock) { pendingOps.removeAll { it.id == op.id } }
                    discarded++
                    setStatus("Nicht auflösbare lokale Änderung verworfen (${op.kind}) – abhängige Einträge fehlen auf dem Server")
                    continue
                }
                val result = executePendingOp(base, token, op.copy(payload = remapped))
                if (result.isSuccess) {
                    synchronized(outboxLock) { pendingOps.removeAll { it.id == op.id } }
                    succeeded++
                } else if (result.exceptionOrNull() is DeadLetterOp) {
                    synchronized(outboxLock) { pendingOps.removeAll { it.id == op.id } }
                    discarded++
                    setStatus(result.exceptionOrNull()?.message ?: "Nicht synchronisierbare Änderung verworfen")
                } else {
                    failed = true
                    // Preserve order: stop at first failure so later dependent ops do not overtake it.
                    if (result.exceptionOrNull()?.message?.startsWith("HTTP 401") == true) {
                        setStatus("Synchronisierung erforderlich: API-Token prüfen. Änderungen bleiben lokal gespeichert.")
                    } else {
                        setStatus("Offline-Änderungen konnten nicht synchronisiert werden – bleiben lokal gespeichert.")
                    }
                    break
                }
            }
            persistPendingOps()
            if (succeeded > 0 && discarded == 0 && !failed) {
                setStatus("$succeeded lokal gespeicherte Änderung(en) synchronisiert")
            }
        } finally {
            replaying = false
        }
        // Reconcile with authoritative server state after a successful drain.
        if (pendingOps.isEmpty() && isLive()) refreshConnection()
    }

    private class DeadLetterOp(message: String) : IllegalArgumentException(message)

    /** Number of surviving queued ops after a dead-letter removal. */
    private fun remainingPendingOps(): Int = synchronized(outboxLock) { pendingOps.size }

    private suspend fun executePendingOp(base: String, token: String, op: PendingOp): Result<Unit> {
        val p = op.payload
        return when (op.kind) {
            "inventory_add" -> {
                val localId = p.optString("id").takeIf { it.isNotBlank() }
                if (localId != null && rejectUnsafeId(localId) == null) {
                    return Result.failure(DeadLetterOp("Ungültige Artikel-ID in der Warteschlange verworfen"))
                }
                val item = InventoryItem(
                    id = localId.orEmpty(),
                    name = p.optString("name"),
                    category = p.optString("category"),
                    location = runCatching { StorageLocation.valueOf(p.optString("location")) }
                        .getOrDefault(StorageLocation.KUEHLSCHRANK),
                    quantity = p.optInt("quantity", 1),
                    unit = p.optString("unit", "Stk"),
                    daysUntilExpiry = p.optInt("daysUntilExpiry", 7),
                    barcode = p.optString("barcode").takeIf { it.isNotBlank() },
                    isFavorite = p.optBoolean("isFavorite", false),
                    minQuantity = p.optInt("minQuantity", 0)
                )
                apiClient.createItem(base, token, item, p.optString("expiryDate").takeIf { it.isNotBlank() })
                    .onSuccess { body -> recordServerId(localId, extractServerId(body)) }
                    .map { }
            }
            "inventory_delete" -> {
                val itemId = resolveId(p.optString("itemId"))
                    ?: return Result.failure(DeadLetterOp("Artikellöschung ohne auflösbare ID verworfen"))
                apiClient.deleteInventoryItem(base, token, itemId).map { }
            }
            "inventory_adjust" -> {
                val itemId = resolveId(p.optString("itemId"))
                    ?: return Result.failure(DeadLetterOp("Mengenänderung ohne gültige Artikel-ID verworfen"))
                apiClient.post(
                    base, token, "/api/items/$itemId/adjust",
                    JSONObject().apply {
                        put("delta", p.optInt("delta"))
                        put("auto_add_to_shopping", false)
                    }
                ).map { }
            }
            "inventory_update" -> {
                val rawId = p.optString("itemId")
                val resolved = resolveId(rawId)
                    ?: return Result.failure(DeadLetterOp("Artikeländerung ohne auflösbare ID verworfen"))
                val id = resolved.toLongOrNull()
                    ?: return Result.failure(DeadLetterOp("Artikel-ID noch nicht vom Server vergeben – Änderung verworfen"))
                apiClient.updateItem(
                    base, token, id, p.optString("name"),
                    expiryDate = p.optString("expiryDate").takeIf { it.isNotBlank() },
                    clearExpiryDate = p.optBoolean("clearExpiryDate", false),
                    isFavorite = if (p.has("isFavorite")) p.optBoolean("isFavorite") else null,
                    minQuantity = if (p.has("minQuantity")) p.optInt("minQuantity") else null
                ).map { }
            }
            "shopping_add" -> {
                val localId = p.optString("id").takeIf { it.isNotBlank() }
                if (localId != null && rejectUnsafeId(localId) == null) {
                    return Result.failure(DeadLetterOp("Ungültige Einkaufslisten-ID in der Warteschlange verworfen"))
                }
                val item = ShoppingItem(
                    id = localId.orEmpty(),
                    name = p.optString("name"),
                    category = p.optString("category", "Sonstiges"),
                    quantity = p.optInt("quantity", 1),
                    unit = p.optString("unit", "Stk"),
                    checked = p.optBoolean("checked", false)
                )
                apiClient.postShoppingItem(base, token, item)
                    .onSuccess { body -> recordServerId(localId, extractServerId(body)) }
                    .map { }
            }
            "shopping_toggle" -> {
                val itemId = resolveId(p.optString("itemId"))
                    ?: return Result.failure(DeadLetterOp("Einkaufslisten-Änderung ohne auflösbare ID verworfen"))
                apiClient.put(
                    base, token, "/api/shopping/$itemId",
                    JSONObject().apply { put("checked", p.optBoolean("checked")) }
                ).map { }
            }
            "shopping_quantity" -> {
                val itemId = resolveId(p.optString("itemId"))
                    ?: return Result.failure(DeadLetterOp("Mengenänderung ohne auflösbare ID verworfen"))
                apiClient.updateShoppingQuantity(
                    base, token, itemId, p.optInt("quantity", 1)
                ).map { }
            }
            "shopping_delete" -> {
                val itemId = resolveId(p.optString("itemId"))
                    ?: return Result.failure(DeadLetterOp("Einkaufslisten-Löschung ohne auflösbare ID verworfen"))
                apiClient.delete(base, token, "/api/shopping/$itemId").map { }
            }
            "recipe_create" -> {
                val localId = p.optString("localId").takeIf { it.isNotBlank() }
                if (localId != null && rejectUnsafeId(localId) == null) {
                    return Result.failure(DeadLetterOp("Ungültige Rezept-ID in der Warteschlange verworfen"))
                }
                val draft = RecipeDraft(
                    title = p.optString("title"),
                    servings = p.optInt("servings", 2),
                    prepMinutes = p.optInt("prepMinutes", 0),
                    cookMinutes = p.optInt("cookMinutes", 0),
                    description = p.optString("description", ""),
                    ingredients = p.optJSONArray("ingredients")?.let { arr ->
                        (0 until arr.length()).mapNotNull { i ->
                            val io = arr.optJSONObject(i) ?: return@mapNotNull null
                            RecipeIngredient(
                                name = io.optString("name"),
                                amount = io.optString("amount", ""),
                                inStock = io.optBoolean("inStock", false),
                                quantity = io.optDouble("quantity", 1.0),
                                unit = io.optString("unit", "Stk")
                            )
                        }
                    } ?: emptyList(),
                    instructions = p.optString("instructions", "")
                )
                apiClient.createRecipe(base, token, draft)
                    .onSuccess { recipe -> recordServerId(localId, recipe.id) }
                    .map { }
            }
            "recipe_update" -> {
                val recipeId = resolveId(p.optString("recipeId"))
                    ?: return Result.failure(DeadLetterOp("Rezeptänderung ohne auflösbare ID verworfen"))
                val draft = RecipeDraft(
                    title = p.optString("title"),
                    servings = p.optInt("servings", 2),
                    prepMinutes = p.optInt("prepMinutes", 0),
                    cookMinutes = p.optInt("cookMinutes", 0),
                    description = p.optString("description", ""),
                    ingredients = p.optJSONArray("ingredients")?.let { arr ->
                        (0 until arr.length()).mapNotNull { i ->
                            val io = arr.optJSONObject(i) ?: return@mapNotNull null
                            RecipeIngredient(
                                name = io.optString("name"),
                                amount = io.optString("amount", ""),
                                inStock = io.optBoolean("inStock", false),
                                quantity = io.optDouble("quantity", 1.0),
                                unit = io.optString("unit", "Stk")
                            )
                        }
                    } ?: emptyList(),
                    instructions = p.optString("instructions", "")
                )
                apiClient.updateRecipe(base, token, recipeId, draft).map { }
            }
            "meal_plan_add" -> {
                val localId = p.optString("id").takeIf { it.isNotBlank() }
                if (localId != null && rejectUnsafeId(localId) == null) {
                    return Result.failure(DeadLetterOp("Ungültige Essensplan-ID in der Warteschlange verworfen"))
                }
                // Custom-title meals have no recipeId; only resolve it when present.
                val rawRecipeId = p.optString("recipeId").takeIf { it.isNotBlank() }
                val resolvedRecipeId = if (rawRecipeId == null) null else {
                    resolveId(rawRecipeId)
                        ?: return Result.failure(DeadLetterOp("Essensplan-Eintrag ohne auflösbare Rezept-ID verworfen"))
                }
                apiClient.createMealPlanEntry(
                    base, token,
                    MealPlanEntry(
                        id = localId.orEmpty(),
                        date = runCatching { LocalDate.parse(p.optString("date")) }.getOrDefault(LocalDate.now()),
                        mealType = MealType.fromApi(p.optString("mealType")),
                        recipeId = resolvedRecipeId,
                        title = p.optString("title", ""),
                        servings = p.optInt("servings", 2)
                    )
                ).onSuccess { created ->
                    recordServerId(localId, created.id.takeIf { it.toLongOrNull() != null })
                }.map { }
            }
            "meal_plan_delete" -> {
                val entryId = resolveId(p.optString("entryId"))
                    ?: return Result.failure(DeadLetterOp("Essensplan-Löschung ohne auflösbare ID verworfen"))
                apiClient.deleteMealPlanEntry(base, token, entryId)
            }
            "scan_event" -> {
                val code = p.optString("code")
                val mode = if (p.optString("mode").equals("in", ignoreCase = true)) ScanMode.REIN else ScanMode.RAUS
                // Capture the server-assigned item ID for barcode-created items so later
                // rename/update ops on the local inv- UUID target the right server item.
                apiClient.postScan(base, token, code, mode)
                    .onSuccess { scan ->
                        val localItemId = p.optString("localItemId").takeIf { it.isNotBlank() }
                        scan.itemId?.let { serverId -> recordServerId(localItemId, serverId) }
                    }
                    .map { }
            }
            else -> Result.failure(DeadLetterOp("Unbekannte Offline-Operation: ${op.kind}"))
        }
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
                val updatedShopping = shop.getOrNull()?.let { apiClient.parseShopping(it) }
                val updatedRecipes = rec?.let { syncRecipeStock(it, inv ?: _uiState.value.inventory) }
                val updatedPlan = plan.getOrNull()
                val updatedReceipts = rcpts
                _uiState.update { state ->
                    val updatedInv = inv ?: state.inventory
                    stateGeneration++
                    state.copy(
                        connectionMode = ConnectionMode.LIVE,
                        sessionExpired = false,
                        inventory = updatedInv,
                        shoppingList = updatedShopping ?: state.shoppingList,
                        recipes = updatedRecipes ?: syncRecipeStock(state.recipes, updatedInv),
                        mealPlan = updatedPlan ?: state.mealPlan,
                        receipts = updatedReceipts ?: state.receipts
                    )
                }
                saveCachedSnapshot()
                if (errors.isNotEmpty()) {
                    setStatus("Backend-Fehler beim Laden: ${errors.joinToString(", ")}")
                }
                replayPendingOps()
            } else {
                _uiState.update { it.copy(connectionMode = ConnectionMode.OFFLINE) }
            }
        }
    }

    private fun isUnauthorized(error: Throwable?): Boolean =
        error?.message?.startsWith("HTTP 401") == true

    // -----------------------------------------------------------------------
    // Offline read cache & automatic reconnect
    // -----------------------------------------------------------------------

    /**
     * Persists authoritative read data as a JSON snapshot so an offline launch
     * still shows the last known inventory, shopping list, recipes, meal plan and receipts.
     */
    private fun saveCachedSnapshot() {
        val file = snapshotFile ?: return
        val state = _uiState.value
        val json = JSONObject().apply {
            put("inventory", JSONArray().apply {
                state.inventory.forEach { item ->
                    put(JSONObject().apply {
                        put("id", item.id)
                        put("name", item.name)
                        put("category", item.category)
                        put("location", item.location.name)
                        put("quantity", item.quantity)
                        put("unit", item.unit)
                        put("daysUntilExpiry", item.daysUntilExpiry)
                        if (item.barcode != null) put("barcode", item.barcode)
                        put("isFavorite", item.isFavorite)
                        put("minQuantity", item.minQuantity)
                    })
                }
            })
            put("shopping", JSONArray().apply {
                state.shoppingList.forEach { item ->
                    put(JSONObject().apply {
                        put("id", item.id)
                        put("name", item.name)
                        put("category", item.category)
                        put("quantity", item.quantity)
                        put("unit", item.unit)
                        put("checked", item.checked)
                    })
                }
            })
            put("recipes", JSONArray().apply {
                state.recipes.forEach { recipe ->
                    put(JSONObject().apply {
                        put("id", recipe.id)
                        put("title", recipe.title)
                        put("durationMinutes", recipe.durationMinutes)
                        put("servings", recipe.servings)
                        put("instructions", recipe.instructions)
                        put("description", recipe.description)
                        put("expiringMatchCount", recipe.expiringMatchCount)
                        put("expiringIngredients", JSONArray().apply {
                            recipe.expiringIngredients.forEach { put(it) }
                        })
                        put("ingredients", JSONArray().apply {
                            recipe.ingredients.forEach { ing ->
                                put(JSONObject().apply {
                                    put("name", ing.name)
                                    put("amount", ing.amount)
                                    put("inStock", ing.inStock)
                                    put("quantity", ing.quantity)
                                    put("unit", ing.unit)
                                })
                            }
                        })
                    })
                }
            })
            put("mealPlan", JSONArray().apply {
                state.mealPlan.forEach { entry ->
                    put(JSONObject().apply {
                        put("id", entry.id)
                        put("date", entry.date.toString())
                        put("mealType", entry.mealType.name)
                        if (entry.recipeId != null) put("recipeId", entry.recipeId)
                        put("title", entry.title)
                        put("servings", entry.servings)
                    })
                }
            })
            put("receipts", JSONArray().apply {
                state.receipts.forEach { receipt ->
                    put(JSONObject().apply {
                        put("id", receipt.id)
                        put("store", receipt.store)
                        put("dateLabel", receipt.dateLabel)
                        put("totalEur", receipt.totalEur)
                        put("fromOcr", receipt.fromOcr)
                        put("items", JSONArray().apply {
                            receipt.items.forEach { item ->
                                put(JSONObject().apply {
                                    put("name", item.name)
                                    put("category", item.category)
                                    put("priceEur", item.priceEur)
                                })
                            }
                        })
                    })
                }
            })
        }
        runCatching {
            val tmp = File(file.parentFile, "${file.name}.tmp")
            FileOutputStream(tmp).use { it.write(json.toString().toByteArray(Charsets.UTF_8)) }
            runCatching {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
            }.recoverCatching { err ->
                if (err is java.nio.file.AtomicMoveNotSupportedException) {
                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                } else throw err
            }.onFailure { tmp.delete() }
        }
    }

    /** Loads the last successful read snapshot on startup; corrupt snapshots are ignored. */
    private fun loadCachedSnapshot() {
        val file = snapshotFile ?: return
        if (!file.exists()) return
        runCatching {
            val obj = JSONObject(file.readText())
            val inventory = obj.optJSONArray("inventory")?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    InventoryItem(
                        id = o.optString("id", "api-$i"),
                        name = o.optString("name", "Artikel"),
                        category = o.optString("category", "Sonstiges"),
                        location = runCatching { StorageLocation.valueOf(o.optString("location")) }
                            .getOrDefault(StorageLocation.KUEHLSCHRANK),
                        quantity = o.optInt("quantity", 1),
                        unit = o.optString("unit", "Stk"),
                        daysUntilExpiry = o.optInt("daysUntilExpiry", 30),
                        barcode = o.optString("barcode", "").takeIf { it.isNotBlank() },
                        isFavorite = o.optBoolean("isFavorite", false),
                        minQuantity = o.optInt("minQuantity", 0)
                    )
                }
            }.orEmpty()
            val shopping = obj.optJSONArray("shopping")?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    ShoppingItem(
                        id = o.optString("id", "shop-$i"),
                        name = o.optString("name", "Artikel"),
                        category = o.optString("category", "Sonstiges"),
                        quantity = o.optInt("quantity", 1),
                        unit = o.optString("unit", "Stk"),
                        checked = o.optBoolean("checked", false)
                    )
                }
            }.orEmpty()
            val recipes = obj.optJSONArray("recipes")?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    val ingredients = o.optJSONArray("ingredients")?.let { ia ->
                        (0 until ia.length()).mapNotNull { j ->
                            val io = ia.optJSONObject(j) ?: return@mapNotNull null
                            RecipeIngredient(
                                name = io.optString("name", "Zutat"),
                                amount = io.optString("amount", ""),
                                inStock = io.optBoolean("inStock", false),
                                quantity = io.optDouble("quantity", 1.0),
                                unit = io.optString("unit", "Stk")
                            )
                        }
                    }.orEmpty()
                    val expiring = o.optJSONArray("expiringIngredients")?.let { ea ->
                        (0 until ea.length()).mapNotNull { k -> ea.optString(k, "").takeIf { it.isNotBlank() } }
                    }.orEmpty()
                    Recipe(
                        id = o.optString("id", "rec-$i"),
                        title = o.optString("title", "Rezept"),
                        durationMinutes = o.optInt("durationMinutes", 20),
                        servings = o.optInt("servings", 2),
                        ingredients = ingredients,
                        instructions = o.optString("instructions", ""),
                        description = o.optString("description", ""),
                        expiringMatchCount = o.optInt("expiringMatchCount", 0),
                        expiringIngredients = expiring
                    )
                }
            }.orEmpty()
            val mealPlan = obj.optJSONArray("mealPlan")?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    val date = runCatching { LocalDate.parse(o.optString("date")) }
                        .getOrDefault(LocalDate.now())
                    MealPlanEntry(
                        id = o.optString("id", "plan-$i"),
                        date = date,
                        mealType = runCatching { MealType.valueOf(o.optString("mealType")) }
                            .getOrDefault(MealType.ABEND),
                        recipeId = o.optString("recipeId", "").takeIf { it.isNotBlank() },
                        title = o.optString("title", ""),
                        servings = o.optInt("servings", 2)
                    )
                }
            }.orEmpty()
            val receipts = obj.optJSONArray("receipts")?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    val items = o.optJSONArray("items")?.let { ia ->
                        (0 until ia.length()).mapNotNull { j ->
                            val io = ia.optJSONObject(j) ?: return@mapNotNull null
                            ReceiptLineItem(
                                name = io.optString("name", "Artikel"),
                                category = io.optString("category", "Sonstiges"),
                                priceEur = io.optDouble("priceEur", 0.0)
                            )
                        }
                    }.orEmpty()
                    Receipt(
                        id = o.optString("id", "rcpt-$i"),
                        store = o.optString("store", "Supermarkt"),
                        dateLabel = o.optString("dateLabel", ""),
                        totalEur = o.optDouble("totalEur", 0.0),
                        items = items,
                        fromOcr = o.optBoolean("fromOcr", false)
                    )
                }
            }.orEmpty()
            _uiState.update {
                it.copy(
                    inventory = inventory,
                    shoppingList = shopping,
                    recipes = syncRecipeStock(recipes, inventory),
                    mealPlan = mealPlan,
                    receipts = receipts
                )
            }
        }
    }

    /** Automatically retries connection when the device regains network access while OFFLINE. */
    private fun registerNetworkCallback(context: Context) {
        val cm = runCatching {
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        }.getOrNull() ?: return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching {
            cm.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (_uiState.value.connectionMode == ConnectionMode.OFFLINE) {
                        refreshConnection()
                    }
                }
            })
        }
    }

    /** Registers a new account on the configured backend and persists the returned session token. */
    suspend fun registerAccount(username: String, password: String): Result<String> {
        val (base, _) = currentBase()
        return apiClient.registerAccount(base, username, password).onSuccess { token ->
            setSessionToken(token)
        }
    }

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

    /**
     * Explicit connection probe for the settings dialog. Uses the same auth-config
     * + health endpoints as [refreshConnection], but returns a categorized result
     * so the UI can explain why a self-hosted server could not be reached.
     */
    suspend fun probeConnection(settings: AppSettings): ConnectionProbeResult {
        apiClient.setAllowLanCleartext(settings.allowLanCleartext)
        val auth = apiClient.getAuthConfig(settings.serverUrl, settings.apiToken)
        auth.exceptionOrNull()?.let { return classifyProbeError(it) }
        val health = apiClient.get(settings.serverUrl, settings.apiToken, "/api/health")
        health.exceptionOrNull()?.let { return classifyProbeError(it) }
        if (auth.getOrNull()?.authRequired == true && settings.apiToken.isBlank()) {
            return ConnectionProbeResult(ConnectionProbeStatus.UNAUTHORIZED)
        }
        return ConnectionProbeResult(ConnectionProbeStatus.CONNECTED)
    }

    private fun classifyProbeError(error: Throwable): ConnectionProbeResult {
        val msg = error.message.orEmpty()
        return when {
            msg.contains("Ungültige Backend-URL") ||
                msg.contains("Ungültige Anfrage-URL") ||
                msg.contains("Nicht unterstütztes Protokoll") ->
                ConnectionProbeResult(ConnectionProbeStatus.INVALID_URL, msg)
            msg.contains("Klartext") || msg.contains("Unsichere") ->
                ConnectionProbeResult(ConnectionProbeStatus.CLEARTEXT_BLOCKED, msg)
            msg.startsWith("HTTP 401") ->
                ConnectionProbeResult(ConnectionProbeStatus.UNAUTHORIZED, msg)
            else -> ConnectionProbeResult(ConnectionProbeStatus.FAILED, msg)
        }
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

    /**
     * Rolls back an optimistic UI mutation when a LIVE API write fails, but only
     * if no concurrent refreshConnection() has replaced state since the write began.
     * Shows an actionable German message instead of letting the UI lie about the result.
     */
    private fun failLiveWrite(action: String, error: Throwable?, generation: Int, restore: () -> Unit) {
        if (_uiState.value.connectionMode == ConnectionMode.LIVE && stateGeneration > generation) {
            // Authoritative data was fetched in the meantime; re-fetch instead of rolling back.
            setStatus("$action konnte nicht gespeichert werden: ${describeConnectionError(error)} – Serverstand wird neu geladen")
            refreshConnection()
            return
        }
        restore()
        setStatus("$action konnte nicht gespeichert werden: ${describeConnectionError(error)}")
    }

    // -----------------------------------------------------------------------
    // Inventory
    // -----------------------------------------------------------------------

    fun adjustInventoryQuantity(itemId: String, delta: Int) {
        val previous = _uiState.value.inventory
        val item = previous.firstOrNull { it.id == itemId } ?: return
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
        if (isLive() && itemId.toIntOrNull() != null) {
            val (base, token) = currentBase()
            val generation = stateGeneration
            scope.launch {
                apiClient.post(
                    base, token, "/api/items/$itemId/adjust",
                    org.json.JSONObject().apply {
                        put("delta", delta)
                        put("auto_add_to_shopping", false)
                    }
                ).onFailure { err ->
                    failLiveWrite("Menge", err, generation) {
                        _uiState.update { it.copy(inventory = previous, recipes = syncRecipeStock(it.recipes, previous)) }
                    }
                }
            }
        } else if (itemId.toIntOrNull() != null) {
            enqueue("inventory_adjust", JSONObject().apply {
                put("itemId", itemId)
                put("delta", delta)
            })
            setStatus(localOnlyStatus("Menge lokal geändert"))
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
        val expiryDate = LocalDatePlus(newItem.daysUntilExpiry)
        val previous = _uiState.value.inventory
        _uiState.update { state ->
            val updated = listOf(newItem) + state.inventory
            state.copy(
                inventory = updated,
                recipes = syncRecipeStock(state.recipes, updated),
                statusMessage = localOnlyStatus("${newItem.name} hinzugefügt")
            )
        }
        if (isLive()) {
            val (base, token) = currentBase()
            val generation = stateGeneration
            scope.launch {
                apiClient.createItem(base, token, newItem, expiryDate = expiryDate)
                    .onFailure { err ->
                        failLiveWrite("Artikel", err, generation) {
                            _uiState.update { it.copy(inventory = previous, recipes = syncRecipeStock(it.recipes, previous)) }
                        }
                    }
                refreshConnection()
            }
        } else {
            enqueue("inventory_add", JSONObject().apply {
                put("id", newItem.id)
                put("name", newItem.name)
                put("category", newItem.category)
                put("location", newItem.location.name)
                put("quantity", newItem.quantity)
                put("unit", newItem.unit)
                put("daysUntilExpiry", newItem.daysUntilExpiry)
                put("expiryDate", expiryDate)
                put("barcode", newItem.barcode.orEmpty())
                put("isFavorite", newItem.isFavorite)
                put("minQuantity", newItem.minQuantity)
            })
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
                "Server nicht erreichbar – lokal $actionLabel (nicht synchronisiert). Artikel kann jetzt umbenannt werden."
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
        if (offline) {
            enqueue("scan_event", JSONObject().apply {
                put("code", code)
                put("mode", if (currentMode == ScanMode.REIN) "in" else "out")
                if (currentMode == ScanMode.REIN && existing == null) {
                    put("localItemId", localId)
                }
            })
        }
    }

    fun renameItem(id: String, newName: String, onResult: (Result<Unit>) -> Unit = {}) {
        updateItem(id, newName, expiryDate = null, updateExpiry = false, onResult = onResult)
    }

    fun toggleFavorite(itemId: String, onResult: (Result<Unit>) -> Unit = {}) {
        val current = _uiState.value.inventory.firstOrNull { it.id == itemId } ?: return
        val nextFavorite = !current.isFavorite
        val previous = _uiState.value.inventory
        val label = if (nextFavorite) "${current.name} als Favorit markiert" else "Favorit für ${current.name} entfernt"
        _uiState.update { state ->
            state.copy(
                inventory = state.inventory.map {
                    if (it.id == itemId) it.copy(isFavorite = nextFavorite) else it
                },
                statusMessage = localOnlyStatus(label)
            )
        }
        persistItemFlags(itemId, current.name, isFavorite = nextFavorite, previous = previous, onResult = onResult)
    }

    private fun persistItemFlags(
        itemId: String,
        name: String,
        isFavorite: Boolean? = null,
        minQuantity: Int? = null,
        previous: List<InventoryItem> = _uiState.value.inventory,
        onResult: (Result<Unit>) -> Unit = {}
    ) {
        val numericId = itemId.toLongOrNull()
        if (isLive() && numericId != null) {
            val (base, token) = currentBase()
            val generation = stateGeneration
            scope.launch {
                val res = apiClient.updateItem(
                    base, token, numericId, name,
                    isFavorite = isFavorite,
                    minQuantity = minQuantity
                )
                res.onFailure { err ->
                    failLiveWrite("Artikel", err, generation) {
                        _uiState.update { it.copy(inventory = previous, recipes = syncRecipeStock(it.recipes, previous)) }
                    }
                }
                onResult(res.map { })
            }
        } else if (numericId != null) {
            enqueue("inventory_update", JSONObject().apply {
                put("itemId", itemId)
                put("name", name)
                if (isFavorite != null) put("isFavorite", isFavorite)
                if (minQuantity != null) put("minQuantity", minQuantity)
            })
            onResult(Result.success(Unit))
        } else {
            // Locally created item not yet on the server: enqueue full creation after sync.
            val item = previous.firstOrNull { it.id == itemId }
            if (item != null && !hasQueuedCreation(itemId)) {
                enqueue("inventory_add", JSONObject().apply {
                    put("id", item.id)
                    put("name", item.name)
                    put("category", item.category)
                    put("location", item.location.name)
                    put("quantity", item.quantity)
                    put("unit", item.unit)
                    put("daysUntilExpiry", item.daysUntilExpiry)
                    put("expiryDate", LocalDatePlus(item.daysUntilExpiry))
                    put("isFavorite", item.isFavorite)
                    put("minQuantity", item.minQuantity)
                })
            }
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
        val previous = _uiState.value.inventory
        val previousScanHistory = _uiState.value.scanHistory
        val item = previous.firstOrNull { it.id == id }
        val actionLabel = if (updateExpiry) "Artikel aktualisiert" else "Umbenannt in $trimmed"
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
                statusMessage = localOnlyStatus(actionLabel)
            )
        }
        val numericId = id.toLongOrNull()
        if (isLive() && numericId != null) {
            val (base, token) = currentBase()
            val generation = stateGeneration
            scope.launch {
                val res = apiClient.updateItem(
                    base, token, numericId, trimmed,
                    expiryDate = normalizedDate,
                    clearExpiryDate = updateExpiry && normalizedDate == null,
                    isFavorite = isFavorite,
                    minQuantity = minQuantity
                )
                res.onFailure { err ->
                    failLiveWrite("Artikel", err, generation) {
                        _uiState.update {
                            it.copy(
                                inventory = previous,
                                scanHistory = previousScanHistory,
                                recipes = syncRecipeStock(it.recipes, previous)
                            )
                        }
                    }
                }
                refreshConnection()
                onResult(res.map { })
            }
        } else if (numericId != null) {
            enqueue("inventory_update", JSONObject().apply {
                put("itemId", id)
                put("name", trimmed)
                if (updateExpiry) {
                    if (normalizedDate != null) put("expiryDate", normalizedDate)
                    else put("clearExpiryDate", true)
                }
                if (isFavorite != null) put("isFavorite", isFavorite)
                if (minQuantity != null) put("minQuantity", minQuantity)
            })
            onResult(Result.success(Unit))
        } else {
            val updatedItem = _uiState.value.inventory.firstOrNull { it.id == id }
            if (updatedItem != null && !hasQueuedCreation(id)) {
                enqueue("inventory_add", JSONObject().apply {
                    put("id", updatedItem.id)
                    put("name", updatedItem.name)
                    put("category", updatedItem.category)
                    put("location", updatedItem.location.name)
                    put("quantity", updatedItem.quantity)
                    put("unit", updatedItem.unit)
                    put("daysUntilExpiry", updatedItem.daysUntilExpiry)
                    put("expiryDate", LocalDatePlus(updatedItem.daysUntilExpiry))
                    put("isFavorite", updatedItem.isFavorite)
                    put("minQuantity", updatedItem.minQuantity)
                })
            }
            onResult(Result.success(Unit))
        }
    }

    // -----------------------------------------------------------------------
    // Shopping list
    // -----------------------------------------------------------------------

    fun toggleShoppingItem(itemId: String) {
        val previous = _uiState.value.shoppingList
        val item = previous.firstOrNull { it.id == itemId } ?: return
        val nextChecked = !item.checked
        _uiState.update { state ->
            state.copy(
                shoppingList = state.shoppingList.map {
                    if (it.id == itemId) it.copy(checked = nextChecked) else it
                }
            )
        }
        if (isLive() && itemId.toIntOrNull() != null) {
            val (base, token) = currentBase()
            val generation = stateGeneration
            scope.launch {
                apiClient.put(
                    base, token, "/api/shopping/$itemId",
                    org.json.JSONObject().apply { put("checked", nextChecked) }
                ).onFailure { err ->
                    failLiveWrite("Einkaufsliste", err, generation) {
                        _uiState.update { it.copy(shoppingList = previous) }
                    }
                }
            }
        } else if (itemId.toIntOrNull() != null) {
            enqueue("shopping_toggle", JSONObject().apply {
                put("itemId", itemId)
                put("checked", nextChecked)
            })
        }
    }

    fun adjustShoppingQuantity(itemId: String, delta: Int) {
        val previous = _uiState.value.shoppingList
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
            val generation = stateGeneration
            scope.launch {
                try {
                    apiClient.updateShoppingQuantity(base, token, itemId, newQuantity)
                        .onFailure { err ->
                            failLiveWrite("Menge", err, generation) {
                                _uiState.update { it.copy(shoppingList = previous) }
                            }
                            refreshConnection()
                        }
                } finally {
                    shoppingQtyPending.remove(itemId)
                }
            }
        } else {
            shoppingQtyPending.remove(itemId)
            if (itemId.toIntOrNull() != null) {
                enqueue("shopping_quantity", JSONObject().apply {
                    put("itemId", itemId)
                    put("quantity", newQuantity)
                })
            }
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
        val previous = _uiState.value.shoppingList
        _uiState.update { state ->
            state.copy(
                shoppingList = listOf(newItem) + state.shoppingList,
                statusMessage = localOnlyStatus("${newItem.name} auf Einkaufsliste")
            )
        }
        if (isLive()) {
            val (base, token) = currentBase()
            val generation = stateGeneration
            scope.launch {
                apiClient.postShoppingItem(base, token, newItem)
                    .onFailure { err ->
                        failLiveWrite("Artikel", err, generation) {
                            _uiState.update { it.copy(shoppingList = previous) }
                        }
                    }
                refreshConnection()
            }
        } else {
            enqueue("shopping_add", JSONObject().apply {
                put("id", newItem.id)
                put("name", newItem.name)
                put("category", newItem.category)
                put("quantity", newItem.quantity)
                put("unit", newItem.unit)
                put("checked", newItem.checked)
            })
        }
    }

    fun removeShoppingItem(itemId: String) {
        val previous = _uiState.value.shoppingList
        val removed = previous.firstOrNull { it.id == itemId } ?: return
        _uiState.update { state ->
            state.copy(
                shoppingList = state.shoppingList.filterNot { it.id == itemId },
                statusMessage = localOnlyStatus("${removed.name} entfernt")
            )
        }
        if (isLive() && itemId.toIntOrNull() != null) {
            val (base, token) = currentBase()
            val generation = stateGeneration
            scope.launch {
                apiClient.delete(base, token, "/api/shopping/$itemId")
                    .onFailure { err ->
                        failLiveWrite("Artikel", err, generation) {
                            _uiState.update { it.copy(shoppingList = previous) }
                        }
                    }
            }
        } else if (itemId.toIntOrNull() != null) {
            enqueue("shopping_delete", JSONObject().apply { put("itemId", itemId) })
        } else {
            // Local-only item: remove its queued creation from the outbox.
            synchronized(outboxLock) {
                pendingOps.removeAll { op ->
                    op.kind == "shopping_add" && op.payload.optString("id") == itemId
                }
            }
            persistPendingOps()
        }
    }

    fun completeShoppingTrip() = completeShoppingTrip(store = null, totalCents = null)

    fun completeShoppingTrip(store: String? = null, totalCents: Int? = null) {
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
                statusMessage = sessionOnlyStatus("${checkedItems.size} Artikel in den Kühlschrank übernommen")
            )
        }
        if (isLive()) {
            val (base, token) = currentBase()
            scope.launch {
                val payload = JSONObject().apply {
                    if (!store.isNullOrBlank()) put("store", store.trim())
                    if (totalCents != null && totalCents >= 0) put("total_cents", totalCents)
                }
                apiClient.post(base, token, "/api/shopping/checkout", payload)
                    .onFailure { setStatus("Einkauf konnte nicht übernommen werden: ${it.message ?: "Unbekannter Fehler"}") }
                refreshConnection()
            }
        }
    }

    /** Deletes an inventory item on the backend (and locally), with an outbox op when offline. */
    fun deleteInventoryItem(id: String) {
        val previous = _uiState.value.inventory
        val removed = previous.firstOrNull { it.id == id } ?: return
        _uiState.update { state ->
            val updated = state.inventory.filterNot { it.id == id }
            state.copy(
                inventory = updated,
                recipes = syncRecipeStock(state.recipes, updated),
                statusMessage = localOnlyStatus("${removed.name} gelöscht")
            )
        }
        val serverId = resolveId(id)
        if (isLive() && serverId != null) {
            val (base, token) = currentBase()
            val generation = stateGeneration
            scope.launch {
                apiClient.deleteInventoryItem(base, token, serverId)
                    .onFailure { err ->
                        failLiveWrite("Artikel", err, generation) {
                            _uiState.update { it.copy(inventory = previous, recipes = syncRecipeStock(it.recipes, previous)) }
                        }
                    }
                refreshConnection()
            }
        } else if (serverId != null) {
            enqueue("inventory_delete", JSONObject().apply { put("itemId", id) })
        } else {
            synchronized(outboxLock) {
                pendingOps.removeAll { op ->
                    op.kind == "inventory_add" && op.payload.optString("id") == id
                }
            }
            persistPendingOps()
        }
    }

    /** Deletes a receipt on the backend (and locally). */
    fun deleteReceipt(id: String, onResult: (Result<Unit>) -> Unit = {}) {
        if (rejectUnsafeId(id) == null) {
            onResult(Result.failure(IllegalArgumentException("Ungültige Bon-ID")))
            return
        }
        val previous = _uiState.value.receipts
        if (previous.none { it.id == id }) {
            onResult(Result.failure(IllegalArgumentException("Bon nicht gefunden")))
            return
        }
        _uiState.update { state ->
            state.copy(
                receipts = state.receipts.filterNot { it.id == id },
                statusMessage = localOnlyStatus("Bon gelöscht")
            )
        }
        val serverId = resolveId(id)
        if (isLive() && serverId != null) {
            val (base, token) = currentBase()
            scope.launch {
                val res = apiClient.deleteReceipt(base, token, serverId).map { }
                res.onFailure { err ->
                    _uiState.update { it.copy(receipts = previous) }
                    setStatus("Bon konnte nicht gelöscht werden: ${describeConnectionError(err)}")
                }
                onResult(res)
                refreshConnection()
            }
        } else {
            onResult(Result.success(Unit))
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
                    sessionOnlyStatus("${toAdd.size} fehlende Zutat(en) für $servings Personen auf die Liste gesetzt")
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
                statusMessage = sessionOnlyStatus("${recipe.title} für $servings Personen als gekocht verbucht")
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
        val previous = _uiState.value.recipes
        _uiState.update { state ->
            state.copy(
                recipes = listOf(syncSingleRecipeStock(localRecipe, state.inventory)) + state.recipes,
                statusMessage = localOnlyStatus("${localRecipe.title} gespeichert")
            )
        }
        if (isLive()) {
            val (base, token) = currentBase()
            val generation = stateGeneration
            scope.launch {
                val res = apiClient.createRecipe(base, token, draft)
                res.onFailure { err ->
                    failLiveWrite("Rezept", err, generation) {
                        _uiState.update { it.copy(recipes = previous) }
                    }
                }
                refreshConnection()
                onResult(res.map { it.id })
            }
        } else {
            enqueue("recipe_create", JSONObject().apply {
                put("localId", localId)
                put("title", draft.title.trim())
                put("servings", draft.servings.coerceAtLeast(1))
                put("prepMinutes", draft.prepMinutes)
                put("cookMinutes", draft.cookMinutes)
                put("description", draft.description)
                put("instructions", draft.instructions)
                put("ingredients", JSONArray().apply {
                    draft.ingredients.forEach { ing ->
                        put(JSONObject().apply {
                            put("name", ing.name)
                            put("amount", ing.amount)
                            put("quantity", ing.quantity)
                            put("unit", ing.unit)
                        })
                    }
                })
            })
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
            state.copy(recipes = updated, statusMessage = if (isLive() || resolveId(id)?.toLongOrNull() != null) {
                localOnlyStatus("${draft.title.trim()} aktualisiert")
            } else {
                sessionOnlyStatus("${draft.title.trim()} aktualisiert")
            })
        }
        val numericId = resolveId(id)?.toLongOrNull()
        if (isLive() && numericId != null) {
            val (base, token) = currentBase()
            scope.launch {
                val res = apiClient.updateRecipe(base, token, numericId.toString(), draft)
                res.onFailure { setStatus("Rezept konnte nicht aktualisiert werden: ${it.message ?: "Unbekannter Fehler"}") }
                refreshConnection()
                onResult(res.map { })
            }
        } else if (numericId != null) {
            enqueue("recipe_update", JSONObject().apply {
                put("recipeId", id)
                put("title", draft.title.trim())
                put("servings", draft.servings.coerceAtLeast(1))
                put("prepMinutes", draft.prepMinutes)
                put("cookMinutes", draft.cookMinutes)
                put("description", draft.description)
                put("instructions", draft.instructions)
                put("ingredients", JSONArray().apply {
                    draft.ingredients.forEach { ing ->
                        put(JSONObject().apply {
                            put("name", ing.name)
                            put("amount", ing.amount)
                            put("quantity", ing.quantity)
                            put("unit", ing.unit)
                        })
                    }
                })
            })
            onResult(Result.success(Unit))
        } else {
            // Locally created recipe: its queued recipe_create already carries the new draft.
            onResult(Result.success(Unit))
        }
    }

    fun deleteRecipe(recipeId: String) {
        val title = _uiState.value.recipes.firstOrNull { it.id == recipeId }?.title.orEmpty()
        if (rejectUnsafeId(recipeId) == null) return
        _uiState.update { state ->
            state.copy(
                recipes = state.recipes.filterNot { it.id == recipeId },
                mealPlan = state.mealPlan.filterNot { it.recipeId == recipeId },
                statusMessage = sessionOnlyStatus("$title gelöscht")
            )
        }
        val serverId = resolveId(recipeId)?.toLongOrNull()
        if (isLive() && serverId != null) {
            val (base, token) = currentBase()
            scope.launch {
                apiClient.deleteRecipe(base, token, serverId.toString())
                    .onFailure { setStatus("Rezept konnte nicht gelöscht werden: ${it.message ?: "Unbekannter Fehler"}") }
                refreshConnection()
            }
        } else {
            // Offline-created recipe: remove its queued creation and every op depending on it
            // so the recipe cannot resurrect on reconnect.
            synchronized(outboxLock) {
                pendingOps.removeAll { op ->
                    when (op.kind) {
                        "recipe_create" -> op.payload.optString("localId") == recipeId
                        "recipe_update", "meal_plan_add" -> op.payload.optString("recipeId") == recipeId
                        else -> false
                    }
                }
                if (idMap.remove(recipeId) != null) {
                    // Drop ops that referenced IDs mapped from this recipe.
                    pendingOps.removeAll { op ->
                        listOf("itemId", "recipeId", "entryId").any { key ->
                            op.payload.optString(key) == recipeId
                        }
                    }
                }
            }
            persistPendingOps()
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
            onResult(remote.recover { RecipeTextParser.parse(rawText) })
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
        if (importJobPolling) {
            setStatus("Ein Rezept wird bereits im Hintergrund importiert…")
            return
        }
        importJobPolling = true
        _uiState.update { it.copy(backgroundBanner = "Rezept wird im Hintergrund extrahiert…") }
        val (base, token) = currentBase()
        scope.launch {
            try {
                if (_uiState.value.connectionMode == ConnectionMode.CHECKING) {
                    // Startup probe may still be in flight; give it a brief chance to settle.
                    for (i in 0 until 30) {
                        if (isLive()) break
                        if (_uiState.value.connectionMode == ConnectionMode.OFFLINE) break
                        delay(100)
                    }
                }
                if (!isLive()) {
                    setStatus("Hintergrund-Import benötigt eine Verbindung zum Backend")
                    return@launch
                }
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
            } catch (err: Throwable) {
                setStatus("Hintergrund-Import fehlgeschlagen: ${err.message ?: "Unbekannter Fehler"}")
            } finally {
                importJobPolling = false
                // Never leave the "extracting…" banner stuck on any failure path.
                _uiState.update { it.copy(backgroundBanner = null) }
            }
        }
    }

    // -----------------------------------------------------------------------
    // Meal plan (v2)
    // -----------------------------------------------------------------------

    fun addMealPlanEntry(entry: MealPlanEntry) {
        val local = entry.copy(id = entry.id.ifBlank { "plan-${UUID.randomUUID().toString().take(8)}" })
        val previous = _uiState.value.mealPlan
        _uiState.update { state ->
            state.copy(
                mealPlan = state.mealPlan + local,
                statusMessage = localOnlyStatus("${local.mealType.label} für ${local.date} geplant")
            )
        }
        if (isLive()) {
            val (base, token) = currentBase()
            val generation = stateGeneration
            scope.launch {
                apiClient.createMealPlanEntry(base, token, local)
                    .onFailure { err ->
                        failLiveWrite("Mahlzeit", err, generation) {
                            _uiState.update { it.copy(mealPlan = previous) }
                        }
                    }
                refreshConnection()
            }
        } else {
            enqueue("meal_plan_add", JSONObject().apply {
                put("id", local.id)
                put("date", local.date.toString())
                put("mealType", local.mealType.apiValue)
                put("recipeId", local.recipeId.orEmpty())
                put("title", local.title)
                put("servings", local.servings)
            })
        }
    }

    fun deleteMealPlanEntry(entryId: String) {
        val previous = _uiState.value.mealPlan
        val removed = previous.firstOrNull { it.id == entryId } ?: return
        _uiState.update { state ->
            state.copy(
                mealPlan = state.mealPlan.filterNot { it.id == entryId },
                statusMessage = localOnlyStatus("Mahlzeit entfernt")
            )
        }
        if (isLive() && entryId.toIntOrNull() != null) {
            val (base, token) = currentBase()
            val generation = stateGeneration
            scope.launch {
                apiClient.deleteMealPlanEntry(base, token, entryId)
                    .onFailure { err ->
                        failLiveWrite("Mahlzeit", err, generation) {
                            _uiState.update { it.copy(mealPlan = previous) }
                        }
                    }
                refreshConnection()
            }
        } else if (entryId.toIntOrNull() != null) {
            enqueue("meal_plan_delete", JSONObject().apply { put("entryId", entryId) })
        } else {
            synchronized(outboxLock) {
                pendingOps.removeAll { it.kind == "meal_plan_add" && it.payload.optString("id") == entryId }
            }
            persistPendingOps()
        }
    }

    fun createWeeklyShoppingList() = createWeeklyShoppingList(startDate = null, endDate = null)

    fun createWeeklyShoppingList(startDate: String? = null, endDate: String? = null) {
        if (_uiState.value.mealPlan.isEmpty()) {
            setStatus("Bitte zuerst Mahlzeiten für die Woche planen")
            return
        }
        if (isLive()) {
            val (base, token) = currentBase()
            scope.launch {
                val res = apiClient.mealPlanToShopping(base, token, startDate, endDate)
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
                    else sessionOnlyStatus("${toAdd.size} Artikel für den Wochenplan auf die Liste gesetzt")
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
                statusMessage = sessionOnlyStatus("Bon von ${parsed.store} (${String.format(Locale.GERMANY, "%.2f €", parsed.totalEur)}) erfasst")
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
        const val OUTBOX_FILE_NAME = "pending_ops.json"
        const val SNAPSHOT_FILE_NAME = "cache_snapshot.json"
    }
}
