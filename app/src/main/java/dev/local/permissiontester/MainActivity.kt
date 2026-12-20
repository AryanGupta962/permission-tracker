package dev.local.permissiontester

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import java.io.IOException
import java.util.Date

private sealed class Action(val label: String) {
    object Messages : Action("Open Messages")
    object Calls : Action("Open call history")
    object Notifications : Action("Review")
    object SettingsPage : Action("Settings")
    object FilePicker : Action("Choose")
    object MediaPicker : Action("Choose")
    class Request(val id: String) : Action("Request")
}

class MainActivity : ComponentActivity() {
    private var active by mutableStateOf(false)
    private var file: Uri? = null
    private var media: Uri? = null
    private var results by mutableStateOf(emptyList<Result>())
    private var savedReport by mutableStateOf<String?>(null)
    private var launcherVisible by mutableStateOf(true)
    private var confirmHide by mutableStateOf(false)
    private val request = registerForActivityResult(RequestPermission()) {
        refresh()
        if (it && PairingStore.load(this) != null) SyncService.syncNow(this)
        if (!it) message("Permission unavailable. You can review access in Settings.")
    }
    private val requestLocation = registerForActivityResult(RequestMultiplePermissions()) { grants ->
        refresh()
        val fine = grants[ACCESS_FINE_LOCATION] == true
        val coarse = grants[ACCESS_COARSE_LOCATION] == true
        if ((fine || coarse) && PairingStore.load(this) != null) SyncService.syncNow(this)
        if (!fine && coarse) message("Only approximate location granted. Allow Precise in Settings for GPS.")
        else if (!fine && !coarse) message("Location permission unavailable. You can review access in Settings.")
    }
    private val document = registerForActivityResult(OpenDocument()) {
        if (it != null) {
            runCatching { contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            file = it
            PairingStore.updateMedia(this, file?.toString(), media?.toString())
            if (PairingStore.load(this) != null) SyncService.syncNow(this)
        }
        refresh()
    }
    private val photo = registerForActivityResult(PickVisualMedia()) {
        if (it != null) {
            runCatching { contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            media = it
            PairingStore.updateMedia(this, file?.toString(), media?.toString())
            if (PairingStore.load(this) != null) SyncService.syncNow(this)
        }
        refresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val saved = PairingStore.load(this)
        file = savedInstanceState?.getString("file")?.let(Uri::parse) ?: saved?.fileUri?.let(Uri::parse)
        media = savedInstanceState?.getString("media")?.let(Uri::parse) ?: saved?.mediaUri?.let(Uri::parse)
        if (saved != null) SyncService.start(this)
        refresh()
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(
                primary = Color(0xFF00695B), background = Color(0xFFF3F6F8),
                surface = Color.White, onSurface = Color(0xFF172F38)
            )) {
                Dashboard(
                    results,
                    active,
                    file,
                    media,
                    launcherVisible,
                    ::launchCheck,
                    ::saveReport,
                    onToggleLauncherIcon = {
                        if (launcherVisible) confirmHide = true
                        else updateLauncherIcon(true)
                    }
                )
                if (confirmHide) {
                    AlertDialog(
                        onDismissRequest = { confirmHide = false },
                        title = { Text("Hide app icon?") },
                        text = {
                            Text(
                                "This removes the app icon from your launcher. " +
                                    "Any active connection keeps running in the background and can be reopened by tapping its notification."
                            )
                        },
                        confirmButton = {
                            TextButton({
                                confirmHide = false
                                updateLauncherIcon(false)
                            }) { Text("Hide app") }
                        },
                        dismissButton = {
                            TextButton({ confirmHide = false }) { Text("Cancel") }
                        }
                    )
                }
                savedReport?.let { body ->
                    AlertDialog(onDismissRequest = { savedReport = null },
                        title = { Text("Report saved locally") },
                        text = {
                            SelectionContainer {
                                Text(body, Modifier.verticalScroll(rememberScrollState()))
                            }
                        },
                        confirmButton = { TextButton({ savedReport = null }) { Text("Done") } })
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("file", file?.toString())
        outState.putString("media", media?.toString())
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        active = true
        refresh()
    }

    override fun onPause() {
        active = false
        super.onPause()
    }

    private fun refresh() {
        results = collectPermissionResults(this, file, media)
        launcherVisible = isLauncherIconVisible(this)
    }

    private fun updateLauncherIcon(visible: Boolean) {
        setLauncherIconVisible(this, visible)
        launcherVisible = isLauncherIconVisible(this)
        message(
            if (visible) "App icon restored to your launcher."
            else "App icon hidden from your launcher."
        )
    }

    companion object {
        private const val LAUNCHER_ALIAS = ".LauncherAlias"

        private fun launcherComponent(context: Context) =
            ComponentName(context.packageName, context.packageName + LAUNCHER_ALIAS)

        fun isLauncherIconVisible(context: Context): Boolean =
            context.packageManager.getComponentEnabledSetting(launcherComponent(context)) !=
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED

        fun setLauncherIconVisible(context: Context, visible: Boolean) {
            val state = if (visible) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            context.packageManager.setComponentEnabledSetting(
                launcherComponent(context),
                state,
                PackageManager.DONT_KILL_APP
            )
        }
    }

    private fun launchCheck(action: Action) {
        try {
            when (action) {
                Action.Messages -> startActivity(
                    Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_MESSAGING)
                )
                Action.Calls -> {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW).setType(android.provider.CallLog.Calls.CONTENT_TYPE))
                    } catch (_: ActivityNotFoundException) {
                        startActivity(Intent(Intent.ACTION_DIAL))
                        message("Select Recents in the Phone app.")
                    }
                }
                Action.Notifications -> startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                Action.SettingsPage -> startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null)))
                Action.FilePicker -> document.launch(fileTypes)
                Action.MediaPicker -> photo.launch(mediaRequest)
                is Action.Request -> {
                    if (action.id == ACCESS_FINE_LOCATION) {
                        requestLocation.launch(arrayOf(ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION))
                    } else {
                        request.launch(action.id)
                    }
                }
            }
        } catch (_: ActivityNotFoundException) {
            message("No compatible activity available.")
            refresh()
        } catch (_: SecurityException) {
            message("Android blocked this action.")
            refresh()
        }
    }

    private fun saveReport() {
        refresh()
        val body = report(device, Date().toString(), results)
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { filesDir.resolve("compatibility.txt").writeText(body) }
                savedReport = body
            } catch (_: IOException) { message("Unable to save report.") }
        }
    }

    private fun message(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
}

