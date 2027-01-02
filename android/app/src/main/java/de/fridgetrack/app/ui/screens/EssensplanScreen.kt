package de.fridgetrack.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import de.fridgetrack.app.model.MealPlanEntry
import de.fridgetrack.app.model.MealType
import de.fridgetrack.app.model.Recipe
import de.fridgetrack.app.ui.components.ConfirmDialog
import de.fridgetrack.app.ui.components.EditorialCard
import de.fridgetrack.app.ui.components.EmptyStateCard
import de.fridgetrack.app.ui.theme.FridgeColors
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.Locale

@Composable
fun EssensplanScreen(
    mealPlan: List<MealPlanEntry>,
    recipes: List<Recipe>,
    onAddEntry: (MealPlanEntry) -> Unit,
    onDeleteEntry: (String) -> Unit,
    onCreateWeeklyShopping: () -> Unit,
    modifier: Modifier = Modifier
) {
    var weekOffset by remember { mutableStateOf(0) }
    var showPlanDialog by remember { mutableStateOf<LocalDate?>(null) }
    var pendingDeleteEntry by remember { mutableStateOf<MealPlanEntry?>(null) }

    val today = LocalDate.now()
    val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).plusWeeks(weekOffset.toLong())
    val days = (0..6).map { monday.plusDays(it.toLong()) }
    val preferredPlanDate = if (today in days) today else monday
    val weekLabel = if (weekOffset == 0) "Diese Woche" else if (weekOffset == -1) "Letzte Woche" else if (weekOffset == 1) "Nächste Woche"
    else "${days.first().format(DateTimeFormatter.ofPattern("d.M.", Locale.GERMANY))} – ${days.last().format(DateTimeFormatter.ofPattern("d.M.yyyy", Locale.GERMANY))}"

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = { weekOffset -= 1 },
                    modifier = Modifier.semantics { contentDescription = "Vorherige Woche" }
                ) {
                    Text("‹", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "Essensplan",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = weekLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(
                    onClick = { weekOffset += 1 },
                    modifier = Modifier.semantics { contentDescription = "Nächste Woche" }
                ) {
                    Text("›", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                }
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = { onCreateWeeklyShopping() },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = FridgeColors.TealFresh)
                ) {
                    Icon(Icons.Default.ShoppingCart, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Wocheneinkauf erstellen", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Button(
                    onClick = { showPlanDialog = preferredPlanDate },
                    shape = RoundedCornerShape(12.dp),
                    colors = FridgeColors.accentButtonColors
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Planen")
                }
            }
        }

        if (mealPlan.none { it.date in days }) {
            item {
                EmptyStateCard(
                    icon = Icons.Default.CalendarMonth,
                    title = "Noch keine Mahlzeiten geplant",
                    description = "Plane Frühstück, Mittag- und Abendessen für die Woche – daraus lässt sich mit einem Tap der Wocheneinkauf erstellen.",
                    actionLabel = "+ Mahlzeit planen",
                    onAction = { showPlanDialog = preferredPlanDate }
                )
            }
        }

        items(days, key = { it.toString() }) { day ->
            val entries = mealPlan.filter { it.date == day }
                .sortedBy { it.mealType.ordinal }
            DayCard(
                date = day,
                entries = entries,
                onAddMeal = { showPlanDialog = day },
                onRequestDeleteEntry = { pendingDeleteEntry = it }
            )
        }
    }

    val deleteEntry = pendingDeleteEntry
    if (deleteEntry != null) {
        ConfirmDialog(
            title = "Mahlzeit löschen?",
            message = "„${deleteEntry.title}“ (${deleteEntry.mealType.label}) wird aus dem Essensplan entfernt.",
            onConfirm = {
                onDeleteEntry(deleteEntry.id)
                pendingDeleteEntry = null
            },
            onDismiss = { pendingDeleteEntry = null }
        )
    }

    val dialogDate = showPlanDialog
    if (dialogDate != null) {
        PlanMealDialog(
            initialDate = dialogDate,
            availableDates = days,
            recipes = recipes,
            onDismiss = { showPlanDialog = null },
            onSave = { entry ->
                onAddEntry(entry)
                showPlanDialog = null
            }
        )
    }
}

