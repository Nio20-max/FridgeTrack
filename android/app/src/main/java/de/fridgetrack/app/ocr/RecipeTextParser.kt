package de.fridgetrack.app.ocr

import de.fridgetrack.app.data.FridgeApiClient
import de.fridgetrack.app.model.RecipeDraft
import de.fridgetrack.app.model.RecipeIngredient

/**
 * Local fallback parser for recipe text extracted by offline Tesseract OCR when the backend
 * /api/recipes/parse-text endpoint is unreachable or returns an error.
 */
object RecipeTextParser {

    private val knownUnits = listOf(
        "g", "kg", "mg", "ml", "l", "EL", "TL", "Stk", "Stück", "Prise",
        "Pck", "Packung", "Dose", "Scheibe", "Zwiebel", "Knoblauchzehe",
        "Ei", "Eier", "Bund", "Becher", "Tasse", "Portion"
    )

    private val ingredientRegex = Regex(
        """^(\d+(?:[.,]\d+)?)\s*(g|kg|mg|ml|l|EL|TL|Stk|Stück|Prise|Pck|Packung|Dose|Scheibe|Zwiebel|Knoblauchzehe|Ei|Eier|Bund|Becher|Tasse|Portion)?\s+(.+)$""",
        RegexOption.IGNORE_CASE
    )

    private val stepRegex = Regex("""^\s*(\d+[.)]|[•\-*])\s*(.+)$""")

    fun parse(rawText: String): RecipeDraft {
        val lines = rawText.lines().map { it.trim() }.filter { it.isNotBlank() }
        if (lines.isEmpty()) {
            return RecipeDraft(
                title = "",
                servings = 2,
                prepMinutes = 20,
                cookMinutes = 0,
                description = "",
                ingredients = emptyList(),
                instructions = ""
            )
        }

        val title = guessTitle(lines)
        val servings = guessServings(lines)
        val duration = guessDuration(lines)

        val ingredients = mutableListOf<RecipeIngredient>()
        val instructionLines = mutableListOf<String>()
        var inIngredients = false
        var inSteps = false

        for (line in lines) {
            val upper = line.uppercase()
            if (isSectionHeader(upper, listOf("ZUTATEN", "ZUTAT", "INGREDIENTS", "MATERIAL"))) {
                inIngredients = true
                inSteps = false
                continue
            }
            if (isSectionHeader(upper, listOf("FÜR", "PORTIONEN", "PERSONEN"))) {
                if (!inSteps) {
                    inIngredients = true
                    continue
                }
            }
            if (isSectionHeader(upper, listOf("ZUBEREITUNG", "ANLEITUNG", "SCHRITTE", "PREPARATION", "STEPS"))) {
                inSteps = true
                inIngredients = false
                continue
            }
            if (line == title ||
                (!inSteps && (line.contains("PORTIONEN", ignoreCase = true) ||
                    line.contains("PERSONEN", ignoreCase = true) ||
                    upper.startsWith("FÜR ")))
            ) {
                continue
            }

            val stepMatch = stepRegex.find(line)
            if (stepMatch != null && stepMatch.groupValues[2].length >= 8) {
                inSteps = true
                inIngredients = false
                instructionLines.add(stepMatch.groupValues[2].trim())
                continue
            }

            val ingMatch = ingredientRegex.find(line)
            if (ingMatch != null && (inIngredients || !inSteps)) {
                val qty = ingMatch.groupValues[1].replace(",", ".").toDoubleOrNull() ?: 1.0
                val rawUnit = ingMatch.groupValues[2]
                val unit = knownUnits.firstOrNull { it.equals(rawUnit, ignoreCase = true) }
                    ?: rawUnit.ifBlank { "Stk" }
                val name = ingMatch.groupValues[3].trim()
                    .replace(Regex("""\s+\d+[.,]\d+\s*(g|kg|ml|l|EL|TL)\b""", RegexOption.IGNORE_CASE), "")
                    .trim()
                    .take(48)
                if (name.length >= 2) {
                    ingredients.add(
                        RecipeIngredient(
                            name = name.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() },
                            amount = FridgeApiClient.formatAmount(qty, unit),
                            inStock = false,
                            quantity = qty,
                            unit = unit
                        )
                    )
                    continue
                }
            }

            if (inSteps && (line.length >= 6 || durationRegex.containsMatchIn(line))) {
                instructionLines.add(line)
            } else if (inIngredients && line.length >= 3 && !line.contains("€")) {
                val (qty, unit) = 1.0 to "Stk"
                ingredients.add(
                    RecipeIngredient(
                        name = line.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }.take(48),
                        amount = FridgeApiClient.formatAmount(qty, unit),
                        inStock = false,
                        quantity = qty,
                        unit = unit
                    )
                )
            }
        }

        val instructions = instructionLines
            .mapIndexed { idx, s -> "${idx + 1}. ${s.trim()}" }
            .joinToString("\n")

        return RecipeDraft(
            title = title,
            servings = servings,
            prepMinutes = duration,
            cookMinutes = 0,
            description = "Aus Foto erkannt (lokale Texterkennung) – bitte prüfen.",
            ingredients = ingredients,
            instructions = instructions
        )
    }

    private val durationRegex = Regex("""(\d+)\s*(Min\.?|Minuten|Mins?)""", RegexOption.IGNORE_CASE)

    private fun guessTitle(lines: List<String>): String {
        val skipWords = listOf("ZUTATEN", "ZUBEREITUNG", "PORTIONEN", "PERSONEN", "REZEPT", "KOCHEN")
        return lines.firstOrNull { line ->
            line.length in 4..60 &&
                skipWords.none { line.uppercase().startsWith(it) } &&
                !ingredientRegex.matches(line) &&
                !line.contains("€")
        }?.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
            ?: "Foto-Rezept"
    }

    private fun guessServings(lines: List<String>): Int {
        val joined = lines.joinToString(" ")
        val match = Regex("""(\d+)\s*(?:Portionen|Personen|Pers\.?)""", RegexOption.IGNORE_CASE).find(joined)
        return match?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(1, 20) ?: 2
    }

    private fun guessDuration(lines: List<String>): Int {
        val joined = lines.joinToString(" ")
        return durationRegex.findAll(joined)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .firstOrNull()?.coerceIn(0, 600) ?: 20
    }

    private fun isSectionHeader(upper: String, keywords: List<String>): Boolean =
        keywords.any { upper == it || upper.startsWith("$it:") || upper.startsWith("$it ") }
}
