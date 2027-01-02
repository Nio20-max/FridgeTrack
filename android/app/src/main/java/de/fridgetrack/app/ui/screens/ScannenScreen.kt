package de.fridgetrack.app.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings as AndroidSettings
import android.view.KeyEvent as AndroidKeyEvent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.android.awaitFrame
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import de.fridgetrack.app.ocr.BarcodeDecoder
import de.fridgetrack.app.model.InventoryItem
import de.fridgetrack.app.model.ScanEvent
import de.fridgetrack.app.model.ScanMode
import de.fridgetrack.app.ui.theme.FridgeColors
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@Composable
fun ScannenScreen(
    scanMode: ScanMode,
    scanHistory: List<ScanEvent>,
    inventory: List<InventoryItem> = emptyList(),
    onScanModeChange: (ScanMode) -> Unit,
    onCodeScanned: (String, String) -> Unit,
    onRenameItem: (String, String) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier
) {
    var renameTarget by remember { mutableStateOf<ScanEvent?>(null) }
    val context = LocalContext.current
    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var cameraActive by remember { mutableStateOf(false) }
    var permissionDenied by remember { mutableStateOf(false) }
    var manualCode by remember { mutableStateOf("") }
    var hardwareBuffer by remember { mutableStateOf("") }
    var lastHardwareScanMs by remember { mutableLongStateOf(0L) }
    var manualFieldFocused by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
        permissionDenied = !granted
        if (granted) cameraActive = true
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val granted = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.CAMERA
                ) == PackageManager.PERMISSION_GRANTED
                hasCameraPermission = granted
                if (granted) permissionDenied = false
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .onPreviewKeyEvent { keyEvent ->
                // When the manual field is focused, let it process typed characters and the
                // Enter/Send action itself; capturing keys here would double-process input
                // from Bluetooth HID scanners that act as a keyboard.
                if (manualFieldFocused) return@onPreviewKeyEvent false
                // Support USB / Bluetooth HID barcode scanners sending Enter-terminated characters
                val native = keyEvent.nativeKeyEvent
                if (keyEvent.type == KeyEventType.KeyUp) {
                    if (native.keyCode == AndroidKeyEvent.KEYCODE_ENTER && hardwareBuffer.isNotBlank()) {
                        val scanned = hardwareBuffer.trim()
                        hardwareBuffer = ""
                        onCodeScanned(scanned, "USB/BT-Scanner")
                        true
                    } else {
                        val ch = native.unicodeChar
                        if (ch > 31) {
                            val now = System.currentTimeMillis()
                            if (now - lastHardwareScanMs > 500) {
                                hardwareBuffer = ""
                            }
                            lastHardwareScanMs = now
                            hardwareBuffer += ch.toChar()
                        }
                        false
                    }
                } else {
                    false
                }
            },
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text("Scannen", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        }

        item {
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                ScanMode.entries.forEachIndexed { index, mode ->
                    val selected = scanMode == mode
                    val activeContainer = if (mode == ScanMode.REIN) {
                        FridgeColors.TealFreshContainer
                    } else {
                        FridgeColors.MagentaExpiredContainer
                    }
                    val activeContent = if (mode == ScanMode.REIN) {
                        FridgeColors.TealFreshOnContainer
                    } else {
                        FridgeColors.MagentaExpiredOnContainer
                    }
                    SegmentedButton(
                        selected = selected,
                        onClick = { onScanModeChange(mode) },
                        shape = SegmentedButtonDefaults.itemShape(
                            index = index,
                            count = ScanMode.entries.size
                        ),
                        colors = SegmentedButtonDefaults.colors(
                            activeContainerColor = activeContainer,
                            activeContentColor = activeContent
                        ),
                        icon = {
                            Icon(
                                imageVector = if (mode == ScanMode.REIN) {
                                    Icons.Default.ArrowDownward
                                } else {
                                    Icons.Default.ArrowUpward
                                },
                                contentDescription = if (mode == ScanMode.REIN) "Rein (Einbuchen)" else "Raus (Verbrauch)",
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    ) {
                        Text(
                            text = if (mode == ScanMode.REIN) "Rein (Einbuchen)" else "Raus (Verbrauch)",
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (cameraActive && hasCameraPermission) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(210.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .border(
                                    width = 2.dp,
                                    color = if (scanMode == ScanMode.REIN) {
                                        FridgeColors.TealFresh
                                    } else {
                                        FridgeColors.MagentaExpired
                                    },
                                    shape = RoundedCornerShape(12.dp)
                                )
                        ) {
                            CameraBarcodePreview(
                                onBarcodeDetected = { code ->
                                    onCodeScanned(code, "Kamera")
                                },
                                modifier = Modifier.fillMaxSize()
                            )
                            Surface(
                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(8.dp)
                            ) {
                                Text(
                                    text = "Barcode oder QR-Code in den Rahmen halten",
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                )
                            }
                        }
                        OutlinedButton(
                            onClick = { cameraActive = false },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Kamera pausieren")
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(160.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.padding(16.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.QrCodeScanner,
                                    contentDescription = "Barcode-Scanner",
                                    tint = if (scanMode == ScanMode.REIN) {
                                        FridgeColors.TealFresh
                                    } else {
                                        FridgeColors.MagentaExpired
                                    },
                                    modifier = Modifier.size(40.dp)
                                )
                                Text(
                                    text = "Kamera-Scanner (EAN / QR)",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                if (permissionDenied || !hasCameraPermission) {
                                    Text(
                                        text = "Kamerazugriff verweigert. Bitte in den Android-App-Einstellungen erlauben oder einen Barcode manuell eingeben.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    TextButton(
                                        onClick = {
                                            val intent = Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                                data = Uri.parse("package:${context.packageName}")
                                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            }
                                            runCatching { context.startActivity(intent) }
                                        }
                                    ) {
                                        Text("App-Einstellungen öffnen")
                                    }
                                }
                                Button(
                                    onClick = {
                                        if (hasCameraPermission) {
                                            cameraActive = true
                                        } else {
                                            permissionLauncher.launch(Manifest.permission.CAMERA)
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = if (scanMode == ScanMode.REIN) {
                                            FridgeColors.TealFresh
                                        } else {
                                            FridgeColors.MagentaExpired
                                        },
                                        contentColor = FridgeColors.onAccent
                                    )
                                ) {
                                    Icon(Icons.Default.CameraAlt, contentDescription = "Kamera starten")
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("Kamera starten")
                                }
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = manualCode,
                            onValueChange = { manualCode = it },
                            label = { Text("Barcode / QR manuell oder USB-Scanner") },
                            placeholder = { Text("z.B. 4008400404127 oder FRIDGE:MODE:OUT") },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(
                                onSend = {
                                    if (manualCode.isNotBlank()) {
                                        onCodeScanned(manualCode, "Manuell")
                                        manualCode = ""
                                    }
                                }
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .onFocusChanged { focusState: FocusState ->
                                    if (focusState.isFocused != manualFieldFocused) {
                                        manualFieldFocused = focusState.isFocused
                                        hardwareBuffer = ""
                                    }
                                }
                        )
                        FilledIconButton(
                            onClick = {
                                if (manualCode.isNotBlank()) {
                                    onCodeScanned(manualCode, "Manuell")
                                    manualCode = ""
                                }
                            },
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = FridgeColors.TealFresh,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            )
                        ) {
                            Icon(Icons.Default.Send, contentDescription = "Code senden")
                        }
                    }

                    Text(
                        text = "QR-Steuerung: FRIDGE:MODE:IN / FRIDGE:MODE:OUT wechselt den Modus.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        item {
            Text(
                text = "Letzte Scans",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        }

        val latest = scanHistory.firstOrNull()
        if (latest != null && (latest.unknownProduct || looksLikeUnknownProduct(latest.itemName))) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(containerColor = FridgeColors.AmberSoonContainer)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Kein Produktname gefunden",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = FridgeColors.AmberSoonOnContainer
                            )
                            Text(
                                text = "${latest.itemName} • ${latest.code}",
                                style = MaterialTheme.typography.bodySmall,
                                color = FridgeColors.AmberSoonOnContainer
                            )
                        }
                        TextButton(onClick = { renameTarget = latest }) {
                            Icon(Icons.Default.Edit, contentDescription = "Artikel umbenennen", modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Umbenennen")
                        }
                    }
                }
            }
        }

        if (scanHistory.isEmpty()) {
            item {
                de.fridgetrack.app.ui.components.EmptyStateCard(
                    icon = Icons.Default.QrCodeScanner,
                    title = "Noch keine Scans",
                    description = "Richte die Kamera auf einen Barcode oder gib einen Code manuell ein, um Artikel ein- oder auszubuchen.",
                    actionLabel = null
                )
            }
        }

        items(scanHistory, key = { it.id }) { event ->
            val isIn = event.mode == ScanMode.REIN
            val canRename = event.unknownProduct || looksLikeUnknownProduct(event.itemName)
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Surface(
                            color = if (isIn) FridgeColors.TealFreshContainer else FridgeColors.MagentaExpiredContainer,
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(
                                text = event.mode.label,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = if (isIn) FridgeColors.TealFreshOnContainer else FridgeColors.MagentaExpiredOnContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                        Column {
                            Text(
                                text = event.itemName,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "${event.code} • ${event.source}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            text = event.timestampLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (canRename) {
                            TextButton(onClick = { renameTarget = event }) {
                                Icon(Icons.Default.Edit, contentDescription = "Artikel umbenennen", modifier = Modifier.size(14.dp))
                                Spacer(modifier = Modifier.width(2.dp))
                                Text("Umbenennen", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
        }
    }

    val target = renameTarget
    if (target != null) {
        var name by remember(target.id) { mutableStateOf(target.itemName) }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("Artikel umbenennen", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Barcode ${target.code}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("Produktname") },
                        placeholder = { Text("z.B. Ritter Sport Marzipan") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val id = target.itemId
                            ?: inventory.firstOrNull { it.barcode == target.code }?.id
                        if (!id.isNullOrBlank() && name.isNotBlank()) {
                            onRenameItem(id, name.trim())
                        }
                        renameTarget = null
                    },
                    enabled = name.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = FridgeColors.TealFresh,
                        contentColor = FridgeColors.onAccent
                    )
                ) { Text("Speichern") }
            },
            dismissButton = { TextButton(onClick = { renameTarget = null }) { Text("Abbrechen") } }
        )
    }
}

private fun looksLikeUnknownProduct(name: String): Boolean {
    val lower = name.trim().lowercase()
    return lower.startsWith("artikel ") || lower == "unbekannter artikel" || lower == "sonstiges"
}

@Composable
private fun CameraBarcodePreview(
    onBarcodeDetected: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentOnBarcode by rememberUpdatedState(onBarcodeDetected)
    val scope = rememberCoroutineScope()
    val executor = remember { Executors.newSingleThreadExecutor() }
    val lastCode = remember { AtomicReference<String?>(null) }
    val lastEmitMs = remember { AtomicLong(0L) }
    val cameraProviderRef = remember { AtomicReference<ProcessCameraProvider?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            runCatching { cameraProviderRef.get()?.unbindAll() }
            executor.shutdown()
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            val previewView = PreviewView(ctx)
            val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
            cameraProviderFuture.addListener({
                val provider = runCatching { cameraProviderFuture.get() }.getOrElse {
                    return@addListener
                }
                cameraProviderRef.set(provider)
                val preview = Preview.Builder().build().also {
                    it.surfaceProvider = previewView.surfaceProvider
                }
                val analysis = ImageAnalysis.Builder()
                    .setTargetResolution(android.util.Size(1280, 720))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .also { imageAnalysis ->
                        imageAnalysis.setAnalyzer(executor) { imageProxy ->
                            try {
                                val value = BarcodeDecoder.decode(imageProxy)
                                val now = System.currentTimeMillis()
                                val previous = lastCode.get()
                                if (!value.isNullOrBlank() && (value != previous || now - lastEmitMs.get() > 2500)) {
                                    lastCode.set(value)
                                    lastEmitMs.set(now)
                                    scope.launch {
                                        awaitFrame()
                                        currentOnBarcode(value)
                                    }
                                }
                            } finally {
                                imageProxy.close()
                            }
                        }
                    }

                runCatching {
                    provider.unbindAll()
                    provider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        analysis
                    )
                }
            }, ContextCompat.getMainExecutor(ctx))
            previewView
        }
    )
}
