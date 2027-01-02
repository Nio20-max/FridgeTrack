package de.fridgetrack.app.ui.screens

import android.Manifest
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.TextSnippet
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import de.fridgetrack.app.model.CategorySpend
import de.fridgetrack.app.model.Receipt
import de.fridgetrack.app.ocr.PhotoOcr
import de.fridgetrack.app.ocr.ReceiptParser
import de.fridgetrack.app.ui.components.EditorialCard
import de.fridgetrack.app.ui.components.EmptyStateCard
import de.fridgetrack.app.ui.theme.FridgeColors
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
fun AusgabenScreen(
    monthlySpendEur: Double,
    averageReceiptEur: Double,
    categoryBreakdown: List<CategorySpend>,
    receipts: List<Receipt>,
    onImportReceiptText: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showTextImportDialog by remember { mutableStateOf(false) }
    var ocrStatus by remember { mutableStateOf<String?>(null) }
    var ocrLoading by remember { mutableStateOf(false) }
    var pendingCameraUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    var isSubmitting by remember { mutableStateOf(false) }

    fun runOcr(uri: Uri) {
        ocrLoading = true
        ocrStatus = "Lokale OCR analysiert Bon…"
        scope.launch {
            try {
                val result = PhotoOcr.recognizeText(context, uri)
                ocrLoading = false
                result.onSuccess { text ->
                    if (text.isNotBlank()) {
                        ocrStatus = null
                        onImportReceiptText(text)
                    } else {
                        ocrStatus = "Kein Text auf dem Bon erkannt. Bitte schärfer fotografieren oder Bon-Text eingeben."
                    }
                }.onFailure { err ->
                    ocrStatus = "OCR-Fehler: ${err.localizedMessage ?: "Unbekannt"}"
                }
            } finally {
                if (uri.authority == "${context.packageName}.fileprovider") {
                    PhotoOcr.deleteTempPhoto(context, uri)
                }
            }
        }
    }

    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture()
    ) { success ->
        val uri = pendingCameraUri
        pendingCameraUri = null
        if (success && uri != null) {
            runOcr(uri)
        } else if (!success) {
            ocrStatus = "Fotoaufnahme abgebrochen"
        }
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            val uri = PhotoOcr.createPhotoUri(context, "receipt")
            pendingCameraUri = uri
            cameraLauncher.launch(uri)
        } else {
            ocrStatus = "Kamerazugriff verweigert. Bitte in den Android-Einstellungen erlauben oder „Aus Galerie“ nutzen."
        }
    }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) runOcr(uri)
    }

    fun launchReceiptCamera() {
        if (PhotoOcr.hasCameraPermission(context)) {
            val uri = PhotoOcr.createPhotoUri(context, "receipt")
            pendingCameraUri = uri
            cameraLauncher.launch(uri)
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    val maxCategorySpend = (categoryBreakdown.maxOfOrNull { it.amountEur } ?: 1.0).coerceAtLeast(1.0)
    val topCategory = categoryBreakdown.firstOrNull()?.category ?: "–"

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text("Ausgaben", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ExpenseKpiCard(
                    label = "Monat gesamt",
                    value = String.format(Locale.GERMANY, "%.2f €", monthlySpendEur),
                    containerColor = FridgeColors.TealFreshContainer,
                    contentColor = FridgeColors.TealFreshOnContainer,
                    modifier = Modifier.weight(1f)
                )
                ExpenseKpiCard(
                    label = "Ø / Einkauf",
                    value = String.format(Locale.GERMANY, "%.2f €", averageReceiptEur),
                    containerColor = FridgeColors.AmberSoonContainer,
                    contentColor = FridgeColors.AmberSoonOnContainer,
                    modifier = Modifier.weight(1f)
                )
                ExpenseKpiCard(
                    label = "Top-Kategorie",
                    value = topCategory,
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        item {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { launchReceiptCamera() },
                        enabled = !ocrLoading,
                        colors = FridgeColors.accentButtonColors,
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 12.dp),
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                    ) {
                        Icon(Icons.Default.CameraAlt, contentDescription = "Bon fotografieren", modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Bon fotografieren", maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(
                        onClick = { imagePickerLauncher.launch("image/*") },
                        enabled = !ocrLoading,
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 12.dp),
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                    ) {
                        Icon(Icons.Default.PhotoLibrary, contentDescription = "Bon aus Galerie wählen", modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Aus Galerie", maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                OutlinedButton(
                    onClick = { showTextImportDialog = true },
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 12.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) {
                    Icon(Icons.Default.TextSnippet, contentDescription = "Bon-Text eingeben", modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Bon-Text eingeben", maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            if (ocrLoading) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = FridgeColors.TealFresh
                    )
                    Text(
                        text = ocrStatus ?: "Lokale OCR analysiert Bon…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else if (ocrStatus != null) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = ocrStatus!!,
                    style = MaterialTheme.typography.bodySmall,
                    color = FridgeColors.MagentaExpired
                )
            }
        }

        item {
            EditorialCard {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Ausgaben nach Kategorie",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    categoryBreakdown.forEachIndexed { idx, cat ->
                        val barColor = FridgeColors.ChartPalette[idx % FridgeColors.ChartPalette.size]
                        val fraction = (cat.amountEur / maxCategorySpend).toFloat().coerceIn(0.05f, 1f)
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = cat.category,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = String.format(Locale.GERMANY, "%.2f €", cat.amountEur),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(10.dp)
                                    .clip(RoundedCornerShape(5.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(fraction)
                                        .fillMaxHeight()
                                        .clip(RoundedCornerShape(5.dp))
                                        .background(barColor)
                                )
                            }
                        }
                    }
                }
            }
        }

        if (receipts.isEmpty()) {
            item {
                EmptyStateCard(
                    icon = Icons.Default.ReceiptLong,
                    title = "Noch keine Kassenbons erfasst",
                    description = "Scanne einen Bon per Foto oder importiere Bon-Text, um deine Ausgaben nach Kategorien zu verfolgen.",
                    actionLabel = "Bon fotografieren",
                    onAction = { launchReceiptCamera() }
                )
            }
        } else {
            item {
                Text(
                    text = "Letzte Kassenbons (${receipts.size})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
            }
            items(receipts, key = { it.id }) { receipt ->
                ReceiptCard(receipt = receipt)
            }
        }
    }

    if (showTextImportDialog) {
        var rawText by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showTextImportDialog = false },
            title = { Text("Bon-Text importieren (OCR-Parser)", fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Füge den erkannten Bon-Text ein oder tippe Positionen ein:",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = rawText,
                        onValueChange = { rawText = it },
                        minLines = 6,
                        maxLines = 10,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (isSubmitting) return@Button
                        isSubmitting = true
                        onImportReceiptText(rawText)
                        showTextImportDialog = false
                    },
                    enabled = rawText.isNotBlank() && !isSubmitting
                ) {
                    Text("Bon verbuchen")
                }
            },
            dismissButton = {
                TextButton(onClick = { showTextImportDialog = false }) { Text("Abbrechen") }
            }
        )
    }
}

