package de.fridgetrack.app.ui.screens

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Kitchen
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import de.fridgetrack.app.model.ExpiryStatus
import de.fridgetrack.app.model.InventoryItem
import de.fridgetrack.app.model.StorageLocation
import de.fridgetrack.app.ui.components.ConfirmDialog
import de.fridgetrack.app.ui.components.EditorialCard
import de.fridgetrack.app.ui.components.ExpiryBadge
import de.fridgetrack.app.ui.theme.FridgeColors
import java.time.LocalDate
import java.time.format.DateTimeFormatter

private data class ItemGroup(
    val key: String,
    val items: List<InventoryItem>
) {
    val displayName: String get() = items.first().name
    val category: String get() = items.first().category
    val location: StorageLocation get() = items.first().location
    val unit: String get() = items.first().unit
    val totalQuantity: Int get() = items.sumOf { it.quantity }
    val soonestItem: InventoryItem get() = items.minByOrNull { it.daysUntilExpiry } ?: items.first()
}

@Composable
fun KuehlschrankScreen(
    inventory: List<InventoryItem>,
    onAdjustQuantity: (String, Int) -> Unit,
    onAddItem: (String, String, StorageLocation, Int, String, Int, Boolean, Int) -> Unit,
    onRenameItem: (String, String) -> Unit = { _, _ -> },
    onUpdateItem: (String, String, String?, Boolean?, Int?) -> Unit = { _, _, _, _, _ -> },
    onToggleFavorite: (String) -> Unit = { _ -> },
    modifier: Modifier = Modifier
) {
    var selectedLocation by remember { mutableStateOf<StorageLocation?>(null) }
    var favoritesOnly by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var showAddDialog by remember { mutableStateOf(false) }
    var editTarget by remember { mutableStateOf<InventoryItem?>(null) }
    var pendingZeroDelete by remember { mutableStateOf<InventoryItem?>(null) }

    fun handleDecrement(item: InventoryItem) {
        if (item.quantity <= 1) {
            pendingZeroDelete = item
        } else {
            onAdjustQuantity(item.id, -1)
        }
    }

    val filtered = remember(inventory, selectedLocation, favoritesOnly, searchQuery) {
        inventory.filter { item ->
            val locMatch = selectedLocation == null || item.location == selectedLocation
            val favMatch = !favoritesOnly || item.isFavorite
            val queryMatch = searchQuery.isBlank() ||
                item.name.contains(searchQuery, ignoreCase = true) ||
                item.category.contains(searchQuery, ignoreCase = true)
            locMatch && favMatch && queryMatch
        }.sortedBy { it.daysUntilExpiry }
    }

    val groups = remember(filtered) {
        filtered
            .groupBy { item ->
                "${item.barcode?.takeIf { it.isNotBlank() } ?: item.name.trim().lowercase()}|${item.location.apiValue}"
            }
            .map { (key, items) -> ItemGroup(key = key, items = items) }
            .sortedBy { it.soonestItem.daysUntilExpiry }
    }

    val freshCount = inventory.count { it.expiryStatus == ExpiryStatus.FRISCH }
    val soonCount = inventory.count { it.expiryStatus == ExpiryStatus.BALD_AB }
    val expiredCount = inventory.count { it.expiryStatus == ExpiryStatus.ABGELAUFEN }

    Box(modifier = modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 100.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                Text(
                    text = "Kühlschrank",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold
                )
            }
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    StatusKpiTile("Frisch", freshCount, FridgeColors.TealFreshContainer, FridgeColors.TealFreshOnContainer, Modifier.weight(1f))
                    StatusKpiTile("Bald ab", soonCount, FridgeColors.AmberSoonContainer, FridgeColors.AmberSoonOnContainer, Modifier.weight(1f))
                    StatusKpiTile("Abgelaufen", expiredCount, FridgeColors.MagentaExpiredContainer, FridgeColors.MagentaExpiredOnContainer, Modifier.weight(1f))
                }
            }
            item {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Im Bestand suchen…") },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            item {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        FilterChip(
                            selected = selectedLocation == null,
                            onClick = { selectedLocation = null },
                            label = { Text("Alle (${inventory.size})") },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = FridgeColors.TealFreshContainer,
                                selectedLabelColor = FridgeColors.TealFreshOnContainer
                            )
                        )
                    }
                    items(StorageLocation.entries) { loc ->
                        FilterChip(
                            selected = selectedLocation == loc,
                            onClick = { selectedLocation = if (selectedLocation == loc) null else loc },
                            label = { Text("${loc.label} (${inventory.count { it.location == loc }})") },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = FridgeColors.TealFreshContainer,
                                selectedLabelColor = FridgeColors.TealFreshOnContainer
                            )
                        )
                    }
                    item {
                        FilterChip(
                            selected = favoritesOnly,
                            onClick = { favoritesOnly = !favoritesOnly },
                            label = { Text("Favoriten (${inventory.count { it.isFavorite }})") },
                            leadingIcon = if (favoritesOnly) {
                                { Icon(Icons.Default.Star, contentDescription = null, modifier = Modifier.size(16.dp)) }
                            } else null,
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = FridgeColors.AmberSoonContainer,
                                selectedLabelColor = FridgeColors.AmberSoonOnContainer,
                                selectedLeadingIconColor = FridgeColors.AmberSoonOnContainer
                            )
                        )
                    }
                }
            }
            if (inventory.isEmpty()) {
                item {
                    EditorialCard {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Surface(color = FridgeColors.TealFreshContainer, shape = RoundedCornerShape(16.dp)) {
                                Icon(
                                    Icons.Default.Kitchen,
                                    contentDescription = null,
                                    tint = FridgeColors.TealFresh,
                                    modifier = Modifier.padding(14.dp).size(30.dp)
                                )
                            }
                            Text("Dein Kühlschrank ist noch leer", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(
                                "Scanne einen Barcode oder füge einen Artikel manuell hinzu, um Bestand und Haltbarkeit im Blick zu behalten.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Button(
                                onClick = { showAddDialog = true },
                                colors = FridgeColors.accentButtonColors,
                                shape = RoundedCornerShape(12.dp)
                            ) { Text("+ Artikel hinzufügen") }
                        }
                    }
                }
            } else if (groups.isEmpty()) {
                item {
                    EditorialCard {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(32.dp), tint = FridgeColors.InkMuted)
                            Text("Keine Artikel gefunden", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(
                                "Passe die Suche oder den Standortfilter an.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            } else {
                items(groups, key = { it.key }) { group ->
                    if (group.items.size == 1) {
                        val single = group.items.first()
                        InventoryItemCard(
                            item = single,
                            onDecrement = { handleDecrement(single) },
                            onIncrement = { onAdjustQuantity(single.id, 1) },
                            onEdit = { editTarget = single },
                            onToggleFavorite = { onToggleFavorite(single.id) }
                        )
                    } else {
                        GroupedInventoryCard(
                            group = group,
                            onAdjustQuantity = onAdjustQuantity,
                            onRequestDecrement = { handleDecrement(it) },
                            onEdit = { editTarget = it },
                            onToggleFavorite = { onToggleFavorite(it.id) }
                        )
                    }
                }
            }
        }

        FloatingActionButton(
            onClick = { showAddDialog = true },
            containerColor = FridgeColors.TealFresh,
            contentColor = FridgeColors.onAccent,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(start = 16.dp, end = 16.dp, bottom = 80.dp)
        ) {
            Icon(Icons.Default.Add, contentDescription = "Artikel hinzufügen")
        }
    }

    if (showAddDialog) {
        AddInventoryDialog(
            onDismiss = { showAddDialog = false },
            onAdd = { name, cat, loc, qty, unit, days, fav, minQty ->
                onAddItem(name, cat, loc, qty, unit, days, fav, minQty)
                showAddDialog = false
            }
        )
    }

    val target = editTarget
    if (target != null) {
        EditItemDialog(
            item = target,
            onDismiss = { editTarget = null },
            onSave = { newName, expiryDate, fav, minQty ->
                onUpdateItem(target.id, newName, expiryDate, fav, minQty)
                editTarget = null
            }
        )
    }

    val deleteTarget = pendingZeroDelete
    if (deleteTarget != null) {
        ConfirmDialog(
            title = "Artikel löschen?",
            message = "„${deleteTarget.name}“ (${deleteTarget.quantity} ${deleteTarget.unit}) wird aus dem Kühlschrank entfernt.",
            onConfirm = {
                onAdjustQuantity(deleteTarget.id, -1)
                pendingZeroDelete = null
            },
            onDismiss = { pendingZeroDelete = null }
        )
    }
}

