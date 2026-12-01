package com.veritas.localresearch.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.veritas.localresearch.i18n.tr

/** Verlauf: fruehere Fragen mit Datum und Umfang; Antippen zeigt Frage und Antwort wieder. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistorySheet(viewModel: ResearchViewModel, onDismiss: () -> Unit) {
    val entries by viewModel.history.collectAsState()
    val running = viewModel.uiState.collectAsState().value.progress.isRunning
    var askClear by remember { mutableStateOf(false) }
    val fmt = remember {
        java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT, com.veritas.localresearch.i18n.I18n.locale)
    }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr("history_title"), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                if (entries.isNotEmpty()) TextButton(onClick = { askClear = true }) { Text(tr("history_clear")) }
            }
            if (entries.isEmpty()) {
                Text(tr("history_empty"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(24.dp))
            }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth().heightIn(max = 560.dp)) {
                items(entries, key = { it.id }) { e ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !running) { viewModel.openHistory(e.id) }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(e.question, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                tr("history_meta", fmt.format(java.util.Date(e.createdAt)), e.words, e.sources),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        IconButton(onClick = { viewModel.removeHistory(e.id) }) {
                            Icon(Icons.Default.Delete, contentDescription = tr("history_delete"))
                        }
                    }
                    HorizontalDivider()
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
    if (askClear) {
        AlertDialog(
            onDismissRequest = { askClear = false },
            text = { Text(tr("history_clear_q")) },
            confirmButton = { TextButton(onClick = { askClear = false; viewModel.clearHistory() }) { Text(tr("history_clear")) } },
            dismissButton = { TextButton(onClick = { askClear = false }) { Text(tr("cancel")) } }
        )
    }
}
