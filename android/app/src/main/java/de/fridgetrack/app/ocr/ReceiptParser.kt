package de.fridgetrack.app.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.googlecode.tesseract.android.TessBaseAPI
import de.fridgetrack.app.model.Receipt
import de.fridgetrack.app.model.ReceiptLineItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID

object ReceiptParser {

    private const val TESSDATA_ASSET_DIR = "tessdata"
    private const val TESS_LANGUAGES = "deu+eng"
    private val requiredLanguages = listOf("deu", "eng")

    private const val MAX_OCR_EDGE_PX = 2048

    /** Runs offline Tesseract OCR (tess-two, Apache-2.0) on the photo at [uri]. */
    suspend fun recognizeTextFromUri(context: Context, uri: Uri): Result<String> =
        withContext(Dispatchers.IO) {
            var api: TessBaseAPI? = null
            var bitmap: Bitmap? = null
            try {
                val tessDataDir = ensureTrainedData(context)
                api = TessBaseAPI()
                if (!api.init(tessDataDir.absolutePath, TESS_LANGUAGES, TessBaseAPI.OEM_TESSERACT_ONLY)) {
                    return@withContext Result.failure(
                        IllegalStateException("Tesseract-Initialisierung fehlgeschlagen (tessdata: ${tessDataDir.absolutePath})")
                    )
                }
                // PSM 6: assume a single uniform block of text (typical for receipts).
                api.setPageSegMode(TessBaseAPI.PageSegMode.PSM_SINGLE_BLOCK)
                val stream = context.contentResolver.openInputStream(uri)
                    ?: return@withContext Result.failure(IllegalArgumentException("Foto konnte nicht gelesen werden"))
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                stream.use { BitmapFactory.decodeStream(it, null, bounds) }
                val longest = maxOf(bounds.outWidth, bounds.outHeight)
                if (longest <= 0) {
                    return@withContext Result.failure(IllegalArgumentException("Foto ist kein gültiges Bild"))
                }
                val sampleSize = maxOf(1, (longest + MAX_OCR_EDGE_PX - 1) / MAX_OCR_EDGE_PX)
                val options = BitmapFactory.Options().apply { this.inSampleSize = sampleSize }
                bitmap = context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, options)
                } ?: return@withContext Result.failure(IllegalArgumentException("Foto konnte nicht gelesen werden"))
                api.setImage(bitmap)
                val text = api.getUTF8Text().orEmpty().trim()
                Result.success(text)
            } catch (_: LinkageError) {
                Result.failure(IllegalStateException("OCR-Bibliothek konnte auf diesem Gerät nicht geladen werden"))
            } catch (_: OutOfMemoryError) {
                Result.failure(IllegalStateException("Foto ist zu groß für die Texterkennung"))
            } catch (e: Throwable) {
                // Native tess-two failures (UnsatisfiedLinkError, native crashes surfaced as
                // RuntimeException/Error) must not crash the app.
                Result.failure(IllegalStateException("Texterkennung fehlgeschlagen: ${e.message ?: "unbekannter Fehler"}"))
            } finally {
                try {
                    api?.end()
                } catch (_: Throwable) {
                    // Ignore native teardown errors.
                }
                bitmap?.recycle()
            }
        }

    /** Copies bundled tessdata_fast traineddata from assets into app-private files/tessdata/. */
    @Synchronized
    private fun ensureTrainedData(context: Context): File {
        val dir = File(context.filesDir, TESSDATA_ASSET_DIR)
        if (!dir.exists() && !dir.mkdirs()) {
            throw IllegalStateException("tessdata-Verzeichnis konnte nicht erstellt werden")
        }
        requiredLanguages.forEach { lang ->
            val target = File(dir, "$lang.traineddata")
            if (!target.exists() || target.length() == 0L) {
                val expected: Long
                val temp = File(dir, "${lang}.traineddata.${UUID.randomUUID()}.tmp")
                try {
                    context.assets.open("$TESSDATA_ASSET_DIR/$lang.traineddata").use { input ->
                        FileOutputStream(temp).use { output ->
                            expected = input.copyTo(output)
                        }
                    }
                    if (expected <= 0L || temp.length() != expected) {
                        throw IllegalStateException("Sprachdaten $lang konnten nicht vollständig kopiert werden")
                    }
                    if (!temp.renameTo(target)) {
                        if (target.exists() && target.length() == expected) {
                            temp.delete()
                        } else {
                            throw IllegalStateException("Sprachdaten $lang konnten nicht installiert werden")
                        }
                    }
                } finally {
                    if (temp.exists()) temp.delete()
                }
                // Verify the final installed file length as well (covers concurrent replace).
                if (target.length() <= 0L) {
                    throw IllegalStateException("Sprachdaten $lang sind unvollständig")
                }
            }
        }
        return dir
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
