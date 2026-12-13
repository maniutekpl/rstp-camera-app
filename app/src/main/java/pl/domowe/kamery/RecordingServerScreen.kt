// Recording server settings (address, login) and the dialog that assigns
// a recordings folder to a camera.
package pl.domowe.kamery

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import java.io.IOException

@Composable
fun RecordingServerScreen(
    saved: RecordingServer?,
    onSave: (RecordingServer) -> Unit,
    onDelete: () -> Unit,
    onBack: () -> Unit,
) {
    var address by remember { mutableStateOf(saved?.address ?: "") }
    var user by remember { mutableStateOf(saved?.user ?: "") }
    var password by remember { mutableStateOf(saved?.password ?: "") }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var connected by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    // Saved only after the folder was listed, so a typo never replaces working settings.
    fun connect() {
        val typed = RecordingServer(address.trim(), user.trim(), password)
        loading = true
        error = null
        connected = false
        scope.launch {
            try {
                listSmb(typed, parseSmbAddress(typed.address)?.path ?: "")
                onSave(typed)
                connected = true
            } catch (e: IOException) {
                error = e.message
            } finally {
                loading = false
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Serwer nagrań",
                style = MaterialTheme.typography.headlineMedium,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(onClick = onBack) { Text("Wróć") }
        }
        OutlinedTextField(
            value = address,
            onValueChange = { address = it },
            label = { Text("Adres folderu z nagraniami") },
            placeholder = { Text("\\\\192.168.1.50\\nagrania") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = user,
            onValueChange = { user = it },
            label = { Text("Login") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            label = { Text("Hasło") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = !loading && address.isNotBlank(), onClick = { connect() }) {
                Text(if (loading) "Łączenie…" else "Połącz i zapisz")
            }
            if (saved != null) {
                TextButton(
                    enabled = !loading,
                    onClick = {
                        onDelete()
                        address = ""
                        user = ""
                        password = ""
                        connected = false
                    },
                ) { Text("Usuń serwer", color = MaterialTheme.colorScheme.error) }
            }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (connected) {
            Text("Połączono i zapisano. Folder nagrań wybierzesz w edycji każdej kamery.")
        }
    }
}

// Browses folders on the recording server; onPick gets the chosen folder's path
// relative to the server address (e.g. "group\camera").
@Composable
fun RecordingsFolderDialog(
    server: RecordingServer,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var path by remember { mutableStateOf("") }
    // null while loading.
    var entries by remember { mutableStateOf<List<SmbEntry>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(server, path) {
        entries = null
        error = null
        val root = parseSmbAddress(server.address)?.path ?: ""
        try {
            entries = listSmb(server, if (path.isEmpty()) root else childPath(root, path))
        } catch (e: IOException) {
            error = e.message
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Folder nagrań") },
        text = {
            Column {
                if (path.isNotEmpty()) {
                    Text(path, style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { path = path.substringBeforeLast('\\', "") }) {
                        Text("⬆ Wyżej")
                    }
                }
                val loaded = entries
                if (error != null) {
                    Text(error ?: "", color = MaterialTheme.colorScheme.error)
                } else if (loaded == null) {
                    Text("Wczytywanie…")
                } else {
                    // Files are sorted newest first.
                    val recordings = loaded.filter { !it.isDir && it.name.endsWith(".mp4") }
                    if (recordings.isNotEmpty()) {
                        Text("Nagrania: ${recordings.size}, najnowsze: ${recordings.first().name}")
                    }
                    // Shinobi keeps still images in "<camera>_timelapse", next to the recordings.
                    val folders = loaded.filter { it.isDir && !it.name.endsWith("_timelapse") }
                    if (folders.isEmpty() && recordings.isEmpty()) Text("Ten folder jest pusty.")
                    LazyColumn {
                        items(folders, key = { it.name }) { folder ->
                            Text(
                                "📁 ${folder.name}",
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { path = childPath(path, folder.name) }
                                    .padding(vertical = 12.dp),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = path.isNotEmpty() && entries != null,
                onClick = { onPick(path) },
            ) { Text("Wybierz ten folder") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Anuluj") } },
    )
}
