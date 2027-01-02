package de.fridgetrack.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material.icons.filled.ShoppingCartCheckout
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import de.fridgetrack.app.model.ShoppingItem
import de.fridgetrack.app.ui.components.ConfirmDialog
import de.fridgetrack.app.ui.components.EditorialCard
import de.fridgetrack.app.ui.components.EmptyStateCard
import de.fridgetrack.app.ui.theme.FridgeColors

@Composable
fun EinkaufScreen(
    shoppingList: List<ShoppingItem>,
    onToggleItem: (String) -> Unit,
    onAdjustQuantity: (String, Int) -> Unit,
    onAddItem: (String) -> Unit,
    onRemoveItem: (String) -> Unit,
    onCompleteTrip: () -> Unit,
    modifier: Modifier = Modifier
) {
    var quickAddText by remember { mutableStateOf("") }
    var pendingDelete by remember { mutableStateOf<ShoppingItem?>(null) }
    var isSubmitting by remember { mutableStateOf(false) }
    val checkedCount = shoppingList.count { it.checked }

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Text("Einkauf", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = quickAddText,
                    onValueChange = { quickAddText = it },
                    placeholder = { Text("Artikel hinzufügen (z.B. Hafermilch)…") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            if (quickAddText.isNotBlank()) {
                                onAddItem(quickAddText)
                                quickAddText = ""
                            }
                        }
                    ),
                    modifier = Modifier.weight(1f)
                )
                FilledIconButton(
                    onClick = {
                        if (quickAddText.isNotBlank()) {
                            onAddItem(quickAddText)
                            quickAddText = ""
                        }
                    },
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = FridgeColors.TealFresh,
                        contentColor = FridgeColors.onAccent
                    )
                ) {
                    Icon(Icons.Default.Add, contentDescription = "Hinzufügen")
                }
            }
        }
        item {
            Button(
                onClick = {
                    if (isSubmitting) return@Button
                    isSubmitting = true
                    onCompleteTrip()
                },
                enabled = checkedCount > 0 && !isSubmitting,
                colors = FridgeColors.accentButtonColors,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.ShoppingCartCheckout, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (checkedCount > 0) "Einkauf abschließen ($checkedCount in Kühlschrank)"
                    else "Einkauf abschließen",
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        if (shoppingList.isEmpty()) {
            item {
                EmptyStateCard(
                    icon = Icons.Default.ShoppingCart,
                    title = "Noch keine Einkäufe geplant",
                    description = "Füge oben einen Artikel hinzu oder erstelle im Essensplan mit einem Tap den Wocheneinkauf.",
                    actionLabel = null
                )
            }
        } else {
            item {
                Text(
                    text = "${shoppingList.size - checkedCount} offen • $checkedCount erledigt",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            items(shoppingList, key = { it.id }) { item ->
                EditorialCard {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = item.checked,
                            onCheckedChange = { onToggleItem(item.id) },
                            colors = CheckboxDefaults.colors(checkedColor = FridgeColors.TealFresh)
                        )
                        androidx.compose.foundation.layout.Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = item.name,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium,
                                textDecoration = if (item.checked) TextDecoration.LineThrough else TextDecoration.None,
                                color = if (item.checked) MaterialTheme.colorScheme.onSurfaceVariant
                                else MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "${item.quantity} ${item.unit} • ${item.category}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(
                                onClick = { onAdjustQuantity(item.id, -1) },
                                enabled = item.quantity > 1
                            ) {
                                Icon(
                                    Icons.Default.Remove,
                                    contentDescription = "Menge verringern",
                                    tint = if (item.quantity > 1) FridgeColors.MagentaExpired
                                    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                                )
                            }
                            Text(
                                text = "${item.quantity}",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 2.dp)
                            )
                            IconButton(onClick = { onAdjustQuantity(item.id, 1) }) {
                                Icon(
                                    Icons.Default.Add,
                                    contentDescription = "Menge erhöhen",
                                    tint = FridgeColors.TealFresh
                                )
                            }
                        }
                        IconButton(onClick = { pendingDelete = item }) {
                            Icon(
                                Icons.Default.DeleteOutline,
                                contentDescription = "Entfernen",
                                tint = FridgeColors.MagentaExpired
                            )
                        }
                    }
                }
            }
        }
    }

    val target = pendingDelete
    if (target != null) {
        ConfirmDialog(
            title = "Artikel entfernen?",
            message = "„${target.name}“ wird von der Einkaufsliste gelöscht.",
            onConfirm = {
                onRemoveItem(target.id)
                pendingDelete = null
            },
            onDismiss = { pendingDelete = null }
        )
    }
}
