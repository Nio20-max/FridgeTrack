package de.fridgetrack.app.data

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import de.fridgetrack.app.BuildConfig
import de.fridgetrack.app.model.InventoryItem
import de.fridgetrack.app.model.MealPlanEntry
import de.fridgetrack.app.model.MealType
import de.fridgetrack.app.model.Receipt
import de.fridgetrack.app.model.ReceiptLineItem
import de.fridgetrack.app.model.Recipe
import de.fridgetrack.app.model.RecipeDraft
import de.fridgetrack.app.model.RecipeIngredient
import de.fridgetrack.app.model.ScanMode
import de.fridgetrack.app.model.ShoppingItem
import de.fridgetrack.app.model.StorageLocation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

class FridgeApiClient(
    /** Opt-in for cleartext HTTP to RFC1918 private IPs and *.local mDNS hostnames. */
    allowLanCleartext: Boolean = false
) {
    @Volatile
    var allowLanCleartext: Boolean = allowLanCleartext
        private set

    /** Called by the repository/UI whenever settings change. */
    fun setAllowLanCleartext(enabled: Boolean) {
        allowLanCleartext = enabled
    }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val safeRequestInterceptor = { chain: okhttp3.Interceptor.Chain ->
        val request = chain.request()
        requireSafeRequest(request.url, request.header("Authorization") != null)
        chain.proceed(request)
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(5000, TimeUnit.MILLISECONDS)
        .writeTimeout(5000, TimeUnit.MILLISECONDS)
        // Application interceptor fails fast before any socket is opened;
        // network interceptor also checks every redirect hop.
        .addInterceptor(safeRequestInterceptor)
        .addNetworkInterceptor(safeRequestInterceptor)
        .build()

    /** APK downloads follow redirects manually with a strict host allowlist, HTTPS only. */
    private val apkDownloadClient = OkHttpClient.Builder()
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(30000, TimeUnit.MILLISECONDS)
        .writeTimeout(5000, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .addInterceptor { chain ->
            val request = chain.request()
            require(request.url.scheme.equals("https", ignoreCase = true)) {
                "APK-Download nur über HTTPS erlaubt – Installation abgebrochen"
            }
            requireSafeRequest(request.url, carriesCredentials = false, requireHttps = true)
            chain.proceed(request)
        }
        .build()

    /** Loopback hosts are always allowed cleartext (they never leave the device). */
    private fun isLoopbackHost(host: String): Boolean {
        val normalized = host.trim().lowercase().removePrefix("[").removeSuffix("]").trimEnd('.')
        return normalized == "localhost" || normalized == "127.0.0.1" || normalized == "::1"
    }

    /**
     * RFC1918 private IPv4 addresses (10/8, 172.16/12, 192.168/16) and *.local mDNS names.
     * Hosts are already canonicalized by HttpUrl (e.g. hex/decimal IPv4 forms are normalized).
     */
    private fun isPrivateLanHost(host: String): Boolean {
        val normalized = host.trim().lowercase().removePrefix("[").removeSuffix("]").trimEnd('.')
        if (normalized.endsWith(".local")) {
            return normalized.length > ".local".length &&
                normalized.dropLast(".local".length).none { it == '.' }
        }
        val parts = normalized.split(".")
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it < 0 || it > 255 }) return false
        return when (octets[0]) {
            10 -> true
            172 -> octets[1] in 16..31
            192 -> octets[1] == 168
            else -> false
        }
    }

    /** True when cleartext to this host would be permitted under the current settings. */
    fun isCleartextAllowedFor(host: String): Boolean {
        val normalized = host.trim().lowercase().removePrefix("[").removeSuffix("]").trimEnd('.')
        return isLoopbackHost(normalized) ||
            (allowLanCleartext && isPrivateLanHost(normalized))
    }

    /**
     * Enforces the app's transport security policy on every request (including redirects).
     * [requireHttps] is used for APK downloads, which stay HTTPS-only regardless of opt-in.
     */
    private fun requireSafeRequest(
        url: HttpUrl,
        carriesCredentials: Boolean,
        requireHttps: Boolean = false
    ) {
        val isHttps = url.scheme.equals("https", ignoreCase = true)
        val isHttp = url.scheme.equals("http", ignoreCase = true)
        require(isHttps || isHttp) {
            "Nicht unterstütztes Protokoll (${url.scheme}) blockiert"
        }
        val loopback = isLoopbackHost(url.host)
        val lanOptIn = allowLanCleartext && isPrivateLanHost(url.host)
        val cleartextAllowed = !requireHttps && (loopback || lanOptIn)
        if (!isHttps && !cleartextAllowed) {
            val hint = if (!requireHttps && allowLanCleartext) {
                " – LAN-Klartext gilt nur für RFC1918-IPs und *.local"
            } else {
                " – aktiviere „LAN-Klartext erlauben“ für lokale Server (10/8, 172.16/12, 192.168/16, *.local)"
            }
            error("Unsichere Klartext-Verbindung zu ${url.host} blockiert: nur HTTPS für entfernte Server erlaubt$hint")
        }
        if (carriesCredentials && !isHttps && !cleartextAllowed) {
            error("Zugangsdaten dürfen nicht unverschlüsselt an entfernte Hosts gesendet werden")
        }
    }

    /** Validates the configured base URL and returns its trimmed form. */
    private fun requireSecureBase(baseUrl: String): String {
        val clean = baseUrl.trim().trimEnd('/')
        val parsed = runCatching { clean.toHttpUrl() }
            .getOrElse { error("Ungültige Backend-URL") }
        requireSafeRequest(parsed, carriesCredentials = false)
        return clean
    }

    private fun buildRequest(url: String, token: String): Request.Builder {
        val parsed = runCatching { url.toHttpUrl() }
            .getOrElse { error("Ungültige Anfrage-URL") }
        requireSafeRequest(parsed, carriesCredentials = token.isNotBlank())
        val builder = Request.Builder().url(parsed)
        if (token.isNotBlank()) {
            builder.addHeader("Authorization", "Bearer ${token.trim()}")
        }
        return builder
    }

    private suspend fun execute(
        baseUrl: String,
        token: String,
        method: String,
        path: String,
        payload: JSONObject? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanUrl = requireSecureBase(baseUrl)
            // An absolute loginEndpoint (or other absolute path) must be used as-is;
            // never prepend the base URL a second time.
            val fullUrl = if (path.startsWith("http://", ignoreCase = true) ||
                path.startsWith("https://", ignoreCase = true)
            ) path else "$cleanUrl$path"
            val builder = buildRequest(fullUrl, token)
            val body = payload?.toString()?.toRequestBody(jsonMediaType)
            val request = when (method) {
                "GET" -> builder.get().build()
                "POST" -> builder.post(body ?: "{}".toRequestBody(jsonMediaType)).build()
                "PUT" -> builder.put(body ?: "{}".toRequestBody(jsonMediaType)).build()
                "DELETE" -> builder.delete(body).build()
                else -> builder.method(method, body).build()
            }
            client.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    error("HTTP ${response.code}: ${text.take(200)}")
                }
                text
            }
        }
    }

    private fun asArray(body: String, vararg keys: String): JSONArray {
        val trimmed = body.trim()
        if (trimmed.startsWith("[")) return JSONArray(trimmed)
        val obj = JSONObject(trimmed)
        for (key in keys) {
            val arr = obj.optJSONArray(key)
            if (arr != null) return arr
        }
        return JSONArray()
    }

    /** org.json's optString turns JSON null into the literal "null"; never leak that into UI state. */
    private fun JSONObject.optStringOrEmpty(key: String): String =
        if (isNull(key)) "" else optString(key, "")

    private fun JSONObject.optStringOr(key: String, fallback: String): String =
        if (isNull(key)) fallback else optString(key, fallback)

    private fun JSONObject.optStringOrNested(key: String, nestedKey: String, fallback: String): String {
        val primary = if (isNull(key)) "" else optString(key, "")
        return primary.ifBlank { optStringOr(nestedKey, fallback) }
    }

    // -----------------------------------------------------------------------
    // Generic HTTP helpers (v1 compatible)
    // -----------------------------------------------------------------------

    /** Minimal auth discovery payload returned by GET /api/auth/config. */
    data class AuthConfig(
        val authRequired: Boolean = false,
        val loginEndpoint: String = "/api/auth/login",
        val authMode: String = ""
    )

    /**
     * Probes GET /api/auth/config to discover whether the configured backend
     * requires interactive login (self-hosted auth-required server).
     *
     * Missing endpoint / 404 (self-hosted legacy backend), network errors or
     * malformed responses all resolve to authRequired=false so self-hosted
     * users are never locked out by a failed probe.
     */
    suspend fun getAuthConfig(baseUrl: String, token: String = ""): Result<AuthConfig> =
        withContext(Dispatchers.IO) {
            runCatching {
                val cleanUrl = requireSecureBase(baseUrl)
                val request = buildRequest("$cleanUrl/api/auth/config", token).get().build()
                client.newCall(request).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    if (response.code == 404 || response.code == 405) {
                        return@runCatching AuthConfig(authRequired = false)
                    }
                    if (!response.isSuccessful) {
                        error("HTTP ${response.code}: ${text.take(200)}")
                    }
                    val obj = runCatching { JSONObject(text.trim()) }.getOrNull()
                        ?: return@runCatching AuthConfig(authRequired = false)
                    val required = when (val raw = obj.opt("auth_required")) {
                        is Boolean -> raw
                        is Number -> raw.toInt() != 0
                        is String -> raw.trim().lowercase() in setOf("true", "1", "yes")
                        else -> false
                    }
                    val mode = obj.optString("auth_mode", obj.optString("mode", ""))
                        .trim().lowercase()
                    val login = obj.optString("login_endpoint", "").trim()
                        .ifBlank { "/api/auth/login" }
                    // Interactive account login is only offered in accounts mode.
                    // In token mode auth_required=true (API needs a Bearer token),
                    // but the user configures that token in settings — no login form.
                    val interactiveLogin = when (mode) {
                        "accounts" -> true
                        "token", "off" -> false
                        else -> required // legacy backend without auth_mode
                    }
                    AuthConfig(
                        authRequired = interactiveLogin,
                        loginEndpoint = login,
                        authMode = mode
                    )
                }
            }
        }

    /**
     * Exchanges username/email + password for a session token at the discovered
     * login endpoint. Accepts common token field names (token, access_token, session_token).
     */
    suspend fun login(
        baseUrl: String,
        loginEndpoint: String,
        identifier: String,
        password: String
    ): Result<String> {
        val cleanBase = requireSecureBase(baseUrl)
        val baseUrlParsed = cleanBase.toHttpUrl()
        val rawEndpoint = loginEndpoint.trim()
        val path = when {
            rawEndpoint.startsWith("http://", ignoreCase = true) ||
                rawEndpoint.startsWith("https://", ignoreCase = true) -> {
                // Absolute login endpoints must be same-origin HTTPS; never send
                // credentials to a different host or over cleartext.
                val absolute = runCatching { rawEndpoint.toHttpUrl() }
                    .getOrElse { error("Ungültiger Login-Endpunkt") }
                require(
                    absolute.scheme.equals("https", ignoreCase = true) &&
                        baseUrlParsed.scheme.equals("https", ignoreCase = true) &&
                        absolute.host.equals(baseUrlParsed.host, ignoreCase = true) &&
                        absolute.port == baseUrlParsed.port
                ) { "Login-Endpunkt muss HTTPS auf demselben Origin sein" }
                absolute.toString()
            }
            rawEndpoint.startsWith("/") -> rawEndpoint
            else -> "/$rawEndpoint"
        }
        val payload = JSONObject().apply {
            put("username", identifier.trim())
            put("email", identifier.trim())
            put("password", password)
        }
        return post(cleanBase, "", path, payload).map { body ->
            val obj = runCatching { JSONObject(body.trim()) }.getOrNull() ?: error("Ungültige Antwort vom Server")
            val token = listOf("token", "access_token", "session_token")
                .mapNotNull { obj.optString(it, "").takeIf { v -> v.isNotBlank() && v != JSONObject.NULL.toString() } }
                .firstOrNull()
                ?: error("Kein Session-Token in der Antwort")
            token
        }
    }

    suspend fun checkHealth(baseUrl: String, token: String): Boolean =
        execute(baseUrl, token, "GET", "/api/health").isSuccess

    suspend fun get(
        baseUrl: String,
        token: String,
        path: String
    ): Result<String> = execute(baseUrl, token, "GET", path)

    suspend fun post(
        baseUrl: String,
        token: String,
        path: String,
        payload: JSONObject
    ): Result<String> = execute(baseUrl, token, "POST", path, payload)

    suspend fun put(
        baseUrl: String,
        token: String,
        path: String,
        payload: JSONObject
    ): Result<String> = execute(baseUrl, token, "PUT", path, payload)

    suspend fun delete(
        baseUrl: String,
        token: String,
        path: String
    ): Result<String> = execute(baseUrl, token, "DELETE", path)

    /** Registers a new account in accounts auth mode and returns the session token. */
    suspend fun registerAccount(
        baseUrl: String,
        username: String,
        password: String
    ): Result<String> = post(
        baseUrl, "", "/api/auth/register",
        JSONObject().apply {
            put("username", username.trim())
            put("password", password)
        }
    ).map { body ->
        val obj = runCatching { JSONObject(body.trim()) }.getOrNull()
            ?: error("Ungültige Antwort vom Server")
        val token = listOf("token", "access_token", "session_token")
            .mapNotNull { obj.optString(it, "").takeIf { v -> v.isNotBlank() && v != "null" } }
            .firstOrNull()
            ?: error("Kein Session-Token in der Antwort")
        token
    }

    suspend fun deleteInventoryItem(baseUrl: String, token: String, id: String): Result<String> =
        delete(baseUrl, token, "/api/items/$id")

    suspend fun deleteReceipt(baseUrl: String, token: String, id: String): Result<String> =
        delete(baseUrl, token, "/api/receipts/$id")

    // -----------------------------------------------------------------------
    // Parsers
    // -----------------------------------------------------------------------

    fun parseInventory(body: String): List<InventoryItem> = buildList {
        val arr = asArray(body, "items", "data")
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val locStr = obj.optStringOr("location", "fridge").uppercase()
            val loc = when {
                locStr.contains("GEFRIER") || locStr.contains("FREEZ") -> StorageLocation.GEFRIERFACH
                locStr.contains("VORRAT") || locStr.contains("PANTRY") -> StorageLocation.VORRAT
                locStr.contains("HOUSEHOLD") || locStr.contains("HAUSHALT") || locStr.contains("BAD") -> StorageLocation.HOUSEHOLD
                else -> StorageLocation.KUEHLSCHRANK
            }
            val expStr = obj.optStringOrEmpty("expiry_date").trim()
            val daysUntilExpiry = if (expStr.isBlank() || expStr == "null") 30 else runCatching {
                ChronoUnit.DAYS.between(LocalDate.now(), LocalDate.parse(expStr.take(10))).toInt()
            }.getOrDefault(30)
            add(
                InventoryItem(
                    id = obj.optStringOr("id", "api-$i"),
                    name = obj.optStringOr("name", "Artikel"),
                    category = obj.optStringOr("category", "Sonstiges"),
                    location = loc,
                    quantity = obj.optInt("quantity", 1),
                    unit = obj.optStringOr("unit", "Stk"),
                    daysUntilExpiry = daysUntilExpiry,
                    barcode = obj.optStringOrEmpty("barcode").takeIf { it.isNotBlank() && it != "null" },
                    isFavorite = obj.optBoolean("is_favorite", false) || obj.optInt("is_favorite", 0) == 1,
                    minQuantity = obj.optInt("min_quantity", 0).coerceAtLeast(0)
                )
            )
        }
    }

    fun parseRecipes(body: String): List<Recipe> = buildList {
        val arr = asArray(body, "recipes", "items", "data")
        for (i in 0 until arr.length()) {
            add(parseRecipe(arr.getJSONObject(i), i))
        }
    }

    /** Parses a single recipe object (e.g. POST /api/recipes response from serialize_recipe_row). */
    private fun parseRecipe(obj: JSONObject, index: Int = 0): Recipe {
        val ingredients = buildList<RecipeIngredient> {
            val ingArr = obj.optJSONArray("ingredients") ?: JSONArray()
            for (j in 0 until ingArr.length()) {
                val ing = ingArr.getJSONObject(j)
                val qty = runCatching { ing.optDouble("quantity", 1.0) }.getOrDefault(1.0)
                val unit = ing.optStringOr("unit", "Stk")
                val amountText = formatAmount(qty, unit)
                add(
                    RecipeIngredient(
                        name = ing.optStringOr("name", "Zutat"),
                        amount = amountText,
                        inStock = ing.optBoolean("in_stock", false),
                        quantity = qty,
                        unit = unit
                    )
                )
            }
        }
        val instructions = obj.optStringOrEmpty("instructions")
            .takeIf { it.isNotBlank() }
            ?: obj.optStringOrEmpty("steps")
        val expiringIngredients = buildList {
            val arr = obj.optJSONArray("expiring_ingredients") ?: JSONArray()
            for (k in 0 until arr.length()) {
                val value = arr.opt(k)?.toString()?.trim().orEmpty()
                if (value.isNotBlank() && value != "null") add(value)
            }
        }
        return Recipe(
            id = obj.optStringOr("id", "rec-$index"),
            title = obj.optStringOrNested("name", "title", "Rezept"),
            durationMinutes = obj.optInt("prep_minutes", obj.optInt("duration_minutes", 20)) +
                obj.optInt("cook_minutes", 0),
            servings = obj.optInt("servings", 2).coerceAtLeast(1),
            ingredients = ingredients,
            instructions = instructions,
            description = obj.optStringOrEmpty("description"),
            expiringMatchCount = obj.optInt("expiring_match_count", 0).coerceAtLeast(0),
            expiringIngredients = expiringIngredients
        )
    }

    fun parseShopping(body: String): List<ShoppingItem> = buildList {
        val arr = asArray(body, "items", "shopping_items", "data")
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            add(
                ShoppingItem(
                    id = obj.optStringOr("id", "shop-$i"),
                    name = obj.optStringOr("name", "Artikel"),
                    category = obj.optStringOr("category", "Sonstiges"),
                    quantity = obj.optInt("quantity", 1),
                    unit = obj.optStringOr("unit", "Stk"),
                    checked = obj.optBoolean("checked", false) || obj.optInt("checked", 0) == 1
                )
            )
        }
    }

    fun parseMealPlan(body: String): List<MealPlanEntry> = buildList {
        val arr = asArray(body, "entries", "items", "meal_plan", "plan", "data")
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val rawDate = listOf("plan_date", "date", "day").firstNotNullOfOrNull { key ->
                obj.optStringOrEmpty(key).takeIf { it.isNotBlank() }
            } ?: LocalDate.now().toString()
            val date = runCatching { LocalDate.parse(rawDate.take(10)) }
                .getOrDefault(LocalDate.now())
            val recipeIdObj = obj.opt("recipe_id")
            val recipeId = when {
                recipeIdObj == null || recipeIdObj === JSONObject.NULL -> null
                else -> recipeIdObj.toString().takeIf { it.isNotBlank() }
            }
            add(
                MealPlanEntry(
                    id = obj.optStringOr("id", "plan-$i"),
                    date = date,
                    mealType = MealType.fromApi(
                        obj.optStringOrNested("meal_type", "meal", "dinner")
                    ),
                    recipeId = recipeId,
                    title = obj.optStringOrEmpty("custom_title").ifBlank {
                        obj.optStringOrNested("title", "recipe_name", "Mahlzeit")
                    },
                    servings = obj.optInt("servings", 2).coerceAtLeast(1)
                )
            )
        }
    }

    fun parseReceipts(body: String): List<Receipt> = buildList {
        val arr = asArray(body, "receipts", "items", "data")
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val items = buildList<ReceiptLineItem> {
                val itemsArr = obj.optJSONArray("items") ?: JSONArray()
                for (j in 0 until itemsArr.length()) {
                    val io = itemsArr.getJSONObject(j)
                    val cents = io.optInt("price_cents", 0)
                    add(
                        ReceiptLineItem(
                            name = io.optStringOr("name", "Artikel"),
                            category = io.optStringOr("category", "Sonstiges"),
                            priceEur = if (io.has("price_cents") && !io.isNull("price_cents")) cents / 100.0
                            else io.optDouble("price_eur", 0.0)
                        )
                    )
                }
            }
            val totalEur = if (obj.has("total_cents") && !obj.isNull("total_cents")) obj.optInt("total_cents", 0) / 100.0
            else obj.optDouble("total_eur", 0.0)
            val rawDate = obj.optStringOrNested("receipt_date", "date_label", "").take(10)
            val dateLabel = runCatching {
                LocalDate.parse(rawDate).format(DateTimeFormatter.ofPattern("dd.MM.yyyy"))
            }.getOrDefault(rawDate.ifBlank { LocalDate.now().format(DateTimeFormatter.ofPattern("dd.MM.yyyy")) })
            add(
                Receipt(
                    id = obj.optStringOr("id", "rcpt-$i"),
                    store = obj.optStringOr("store", "Supermarkt"),
                    dateLabel = dateLabel,
                    totalEur = totalEur,
                    items = items
                )
            )
        }
    }

    // -----------------------------------------------------------------------
    // v1 endpoints (preserved)
    // -----------------------------------------------------------------------

    suspend fun fetchInventory(baseUrl: String, token: String): List<InventoryItem>? =
        get(baseUrl, token, "/api/items").getOrNull()?.let { parseInventory(it) }

    data class ScanResult(
        val action: String = "",
        val message: String = "",
        val name: String = "",
        val brand: String = "",
        val category: String = "",
        val unit: String = "",
        val quantity: Int = 0,
        val itemId: String? = null
    )

    data class BarcodeLookup(
        val found: Boolean = false,
        val name: String = "",
        val brand: String = "",
        val category: String = "",
        val unit: String = ""
    )

    suspend fun postScan(baseUrl: String, token: String, code: String, mode: ScanMode): Result<ScanResult> =
        post(
            baseUrl, token, "/api/scan",
            JSONObject().apply {
                put("code", code)
                put("mode", if (mode == ScanMode.REIN) "in" else "out")
                put("quantity", 1)
                put("auto_add_to_shopping", false)
            }
        ).map { parseScanResult(it) }

    private fun parseScanResult(body: String): ScanResult {
        val obj = runCatching { JSONObject(body.trim()) }.getOrNull() ?: return ScanResult()
        val item = obj.optJSONObject("item")
        val nameFromItem = item?.optString("name", "").orEmpty()
        val rawName = if (!nameFromItem.isNullOrBlank()) {
            nameFromItem
        } else {
            val raw = obj.optString("name", "")
            if (raw == JSONObject.NULL.toString() || raw == "null") "" else raw
        }
        fun clean(value: String?): String =
            value?.trim()?.takeIf { it.isNotEmpty() && it != "null" && it != JSONObject.NULL.toString() }.orEmpty()
        return ScanResult(
            action = clean(obj.optString("action")),
            message = clean(obj.optString("message")),
            name = clean(rawName),
            brand = clean(item?.optString("brand") ?: obj.optString("brand")),
            category = clean(item?.optString("category") ?: obj.optString("category")),
            unit = clean(item?.optString("unit") ?: obj.optString("unit")),
            quantity = item?.optInt("quantity", 0) ?: obj.optInt("quantity", 0),
            itemId = item?.optString("id")?.takeIf { it.isNotBlank() && it != "null" }
        )
    }

    suspend fun lookupBarcode(baseUrl: String, token: String, barcode: String): Result<BarcodeLookup> =
        get(baseUrl, token, "/api/lookup/${URLEncoder.encode(barcode, "UTF-8")}").map { body ->
            val obj = JSONObject(body.trim())
            fun clean(value: String?): String =
                value?.trim()?.takeIf { it.isNotEmpty() && it != "null" && it != JSONObject.NULL.toString() }.orEmpty()
            BarcodeLookup(
                found = obj.optBoolean("found", false),
                name = clean(obj.optString("name")),
                brand = clean(obj.optString("brand")),
                category = clean(obj.optString("category")),
                unit = clean(obj.optString("unit"))
            )
        }

    suspend fun createItem(
        baseUrl: String,
        token: String,
        item: InventoryItem,
        expiryDate: String? = null
    ): Result<String> = post(
        baseUrl, token, "/api/items",
        JSONObject().apply {
            put("name", item.name.trim())
            put("category", item.category)
            put("quantity", item.quantity)
            put("unit", item.unit)
            put("location", item.location.apiValue)
            if (!expiryDate.isNullOrBlank()) put("expiry_date", expiryDate.trim())
            put("is_favorite", item.isFavorite)
            put("min_quantity", item.minQuantity.coerceAtLeast(0))
        }
    )

    suspend fun updateItem(
        baseUrl: String,
        token: String,
        id: Long,
        name: String,
        category: String? = null,
        location: String? = null,
        expiryDate: String? = null,
        clearExpiryDate: Boolean = false,
        isFavorite: Boolean? = null,
        minQuantity: Int? = null
    ): Result<String> {
        val payload = JSONObject().apply {
            put("name", name.trim())
            if (!category.isNullOrBlank()) put("category", category.trim())
            if (!location.isNullOrBlank()) put("location", location.trim())
            if (clearExpiryDate) {
                put("expiry_date", JSONObject.NULL)
            } else if (!expiryDate.isNullOrBlank()) {
                put("expiry_date", expiryDate.trim())
            }
            if (isFavorite != null) put("is_favorite", isFavorite)
            if (minQuantity != null) put("min_quantity", minQuantity.coerceAtLeast(0))
        }
        return put(baseUrl, token, "/api/items/$id", payload)
    }

    suspend fun postShoppingItem(baseUrl: String, token: String, item: ShoppingItem): Result<String> =
        post(
            baseUrl, token, "/api/shopping",
            JSONObject().apply {
                put("name", item.name)
                put("category", item.category)
                put("quantity", item.quantity)
                put("unit", item.unit)
                put("checked", item.checked)
            }
        )

    suspend fun updateShoppingQuantity(
        baseUrl: String,
        token: String,
        id: String,
        quantity: Int
    ): Result<String> = put(
        baseUrl, token, "/api/shopping/$id",
        JSONObject().apply { put("quantity", quantity.coerceAtLeast(1)) }
    )

    suspend fun postReceipt(baseUrl: String, token: String, receipt: Receipt): Boolean {
        val receiptDate = runCatching {
            LocalDate.parse(receipt.dateLabel, DateTimeFormatter.ofPattern("dd.MM.yyyy")).toString()
        }.getOrElse {
            runCatching { LocalDate.parse(receipt.dateLabel.take(10)).toString() }
                .getOrElse { LocalDate.now().toString() }
        }
        val itemsJson = JSONArray().apply {
            receipt.items.forEach { item: ReceiptLineItem ->
                put(
                    JSONObject().apply {
                        put("name", item.name)
                        put("category", item.category)
                        put("price_cents", (item.priceEur * 100).roundToInt())
                        put("quantity", 1)
                    }
                )
            }
        }
        return post(
            baseUrl, token, "/api/receipts",
            JSONObject().apply {
                put("store", receipt.store)
                put("receipt_date", receiptDate)
                put("total_cents", (receipt.totalEur * 100).roundToInt())
                put("items", itemsJson)
            }
        ).isSuccess
    }

    // -----------------------------------------------------------------------
    // v2: Recipes
    // -----------------------------------------------------------------------

    private fun recipePayload(draft: RecipeDraft): JSONObject = JSONObject().apply {
        put("name", draft.title.trim())
        put("description", draft.description.trim())
        put("servings", draft.servings.coerceAtLeast(1))
        // Send both explicitly: the server computes duration as prep + cook, so
        // folding cook into prep double-counts cook time when editing a recipe.
        put("prep_minutes", draft.prepMinutes.coerceAtLeast(0))
        put("cook_minutes", draft.cookMinutes.coerceAtLeast(0))
        put("instructions", draft.instructions.trim())
        put("ingredients", JSONArray().apply {
            draft.ingredients.filter { it.name.isNotBlank() }.forEach { ing ->
                put(
                    JSONObject().apply {
                        put("name", ing.name.trim())
                        put("quantity", if (ing.quantity > 0) ing.quantity else 1.0)
                        put("unit", ing.unit.ifBlank { "Stk" })
                    }
                )
            }
        })
    }

    suspend fun fetchRecipes(baseUrl: String, token: String): List<Recipe>? =
        get(baseUrl, token, "/api/recipes").getOrNull()?.let { parseRecipes(it) }

    suspend fun createRecipe(baseUrl: String, token: String, draft: RecipeDraft): Result<Recipe> =
        post(baseUrl, token, "/api/recipes", recipePayload(draft)).map { body ->
            // POST /api/recipes returns a single serialized recipe object (serialize_recipe_row),
            // not an array or {"recipes": [...]} wrapper.
            val trimmed = body.trim()
            if (trimmed.startsWith("{")) {
                parseRecipe(JSONObject(trimmed))
            } else {
                parseRecipes(body).firstOrNull() ?: error("Rezept nicht zurückgegeben")
            }
        }

    suspend fun updateRecipe(baseUrl: String, token: String, id: String, draft: RecipeDraft): Result<Recipe> =
        put(baseUrl, token, "/api/recipes/$id", recipePayload(draft)).map { body ->
            val trimmed = body.trim()
            if (trimmed.startsWith("{")) {
                parseRecipe(JSONObject(trimmed))
            } else {
                parseRecipes(body).firstOrNull() ?: error("Rezept nicht zurückgegeben")
            }
        }

    suspend fun deleteRecipe(baseUrl: String, token: String, id: String): Result<Unit> =
        delete(baseUrl, token, "/api/recipes/$id").map { }

    suspend fun importRecipe(baseUrl: String, token: String, url: String): Result<RecipeDraft> =
        post(baseUrl, token, "/api/recipes/import", JSONObject().apply { put("url", url.trim()) })
            .map { parseRecipeDraft(it) }

    suspend fun parseRecipeText(baseUrl: String, token: String, text: String): Result<RecipeDraft> =
        post(baseUrl, token, "/api/recipes/parse-text", JSONObject().apply { put("raw_text", text.trim()) })
            .map { parseRecipeDraft(it) }

    data class ImportJob(
        val id: Long = 0,
        val status: String = "",
        val recipeId: Long? = null,
        val recipeName: String = "",
        val error: String = ""
    ) {
        val isDone: Boolean get() = status.equals("done", ignoreCase = true)
        val isFailed: Boolean get() = status.equals("failed", ignoreCase = true)
        val isPending: Boolean get() = !isDone && !isFailed
    }

    suspend fun postRecipeImportAsync(baseUrl: String, token: String, url: String): Result<ImportJob> =
        post(baseUrl, token, "/api/recipes/import-async", JSONObject().apply { put("url", url.trim()) })
            .map { parseImportJob(it) }

    suspend fun fetchImportJob(baseUrl: String, token: String, jobId: Long): Result<ImportJob> =
        get(baseUrl, token, "/api/recipes/import-jobs/$jobId")
            .map { parseImportJob(it) }

    private fun parseImportJob(body: String): ImportJob {
        val obj = JSONObject(body.trim())
        val job = obj.optJSONObject("job") ?: obj
        val recipeIdObj = job.opt("recipe_id")
        val recipeId = when {
            recipeIdObj == null || recipeIdObj === JSONObject.NULL -> null
            else -> recipeIdObj.toString().toLongOrNull()
        }
        val id = job.optLong("id", 0L).let { if (it > 0L) it else job.optLong("job_id", 0L) }
        return ImportJob(
            id = id,
            status = job.optStringOr("status", "queued"),
            recipeId = recipeId,
            recipeName = job.optStringOrNested("recipe_name", "name", ""),
            error = job.optStringOrNested("error", "error_message", "")
        )
    }

    suspend fun addMissingRecipeIngredients(
        baseUrl: String, token: String, id: String, servings: Int
    ): Result<Unit> = post(
        baseUrl, token, "/api/recipes/$id/add-missing",
        JSONObject().apply { put("servings", servings.coerceAtLeast(1)) }
    ).map { }

    suspend fun cookRecipe(
        baseUrl: String, token: String, id: String, servings: Int
    ): Result<Unit> = post(
        baseUrl, token, "/api/recipes/$id/cook",
        JSONObject().apply { put("servings", servings.coerceAtLeast(1)) }
    ).map { }

    private fun parseRecipeDraft(body: String): RecipeDraft {
        val obj = JSONObject(body)
        val ingredients = buildList<RecipeIngredient> {
            val arr = obj.optJSONArray("ingredients") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val io = arr.getJSONObject(i)
                val qty = runCatching { io.optDouble("quantity", 1.0) }.getOrDefault(1.0)
                val unit = io.optStringOr("unit", "Stk")
                add(
                    RecipeIngredient(
                        name = io.optStringOrEmpty("name"),
                        amount = formatAmount(qty, unit),
                        inStock = io.optBoolean("in_stock", false),
                        quantity = qty,
                        unit = unit
                    )
                )
            }
        }
        val rawInstructions = obj.optStringOrEmpty("instructions")
        val steps: String = when {
            rawInstructions.isNotBlank() -> rawInstructions
            else -> obj.optJSONArray("steps")?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    val step = if (arr.isNull(i)) "" else arr.optString(i, "")
                    if (step.isBlank() || step == "null") null else "${i + 1}. $step"
                }.joinToString("\n")
            }.orEmpty()
        }
        return RecipeDraft(
            title = obj.optStringOrNested("name", "title", ""),
            servings = obj.optInt("servings", 2).coerceAtLeast(1),
            prepMinutes = obj.optInt("prep_minutes", 20),
            cookMinutes = obj.optInt("cook_minutes", 0),
            description = obj.optStringOrEmpty("description"),
            ingredients = ingredients,
            instructions = steps
        )
    }

    // -----------------------------------------------------------------------
    // v2: Meal plan
    // -----------------------------------------------------------------------

    suspend fun fetchMealPlan(
        baseUrl: String,
        token: String,
        start: LocalDate = LocalDate.now().minusDays(30),
        end: LocalDate = LocalDate.now().plusDays(365)
    ): Result<List<MealPlanEntry>> =
        get(baseUrl, token, "/api/meal-plan?start=$start&end=$end").map { parseMealPlan(it) }

    suspend fun createMealPlanEntry(
        baseUrl: String, token: String, entry: MealPlanEntry
    ): Result<MealPlanEntry> = post(
        baseUrl, token, "/api/meal-plan",
        JSONObject().apply {
            put("plan_date", entry.date.toString())
            put("meal_type", entry.mealType.apiValue)
            if (entry.recipeId != null) {
                entry.recipeId.toLongOrNull()?.let { put("recipe_id", it) }
                    ?: put("custom_title", entry.title)
            } else {
                put("custom_title", entry.title)
            }
            put("servings", entry.servings)
        }
    ).map { body ->
        val trimmed = body.trim()
        if (trimmed.startsWith("{")) {
            parseMealPlan(trimmed).firstOrNull() ?: entry
        } else {
            parseMealPlan(body).firstOrNull() ?: entry
        }
    }

    suspend fun updateMealPlanEntry(
        baseUrl: String, token: String, entry: MealPlanEntry
    ): Result<Unit> = put(
        baseUrl, token, "/api/meal-plan/${entry.id}",
        JSONObject().apply {
            put("plan_date", entry.date.toString())
            put("meal_type", entry.mealType.apiValue)
            if (entry.recipeId != null) {
                entry.recipeId.toLongOrNull()?.let { put("recipe_id", it) }
                    ?: put("custom_title", entry.title)
            } else {
                put("custom_title", entry.title)
            }
            put("servings", entry.servings)
        }
    ).map { }

    suspend fun deleteMealPlanEntry(baseUrl: String, token: String, id: String): Result<Unit> =
        delete(baseUrl, token, "/api/meal-plan/$id").map { }

    suspend fun mealPlanToShopping(
        baseUrl: String,
        token: String,
        start: LocalDate = LocalDate.now(),
        end: LocalDate = LocalDate.now().plusDays(7)
    ): Result<Unit> = mealPlanToShopping(baseUrl, token, start.toString(), end.toString())

    suspend fun mealPlanToShopping(
        baseUrl: String,
        token: String,
        start: String?,
        end: String?
    ): Result<Unit> =
        post(baseUrl, token, "/api/meal-plan/to-shopping", JSONObject().apply {
            put("start", (start ?: LocalDate.now().toString()).take(10))
            put("end", (end ?: LocalDate.now().plusDays(7).toString()).take(10))
        }).map { }

    suspend fun fetchReceipts(baseUrl: String, token: String): List<Receipt>? =
        get(baseUrl, token, "/api/receipts").getOrNull()?.let { parseReceipts(it) }

    // -----------------------------------------------------------------------
    // Self-update
    // -----------------------------------------------------------------------

    data class AppRelease(
        val versionCode: Int = 0,
        val versionName: String = "",
        val apkUrl: String = "",
        val changelog: String = "",
        val sha256: String = ""
    )

    suspend fun checkLatestApp(baseUrl: String, token: String): Result<AppRelease> =
        get(baseUrl, token, "/api/app/latest").map { parseAppRelease(it) }

    /**
     * Queries GitHub Releases directly as an alternative to the backend proxy.
     * Public repository — no token is sent. Parses tag_name/name/body and the
     * first HTTPS .apk asset's browser_download_url into the same shape as
     * /api/app/latest.
     */
    suspend fun checkLatestAppFromGitHub(): Result<AppRelease> = withContext(Dispatchers.IO) {
        runCatching {
            val request = Request.Builder()
                .url(GITHUB_LATEST_RELEASE_URL)
                .header("User-Agent", GITHUB_USER_AGENT)
                .header("Accept", "application/vnd.github+json")
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) error("HTTP ${response.code}: ${text.take(200)}")
                parseGitHubRelease(text)
            }
        }
    }

    private fun parseAppRelease(body: String): AppRelease {
        val obj = JSONObject(body.trim())
        return AppRelease(
            versionCode = obj.optInt("version_code", 0),
            versionName = obj.optString("version_name", ""),
            apkUrl = obj.optString("apk_url", ""),
            changelog = obj.optString("changelog", ""),
            sha256 = obj.optString("sha256", "")
        )
    }

    internal fun parseGitHubRelease(body: String): AppRelease {
        val obj = JSONObject(body.trim())
        val tag = obj.optString("tag_name", "").trim()
        val title = obj.optString("name", "").trim()
        val plainTag = tag.removePrefix("v").removePrefix("V")
        val versionName = plainTag.replace(Regex("-\\d+$"), "").ifBlank { title }
        require(versionName.isNotBlank()) { "GitHub Release ohne Version" }
        val versionCode = run {
            val plain = plainTag
            val trailingCode = Regex("(?:-|\bcode)(\\d+)$", RegexOption.IGNORE_CASE)
                .find(tag)?.groupValues?.get(1)
            when {
                plain.toIntOrNull() != null -> plain.toInt()
                trailingCode != null -> trailingCode.toInt()
                else -> {
                    val parts = Regex("\\d+").findAll(tag).map { it.value.toInt() }.toList()
                    when {
                        parts.size >= 3 -> parts[0] * 10000 + parts[1] * 100 + parts[2]
                        parts.isNotEmpty() -> parts.joinToString("").toIntOrNull() ?: 0
                        else -> 0
                    }
                }
            }
        }
        val assets = obj.optJSONArray("assets") ?: JSONArray()
        var apkUrl = ""
        var sha256 = ""
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            // Exact release asset name only: ignore debug/other .apk assets and
            // require a valid sha256:<64 hex> digest on the chosen asset.
            val name = asset.optString("name", "").trim()
            if (!name.equals(APK_ASSET_NAME, ignoreCase = true)) continue
            val downloadUrl = asset.optString("browser_download_url", "").trim()
            if (!isSafeHttpsApkUrl(downloadUrl)) continue
            val digest = normalizeSha256(asset.optString("digest", "").trim())
            if (digest == null) continue
            apkUrl = downloadUrl
            sha256 = digest
            break
        }
        require(apkUrl.isNotBlank()) { "GitHub Release enthält keine gültige FridgeTrack.apk mit SHA-256-Digest" }
        return AppRelease(
            versionCode = versionCode,
            versionName = versionName,
            apkUrl = apkUrl,
            changelog = obj.optString("body", "").trim(),
            sha256 = sha256
        )
    }

    /** Only HTTPS links on trusted GitHub release hosts are accepted for APK assets. */
    private fun isSafeHttpsApkUrl(url: String): Boolean {
        val parsed = runCatching { url.toHttpUrl() }.getOrNull() ?: return false
        if (!parsed.scheme.equals("https", ignoreCase = true)) return false
        return isAllowedApkHost(parsed.host)
    }

    /** Exact host allowlist; rejects look-alikes like release-assets.githubusercontent.com.evil.com. */
    internal fun isAllowedApkHost(rawHost: String): Boolean {
        val host = rawHost.trim().lowercase().removePrefix("[").removeSuffix("]").trimEnd('.')
        return host == GITHUB_DOWNLOAD_HOST ||
            host.endsWith(".$GITHUB_DOWNLOAD_HOST") ||
            host == GITHUB_OBJECTS_HOST ||
            host == GITHUB_RELEASE_ASSETS_HOST
    }

    /** Resolves a relative apk_url (legacy /api/app/latest.apk) against the backend base URL. */
    fun resolveApkUrl(baseUrl: String, apkUrl: String): String {
        val trimmed = apkUrl.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("https://", ignoreCase = true)) {
            // Absolute HTTPS URLs (e.g. GitHub release asset downloads) are used as-is,
            // but only from GitHub release hosts to avoid arbitrary redirect targets.
            val parsed = runCatching { trimmed.toHttpUrl() }.getOrNull()
            return if (parsed != null &&
                isSafeHttpsApkUrl(trimmed) &&
                parsed.port == 443
            ) trimmed else ""
        }
        // Plain http:// absolute URLs are never accepted for APK downloads.
        if (trimmed.startsWith("http://", ignoreCase = true)) return ""
        val cleanBase = baseUrl.trim().trimEnd('/')
        // APK downloads must be HTTPS even when the app talks to a local http:// backend.
        if (!cleanBase.startsWith("https://", ignoreCase = true)) return ""
        return if (trimmed.startsWith("/")) "$cleanBase$trimmed" else "$cleanBase/$trimmed"
    }

    /**
     * Downloads an APK with strict redirect validation and mandatory SHA-256 verification.
     *
     * Redirects are never followed automatically: only same-origin redirects or redirects
     * to trusted HTTPS GitHub release hosts are permitted. If [expectedSha256] is non-blank,
     * the downloaded file's SHA-256 must match (plain hex or "sha256:<hex>"), otherwise
     * the file is deleted and the call fails closed.
     */
    suspend fun downloadApk(
        url: String,
        destFile: File,
        expectedSha256: String? = null,
        onProgress: suspend (Int) -> Unit = {}
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            require(url.isNotBlank()) { "Keine APK-URL vorhanden" }
            val initialApkUrl = runCatching { url.toHttpUrl() }
                .getOrElse { error("Ungültige APK-URL") }
            requireSafeRequest(initialApkUrl, carriesCredentials = false, requireHttps = true)
            val expectedHex = normalizeSha256(expectedSha256)
            require(expectedHex != null) {
                "Kein gültiger SHA-256-Prüfwert für das Update vorhanden – Installation abgebrochen"
            }
            destFile.parentFile?.mkdirs()
            var currentUrl = url
            var downloadedBytes: File? = null
            try {
                for (hop in 0..MAX_APK_REDIRECTS) {
                    val origin = parseApkOrigin(url)
                    require(origin != null) { "Ungültige APK-URL" }
                    require(isAllowedApkRedirectTarget(currentUrl, origin)) {
                        "APK-Download zu unsicherem Host umgeleitet – Installation abgebrochen"
                    }
                    val request = Request.Builder()
                        .url(currentUrl)
                        .header("User-Agent", GITHUB_USER_AGENT)
                        .get()
                        .build()
                    apkDownloadClient.newCall(request).execute().use { response ->
                        if (response.isRedirect) {
                            val location = response.header("Location").orEmpty().trim()
                            require(location.isNotBlank()) { "Umleitung ohne Ziel beim APK-Download" }
                            currentUrl = currentUrl.toHttpUrl().resolve(location)?.toString()
                                ?: error("Ungültiges Umleitungsziel beim APK-Download")
                            return@use
                        }
                        if (!response.isSuccessful) error("HTTP ${response.code} beim APK-Download")
                        val body = response.body ?: error("Leere APK-Antwort")
                        val total = body.contentLength()
                        require(total <= 0 || total <= MAX_APK_BYTES) {
                            "APK-Download zu groß (> ${MAX_APK_BYTES / (1024 * 1024)} MB) – Installation abgebrochen"
                        }
                        var downloaded = 0L
                        body.byteStream().use { input ->
                            FileOutputStream(destFile).use { output ->
                                val buffer = ByteArray(8192)
                                var read: Int
                                while (input.read(buffer).also { read = it } != -1) {
                                    downloaded += read
                                    require(downloaded <= MAX_APK_BYTES) {
                                        "APK-Download zu groß (> ${MAX_APK_BYTES / (1024 * 1024)} MB) – Installation abgebrochen"
                                    }
                                    output.write(buffer, 0, read)
                                    if (total > 0) {
                                        val pct = ((downloaded * 100) / total).toInt().coerceIn(0, 100)
                                        withContext(Dispatchers.Main) { onProgress(pct) }
                                    }
                                }
                            }
                        }
                        downloadedBytes = destFile
                    }
                    if (downloadedBytes != null) break
                    require(hop < MAX_APK_REDIRECTS) { "Zu viele Umleitungen beim APK-Download" }
                }
                val file = downloadedBytes ?: error("APK-Download fehlgeschlagen")
                require(file.length() > 0) { "APK-Datei ist leer" }
                val actualHex = sha256Of(file)
                require(actualHex.equals(expectedHex, ignoreCase = true)) {
                    "SHA-256-Prüfung fehlgeschlagen: APK entspricht nicht dem veröffentlichten Prüfwert – Installation abgebrochen"
                }
                withContext(Dispatchers.Main) { onProgress(100) }
                file
            } catch (err: Throwable) {
                runCatching { destFile.delete() }
                throw err
            }
        }
    }

    data class ApkOrigin(val scheme: String, val host: String, val port: Int)

    private fun parseApkOrigin(rawUrl: String): ApkOrigin? {
        val parsed = runCatching { rawUrl.toHttpUrl() }.getOrNull() ?: return null
        return ApkOrigin(parsed.scheme, parsed.host, parsed.port)
    }

    /** Same-origin HTTPS redirects, or HTTPS redirects to GitHub release asset hosts. */
    internal fun isAllowedApkRedirectTarget(
        rawUrl: String,
        origin: ApkOrigin? = null
    ): Boolean {
        val effectiveOrigin = origin ?: parseApkOrigin(rawUrl) ?: return false
        val parsed = runCatching { rawUrl.toHttpUrl() }.getOrNull() ?: return false
        if (!parsed.scheme.equals("https", ignoreCase = true)) return false
        if (effectiveOrigin.scheme.equals("https", ignoreCase = true) &&
            parsed.host.equals(effectiveOrigin.host, ignoreCase = true) &&
            parsed.port == effectiveOrigin.port
        ) return true
        return parsed.port == 443 && isAllowedApkHost(parsed.host)
    }

    /** Extracts a lowercase 64-char hex digest from "sha256:<hex>" or plain hex. */
    private fun normalizeSha256(raw: String?): String? {
        if (raw == null) return null
        var hex = raw.trim()
        if (hex.startsWith("sha256:", ignoreCase = true)) hex = hex.substring(7).trim()
        return if (Regex("^[0-9a-fA-F]{64}$").matches(hex)) hex.lowercase() else null
    }

    private fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(8192)
            var read: Int
            while (input.read(buffer).also { read = it } != -1) {
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val GITHUB_LATEST_RELEASE_URL =
            "https://api.github.com/repos/Nio20-max/FridgeTrack/releases/latest"
        private const val GITHUB_DOWNLOAD_HOST = "github.com"
        private const val GITHUB_OBJECTS_HOST = "objects.githubusercontent.com"
        // Live GitHub release asset downloads 302 to this host (verified 2026-12-31).
        private const val GITHUB_RELEASE_ASSETS_HOST = "release-assets.githubusercontent.com"
        private const val APK_ASSET_NAME = "FridgeTrack.apk"
        /** Pinned SHA-256 of the installed app's signing certificate (F-Droid / release keystore). */
        const val PINNED_SIGNING_CERT_SHA256 =
            "06b6ce388704de349c7c2204c3bec7590b66a86050e40c4c705378392452de31"
        private const val GITHUB_USER_AGENT = "FridgeTrack-Android/1.0"
        private const val MAX_APK_REDIRECTS = 5
        private const val MAX_APK_BYTES = 150L * 1024L * 1024L

        /**
         * Runtime signing-certificate check before installing an update.
         *
         * Uses [PackageManager.getPackageArchiveInfo] with [PackageManager.GET_SIGNING_CERTIFICATES]
         * on the downloaded APK and compares the SHA-256 of its certificate DER bytes with
         * [PINNED_SIGNING_CERT_SHA256]. Prevents installing an APK from a different signing
         * key (e.g. Play/F-Droid builds) which Android would reject as INSTALL_FAILED_UPDATE_INCOMPATIBLE.
         */
        fun verifyApkSigningCertificate(context: Context, apkFile: File): Boolean {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                @Suppress("DEPRECATION")
                PackageManager.GET_SIGNATURES
            }
            val info = context.packageManager.getPackageArchiveInfo(apkFile.path, flags) ?: return false
            if (info.packageName != context.packageName) return false
            if (info.longVersionCode <= BuildConfig.VERSION_CODE) return false
            val certBytes: List<ByteArray> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val signingInfo = info.signingInfo ?: return false
                // Only the current signing certificate is authoritative; historical
                // rotated-out certs in signingCertificateHistory must never be accepted.
                val certs = when {
                    signingInfo.hasMultipleSigners() -> return false
                    else -> signingInfo.apkContentsSigners
                }
                certs?.map { it.toByteArray() }.orEmpty()
            } else {
                @Suppress("DEPRECATION")
                info.signatures?.map { it.toByteArray() }.orEmpty()
            }
            if (certBytes.size != 1) return false
            val digest = MessageDigest.getInstance("SHA-256")
            val certHash = digest.digest(certBytes.single())
                .joinToString("") { "%02x".format(it) }
            return certHash.equals(PINNED_SIGNING_CERT_SHA256, ignoreCase = true)
        }

        fun formatAmount(qty: Double, unit: String): String {
            val number = if (qty == qty.toLong().toDouble()) qty.toLong().toString()
            else String.format(java.util.Locale.GERMANY, "%.1f", qty)
            return "$number $unit".trim()
        }

        fun parseAmount(amount: String): Pair<Double, String> {
            val trimmed = amount.trim()
            val match = Regex("""^(\d+(?:[.,]\d+)?)\s*(.*)$""").find(trimmed)
            return if (match != null) {
                val q = match.groupValues[1].replace(",", ".").toDoubleOrNull() ?: 1.0
                q to match.groupValues[2].trim().ifBlank { "Stk" }
            } else {
                1.0 to trimmed.ifBlank { "Stk" }
            }
        }
    }
}
