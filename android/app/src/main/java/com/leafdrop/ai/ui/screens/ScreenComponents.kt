package com.leafdrop.ai.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.leafdrop.ai.ExportDestination
import com.leafdrop.ai.ExportKind
import com.leafdrop.ai.LeafDropViewModel
import com.leafdrop.ai.core.getAdjuvant
import com.leafdrop.ai.ui.theme.*
import java.util.Locale

fun Double.fmt(digits: Int = 2): String = "%.${digits}f".format(Locale.ROOT, this)
fun Double?.shown(digits: Int = 2): String = this?.fmt(digits) ?: "—"

fun materialName(key: String): String = getAdjuvant(key)?.nameZh ?: key

@Composable
fun PageHeading(title: String, subtitle: String? = null) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = LeafPrimaryDark)
        if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = LeafMuted)
    }
}

@Composable
fun SectionCard(title: String, subtitle: String? = null, content: @Composable ColumnScope.() -> Unit) {
    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.outlinedCardColors(containerColor = Color.White),
        border = BorderStroke(1.dp, LeafBorder),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = LeafInk)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = LeafMuted)
            content()
        }
    }
}

@Composable
fun MetricCard(label: String, value: String, detail: String? = null, modifier: Modifier = Modifier) {
    Card(modifier, shape = RoundedCornerShape(14.dp), colors = CardDefaults.cardColors(containerColor = LeafContainer)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = LeafMuted)
            Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = LeafPrimaryDark)
            if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall, color = LeafMuted)
        }
    }
}

@Composable
fun StatusLabel(text: String, tint: Color = LeafPrimaryDark, background: Color = LeafContainer) {
    Surface(shape = RoundedCornerShape(8.dp), color = background, contentColor = tint) {
        Text(text, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
fun <T> ChoiceButton(
    label: String, choices: List<T>, selected: T, onSelect: (T) -> Unit,
    modifier: Modifier = Modifier, buttonModifier: Modifier = Modifier, text: (T) -> String,
) {
    var expanded by remember { mutableStateOf(false) }
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = LeafMuted)
        Box {
            OutlinedButton(
                onClick = { expanded = true },
                enabled = choices.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().then(buttonModifier),
                shape = RoundedCornerShape(12.dp),
                contentPadding = PaddingValues(horizontal = 12.dp),
            ) {
                Text(text(selected), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Icon(Icons.Default.ArrowDropDown, contentDescription = null)
            }
            DropdownMenu(
                expanded, { expanded = false },
                modifier = Modifier.heightIn(max = 360.dp).widthIn(min = 180.dp, max = 320.dp),
            ) {
                choices.forEach { item ->
                    DropdownMenuItem(text = { Text(text(item)) }, onClick = {
                        expanded = false
                        onSelect(item)
                    })
                }
            }
        }
    }
}

@Composable
fun ExpandableSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        TextButton(onClick = { expanded = !expanded }) {
            Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, contentDescription = null)
            Spacer(Modifier.width(6.dp))
            Text(title)
        }
        if (expanded) content()
    }
}

@Composable
fun ExportButton(
    label: String, kind: ExportKind, vm: LeafDropViewModel, enabled: Boolean = true, document: Boolean = true,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(
            onClick = {
                if (document) expanded = true else vm.export(kind, ExportDestination.SHARE)
            },
            enabled = enabled,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
        ) {
            Icon(Icons.Default.FileDownload, contentDescription = null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(label)
        }
        DropdownMenu(expanded, { expanded = false }) {
            DropdownMenuItem(text = { Text("通过其他应用分享") }, onClick = {
                expanded = false
                vm.export(kind, ExportDestination.SHARE)
            })
            DropdownMenuItem(text = { Text("另存为文件") }, onClick = {
                expanded = false
                vm.export(kind, ExportDestination.DOCUMENT)
            })
        }
    }
}

@Composable
fun NumberInput(
    label: String, value: String, onChange: (String) -> Unit, modifier: Modifier = Modifier,
    integer: Boolean = false,
) {
    OutlinedTextField(
        value, onChange, modifier, label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = if (integer) KeyboardType.Number else KeyboardType.Decimal),
    )
}

@Composable
fun ToggleRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit, enabled: Boolean = true) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked, onChange, enabled = enabled)
    }
}

@Composable
fun InlineLoading(label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        Text(label, style = MaterialTheme.typography.bodySmall, color = LeafMuted)
    }
}