@Composable
private fun DayCard(
    date: LocalDate,
    entries: List<MealPlanEntry>,
    onAddMeal: () -> Unit,
    onRequestDeleteEntry: (MealPlanEntry) -> Unit
) {
    val today = LocalDate.now()
    val isToday = date == today
    val dayName = date.format(DateTimeFormatter.ofPattern("EEEE", Locale.GERMANY))
        .replaceFirstChar { it.uppercase() }
    val dateLabel = date.format(DateTimeFormatter.ofPattern("d. MMM", Locale.GERMANY))

    EditorialCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = dayName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = if (isToday) FridgeColors.TealFresh else MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = dateLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (isToday) {
                        Surface(
                            color = FridgeColors.TealFreshContainer,
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(
                                text = "Heute",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = FridgeColors.TealFreshOnContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }
                }
                TextButton(onClick = onAddMeal) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("+ Mahlzeit planen", style = MaterialTheme.typography.labelMedium)
                }
            }

            if (entries.isEmpty()) {
                Text(
                    text = "Noch nichts geplant",
                    style = MaterialTheme.typography.bodySmall,
                    color = FridgeColors.InkMuted
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    entries.forEach { entry ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(10.dp))
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = entry.mealType.label,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = FridgeColors.TealFresh
                                )
                                Text(
                                    text = entry.title,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Surface(
                                color = FridgeColors.AmberSoonContainer,
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                ) {
                                    Icon(
                                        Icons.Default.People,
                                        contentDescription = null,
                                        modifier = Modifier.size(13.dp),
                                        tint = FridgeColors.AmberSoonOnContainer
                                    )
                                    Text(
                                        text = "${entry.servings} Pers.",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = FridgeColors.AmberSoonOnContainer
                                    )
                                }
                            }
                            IconButton(
                                onClick = { onRequestDeleteEntry(entry) },
                                modifier = Modifier.size(48.dp)
                            ) {
                                Icon(
                                    Icons.Default.DeleteOutline,
                                    contentDescription = "Mahlzeit löschen",
                                    modifier = Modifier.size(18.dp),
                                    tint = FridgeColors.MagentaExpired
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlanMealDialog(
    initialDate: LocalDate,
    availableDates: List<LocalDate>,
    recipes: List<Recipe>,
    onDismiss: () -> Unit,
    onSave: (MealPlanEntry) -> Unit
) {
    var selectedDate by remember { mutableStateOf(initialDate) }
    var mealType by remember { mutableStateOf(MealType.ABEND) }
    var selectedRecipeId by remember { mutableStateOf<String?>(null) }
    var customTitle by remember { mutableStateOf("") }
    var servings by remember { mutableStateOf(2) }
    var isSubmitting by remember { mutableStateOf(false) }

    val selectedRecipe = recipes.firstOrNull { it.id == selectedRecipeId }
    val effectiveTitle = selectedRecipe?.title ?: customTitle.trim()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Mahlzeit planen", fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Datum wählen", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    availableDates.forEach { d ->
                        FilterChip(
                            selected = selectedDate == d,
                            onClick = { selectedDate = d },
                            label = {
                                Text(
                                    d.format(DateTimeFormatter.ofPattern("E d.", Locale.GERMANY)),
                                    style = MaterialTheme.typography.labelSmall
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = FridgeColors.TealFreshContainer,
                                selectedLabelColor = FridgeColors.TealFreshOnContainer
                            )
                        )
                    }
                }

                Text("Mahlzeit", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    MealType.entries.forEach { type ->
                        FilterChip(
                            selected = mealType == type,
                            onClick = { mealType = type },
                            label = { Text(type.label, style = MaterialTheme.typography.labelSmall) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = FridgeColors.TealFreshContainer,
                                selectedLabelColor = FridgeColors.TealFreshOnContainer
                            )
                        )
                    }
                }

                if (recipes.isNotEmpty()) {
                    Text("Rezept auswählen (optional)", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        FilterChip(
                            selected = selectedRecipeId == null,
                            onClick = { selectedRecipeId = null },
                            label = { Text("Eigener Titel", style = MaterialTheme.typography.labelSmall) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = FridgeColors.TealFreshContainer,
                                selectedLabelColor = FridgeColors.TealFreshOnContainer
                            )
                        )
                        recipes.forEach { r ->
                            FilterChip(
                                selected = selectedRecipeId == r.id,
                                onClick = {
                                    selectedRecipeId = if (selectedRecipeId == r.id) null else r.id
                                    servings = r.servings
                                },
                                label = { Text(r.title, style = MaterialTheme.typography.labelSmall, maxLines = 1) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = FridgeColors.TealFreshContainer,
                                    selectedLabelColor = FridgeColors.TealFreshOnContainer
                                )
                            )
                        }
                    }
                }

                if (selectedRecipe == null) {
                    OutlinedTextField(
                        value = customTitle,
                        onValueChange = { customTitle = it },
                        label = { Text("Titel der Mahlzeit") },
                        placeholder = { Text("z.B. Reste-Auflauf") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Anzahl Personen", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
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
                            modifier = Modifier.padding(horizontal = 8.dp)
                        )
                        IconButton(
                            onClick = { servings = (servings + 1).coerceAtMost(20) },
                            modifier = Modifier.semantics { contentDescription = "Personen erhöhen" }
                        ) {
                            Text("+", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (isSubmitting) return@Button
                    isSubmitting = true
                    onSave(
                        MealPlanEntry(
                            id = "",
                            date = selectedDate,
                            mealType = mealType,
                            recipeId = selectedRecipeId,
                            title = effectiveTitle.ifBlank { mealType.label },
                            servings = servings
                        )
                    )
                },
                enabled = effectiveTitle.isNotBlank() && !isSubmitting,
                colors = FridgeColors.accentButtonColors
            ) { Text("Speichern") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } }
    )
}
