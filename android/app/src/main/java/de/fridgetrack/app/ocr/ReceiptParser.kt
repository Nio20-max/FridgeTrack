package de.fridgetrack.app.ocr

import android.content.Context
import android.net.Uri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import de.fridgetrack.app.model.Receipt
import de.fridgetrack.app.model.ReceiptLineItem
import kotlinx.coroutines.suspendCancellableCoroutine
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.coroutines.resume

object ReceiptParser {

    suspend fun recognizeTextFromUri(context: Context, uri: Uri): Result<String> =
        suspendCancellableCoroutine { cont ->
            var recognizer: com.google.mlkit.vision.text.TextRecognizer? = null
            cont.invokeOnCancellation { runCatching { recognizer?.close() } }
            try {
                val image = InputImage.fromFilePath(context, uri)
                recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                recognizer!!.process(image)
                    .addOnSuccessListener { visionText ->
                        runCatching { recognizer?.close() }
                        if (cont.isActive) cont.resume(Result.success(visionText.text))
                    }
                    .addOnFailureListener { e ->
                        runCatching { recognizer?.close() }
                        if (cont.isActive) cont.resume(Result.failure(e))
                    }
            } catch (e: Exception) {
                runCatching { recognizer?.close() }
                if (cont.isActive) cont.resume(Result.failure(e))
            }
        }

    fun parseReceiptText(rawText: String): Receipt {
        val lines = rawText.lines()
            .map { it.trim() }
            .filter { it.isNotBlank() }

        val knownStores = listOf("REWE", "EDEKA", "ALDI", "LIDL", "PENNY", "NETTO", "KAUFLAND", "DM", "ROSSMANN")
        val store = lines.firstOrNull { line ->
            knownStores.any { storeName -> line.uppercase().contains(storeName) }
        }?.take(28) ?: "Supermarkt (Bon-Scan)"

        val priceRegex = Regex("""(.+?)\s+(-?\d+[.,]\d{2})\s*[A-Z€*]*$""")
        val ignoreKeywords = listOf("SUMME", "GESAMT", "TOTAL", "MWST", "STEUER", "BAR", "KARTE", "EC-", "VISA", "MASTERCARD", "RÜCKGELD", "ZAHLBETRAG")

        val parsedItems = mutableListOf<ReceiptLineItem>()
        var explicitTotal: Double? = null

        for (line in lines) {
            val match = priceRegex.find(line) ?: continue
            val rawName = match.groupValues[1].trim()
            val price = match.groupValues[2].replace(",", ".").toDoubleOrNull() ?: continue
            val upper = rawName.uppercase()

            if (upper.contains("SUMME") || upper.contains("GESAMT") || upper.contains("TOTAL") || upper.contains("ZAHLBETRAG")) {
                if (price > 0) explicitTotal = price
                continue
            }
            if (ignoreKeywords.any { upper.contains(it) } || price <= 0.0 || rawName.length < 2) {
                continue
            }

            parsedItems.add(
                ReceiptLineItem(
                    name = cleanItemName(rawName),
                    category = guessCategory(rawName),
                    priceEur = price
                )
            )
        }

        val total = explicitTotal ?: parsedItems.sumOf { it.priceEur }
        val today = LocalDate.now().format(DateTimeFormatter.ofPattern("dd.MM.yyyy"))

        return Receipt(
            id = "rcpt-${UUID.randomUUID().toString().take(8)}",
            store = store,
            dateLabel = today,
            totalEur = total,
            items = parsedItems,
            fromOcr = true
        )
    }

    private fun cleanItemName(raw: String): String {
        return raw.lowercase()
            .split(Regex("\\s+"))
            .joinToString(" ") { word ->
                word.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
            }
            .take(36)
    }

    private fun guessCategory(name: String): String {
        val u = name.uppercase()
        return when {
            listOf("MILCH", "JOGHURT", "KÄSE", "GOUDA", "BUTTER", "SAHNE", "QUARK").any { u.contains(it) } -> "Milchprodukte"
            listOf("TOMAT", "SPINAT", "APFEL", "BANANE", "SALAT", "GURKE", "KAROTTE", "OBST", "GEMÜSE").any { u.contains(it) } -> "Obst & Gemüse"
            listOf("HÄHNCHEN", "FLEISCH", "WURST", "LACHS", "FISCH", "HACK").any { u.contains(it) } -> "Fleisch & Fisch"
            listOf("TK", "TIEFKÜHL", "PIZZA", "ERBSEN", "BEEREN", "EIS").any { u.contains(it) } -> "Tiefkühl"
            listOf("BROT", "BRÖTCHEN", "CROISSANT", "KUCHEN").any { u.contains(it) } -> "Backwaren"
            listOf("NUDEL", "SPAGHETTI", "REIS", "MEHL", "ÖL", "KAFFEE", "PASSIERT").any { u.contains(it) } -> "Vorrat"
            else -> "Sonstiges"
        }
    }
}
