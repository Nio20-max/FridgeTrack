package de.fridgetrack.app.ui.screens

import android.Manifest
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AddShoppingCart
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Restaurant
import androidx.compose.material.icons.filled.RestaurantMenu
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import de.fridgetrack.app.data.FridgeApiClient
import de.fridgetrack.app.ocr.PhotoOcr
import de.fridgetrack.app.model.Recipe
import de.fridgetrack.app.model.RecipeDraft
import de.fridgetrack.app.model.RecipeIngredient
import de.fridgetrack.app.ui.components.ConfirmDialog
import de.fridgetrack.app.ui.components.EditorialCard
import de.fridgetrack.app.ui.components.EmptyStateCard
import de.fridgetrack.app.ui.theme.FridgeColors
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
fun RezepteScreen(
    recipes: List<Recipe>,
    onCreateRecipe: (RecipeDraft, (Result<String>) -> Unit) -> Unit,
    onUpdateRecipe: (String, RecipeDraft, (Result<Unit>) -> Unit) -> Unit,
    onDeleteRecipe: (String) -> Unit,
    onImportRecipe: (String, (Result<RecipeDraft>) -> Unit) -> Unit,
    onImportBackground: (String) -> Unit = {},
    onImportRecipeFromText: (String, (Result<RecipeDraft>) -> Unit) -> Unit,
    onAddMissingToShoppingList: (String, Int) -> Unit,
    onMarkCooked: (String, Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var detailRecipe by remember { mutableStateOf<Recipe?>(null) }
    var editorState by remember { mutableStateOf<EditorTarget?>(null) }
    var showImportDialog by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<Recipe?>(null) }
    var photoStatus by remember { mutableStateOf<String?>(null) }
    var photoLoading by remember { mutableStateOf(false) }
    var pendingCameraUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    var useLeftoversFirst by remember { mutableStateOf(false) }

    val displayedRecipes = remember(recipes, useLeftoversFirst) {
        if (useLeftoversFirst) {
            recipes.sortedWith(
                compareByDescending<Recipe> { it.expiringMatchCount }
                    .thenByDescending { it.matchPercent }
                    .thenBy { it.title.lowercase(java.util.Locale.GERMANY) }
            )
        } else recipes
    }

    fun runPhotoOcr(uri: Uri) {
        photoLoading = true
        photoStatus = "Text wird lokal per Tesseract aus dem Foto gelesen…"
        scope.launch {
            PhotoOcr.pruneOldPhotos(context)
            PhotoOcr.recognizeText(context, uri)
                .onSuccess { text ->
                    PhotoOcr.deleteTempPhoto(context, uri)
                    if (text.isBlank()) {
                        photoLoading = false
                        photoStatus = "Kein Text auf dem Foto erkannt. Bitte schärfer fotografieren."
                        return@onSuccess
                    }
                    photoStatus = "Rezepttext wird analysiert…"
                    onImportRecipeFromText(text) { result ->
                        photoLoading = false
                        result.onSuccess { draft ->
                            photoStatus = null
                            showImportDialog = false
                            editorState = EditorTarget.New(draft)
                        }.onFailure { err ->
                            photoStatus = "Rezept konnte nicht erkannt werden: ${err.localizedMessage ?: "Unbekannt"}"
                        }
                    }
                }
                .onFailure { err ->
                    PhotoOcr.deleteTempPhoto(context, uri)
                    photoLoading = false
                    photoStatus = "OCR-Fehler: ${err.localizedMessage ?: "Unbekannt"}"
                }
        }
    }

    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture()
    ) { success ->
        val uri = pendingCameraUri
        pendingCameraUri = null
        if (success && uri != null) {
            runPhotoOcr(uri)
        } else if (!success) {
            photoStatus = "Fotoaufnahme abgebrochen"
        }
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            val uri = PhotoOcr.createPhotoUri(context, "recipe")
            pendingCameraUri = uri
            cameraLauncher.launch(uri)
        } else {
            photoStatus = "Kamerazugriff verweigert. Bitte in den Android-Einstellungen erlauben oder „Aus Galerie“ nutzen."
        }
    }

    val galleryLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) runPhotoOcr(uri)
    }

    fun launchRecipeCamera() {
        if (PhotoOcr.hasCameraPermission(context)) {
            val uri = PhotoOcr.createPhotoUri(context, "recipe")
            pendingCameraUri = uri
            cameraLauncher.launch(uri)
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    // Keep detail fresh if recipes list changes
    val currentDetail = detailRecipe?.let { d -> recipes.firstOrNull { it.id == d.id } ?: d }

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilterChip(
                    selected = useLeftoversFirst,
                    onClick = { useLeftoversFirst = !useLeftoversFirst },
                    label = { Text("Reste verwerten") },
                    leadingIcon = if (useLeftoversFirst) {
                        {
                            Icon(
                                Icons.Default.CheckCircle,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    } else null,
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = FridgeColors.AmberSoonContainer,
                        selectedLabelColor = FridgeColors.AmberSoonOnContainer,
                        selectedLeadingIconColor = FridgeColors.AmberSoonOnContainer
                    )
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Rezepte",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "${recipes.size} gespeicherte Rezepte",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                OutlinedButton(
                    onClick = { showImportDialog = true },
                    enabled = !photoLoading,
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = FridgeColors.TealFresh)
                ) {
                    Icon(Icons.Default.Link, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Import", maxLines = 1)
                }
                OutlinedButton(
                    onClick = { launchRecipeCamera() },
                    enabled = !photoLoading,
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = FridgeColors.TealFresh)
                ) {
                    Icon(Icons.Default.CameraAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Foto", maxLines = 1)
                }
                Button(
                    onClick = { editorState = EditorTarget.New(null) },
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                    colors = FridgeColors.accentButtonColors
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("+ Neu", maxLines = 1)
                }
            }
            if (photoLoading) {
                Spacer(modifier = Modifier.height(6.dp))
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
                        text = photoStatus ?: "Foto wird analysiert…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else if (photoStatus != null) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = photoStatus!!,
                    style = MaterialTheme.typography.bodySmall,
                    color = FridgeColors.MagentaExpired
                )
            }
        }

        if (recipes.isEmpty()) {
            item {
                EmptyStateCard(
                    icon = Icons.Default.RestaurantMenu,
                    title = "Noch keine Rezepte",
                    description = "Importiere eins von Chefkoch oder erstelle ein neues – Zutaten werden automatisch mit deinem Bestand abgeglichen.",
                    actionLabel = "+ Rezept erstellen",
                    onAction = { editorState = EditorTarget.New(null) }
                )
            }
            item {
                OutlinedButton(
                    onClick = { showImportDialog = true },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(Icons.Default.Link, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Von Chefkoch / URL importieren")
                }
            }
        } else {
            items(displayedRecipes, key = { it.id }) { recipe ->
                RecipeSummaryCard(
                    recipe = recipe,
                    onClick = { detailRecipe = recipe }
                )
            }
        }
    }

    val detail = currentDetail
    if (detail != null) {
        RecipeDetailDialog(
            recipe = detail,
            onDismiss = { detailRecipe = null },
            onAddMissing = { servings -> onAddMissingToShoppingList(detail.id, servings) },
            onMarkCooked = { servings -> onMarkCooked(detail.id, servings) },
            onEdit = { editorState = EditorTarget.Edit(detail) },
            onDelete = { pendingDelete = detail }
        )
    }

    val target = editorState
    if (target != null) {
        RecipeEditorDialog(
            target = target,
            onDismiss = { editorState = null },
            onSave = { draft ->
                when (target) {
                    is EditorTarget.New -> onCreateRecipe(draft) { result ->
                        if (result.isSuccess) editorState = null
                    }
                    is EditorTarget.Edit -> onUpdateRecipe(target.recipe.id, draft) { result ->
                        if (result.isSuccess) editorState = null
                    }
                }
            }
        )
    }

    if (showImportDialog) {
        RecipeImportDialog(
            onDismiss = { showImportDialog = false },
            onImportUrl = { url, onResult -> onImportRecipe(url, onResult) },
            onImportSuccess = { draft ->
                showImportDialog = false
                editorState = EditorTarget.New(draft)
            },
            onImportBackgroundUrl = { url ->
                showImportDialog = false
                onImportBackground(url)
            },
            onTakePhoto = {
                showImportDialog = false
                launchRecipeCamera()
            },
            onPickGallery = {
                showImportDialog = false
                galleryLauncher.launch("image/*")
            }
        )
    }

    pendingDelete?.let { recipe ->
        ConfirmDialog(
            title = "Rezept löschen?",
            message = "„${recipe.title}“ wird unwiderruflich gelöscht.",
            onConfirm = {
                onDeleteRecipe(recipe.id)
                if (detailRecipe?.id == recipe.id) detailRecipe = null
                pendingDelete = null
            },
            onDismiss = { pendingDelete = null }
        )
    }
}

