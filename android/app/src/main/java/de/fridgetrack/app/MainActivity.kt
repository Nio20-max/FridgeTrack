package de.fridgetrack.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import de.fridgetrack.app.data.FridgeRepository
import de.fridgetrack.app.model.ThemeMode
import de.fridgetrack.app.ui.FridgeTrackApp
import de.fridgetrack.app.ui.theme.FridgeTrackTheme

class MainActivity : ComponentActivity() {
    private var themeMode by mutableStateOf(ThemeMode.SYSTEM)
    private val repository by lazy { FridgeRepository(applicationContext) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        themeMode = loadThemeMode()
        enableEdgeToEdge()
        setContent {
            FridgeTrackTheme(themeMode = themeMode) {
                FridgeTrackApp(
                    repository = repository,
                    themeMode = themeMode,
                    onThemeModeChange = { mode ->
                        themeMode = mode
                        saveThemeMode(mode)
                    }
                )
            }
        }
        handleShareIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    /** Extracts the first http(s) URL from a shared text (Instagram Reels, Chefkoch, TikTok, browser). */
    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND || intent.type?.startsWith("text/plain") != true) return
        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        val url = URL_REGEX.find(sharedText)?.value?.trimEnd(')', ']', '}', '.', ',') ?: return
        repository.submitBackgroundRecipeImport(url)
        // Consume the intent so a configuration change doesn't re-submit the same job.
        intent.action = null
    }

    private fun loadThemeMode(): ThemeMode {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return runCatching {
            ThemeMode.valueOf(prefs.getString(KEY_THEME_MODE, ThemeMode.SYSTEM.name) ?: ThemeMode.SYSTEM.name)
        }.getOrDefault(ThemeMode.SYSTEM)
    }

    private fun saveThemeMode(mode: ThemeMode) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_THEME_MODE, mode.name)
            .apply()
    }

    companion object {
        const val PREFS_NAME = "fridgetrack_prefs"
        const val KEY_THEME_MODE = "theme_mode"
        private val URL_REGEX = Regex("""https?://\S+""")
    }
}
