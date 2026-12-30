package de.fridgetrack.app.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Login
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import de.fridgetrack.app.R
import de.fridgetrack.app.data.FridgeApiClient
import de.fridgetrack.app.model.AppSettings
import de.fridgetrack.app.ui.theme.FridgeColors
import kotlinx.coroutines.launch

/** Mirrors backend/auth.py MIN_PASSWORD_LENGTH. */
private const val MIN_PASSWORD_LENGTH = 10

/**
 * Shown only when GET /api/auth/config reports auth_required=true (hosted tier).
 * On success the returned session token is saved into AppSettings.apiToken, which
 * FridgeApiClient already sends as an Authorization: Bearer header.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LoginScreen(
    settings: AppSettings,
    loginEndpoint: String,
    apiClient: FridgeApiClient,
    onLoginSuccess: (String) -> Unit,
    onOpenServerSettings: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var identifier by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun openLegalUrl(urlRes: Int) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(context.getString(urlRes))).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    fun submit() {
        if (busy) return
        if (identifier.isBlank() || password.isBlank()) {
            error = context.getString(R.string.login_error_credentials)
            return
        }
        if (password.length < MIN_PASSWORD_LENGTH) {
            error = context.getString(R.string.login_error_password_length)
            return
        }
        busy = true
        error = null
        scope.launch {
            val result = apiClient.login(
                baseUrl = settings.serverUrl,
                loginEndpoint = loginEndpoint,
                identifier = identifier,
                password = password
            )
            busy = false
            result.onSuccess { token ->
                onLoginSuccess(token)
            }.onFailure { err ->
                val msg = err.message.orEmpty()
                error = if (msg.startsWith("HTTP 401") || msg.startsWith("HTTP 403")) {
                    context.getString(R.string.login_error_credentials)
                } else {
                    context.getString(R.string.login_error_generic, msg.ifBlank { "Unbekannter Fehler" })
                }
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                Text(
                    text = "FridgeTrack",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold
                )
            },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.background
            )
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = stringResource(R.string.login_title),
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = stringResource(R.string.login_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                value = identifier,
                onValueChange = { identifier = it },
                label = { Text(stringResource(R.string.login_identifier_label)) },
                singleLine = true,
                enabled = !busy,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text(stringResource(R.string.login_password_label)) },
                singleLine = true,
                enabled = !busy,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }),
                modifier = Modifier.fillMaxWidth()
            )
            val err = error
            if (err != null) {
                Text(
                    text = err,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Button(
                onClick = { submit() },
                enabled = !busy,
                colors = ButtonDefaults.buttonColors(containerColor = FridgeColors.TealFresh),
                modifier = Modifier.fillMaxWidth()
            ) {
                if (busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.height(18.dp),
                        strokeWidth = 2.dp,
                        color = androidx.compose.ui.graphics.Color.White
                    )
                } else {
                    Text(stringResource(R.string.login_button))
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = { openLegalUrl(R.string.legal_privacy_url) }) {
                    Text(
                        text = stringResource(R.string.legal_privacy_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = FridgeColors.TealFresh,
                        textDecoration = TextDecoration.Underline
                    )
                }
                Text(
                    text = "·",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TextButton(onClick = { openLegalUrl(R.string.legal_imprint_url) }) {
                    Text(
                        text = stringResource(R.string.legal_imprint_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = FridgeColors.TealFresh,
                        textDecoration = TextDecoration.Underline
                    )
                }
            }
            TextButton(onClick = onOpenServerSettings, enabled = !busy) {
                Text(
                    text = stringResource(R.string.login_server_settings),
                    color = FridgeColors.TealFresh
                )
            }
        }
    }
}