@Composable
private fun StatusKpiTile(
    title: String,
    count: Int,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier
) {
    Surface(modifier = modifier, color = containerColor, shape = RoundedCornerShape(14.dp)) {
        Column(
            modifier = Modifier.padding(vertical = 12.dp, horizontal = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(text = count.toString(), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = contentColor)
            Text(text = title, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = contentColor)
        }
    }
}

@Composable
private fun InventoryItemCard(
    item: InventoryItem,
    onDecrement: () -> Unit,
    onIncrement: () -> Unit,
    onEdit: () -> Unit,
    onToggleFavorite: () -> Unit
) {
    EditorialCard {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(text = item.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    text = "${item.category} • ${item.location.label}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ExpiryBadge(status = item.expiryStatus, label = item.expiryLabel)
                    if (item.minQuantity > 0) {
                        Surface(
                            color = FridgeColors.AmberSoonContainer,
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(
                                text = "Min. ${item.minQuantity}",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = FridgeColors.AmberSoonOnContainer,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                            )
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.width(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onToggleFavorite) {
                    Icon(
                        imageVector = if (item.isFavorite) Icons.Default.Star else Icons.Default.StarBorder,
                        contentDescription = if (item.isFavorite) "Favorit entfernen" else "Als Favorit markieren",
                        tint = if (item.isFavorite) FridgeColors.AmberSoon else FridgeColors.InkMuted
                    )
                }
                IconButton(onClick = onEdit) {
                    Icon(Icons.Default.Edit, contentDescription = "Artikel bearbeiten", tint = FridgeColors.InkMuted)
                }
                IconButton(onClick = onDecrement) {
                    Icon(
                        Icons.Default.Remove,
                        contentDescription = if (item.quantity <= 1) "Artikel löschen" else "Menge verringern",
                        tint = FridgeColors.MagentaExpired
                    )
                }
                Text(
                    text = "${item.quantity} ${item.unit}",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
                IconButton(onClick = onIncrement) {
                    Icon(Icons.Default.Add, contentDescription = "Menge erhöhen", tint = FridgeColors.TealFresh)
                }
            }
        }
    }
}

@Composable
private fun GroupedInventoryCard(
    group: ItemGroup,
    onAdjustQuantity: (String, Int) -> Unit,
    onRequestDecrement: (InventoryItem) -> Unit,
    onEdit: (InventoryItem) -> Unit,
    onToggleFavorite: (InventoryItem) -> Unit
) {
    var expanded by remember(group.key) { mutableStateOf(false) }
    val soonest = group.soonestItem

    EditorialCard {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, top = 16.dp, end = 8.dp, bottom = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = group.displayName,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Surface(
                            color = FridgeColors.TealFreshContainer,
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(
                                text = "${group.items.size} Chargen",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = FridgeColors.TealFreshOnContainer,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                            )
                        }
                        if (group.items.any { it.isFavorite }) {
                            Icon(
                                Icons.Default.Star,
                                contentDescription = "Favorit",
                                tint = FridgeColors.AmberSoon,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                        if (group.items.any { it.minQuantity > 0 }) {
                            Surface(
                                color = FridgeColors.AmberSoonContainer,
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text(
                                    text = "Min. ${group.items.maxOf { it.minQuantity }}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = FridgeColors.AmberSoonOnContainer,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                                )
                            }
                        }
                    }
                    Text(
                        text = "${group.category} • ${group.location.label}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "${group.totalQuantity} ${group.unit}",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        ExpiryBadge(status = soonest.expiryStatus, label = soonest.expiryLabel)
                    }
                }
                IconButton(onClick = { expanded = !expanded }) {
                    Icon(
                        imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = if (expanded) "Chargen ausblenden" else "Chargen anzeigen",
                        tint = FridgeColors.InkMuted
                    )
                }
            }

            if (expanded) {
                HorizontalDivider(color = FridgeColors.CardBorder)
                group.items.forEach { batch ->
                    BatchRow(
                        item = batch,
                        onDecrement = { onRequestDecrement(batch) },
                        onIncrement = { onAdjustQuantity(batch.id, 1) },
                        onEdit = { onEdit(batch) },
                        onToggleFavorite = { onToggleFavorite(batch) }
                    )
                    HorizontalDivider(color = FridgeColors.CardBorder)
                }
            }
        }
    }
}

@Composable
private fun BatchRow(
    item: InventoryItem,
    onDecrement: () -> Unit,
    onIncrement: () -> Unit,
    onEdit: () -> Unit,
    onToggleFavorite: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "${item.quantity} ${item.unit}",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold
                )
                if (item.minQuantity > 0) {
                    Text(
                        text = "Min. ${item.minQuantity}",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = FridgeColors.AmberSoonOnContainer
                    )
                }
            }
            ExpiryBadge(status = item.expiryStatus, label = item.expiryLabel)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onToggleFavorite) {
                Icon(
                    imageVector = if (item.isFavorite) Icons.Default.Star else Icons.Default.StarBorder,
                    contentDescription = if (item.isFavorite) "Favorit entfernen" else "Als Favorit markieren",
                    tint = if (item.isFavorite) FridgeColors.AmberSoon else FridgeColors.InkMuted
                )
            }
            IconButton(onClick = onEdit) {
                Icon(Icons.Default.Edit, contentDescription = "Artikel bearbeiten", tint = FridgeColors.InkMuted)
            }
            IconButton(onClick = onDecrement) {
                Icon(
                    Icons.Default.Remove,
                    contentDescription = if (item.quantity <= 1) "Artikel löschen" else "Menge verringern",
                    tint = FridgeColors.MagentaExpired
                )
            }
            IconButton(onClick = onIncrement) {
                Icon(Icons.Default.Add, contentDescription = "Menge erhöhen", tint = FridgeColors.TealFresh)
            }
        }
    }
}

