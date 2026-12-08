package com.example.pcdrop

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.Locale

fun fmtBytes(b: Long): String {
    if (b < 1024) return "$b B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var v = b.toDouble()
    var i = -1
    while (v >= 1024 && i < units.size - 1) {
        v /= 1024; i++
    }
    return String.format(Locale.getDefault(), "%.1f %s", v, units[i])
}

fun fmtEta(seconds: Long): String = when {
    seconds < 60 -> "${seconds}s"
    seconds < 3600 -> "${seconds / 60}m ${seconds % 60}s"
    else -> "${seconds / 3600}h ${(seconds % 3600) / 60}m"
}

@Composable
fun App(vm: PcDropViewModel = viewModel()) {
    val st by vm.state.collectAsState()
    val snack = remember { SnackbarHostState() }

    LaunchedEffect(st.error) {
        st.error?.let {
            snack.showSnackbar(it)
            vm.clearError()
        }
    }
    BackHandler(enabled = st.screen == Screen.FOLDER) {
        if (st.folderFromTransfer) vm.cancelFolderPicker() else vm.disconnect(null, true)
    }

    Scaffold(snackbarHost = { SnackbarHost(snack) }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            when (st.screen) {
                Screen.WAITING -> WaitingScreen(st, vm)
                Screen.FOLDER -> FolderScreen(st, vm)
                Screen.TRANSFER -> TransferScreen(st, vm)
            }
        }
    }
}

@Composable
fun WaitingScreen(st: UiState, vm: PcDropViewModel) {
    var pending by remember { mutableStateOf<Pc?>(null) }
    var manual by remember { mutableStateOf(false) }

    Column(
        Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.height(32.dp))
        Text("PcDrop", style = MaterialTheme.typography.headlineLarge)
        Spacer(Modifier.height(24.dp))
        CircularProgressIndicator()
        Spacer(Modifier.height(16.dp))
        Text(
            if (st.connecting) "Conectando…" else "Esperando conexión con un ordenador…",
            style = MaterialTheme.typography.titleMedium
        )
        Spacer(Modifier.height(8.dp))
        Text(
            "Abre receiver.py en tu PC y conecta móvil y PC a la misma red WiFi.",
            style = MaterialTheme.typography.bodySmall
        )
        Spacer(Modifier.height(24.dp))

        if (st.pcs.isNotEmpty()) {
            Text(
                "Ordenadores detectados",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            LazyColumn(Modifier.weight(1f)) {
                items(st.pcs, key = { "${it.host}:${it.port}" }) { pc ->
                    Card(
                        onClick = { pending = pc },
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                    ) {
                        Column(Modifier.padding(16.dp)) {
                            Text("🖥  ${pc.name}", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "${pc.os} · ${pc.host}  —  toca para conectar",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            }
        } else {
            Spacer(Modifier.weight(1f))
        }
        OutlinedButton(onClick = { manual = true }) { Text("Conectar por IP") }
    }

    if (pending != null || manual) {
        ConnectDialog(
            pc = pending,
            onDismiss = { pending = null; manual = false },
            onConnect = { pc, pin ->
                pending = null; manual = false
                vm.connect(pc, pin)
            }
        )
    }
}

@Composable
fun ConnectDialog(pc: Pc?, onDismiss: () -> Unit, onConnect: (Pc, String) -> Unit) {
    var ip by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (pc != null) "Conectar con ${pc.name}" else "Conectar por IP") },
        text = {
            Column {
                if (pc == null) {
                    OutlinedTextField(
                        value = ip,
                        onValueChange = { ip = it.trim() },
                        label = { Text("IP del PC") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
                    )
                    Spacer(Modifier.height(8.dp))
                }
                OutlinedTextField(
                    value = pin,
                    onValueChange = { pin = it.filter(Char::isDigit).take(8) },
                    label = { Text("PIN que muestra el PC") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword)
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = pin.isNotEmpty() && (pc != null || ip.isNotEmpty()),
                onClick = { onConnect(pc ?: Pc(ip, "", ip, Net.TCP_PORT), pin) }
            ) { Text("Conectar") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } }
    )
}

@Composable
fun FolderScreen(st: UiState, vm: PcDropViewModel) {
    var newFolder by remember { mutableStateOf(false) }
    val l = st.listing

    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Text(
            "Carpeta de destino en ${st.connected?.name ?: "el PC"}",
            style = MaterialTheme.typography.headlineSmall
        )
        if (st.folderFromTransfer) {
            Spacer(Modifier.height(4.dp))
            Text(
                "La transferencia sigue en marcha. Los archivos que aún no han empezado usarán la nueva carpeta.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            when {
                l == null -> "Cargando…"
                l.path.isEmpty() -> "Inicio y unidades"
                else -> l.path
            },
            style = MaterialTheme.typography.bodyMedium
        )
        if (st.listingLoading) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else {
            Spacer(Modifier.height(4.dp))
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                enabled = l?.parent != null,
                onClick = { l?.parent?.let { vm.browse(it) } }
            ) { Text("⬆ Subir") }
            OutlinedButton(
                enabled = l != null && l.path.isNotEmpty(),
                onClick = { newFolder = true }
            ) { Text("＋ Nueva carpeta") }
        }
        Spacer(Modifier.height(8.dp))
        LazyColumn(Modifier.weight(1f)) {
            val entries = l?.entries ?: emptyList()
            if (entries.isEmpty() && l != null && !st.listingLoading) {
                item { Text("No hay subcarpetas aquí", Modifier.padding(vertical = 16.dp)) }
            }
            items(entries, key = { it.path }) { e ->
                Text(
                    "📁  ${e.name}",
                    Modifier.fillMaxWidth().clickable { vm.browse(e.path) }.padding(vertical = 14.dp)
                )
                HorizontalDivider()
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (st.folderFromTransfer) {
                OutlinedButton(onClick = { vm.cancelFolderPicker() }) { Text("Cancelar") }
                Spacer(Modifier.width(8.dp))
            }
            Button(
                modifier = Modifier.weight(1f),
                enabled = l != null && l.path.isNotEmpty(),
                onClick = { vm.useCurrentFolder() }
            ) { Text("Usar esta carpeta") }
        }
    }

    if (newFolder) {
        var name by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { newFolder = false },
            title = { Text("Nueva carpeta") },
            text = {
                OutlinedTextField(
                    value = name, onValueChange = { name = it },
                    label = { Text("Nombre") }, singleLine = true
                )
            },
            confirmButton = {
                TextButton(enabled = name.isNotBlank(), onClick = {
                    vm.createFolder(name); newFolder = false
                }) { Text("Crear") }
            },
            dismissButton = { TextButton(onClick = { newFolder = false }) { Text("Cancelar") } }
        )
    }
}

@Composable
fun TransferScreen(st: UiState, vm: PcDropViewModel) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        vm.addFiles(it)
    }
    val sending = st.items.any { it.state == ItemState.SENDING }
    val pendingWork = st.items.any { it.state == ItemState.SENDING || it.state == ItemState.QUEUED }

    val view = LocalView.current
    DisposableEffect(sending) {
        view.keepScreenOn = sending
        onDispose { view.keepScreenOn = false }
    }

    val counted = st.items.filter { it.state != ItemState.CANCELED }
    val total = counted.sumOf { it.size.coerceAtLeast(0L) }
    val sent = counted.sumOf { it.sent }
    val remaining = (total - sent).coerceAtLeast(0L)

    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (st.linkOk) "🟢" else "🟠")
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(st.connected?.name ?: "", style = MaterialTheme.typography.titleMedium)
                        Text(
                            if (st.linkOk) "Conectado · ${st.connected?.os ?: ""}" else "Reconectando…",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    TextButton(onClick = { vm.disconnect(null, true) }) { Text("Desconectar") }
                }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Text("Carpeta de destino", style = MaterialTheme.typography.labelMedium)
                Text(st.destination ?: "—", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = { vm.openFolderPicker() }) { Text("Cambiar carpeta") }
            }
        }

        Spacer(Modifier.height(12.dp))
        if (counted.isNotEmpty()) {
            LinearProgressIndicator(
                progress = { if (total > 0) (sent.toFloat() / total).coerceIn(0f, 1f) else 0f },
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(4.dp))
            val eta = if (sending && st.speedBps > 0) " · quedan ${fmtEta(remaining / st.speedBps)}" else ""
            Text(
                "${fmtBytes(sent)} / ${fmtBytes(total)} · ${fmtBytes(st.speedBps)}/s$eta",
                style = MaterialTheme.typography.bodySmall
            )
        }
        Spacer(Modifier.height(8.dp))

        LazyColumn(Modifier.weight(1f)) {
            if (st.items.isEmpty()) {
                item {
                    Text(
                        "Pulsa «Añadir archivos» para elegir fotos, vídeos o documentos. " +
                                "Se enviarán al PC en cuanto los selecciones.",
                        Modifier.padding(vertical = 24.dp)
                    )
                }
            }
            items(st.items, key = { it.id }) { ItemRow(it, vm) }
        }

        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { picker.launch(arrayOf("*/*")) }) { Text("Añadir archivos") }
            OutlinedButton(onClick = { vm.clearFinished() }) { Text("Limpiar") }
            if (pendingWork) TextButton(onClick = { vm.cancelAll() }) { Text("Cancelar todo") }
        }
    }
}

