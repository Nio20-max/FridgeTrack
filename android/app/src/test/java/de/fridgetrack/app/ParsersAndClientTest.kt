package de.fridgetrack.app

import de.fridgetrack.app.data.FridgeApiClient
import de.fridgetrack.app.ocr.ReceiptParser
import de.fridgetrack.app.ocr.RecipeTextParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-JVM unit tests for offline parsers and APK update allowlists. */
class ParsersAndClientTest {

    // -----------------------------------------------------------------------
    // ReceiptParser.parseReceiptText
    // -----------------------------------------------------------------------

    @Test
    fun receiptParser_extractsStoreItemsAndTotal() {
        val text = """
            REWE Markt
            01.02.2027
            Vollmilch 3,5% 1,29
            Bananen 1,99
            SUMME 3,28
        """.trimIndent()
        val receipt = ReceiptParser.parseReceiptText(text)
        assertEquals("REWE Markt", receipt.store)
        assertEquals(2, receipt.items.size)
        assertEquals(1.29, receipt.items[0].priceEur, 0.001)
        assertEquals(1.99, receipt.items[1].priceEur, 0.001)
        assertEquals(3.28, receipt.totalEur, 0.001)
    }

    @Test
    fun receiptParser_wordBoundaryPreventsFalseStoreMatch() {
        // "NETTO" only appears inside "NETTOPREIS"; "DM" only inside "MILCHPRODUKTE".
        val text = """
            NETTOPREIS 1,00
            MILCHPRODUKTE 2,50
        """.trimIndent()
        val receipt = ReceiptParser.parseReceiptText(text)
        assertEquals("Supermarkt (Bon-Scan)", receipt.store)
    }

    @Test
    fun receiptParser_recognizesNettoAndDmAsWholeWords() {
        assertEquals("NETTO", ReceiptParser.parseReceiptText("NETTO\nApfel 1,00").store)
        assertTrue(ReceiptParser.parseReceiptText("DM Drogerie\nShampoo 2,00").store.startsWith("DM"))
    }

    @Test
    fun receiptParser_ignoresTaxPaymentAndSubtotalLines() {
        val text = """
            EDEKA
            Vollmilch 1,29
            ZWISCHENSUMME 1,29
            NETTO 1,19
            UST 0,10
            BRUTTO 1,29
            GEGEBEN 20,00
            WECHSELGELD 18,71
            GIROCARD 1,29
            PAYBACK 0,00
            SUMME 1,29
        """.trimIndent()
        val receipt = ReceiptParser.parseReceiptText(text)
        assertEquals("EDEKA", receipt.store)
        assertEquals(1, receipt.items.size)
        assertEquals("Vollmilch", receipt.items[0].name)
        assertEquals(1.29, receipt.totalEur, 0.001)
    }

    @Test
    fun receiptParser_fallsBackToSumOfItemsWhenNoTotalLine() {
        val receipt = ReceiptParser.parseReceiptText("ALDI\nBrot 1,49\nKäse 2,29")
        assertEquals(2, receipt.items.size)
        assertEquals(3.78, receipt.totalEur, 0.001)
    }

    // -----------------------------------------------------------------------
    // RecipeTextParser.parse
    // -----------------------------------------------------------------------

    @Test
    fun recipeTextParser_parsesIngredientsAndSteps() {
        val text = """
            Nudelauflauf
            FÜR 4 PERSONEN
            ZUTATEN
            500 g Nudeln
            2 EL Öl
            ZUBEREITUNG
            1. Nudeln 10 Minuten kochen
            2. Mit Öl vermengen und backen
        """.trimIndent()
        val draft = RecipeTextParser.parse(text)
        assertEquals("Nudelauflauf", draft.title)
        assertEquals(4, draft.servings)
        assertEquals(2, draft.ingredients.size)
        assertEquals("Nudeln", draft.ingredients[0].name)
        assertEquals(500.0, draft.ingredients[0].quantity, 0.001)
        assertTrue(draft.instructions.contains("1. Nudeln 10 Minuten kochen"))
        assertTrue(draft.instructions.contains("2. Mit Öl vermengen und backen"))
    }

    @Test
    fun recipeTextParser_keepsDurationLinesInSteps() {
        val text = """
            Pfannkuchen
            ZUTATEN
            200 g Mehl
            ZUBEREITUNG
            Teig 20 Minuten ruhen lassen
            2. In der Pfanne backen
        """.trimIndent()
        val draft = RecipeTextParser.parse(text)
        assertTrue(
            "Step with duration must not be dropped",
            draft.instructions.contains("Teig 20 Minuten ruhen lassen")
        )
        assertEquals(20, draft.prepMinutes)
    }