@Composable
private fun FavoriteAndMinStockFields(
    isFavorite: Boolean,
    onFavoriteChange: (Boolean) -> Unit,
    minQuantity: Int,
    onMinQuantityChange: (Int) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = if (isFavorite) Icons.Default.Star else Icons.Default.StarBorder,
                contentDescription = null,
                tint = if (isFavorite) FridgeColors.AmberSoon else FridgeColors.InkMuted,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text("Favorit", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
        }
        Switch(
            checked = isFavorite,
            onCheckedChange = onFavoriteChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = FridgeColors.onAccent,
                checkedTrackColor = FridgeColors.AmberSoon,
                checkedBorderColor = FridgeColors.AmberSoon,
                checkedIconColor = FridgeColors.AmberSoonOnContainer,
                uncheckedThumbColor = FridgeColors.onAccent,
                uncheckedTrackColor = FridgeColors.InkMuted,
                uncheckedBorderColor = FridgeColors.InkMuted,
                uncheckedIconColor = FridgeColors.InkMuted
            )
        )
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Mindestbestand (Auto-Nachkauf)",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "0 = aus",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { onMinQuantityChange((minQuantity - 1).coerceAtLeast(0)) }) {
                Icon(Icons.Default.Remove, contentDescription = "Mindestbestand verringern", tint = FridgeColors.MagentaExpired)
            }
            Text(
                text = "$minQuantity",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 8.dp)
            )
            IconButton(onClick = { onMinQuantityChange((minQuantity + 1).coerceAtMost(99)) }) {
                Icon(Icons.Default.Add, contentDescription = "Mindestbestand erhöhen", tint = FridgeColors.TealFresh)
            }
        }
    }
}