@Composable
private fun ExpenseKpiCard(
    label: String,
    value: String,
    containerColor: androidx.compose.ui.graphics.Color,
    contentColor: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        color = containerColor,
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = contentColor
            )
            Text(
                text = value,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = contentColor,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun ReceiptCard(receipt: Receipt) {
    var expanded by remember { mutableStateOf(false) }

    EditorialCard(
        onClick = { expanded = !expanded },
        contentDescription = if (expanded) "Kassenbon ${receipt.store} einklappen" else "Kassenbon ${receipt.store} ausklappen"
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Default.ReceiptLong,
                        contentDescription = null,
                        tint = FridgeColors.TealFresh
                    )
                    Column {
                        Text(
                            text = receipt.store,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "${receipt.dateLabel} • ${receipt.items.size} Positionen" +
                                if (receipt.fromOcr) " • OCR" else "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = String.format(Locale.GERMANY, "%.2f €", receipt.totalEur),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Icon(
                        imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = if (expanded) "Positionen ausblenden" else "Positionen anzeigen"
                    )
                }
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier.padding(top = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    HorizontalDivider()
                    receipt.items.forEach { item ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "${item.name} (${item.category})",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = String.format(Locale.GERMANY, "%.2f €", item.priceEur),
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
        }
    }
}