    @Test
    fun recipeTextParser_fuerHeaderDoesNotSwitchOutOfIngredients() {
        val text = """
            Kuchen
            FÜR 4 PERSONEN
            ZUTATEN
            200 g Mehl
            100 g Zucker
            3 Eier
        """.trimIndent()
        val draft = RecipeTextParser.parse(text)
        assertEquals(3, draft.ingredients.size)
        assertEquals("", draft.instructions)
    }

    @Test
    fun recipeTextParser_handlesBlankInput() {
        val draft = RecipeTextParser.parse("")
        assertEquals("", draft.title)
        assertTrue(draft.ingredients.isEmpty())
        assertEquals("", draft.instructions)
    }

    // -----------------------------------------------------------------------
    // APK update allowlists
    // -----------------------------------------------------------------------

    @Test
    fun apkHostAllowlist_acceptsTrustedHosts() {
        val client = FridgeApiClient()
        assertTrue(client.isAllowedApkHost("github.com"))
        assertTrue(client.isAllowedApkHost("objects.githubusercontent.com"))
        assertTrue(client.isAllowedApkHost("release-assets.githubusercontent.com"))
        assertTrue(client.isAllowedApkHost("GITHUB.COM."))
    }

    @Test
    fun apkHostAllowlist_rejectsLookalikesAndHttp() {
        val client = FridgeApiClient()
        assertFalse(client.isAllowedApkHost("github.com.evil.com"))
        assertFalse(client.isAllowedApkHost("evil-github.com"))
        assertFalse(client.isAllowedApkHost("release-assets.githubusercontent.com.evil.com"))
        assertFalse(client.isAllowedApkHost("http://github.com"))
    }

    @Test
    fun apkRedirectTarget_allowsSameOriginAndTrustedHttpsOnly() {
        val client = FridgeApiClient()
        val origin = FridgeApiClient.ApkOrigin("https", "github.com", 443)
        assertTrue(client.isAllowedApkRedirectTarget("https://objects.githubusercontent.com/a.apk", origin))
        assertTrue(client.isAllowedApkRedirectTarget("https://github.com/redirect", origin))
        assertFalse(client.isAllowedApkRedirectTarget("http://github.com/redirect", origin))
        assertFalse(client.isAllowedApkRedirectTarget("https://evil.com/a.apk", origin))
        assertFalse(client.isAllowedApkRedirectTarget("https://github.com.evil.com/a.apk", origin))
    }

    @Test
    fun parseGitHubRelease_readsVersionAndSha256Asset() {
        val sha = "a".repeat(64)
        val json = """
            {
              "tag_name": "v2.6.0-42",
              "name": "FridgeTrack 2.6.0",
              "body": "Bugfixes",
              "assets": [
                {"name": "FridgeTrack-debug.apk", "browser_download_url": "https://github.com/Nio20-max/FridgeTrack/releases/download/v2.6.0/FridgeTrack-debug.apk", "digest": "sha256:$sha"},
                {"name": "FridgeTrack.apk", "browser_download_url": "https://github.com/Nio20-max/FridgeTrack/releases/download/v2.6.0/FridgeTrack.apk", "digest": "sha256:$sha"}
              ]
            }
        """.trimIndent()
        val release = FridgeApiClient().parseGitHubRelease(json)
        assertEquals("2.6.0", release.versionName)
        assertEquals(42, release.versionCode)
        assertEquals("https://github.com/Nio20-max/FridgeTrack/releases/download/v2.6.0/FridgeTrack.apk", release.apkUrl)
        assertEquals(sha, release.sha256)
        assertEquals("Bugfixes", release.changelog)
    }

    @Test(expected = IllegalArgumentException::class)
    fun parseGitHubRelease_rejectsUnsafeAssetHost() {
        val sha = "a".repeat(64)
        val json = """
            {
              "tag_name": "v2.6.0",
              "assets": [
                {"name": "FridgeTrack.apk", "browser_download_url": "https://evil.com/FridgeTrack.apk", "digest": "sha256:$sha"}
              ]
            }
        """.trimIndent()
        FridgeApiClient().parseGitHubRelease(json)
    }
}
