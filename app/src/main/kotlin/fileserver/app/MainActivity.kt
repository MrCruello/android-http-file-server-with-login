package fileserver.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS
import android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION
import android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION
import android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import fileserver.ClientLimit
import fileserver.Passwords
import fileserver.User
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { AppTheme { MainScreen() } }
    }
}

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val colors = if (isSystemInDarkTheme()) {
        darkColorScheme(primary = Color(0xFF5FCE9C), onPrimary = Color(0xFF06281A))
    } else {
        lightColorScheme(primary = Color(0xFF0B6B46), onPrimary = Color.White)
    }
    MaterialTheme(colorScheme = colors) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background, content = content)
    }
}

@Composable
fun MainScreen() {
    val context = LocalContext.current
    val store = remember { SettingsStore.get(context) }
    val settings by store.settings.collectAsState()
    val state by ServerService.state.collectAsState()
    var editing by remember { mutableStateOf<User?>(null) }
    var adding by rememberSaveable { mutableStateOf(false) }

    fun change(update: (Settings) -> Settings) {
        store.update(update)
        ServerService.settingsChanged(context)
    }

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.widthIn(max = 600.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("File Server", style = MaterialTheme.typography.headlineMedium)
            StatusCard(state, hasUsers = settings.users.isNotEmpty())
            PermissionsCard()
            UsersCard(settings.users, onAdd = { adding = true }, onEdit = { editing = it })
            OptionsCard(settings, ::change)
            LimitCard(settings.limit, onChange = { new -> change { it.copy(limit = new) } })
            Text(
                "HTTP is not encrypted: others on the same network could read passwords and files. " +
                    "Use it on networks you trust, and do not open the port to the internet.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    if (adding || editing != null) {
        val old = editing
        UserDialog(
            old = old,
            otherNames = settings.users.map { it.name } - setOfNotNull(old?.name),
            onSave = { new -> change { s -> s.copy(users = s.users.filter { it.name != old?.name } + new) } },
            onDelete = { change { s -> s.copy(users = s.users.filter { it.name != old?.name }) } },
            onClose = { adding = false; editing = null },
        )
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun StatusCard(state: ServerState, hasUsers: Boolean) {
    val context = LocalContext.current
    // Turning a hotspot on or off sends no event, so look again while the screen is visible.
    val addresses by remember {
        flow {
            while (true) {
                emit(LocalAddresses.list())
                delay(3000)
            }
        }.flowOn(Dispatchers.IO)
    }.collectAsStateWithLifecycle(emptyList())
    val title = when (state) {
        is ServerState.Running -> "Running"
        is ServerState.Failed -> "Could not start"
        ServerState.Starting -> "Starting"
        ServerState.Stopped -> "Stopped"
    }
    Section(title) {
        when (state) {
            is ServerState.Running -> if (addresses.isEmpty() && !state.limit.loopbackOnly) {
                Text("Connect to Wi-Fi or turn on a hotspot to reach the server.")
            } else {
                Text(
                    when (state.limit) {
                        ClientLimit.None -> "Open in a browser on another device:"
                        ClientLimit.ThisDevice -> "Open in a browser on this device:"
                        is ClientLimit.Proxy -> "Only the reverse proxy at ${state.limit.address} can connect. It should forward to:"
                    },
                )
                SelectionContainer {
                    Column {
                        val shown = if (state.limit.loopbackOnly) listOf(ClientLimit.LOOPBACK) else addresses
                        shown.forEach { Text("http://$it:${state.port}", style = MaterialTheme.typography.titleLarge) }
                    }
                }
                Text(
                    if (state.limit is ClientLimit.Proxy) "As a network drive (WebDAV): add /dav to the proxy's address."
                    else "As a network drive (WebDAV): add /dav to the address.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            is ServerState.Failed -> Text(state.message, color = MaterialTheme.colorScheme.error)
            else -> if (!hasUsers) Text("Add a user below, then start the server.")
        }
        if (state == ServerState.Stopped) {
            Button(onClick = { ServerService.start(context) }, enabled = hasUsers) { Text("Start") }
        } else {
            OutlinedButton(onClick = { ServerService.stop(context) }) { Text("Stop") }
        }
    }
}

// ---- Permissions ----

object Access {
    fun storage(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else granted(context, Manifest.permission.WRITE_EXTERNAL_STORAGE)

    fun notifications(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 || granted(context, Manifest.permission.POST_NOTIFICATIONS)

    fun battery(context: Context): Boolean =
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

    private fun granted(context: Context, permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}

/** Lists what still has to be allowed; disappears when nothing is missing. */
@SuppressLint("BatteryLife") // a server must stay reachable while the device sleeps
@Composable
private fun PermissionsCard() {
    val context = LocalContext.current
    var checks by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { checks++ }
    val storage = remember(checks) { Access.storage(context) }
    val notifications = remember(checks) { Access.notifications(context) }
    val battery = remember(checks) { Access.battery(context) }

    fun open(vararg intents: Intent) {
        // Some devices lack some of these settings pages; use the first one that opens.
        for (i in intents) if (runCatching { context.startActivity(i) }.isSuccess) return
    }
    val app = "package:${context.packageName}".toUri()
    val launcher = rememberLauncherForActivityResult(RequestMultiplePermissions()) { result ->
        checks++
        // After two refusals Android no longer asks, so show the settings page instead.
        if (result.isNotEmpty() && result.values.none { it }) open(Intent(ACTION_APPLICATION_DETAILS_SETTINGS, app))
    }
    if (storage && notifications && battery) return

    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Needs your permission", style = MaterialTheme.typography.titleMedium)
            if (!storage) PermissionRow("Files: without this, users see no files.") {
                if (Build.VERSION.SDK_INT >= 30) {
                    open(Intent(ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, app), Intent(ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                } else {
                    launcher.launch(
                        arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE),
                    )
                }
            }
            if (!notifications) PermissionRow("Notifications: shows that the server is running.") {
                if (Build.VERSION.SDK_INT >= 33) launcher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
            }
            if (!battery) PermissionRow("Battery: lets the server answer while the device sleeps.") {
                open(Intent(ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, app), Intent(ACTION_APPLICATION_DETAILS_SETTINGS, app))
            }
        }
    }
}

@Composable
private fun PermissionRow(text: String, onAllow: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(text, Modifier.weight(1f))
        Button(onClick = onAllow) { Text("Allow") }
    }
}

// ---- Options ----

@Composable
private fun OptionsCard(settings: Settings, change: ((Settings) -> Settings) -> Unit) {
    var text by rememberSaveable(settings.port) { mutableStateOf(settings.port.toString()) }
    val port = text.toIntOrNull()?.takeIf { it in SettingsStore.PORTS }
    Section("Options") {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.filter(Char::isDigit).take(5) },
                label = { Text("Port") },
                singleLine = true,
                isError = port == null,
                supportingText = { Text("${SettingsStore.PORTS.first} to ${SettingsStore.PORTS.last}") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f),
            )
            Button(
                onClick = { port?.let { p -> change { it.copy(port = p) } } },
                enabled = port != null && port != settings.port,
            ) { Text("Apply") }
        }
        Row(
            Modifier.fillMaxWidth().toggleable(settings.startAtBoot, role = Role.Switch) { on ->
                change { it.copy(startAtBoot = on) }
            },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Start when the device starts")
                Text(
                    "After a restart, unlock the device once first.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(settings.startAtBoot, onCheckedChange = null)
        }
    }
}

private enum class LimitChoice(val title: String, val detail: String) {
    NONE("Any device on the network", "Everyone still has to log in."),
    DEVICE("Only this device", "Other devices cannot connect."),
    PROXY("Only a reverse proxy", "Others must go through it. It can add HTTPS."),
}

@Composable
private fun LimitCard(limit: ClientLimit, onChange: (ClientLimit) -> Unit) {
    val saved = when (limit) {
        ClientLimit.None -> LimitChoice.NONE
        ClientLimit.ThisDevice -> LimitChoice.DEVICE
        is ClientLimit.Proxy -> LimitChoice.PROXY
    }
    var choice by rememberSaveable(saved) { mutableStateOf(saved) }
    var address by rememberSaveable { mutableStateOf((limit as? ClientLimit.Proxy)?.address ?: ClientLimit.LOOPBACK) }
    // Null while the address is not complete.
    val new = when (choice) {
        LimitChoice.NONE -> ClientLimit.None
        LimitChoice.DEVICE -> ClientLimit.ThisDevice
        LimitChoice.PROXY -> address.takeIf(ClientLimit::isAddress)?.let { ClientLimit.Proxy(it) }
    }
    Section("Who can connect") {
        Column(Modifier.selectableGroup()) {
            LimitChoice.entries.forEach { c ->
                Row(
                    Modifier.fillMaxWidth().selectable(c == choice, role = Role.RadioButton) { choice = c }.padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    RadioButton(c == choice, onClick = null)
                    Column {
                        Text(c.title)
                        Text(
                            c.detail,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        if (choice == LimitChoice.PROXY) OutlinedTextField(
            value = address,
            onValueChange = { text -> address = text.filter { it in '0'..'9' || it == '.' }.take(15) },
            label = { Text("Proxy address") },
            singleLine = true,
            isError = new == null,
            supportingText = { Text("Keep ${ClientLimit.LOOPBACK} if the proxy runs on this device. Otherwise its IP address, such as 192.168.1.5.") },
            // The number keyboard lacks the dot on some devices.
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth(),
        )
        if (new != limit) {
            Text("The server restarts, so everyone has to log in again.", style = MaterialTheme.typography.bodySmall)
            Button(onClick = { new?.let(onChange) }, enabled = new != null) { Text("Apply") }
        }
    }
}

// ---- Users ----

@Composable
private fun UsersCard(users: List<User>, onAdd: () -> Unit, onEdit: (User) -> Unit) {
    Section("Users") {
        if (users.isEmpty()) Text("Each user logs in with a name and password and sees only their own folder.")
        users.sortedBy { it.name.lowercase() }.forEach { user ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(user.name, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        user.root,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = { onEdit(user) }) { Text("Edit") }
            }
            HorizontalDivider()
        }
        OutlinedButton(onClick = onAdd) { Text("Add user") }
    }
}

private const val MIN_PASSWORD = 6

@Composable
private fun UserDialog(
    old: User?,
    otherNames: List<String>,
    onSave: (User) -> Unit,
    onDelete: () -> Unit,
    onClose: () -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(old?.name.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var visible by rememberSaveable { mutableStateOf(false) }
    var root by rememberSaveable { mutableStateOf(old?.root ?: Environment.getExternalStorageDirectory().path) }
    var picking by rememberSaveable { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    val cleanName = name.trim()
    val problem = when {
        cleanName.isEmpty() -> "Enter a username."
        cleanName.any { it == ':' || it.isISOControl() } -> "The username cannot contain \":\"."
        cleanName in otherNames -> "There already is a user with this name."
        old == null && password.isEmpty() -> "Enter a password."
        password.isNotEmpty() && password.length < MIN_PASSWORD -> "Use at least $MIN_PASSWORD characters for the password."
        else -> null
    }

    if (picking) {
        FolderPicker(root, onPick = { root = it; picking = false }, onClose = { picking = false })
        return
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete user ${old?.name}?") },
            text = { Text("They can no longer log in. The files in their folder stay.") },
            confirmButton = { TextButton(onClick = { onDelete(); onClose() }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
        return
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (old == null) "Add user" else "Edit user") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Username") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text(if (old == null) "Password" else "New password (optional)") },
                    singleLine = true,
                    visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = { TextButton(onClick = { visible = !visible }) { Text(if (visible) "Hide" else "Show") } },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("Folder", style = MaterialTheme.typography.labelLarge)
                Text(root)
                OutlinedButton(onClick = { picking = true }) { Text("Choose folder") }
                if (problem != null) Text(problem, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (old != null) TextButton(onClick = { confirmDelete = true }) {
                    Text("Delete user", color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = problem == null && !saving,
                onClick = {
                    saving = true
                    scope.launch {
                        // Hashing is slow on purpose, so keep it off the UI thread.
                        val hash = if (password.isEmpty()) old!!.passwordHash
                        else withContext(Dispatchers.Default) { Passwords.hash(password) }
                        onSave(User(cleanName, hash, root))
                        onClose()
                    }
                },
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } },
    )
}

/** Phone storage plus any SD cards and USB drives. */
private fun storageVolumes(context: Context): List<File> =
    (listOf(Environment.getExternalStorageDirectory()) +
        context.getExternalFilesDirs(null).filterNotNull().map { File(it.path.substringBefore("/Android/")) }).distinct()

@Composable
private fun FolderPicker(start: String, onPick: (String) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val volumes = remember { storageVolumes(context) }
    // null shows the list of volumes
    var path by rememberSaveable { mutableStateOf(start.takeIf { File(it).isDirectory }) }
    var creating by rememberSaveable { mutableStateOf(false) }
    var newName by rememberSaveable { mutableStateOf("") }
    var error by rememberSaveable { mutableStateOf<String?>(null) }

    val dir = path?.let(::File)
    val folders by produceState(emptyList<File>(), path) {
        value = withContext(Dispatchers.IO) {
            if (dir == null) volumes
            else dir.listFiles { f -> f.isDirectory }.orEmpty().sortedBy { it.name.lowercase() }
        }
    }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Choose folder") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(path ?: "Storage", style = MaterialTheme.typography.bodyMedium)
                if (creating) {
                    OutlinedTextField(newName, { newName = it }, label = { Text("New folder name") }, singleLine = true)
                    Row {
                        TextButton(
                            enabled = newName.isNotBlank() && '/' !in newName,
                            onClick = {
                                val f = File(dir, newName.trim())
                                if (f.isDirectory || f.mkdir()) {
                                    path = f.path
                                    creating = false
                                    newName = ""
                                    error = null
                                } else {
                                    error = "Android did not allow creating this folder here."
                                }
                            },
                        ) { Text("Create") }
                        TextButton(onClick = { creating = false; error = null }) { Text("Cancel") }
                    }
                } else if (dir != null) {
                    Row {
                        TextButton(onClick = { path = if (dir in volumes) null else dir.parent }) { Text("Up") }
                        TextButton(onClick = { creating = true }) { Text("New folder") }
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
                    items(folders, key = { it.path }) { f ->
                        Text(
                            if (dir != null) f.name else if (f == volumes[0]) "Phone storage" else "SD card or USB (${f.name})",
                            Modifier.fillMaxWidth().clickable { path = f.path }.padding(vertical = 14.dp),
                        )
                    }
                }
                if (folders.isEmpty()) {
                    Text(
                        if (Access.storage(context)) "No folders in here." else "Allow access to files first to see folders.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = { TextButton(enabled = path != null, onClick = { path?.let(onPick) }) { Text("Use this folder") } },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } },
    )
}