@Composable
fun ItemRow(item: TransferItem, vm: PcDropViewModel) {
    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    item.name, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyLarge
                )
                val sizeText = if (item.size >= 0) fmtBytes(item.size) else "tamaño desconocido"
                when (item.state) {
                    ItemState.QUEUED ->
                        Text("En cola · $sizeText", style = MaterialTheme.typography.bodySmall)

                    ItemState.SENDING -> {
                        if (item.size > 0) {
                            LinearProgressIndicator(
                                progress = { (item.sent.toFloat() / item.size).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                            )
                        } else {
                            LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 4.dp))
                        }
                        Text(
                            "${fmtBytes(item.sent)} / $sizeText → ${item.destPath}",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }

                    ItemState.DONE -> {
                        val renamed = if (item.savedAs != null && item.savedAs != item.name)
                            " (guardado como ${item.savedAs})" else ""
                        Text(
                            "✓ $sizeText → ${item.destPath}$renamed",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }

                    ItemState.ERROR -> Text(
                        "✗ ${item.error ?: "Error"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )

                    ItemState.CANCELED ->
                        Text("Cancelado", style = MaterialTheme.typography.bodySmall)
                }
            }
            when (item.state) {
                ItemState.QUEUED, ItemState.SENDING ->
                    TextButton(onClick = { vm.cancelItem(item.id) }) { Text("✕") }

                ItemState.ERROR ->
                    TextButton(onClick = { vm.retry(item.id) }) { Text("Reintentar") }

                else -> Unit
            }
        }
    }
}