private val GERMAN_DATE_FORMATTER = DateTimeFormatter.ofPattern("dd.MM.uuuu")

private fun parseFlexibleDate(input: String): LocalDate? {
    val trimmed = input.trim()
    if (trimmed.isBlank()) return null
    return runCatching { LocalDate.parse(trimmed) }.getOrNull()
        ?: runCatching { LocalDate.parse(trimmed, GERMAN_DATE_FORMATTER) }.getOrNull()
}

@Composable
private fun EditItemDialog(
    item: InventoryItem,
    onDismiss: () -> Unit,
    onSave: (String, String?, Boolean, Int) -> Unit
) {
    val initialDate = remember(item.id, item.daysUntilExpiry) {
        runCatching { LocalDate.now().plusDays(item.daysUntilExpiry.toLong()).toString() }.getOrNull() ?: ""
    }
    var name by remember(item.id, item.name) { mutableStateOf(item.name) }
    var expiryDate by remember(item.id, initialDate) { mutableStateOf(initialDate) }
    var dateError by remember(item.id) { mutableStateOf(false) }
    var isFavorite by remember(item.id, item.isFavorite) { mutableStateOf(item.isFavorite) }
    var minQuantity by remember(item.id, item.minQuantity) { mutableIntStateOf(item.minQuantity) }

    val dateIsValid = expiryDate.isBlank() || parseFlexibleDate(expiryDate) != null

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Artikel bearbeiten", fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    placeholder = { Text("z.B. Ritter Sport Marzipan") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = expiryDate,
                    onValueChange = {
                        expiryDate = it
                        dateError = it.isNotBlank() && parseFlexibleDate(it) == null
                    },
                    label = { Text("Ablaufdatum (YYYY-MM-DD oder TT.MM.JJJJ)") },
                    placeholder = { Text("2026-12-31 oder 31.12.2026") },
                    singleLine = true,
                    isError = dateError,
                    supportingText = if (dateError) ({ Text("Bitte gültiges Datum: YYYY-MM-DD oder TT.MM.JJJJ") }) else null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf("+3 T" to 3, "+7 T" to 7, "+14 T" to 14, "+30 T" to 30).forEach { (label, days) ->
                        val targetDate = LocalDate.now().plusDays(days.toLong()).toString()
                        FilterChip(
                            selected = parseFlexibleDate(expiryDate)?.toString() == targetDate,
                            onClick = {
                                expiryDate = targetDate
                                dateError = false
                            },
                            label = { Text(label, style = MaterialTheme.typography.labelSmall) }
                        )
                    }
                    FilterChip(
                        selected = expiryDate.isBlank(),
                        onClick = {
                            expiryDate = ""
                            dateError = false
                        },
                        label = { Text("Kein Datum", style = MaterialTheme.typography.labelSmall) }
                    )
                }
                FavoriteAndMinStockFields(
                    isFavorite = isFavorite,
                    onFavoriteChange = { isFavorite = it },
                    minQuantity = minQuantity,
                    onMinQuantityChange = { minQuantity = it }
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val normalizedDate = if (expiryDate.isBlank()) "" else parseFlexibleDate(expiryDate)?.toString()
                    onSave(name.trim(), normalizedDate, isFavorite, minQuantity)
                },
                enabled = name.isNotBlank() && dateIsValid,
                colors = FridgeColors.accentButtonColors
            ) { Text("Speichern") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } }
    )
}

