package de.fridgetrack.app.model

import java.time.LocalDate

enum class StorageLocation(val label: String, val apiValue: String) {
    KUEHLSCHRANK("Kühlschrank", "fridge"),
    GEFRIERFACH("Gefrierfach", "freezer"),
    VORRAT("Vorrat", "pantry"),
    HOUSEHOLD("Bad & Haushalt", "household")
}

enum class ThemeMode(val label: String) {
    SYSTEM("System"),
    LIGHT("Hell"),
    DARK("Dunkel")
}

enum class ExpiryStatus(val label: String) {
    FRISCH("Frisch"),
    BALD_AB("Läuft bald ab"),
    ABGELAUFEN("Abgelaufen")
}

enum class ScanMode(val label: String) {
    REIN("Rein"),
    RAUS("Raus")
}

enum class ConnectionMode {
    CHECKING,
    LIVE,
    OFFLINE
}

enum class MealType(val label: String, val apiValue: String) {
    FRUEHSTUECK("Frühstück", "breakfast"),
    MITTAG("Mittagessen", "lunch"),
    ABEND("Abendessen", "dinner"),
    SNACK("Snack", "snack");

    companion object {
        fun fromApi(value: String?): MealType = when (value?.lowercase()) {
            "breakfast", "frühstück", "fruehstueck" -> FRUEHSTUECK
            "lunch", "mittagessen", "mittag" -> MITTAG
            "dinner", "abendessen", "abend" -> ABEND
            "snack" -> SNACK
            else -> ABEND
        }
    }
}

data class InventoryItem(
    val id: String,
    val name: String,
    val category: String,
    val location: StorageLocation,
    val quantity: Int,
    val unit: String,
    val daysUntilExpiry: Int,
    val barcode: String? = null,
    val isFavorite: Boolean = false,
    val minQuantity: Int = 0
) {
    val expiryStatus: ExpiryStatus
        get() = when {
            daysUntilExpiry < 0 -> ExpiryStatus.ABGELAUFEN
            daysUntilExpiry <= 3 -> ExpiryStatus.BALD_AB
            else -> ExpiryStatus.FRISCH
        }

    val expiryLabel: String
        get() = when {
            daysUntilExpiry < -1 -> "Seit ${-daysUntilExpiry} Tagen abgelaufen"
            daysUntilExpiry == -1 -> "Seit gestern abgelaufen"
            daysUntilExpiry == 0 -> "Heute abgelaufen"
            daysUntilExpiry == 1 -> "Läuft morgen ab"
            daysUntilExpiry <= 3 -> "Noch $daysUntilExpiry Tage"
            else -> "Noch $daysUntilExpiry Tage"
        }
}

data class ScanEvent(
    val id: String,
    val code: String,
    val itemName: String,
    val mode: ScanMode,
    val timestampLabel: String,
    val source: String,
    val itemId: String? = null,
    val unknownProduct: Boolean = false
)

data class ShoppingItem(
    val id: String,
    val name: String,
    val category: String,
    val quantity: Int,
    val unit: String,
    val checked: Boolean = false
)

data class RecipeIngredient(
    val name: String,
    val amount: String,
    val inStock: Boolean,
    val quantity: Double = 1.0,
    val unit: String = "Stk"
)

data class Recipe(
    val id: String,
    val title: String,
    val durationMinutes: Int,
    val servings: Int,
    val ingredients: List<RecipeIngredient>,
    val instructions: String,
    val description: String = "",
    val expiringMatchCount: Int = 0,
    val expiringIngredients: List<String> = emptyList()
) {
    val matchPercent: Int
        get() {
            if (ingredients.isEmpty()) return 0
            val matched = ingredients.count { it.inStock }
            return (matched * 100) / ingredients.size
        }

    val missingIngredients: List<RecipeIngredient>
        get() = ingredients.filter { !it.inStock }

    val instructionSteps: List<String>
        get() = instructions.split(Regex("(?m)^\\s*(?:\\d+[.)]|[-*•])\\s*|\\n+"))
            .map { it.trim() }
            .filter { it.isNotBlank() }
}

data class RecipeDraft(
    val title: String,
    val servings: Int,
    val prepMinutes: Int,
    val cookMinutes: Int,
    val description: String,
    val ingredients: List<RecipeIngredient>,
    val instructions: String
)

data class MealPlanEntry(
    val id: String,
    val date: LocalDate,
    val mealType: MealType,
    val recipeId: String? = null,
    val title: String,
    val servings: Int = 2
)

data class ReceiptLineItem(
    val name: String,
    val category: String,
    val priceEur: Double
)

data class Receipt(
    val id: String,
    val store: String,
    val dateLabel: String,
    val totalEur: Double,
    val items: List<ReceiptLineItem>,
    val fromOcr: Boolean = false
)

data class CategorySpend(
    val category: String,
    val amountEur: Double
)

data class AppSettings(
    val serverUrl: String = "http://localhost:8790",
    val apiToken: String = "",
    /** Opt-in for cleartext HTTP to RFC1918 LAN IPs and *.local mDNS hosts. */
    val allowLanCleartext: Boolean = false,
    /** True once the user has explicitly saved a server URL (drives first-run onboarding). */
    val serverConfigured: Boolean = false
)