private sealed class EditorTarget {
    data class New(val initialDraft: RecipeDraft?) : EditorTarget()
    data class Edit(val recipe: Recipe) : EditorTarget()
}

@Composable
private fun RecipeSummaryCard(
    recipe: Recipe,
    onClick: () -> Unit
) {
    val match = recipe.matchPercent
    val matchLabel = when {
        match >= 80 -> "Gut da"
        match >= 50 -> "Teilweise da"
        else -> "Wenig da"
    }
    val (matchContainer, matchOnContainer) = when {
        match >= 80 -> FridgeColors.TealFreshContainer to FridgeColors.TealFreshOnContainer
        match >= 50 -> FridgeColors.AmberSoonContainer to FridgeColors.AmberSoonOnContainer
        else -> FridgeColors.MagentaExpiredContainer to FridgeColors.MagentaExpiredOnContainer
    }

    EditorialCard(onClick = onClick, contentDescription = "Rezept ${recipe.title} öffnen, $matchLabel ($match%)") {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = recipe.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(Icons.Default.Schedule, contentDescription = null, modifier = Modifier.size(14.dp), tint = FridgeColors.InkMuted)
                        val portions = if (recipe.servings == 1) "1 Person" else "${recipe.servings} Personen"
                        Text(
                            text = "${recipe.durationMinutes} Min. • $portions",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Surface(color = matchContainer, shape = RoundedCornerShape(10.dp)) {
                    Text(
                        text = "$match% • $matchLabel",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = matchOnContainer,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }
            }

            if (recipe.expiringMatchCount > 0) {
                Surface(
                    color = FridgeColors.AmberSoonContainer,
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = "Verwertet ${recipe.expiringMatchCount} bald ablaufende",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = FridgeColors.AmberSoonOnContainer
                        )
                        if (recipe.expiringIngredients.isNotEmpty()) {
                            Text(
                                text = recipe.expiringIngredients.joinToString(", "),
                                style = MaterialTheme.typography.bodySmall,
                                color = FridgeColors.AmberSoonOnContainer,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                LinearProgressIndicator(
                    progress = { match / 100f },
                    color = when {
                        match >= 80 -> FridgeColors.TealFresh
                        match >= 50 -> FridgeColors.AmberSoon
                        else -> FridgeColors.MagentaExpired
                    },
                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier
                        .weight(1f)
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                )
                Text(
                    text = "$match% $matchLabel",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = matchOnContainer
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "${recipe.ingredients.size} Zutaten • ${recipe.missingIngredients.size} fehlen",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "Details ›",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = FridgeColors.TealFresh
                )
            }
        }
    }
}

@Composable
private fun RecipeDetailDialog(
    recipe: Recipe,
    onDismiss: () -> Unit,
    onAddMissing: (Int) -> Unit,
    onMarkCooked: (Int) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    var servings by remember(recipe.id) { mutableStateOf(recipe.servings) }
    val steps = recipe.instructionSteps
    var checkedSteps by remember(recipe.id, steps) {
        mutableStateOf(List(steps.size) { false })
    }
    var isSubmitting by remember { mutableStateOf(false) }
    val scale = servings.toDouble() / recipe.servings.coerceAtLeast(1).toDouble()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(recipe.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(
                    text = "${recipe.durationMinutes} Min. • ${recipe.matchPercent}% Zutaten vorrätig",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                if (recipe.description.isNotBlank()) {
                    Text(recipe.description, style = MaterialTheme.typography.bodyMedium)
                }

                // servings stepper
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(FridgeColors.BackgroundWarm, RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Personen", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = { servings = (servings - 1).coerceAtLeast(1) },
                            modifier = Modifier.semantics { contentDescription = "Personen verringern" }
                        ) {
                            Text("−", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        }
                        Text(
                            text = "$servings",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 10.dp)
                        )
                        IconButton(
                            onClick = { servings = (servings + 1).coerceAtMost(20) },
                            modifier = Modifier.semantics { contentDescription = "Personen erhöhen" }
                        ) {
                            Text("+", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                // Scaled ingredients
                Text("Zutaten", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                if (recipe.ingredients.isEmpty()) {
                    Text("Keine Zutaten hinterlegt", style = MaterialTheme.typography.bodySmall, color = FridgeColors.InkMuted)
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        recipe.ingredients.forEach { ing ->
                            val (qty, unit) = FridgeApiClient.parseAmount(ing.amount)
                            val scaled = qty * scale
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = if (ing.inStock) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
                                    contentDescription = if (ing.inStock) "Vorrätig" else "Fehlt",
                                    tint = if (ing.inStock) FridgeColors.TealFresh else FridgeColors.AmberSoon,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = ing.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (ing.inStock) MaterialTheme.colorScheme.onSurface else FridgeColors.InkSecondary,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    text = FridgeApiClient.formatAmount(scaled, unit),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }

                // Checkable numbered instructions
                if (steps.isNotEmpty()) {
                    Text("Schritt-für-Schritt-Anleitung", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        steps.forEachIndexed { index, step ->
                            val isChecked = checkedSteps.getOrElse(index) { false }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .semantics(mergeDescendants = true) {
                                        contentDescription = "Schritt ${index + 1}: $step, ${if (isChecked) "erledigt" else "offen"}"
                                    }
                                    .clickable {
                                        checkedSteps = checkedSteps.toMutableList().also {
                                            while (it.size <= index) it.add(false)
                                            it[index] = !isChecked
                                        }
                                    }
                                    .heightIn(min = 48.dp)
                                    .padding(horizontal = 4.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = if (isChecked) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
                                    contentDescription = null,
                                    tint = if (isChecked) FridgeColors.TealFresh else FridgeColors.InkMuted,
                                    modifier = Modifier.size(28.dp)
                                )
                                Surface(
                                    color = FridgeColors.TealFreshContainer,
                                    shape = RoundedCornerShape(6.dp)
                                ) {
                                    Text(
                                        text = "${index + 1}",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = FridgeColors.TealFreshOnContainer,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                    )
                                }
                                Text(
                                    text = step,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (isChecked) FridgeColors.InkMuted else MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }

                // Secondary actions
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = onEdit,
                        enabled = !isSubmitting,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp)
                    ) { Text("Bearbeiten") }
                    OutlinedButton(
                        onClick = {
                            isSubmitting = true
                            onDelete()
                        },
                        enabled = !isSubmitting,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = FridgeColors.MagentaExpired)
                    ) {
                        Icon(Icons.Default.DeleteOutline, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Löschen")
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        isSubmitting = true
                        onAddMissing(servings)
                    },
                    enabled = !isSubmitting,
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = FridgeColors.TealFresh)
                ) {
                    Icon(Icons.Default.AddShoppingCart, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Auf Liste")
                }
                Button(
                    onClick = {
                        isSubmitting = true
                        onMarkCooked(servings)
                    },
                    enabled = !isSubmitting,
                    shape = RoundedCornerShape(10.dp),
                    colors = FridgeColors.accentButtonColors
                ) {
                    Icon(Icons.Default.Restaurant, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Gekocht")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Schließen") }
        }
    )
}

@Composable
private fun RecipeImportDialog(
    onDismiss: () -> Unit,
    onImportUrl: (String, (Result<RecipeDraft>) -> Unit) -> Unit,
    onImportSuccess: (RecipeDraft) -> Unit,
    onImportBackgroundUrl: (String) -> Unit,
    onTakePhoto: () -> Unit,
    onPickGallery: () -> Unit
) {
    var url by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var importError by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = { if (!loading) onDismiss() },
        title = { Text("Rezept importieren", fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "URL (Chefkoch, Instagram Reel & Co.) oder fotografiere ein Rezept – Zutaten und Schritte werden vor dem Speichern im Editor geprüft.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it; importError = null },
                    label = { Text("Rezept-URL") },
                    placeholder = { Text("https://www.instagram.com/reel/...") },
                    singleLine = true,
                    isError = importError != null,
                    modifier = Modifier.fillMaxWidth()
                )
                if (importError != null) {
                    Text(
                        text = importError!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = FridgeColors.MagentaExpired
                    )
                }
                Button(
                    onClick = {
                        importError = null
                        loading = true
                        onImportUrl(url.trim()) { result ->
                            loading = false
                            result.onSuccess { draft ->
                                importError = null
                                onImportSuccess(draft)
                            }.onFailure { err ->
                                importError = "Import fehlgeschlagen: ${err.localizedMessage ?: "Unbekannt"}"
                            }
                        }
                    },
                    enabled = url.isNotBlank() && !loading,
                    colors = FridgeColors.accentButtonColors,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp)
                ) { Text("Von URL importieren") }
                OutlinedButton(
                    onClick = { onImportBackgroundUrl(url.trim()) },
                    enabled = url.isNotBlank() && !loading,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = FridgeColors.TealFresh)
                ) { Text("Instagram / Reel im Hintergrund importieren") }
                HorizontalDivider(color = FridgeColors.CardBorder)
                Text("Rezept aus Foto", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                OutlinedButton(
                    onClick = onTakePhoto,
                    enabled = !loading,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = FridgeColors.TealFresh)
                ) {
                    Icon(Icons.Default.CameraAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Rezept fotografieren")
                }
                OutlinedButton(
                    onClick = onPickGallery,
                    enabled = !loading,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = FridgeColors.TealFresh)
                ) {
                    Icon(Icons.Default.PhotoLibrary, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Aus Galerie")
                }
                if (loading) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = FridgeColors.TealFresh)
                        Text("Rezept wird geladen…", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Schließen") } }
    )
}

@Composable
private fun RecipeEditorDialog(
    target: EditorTarget,
    onDismiss: () -> Unit,
    onSave: (RecipeDraft) -> Unit
) {
    val prefill = when (target) {
        is EditorTarget.New -> target.initialDraft
        is EditorTarget.Edit -> null
    }
    val existing = (target as? EditorTarget.Edit)?.recipe

    val editorKey = existing?.id ?: "new"
    var title by remember(editorKey) { mutableStateOf(prefill?.title ?: existing?.title ?: "") }
    var servingsText by remember(editorKey) {
        mutableStateOf((prefill?.servings ?: existing?.servings ?: 2).toString())
    }
    var prepMinutesText by remember(editorKey) {
        mutableStateOf((prefill?.prepMinutes ?: existing?.durationMinutes ?: 20).toString())
    }
    var cookMinutesText by remember(editorKey) {
        mutableStateOf((prefill?.cookMinutes ?: 0).toString())
    }
    var description by remember(editorKey) { mutableStateOf(prefill?.description ?: existing?.description ?: "") }
    var instructions by remember(editorKey) { mutableStateOf(prefill?.instructions ?: existing?.instructions ?: "") }
    var ingredients by remember(editorKey) {
        mutableStateOf(
            prefill?.ingredients ?: existing?.ingredients ?: listOf(RecipeIngredient("", "1 Stk", false, 1.0, "Stk"))
        )
    }
    var errorMessage by remember(editorKey) { mutableStateOf<String?>(null) }
    var isSubmitting by remember(editorKey) { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = if (existing != null) "Rezept bearbeiten" else if (prefill != null) "Importiertes Rezept prüfen" else "Neues Rezept",
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it; errorMessage = null },
                    label = { Text("Rezeptname") },
                    placeholder = { Text("z.B. Linsensuppe") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = servingsText,
                        onValueChange = { servingsText = it.filter { c -> c.isDigit() }.take(3) },
                        label = { Text("Personen") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = prepMinutesText,
                        onValueChange = { prepMinutesText = it.filter { c -> c.isDigit() }.take(4) },
                        label = { Text("Vorbereitung (Min.)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = cookMinutesText,
                        onValueChange = { cookMinutesText = it.filter { c -> c.isDigit() }.take(4) },
                        label = { Text("Kochen (Min.)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                }
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("Kurzbeschreibung (optional)") },
                    modifier = Modifier.fillMaxWidth()
                )

                Text("Zutaten", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    ingredients.forEachIndexed { index, ing ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            OutlinedTextField(
                                value = ing.name,
                                onValueChange = { v -> ingredients = ingredients.toMutableList().also { it[index] = ing.copy(name = v) } },
                                label = { Text("Zutat") },
                                singleLine = true,
                                modifier = Modifier.weight(1.4f)
                            )
                            OutlinedTextField(
                                value = ing.amount,
                                onValueChange = { v -> ingredients = ingredients.toMutableList().also { it[index] = ing.copy(amount = v) } },
                                label = { Text("Menge") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(onClick = { ingredients = ingredients.toMutableList().also { it.removeAt(index) } }) {
                                Icon(Icons.Default.DeleteOutline, contentDescription = "Zutat entfernen", modifier = Modifier.size(18.dp), tint = FridgeColors.MagentaExpired)
                            }
                        }
                    }
                    TextButton(onClick = {
                        ingredients = ingredients + RecipeIngredient("", "1 Stk", false, 1.0, "Stk")
                    }) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Zutat hinzufügen")
                    }
                }

                OutlinedTextField(
                    value = instructions,
                    onValueChange = { instructions = it },
                    label = { Text("Schritt-für-Schritt-Anleitung") },
                    placeholder = { Text("1. Zwiebeln andünsten…\n2. …") },
                    minLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )

                if (errorMessage != null) {
                    Text(errorMessage!!, color = FridgeColors.MagentaExpired, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (isSubmitting) return@Button
                    if (title.isBlank()) {
                        errorMessage = "Bitte einen Rezeptnamen eingeben"
                        return@Button
                    }
                    isSubmitting = true
                    val parsedIngredients = ingredients.filter { it.name.isNotBlank() }.map { ing ->
                        val (qty, unit) = FridgeApiClient.parseAmount(ing.amount)
                        ing.copy(quantity = qty, unit = unit, amount = FridgeApiClient.formatAmount(qty, unit))
                    }
                    onSave(
                        RecipeDraft(
                            title = title.trim(),
                            servings = servingsText.toIntOrNull()?.coerceAtLeast(1) ?: 2,
                            prepMinutes = prepMinutesText.toIntOrNull() ?: 0,
                            cookMinutes = cookMinutesText.toIntOrNull() ?: 0,
                            description = description.trim(),
                            ingredients = parsedIngredients,
                            instructions = instructions.trim()
                        )
                    )
                },
                enabled = !isSubmitting,
                colors = FridgeColors.accentButtonColors
            ) { Text("Speichern") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } }
    )
}