@Composable
private fun AddInventoryDialog(
    onDismiss: () -> Unit,
    onAdd: (String, String, StorageLocation, Int, String, Int, Boolean, Int) -> Unit
) {
    val categoryOptions = listOf(
        "Milchprodukte", "Obst & Gemüse", "Fleisch & Fisch", "Backwaren",
        "Getränke", "Tiefkühl", "Vorrat", "Drogerie & Bad", "Haushalt", "Sonstiges"
    )
    var name by remember { mutableStateOf("") }
    var category by remember { mutableStateOf("Milchprodukte") }
    var location by remember { mutableStateOf(StorageLocation.KUEHLSCHRANK) }
    var quantityText by remember { mutableStateOf("1") }
    var unit by remember { mutableStateOf("Stk") }
    var daysText by remember { mutableStateOf("7") }
    var isFavorite by remember { mutableStateOf(false) }
    var minQuantity by remember { mutableIntStateOf(0) }

    val parsedQuantity = runCatching {
        quantityText.trim().replace(',', '.').toDoubleOrNull()
    }.getOrNull()
    val parsedDays = daysText.trim().toIntOrNull()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Neuer Artikel", fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Name") }, placeholder = { Text("z.B. Naturjoghurt") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = category, onValueChange = { category = it }, label = { Text("Kategorie") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    categoryOptions.forEach { option ->
                        FilterChip(
                            selected = category == option,
                            onClick = { category = option },
                            label = { Text(option, style = MaterialTheme.typography.labelSmall) }
                        )
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    StorageLocation.entries.forEach { loc ->
                        FilterChip(
                            selected = location == loc,
                            onClick = { location = loc },
                            label = { Text(loc.label, style = MaterialTheme.typography.labelSmall) }
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = quantityText,
                        onValueChange = {
                            quantityText = it.filter { ch -> ch.isDigit() || ch == ',' || ch == '.' }
                        },
                        label = { Text("Menge") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                        isError = parsedQuantity == null || parsedQuantity <= 0.0,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(value = unit, onValueChange = { unit = it }, label = { Text("Einheit") }, singleLine = true, modifier = Modifier.weight(1f))
                }
                OutlinedTextField(
                    value = daysText,
                    onValueChange = {
                        daysText = it.filter { ch -> ch.isDigit() || ch == '-' }.take(4)
                    },
                    label = { Text("Haltbar (Tage)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    isError = parsedDays == null || parsedDays !in -365..3650,
                    supportingText = if (parsedDays == null || parsedDays !in -365..3650) {
                        { Text("Bitte ganze Tage zwischen -365 und 3650") }
                    } else null,
                    modifier = Modifier.fillMaxWidth()
                )
                FavoriteAndMinStockFields(
                    isFavorite = isFavorite,
                    onFavoriteChange = { isFavorite = it },
                    minQuantity = minQuantity,
                    onMinQuantityChange = { minQuantity = it }
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onAdd(
                        name.trim(), category.trim(), location,
                        (parsedQuantity ?: 1.0).let { q ->
                            if (q <= 0.0) 1 else q.toInt().coerceAtLeast(1)
                        },
                        unit,
                        (parsedDays ?: 7).coerceIn(-365, 3650),
                        isFavorite,
                        minQuantity
                    )
                },
                enabled = name.isNotBlank() && parsedQuantity != null && parsedQuantity > 0.0 &&
                    parsedDays != null && parsedDays in -365..3650,
                colors = FridgeColors.accentButtonColors
            ) { Text("Hinzufügen") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } }
    )
}