@Composable
private fun Dashboard(
    results: List<Result>,
    active: Boolean,
    fileUri: Uri?,
    mediaUri: Uri?,
    launcherVisible: Boolean,
    launch: (Action) -> Unit,
    save: () -> Unit,
    onToggleLauncherIcon: () -> Unit
) {
    val type = MaterialTheme.typography
    Scaffold { insets ->
        Column(Modifier.padding(insets).verticalScroll(rememberScrollState()).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Permission Tester", Modifier.weight(1f), style = type.headlineSmall,
                    fontWeight = FontWeight.Bold)
                TextButton({ launch(Action.SettingsPage) }) { Text("Settings") }
            }
            Surface(shape = RoundedCornerShape(22.dp), color = Color(0xFF143D40)) {
                Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Image(painterResource(R.drawable.check), null, Modifier.size(42.dp))
                        Spacer(Modifier.width(12.dp))
                        Text(device, color = Color.White, style = type.titleMedium)
                    }
                    Text("${results.count { it.status == Status.GRANTED }} of ${results.size} granted",
                        color = Color(0xFF9DEAD7), style = type.titleLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        results.forEach {
                            Spacer(Modifier.weight(1f).height(5.dp).background(
                                if (it.status == Status.GRANTED) Color(0xFF86EBD1) else Color(0xFF416365),
                                RoundedCornerShape(4.dp)))
                        }
                    }
                }
            }
            Button(save, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Save local report") }
            OutlinedButton(onToggleLauncherIcon, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(if (launcherVisible) "Hide app" else "Show app icon")
            }
            Surface(shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Review on this phone", style = type.titleMedium)
                    Text("Opening another app keeps Android sharing active. Use Live dashboard below to stop sharing.",
                        style = type.bodySmall)
                    listOf(Action.Messages, Action.Calls).forEach { action ->
                        OutlinedButton({ launch(action) }, Modifier.fillMaxWidth()) { Text(action.label) }
                    }
                }
            }
            LivePanel(results, active, fileUri, mediaUri)
            if (BuildConfig.BASIC) {
                Text("Basic build • SMS and call history are excluded from testing.", style = type.bodyMedium)
            }
            Text("Runtime permissions", style = type.titleMedium)
            Text("Denied includes access you haven’t requested. Permission checks only inspect grant status; Call logs and SMS are read only if granted and explicitly approved in Live dashboard.",
                style = type.bodySmall)
            results.forEachIndexed { index, result ->
                if (index in permissions.size until results.lastIndex) return@forEachIndexed
                if (index == results.lastIndex) {
                    Text("Special access", style = type.titleMedium)
                }
                val action = when {
                    result.status == Status.UNSUPPORTED -> null
                    index == results.lastIndex -> Action.Notifications
                    result.status == Status.DENIED -> Action.Request(permissions[index].id)
                    else -> Action.SettingsPage
                }
                CheckRow(result, action, launch)
            }
            Text("Synthetic examples", style = type.titleMedium)
            Surface(shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Call  •  Alex Demo  •  Incoming, 2 min")
                    HorizontalDivider()
                    Text("SMS  •  Sam Example  •  See you at noon!")
                }
            }
        }
    }
}

@Composable
private fun CheckRow(result: Result, action: Action?, launch: (Action) -> Unit) {
    val tint = when (result.status) {
        Status.GRANTED -> Color(0xFF006653)
        Status.DENIED -> Color(0xFF964313)
        Status.RESTRICTED -> Color(0xFF94294E)
        else -> Color(0xFF465A70)
    }
    Surface(shape = RoundedCornerShape(16.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(result.name, style = MaterialTheme.typography.titleMedium)
                Text(result.status.label, Modifier.background(tint.copy(alpha = .1f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 8.dp, vertical = 3.dp), tint, style = MaterialTheme.typography.labelMedium)
                Text(result.detail, style = MaterialTheme.typography.bodySmall)
            }
            if (action != null) TextButton({ launch(action) }) { Text(action.label) }
        }
    }
}
