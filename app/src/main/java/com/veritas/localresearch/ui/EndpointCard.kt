package com.veritas.localresearch.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.veritas.localresearch.i18n.tr

/** Sprachmodell auf einem OpenAI-kompatiblen Server: Adresse, Schluessel, Modell und Verbindungspruefung. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EndpointCard(uiState: ResearchUiState, viewModel: ResearchViewModel) {
    val settings by viewModel.settingsStore.state.collectAsState()
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr("endpoint_title"), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f))
                Switch(checked = settings.useEndpoint, onCheckedChange = { on -> viewModel.updateSettings { it.copy(useEndpoint = on) } })
            }
            Text(tr("endpoint_info"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (settings.useEndpoint) {
                OutlinedTextField(
                    value = settings.endpointUrl,
                    // Der Schluessel gehoert zum Server, fuer den er eingegeben wurde (endpointKeyHost); an einen
                    // anderen Server geht er nicht. So loescht schon das Tippen der Adresse keinen Schluessel.
                    onValueChange = { v -> viewModel.updateSettings { it.copy(endpointUrl = v.trim()) } },
                    label = { Text(tr("endpoint_url")) },
                    placeholder = { Text("https://api.example.org/v1") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = settings.endpointKeyShown,
                    onValueChange = { v ->
                        viewModel.updateSettings {
                            it.copy(endpointKey = v.trim(),
                                endpointKeyHost = com.veritas.localresearch.settings.AppSettings.originOf(it.endpointUrl).orEmpty())
                        }
                    },
                    label = { Text(tr("endpoint_key")) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = settings.endpointModel,
                    onValueChange = { v -> viewModel.updateSettings { it.copy(endpointModel = v.trim()) } },
                    label = { Text(tr("endpoint_model")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (settings.endpointUrl.startsWith("http://", ignoreCase = true) && !isLocalHost(settings.endpointUrl)) {
                    Text(tr("endpoint_http"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = viewModel::checkEndpoint, enabled = settings.endpointUrl.isNotBlank() && !uiState.endpointChecking) {
                        Text(tr("endpoint_check"))
                    }
                    if (uiState.endpointChecking) {
                        Spacer(Modifier.width(12.dp))
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    }
                }
                uiState.endpointStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                if (uiState.endpointModels.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        uiState.endpointModels.take(40).forEach { m ->
                            FilterChip(
                                selected = m == settings.endpointModel,
                                onClick = { viewModel.updateSettings { it.copy(endpointModel = m) } },
                                label = { Text(m) }
                            )
                        }
                    }
                }
                if (!settings.endpoint.isComplete) {
                    Text(tr("endpoint_incomplete"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

private fun extractHost(url: String): String? = com.veritas.localresearch.settings.AppSettings.hostOf(url)

/** Server im eigenen Rechner oder Heimnetz (dort ist http ueblich, etwa bei Ollama oder LM Studio). */
internal fun isLocalHost(url: String): Boolean {
    val host = extractHost(url) ?: return false
    if (host == "localhost" || host.endsWith(".local")) return true
    // Nur echte IP-Literale pruefen ("10.example.com" ist ein Hostname, keine IP)
    val isIpLiteral = host.all { it.isDigit() || it == '.' } || ':' in host
    if (!isIpLiteral) return false
    val addr = runCatching { java.net.InetAddress.getByName(host) }.getOrNull() ?: return false
    return addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress
}
