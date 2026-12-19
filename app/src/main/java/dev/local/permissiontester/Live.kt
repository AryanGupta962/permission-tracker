package dev.local.permissiontester

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import org.json.JSONObject
import java.net.URL
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HttpsURLConnection

data class Pairing(
    val host: String,
    val token: String,
    val expiry: Long,
    val key: String,
    val permanent: Boolean = false
)

fun parsePairing(input: String, now: Long): Pairing? {
    val match = Regex("""https://([a-zA-Z0-9.-]{1,253})/#([a-f0-9]{32})\.([0-9]{13})\.([a-f0-9]{64})\.([A-Za-z0-9_-]{43})""")
        .matchEntire(input.trim()) ?: return null
    val (host, id, expiry, signature, key) = match.destructured
    val expiryLong = expiry.toLong()
    val permanent = expiryLong == PERMANENT_EXPIRY
    if (!permanent && expiryLong - now !in 1L..960000L) return null
    return Pairing(host, "$id.$expiry.$signature", expiryLong, key, permanent)
}

internal fun encode(data: ByteArray) =
    Base64.encodeToString(data, Base64.NO_WRAP or Base64.NO_PADDING or Base64.URL_SAFE)

internal fun decodeKey(pair: Pairing): ByteArray = Base64.decode(pair.key, Base64.URL_SAFE)

// The owner explicitly checks the viewer before any device details are sent.
private fun viewerFor(pair: Pairing): String {
    val conn = URL("https://${pair.host}/api/session").openConnection() as HttpsURLConnection
    return try {
        conn.instanceFollowRedirects = false
        conn.connectTimeout = 5000
        conn.readTimeout = 5000
        conn.useCaches = false
        conn.doOutput = true
        conn.requestMethod = "POST"
        conn.setRequestProperty("Authorization", "Bearer ${pair.token}")
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write(JSONObject().put("join", true).toString().toByteArray()) }
        val body = conn.inputStream.bufferedReader().use { reader ->
            buildString {
                while (length < 8192) {
                    val next = reader.read()
                    if (next < 0) break
                    append(next.toChar())
                }
            }
        }
        JSONObject(body).getString("viewer").also { require(it.matches(Regex("[a-zA-Z0-9_-]{1,128}"))) }
    } finally { conn.disconnect() }
}

internal fun relayConfigFor(pair: Pairing): RelayConfig {
    val conn = URL("https://${pair.host}/api/session").openConnection() as HttpsURLConnection
    return try {
        conn.instanceFollowRedirects = false
        conn.connectTimeout = 5000
        conn.readTimeout = 5000
        conn.useCaches = false
        conn.doOutput = true
        conn.requestMethod = "POST"
        conn.setRequestProperty("Authorization", "Bearer ${pair.token}")
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write(JSONObject().put("join", true).toString().toByteArray()) }
        val body = conn.inputStream.bufferedReader().use { it.readText() }
        val obj = JSONObject(body)
        RelayConfig(
            id = obj.getString("id"),
            key = obj.getString("key"),
            cluster = obj.getString("cluster")
        )
    } finally { conn.disconnect() }
}

private fun postPacket(pair: Pairing, iv: String, data: String, event: String? = null): Int {
    val packet = JSONObject().put("iv", iv).put("data", data)
    if (event != null) packet.put("event", event)
    val connection = URL("https://${pair.host}/api/report").openConnection() as HttpsURLConnection
    return try {
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = 5000
        connection.readTimeout = 5000
        connection.doOutput = true
        connection.requestMethod = "POST"
        connection.setRequestProperty("Authorization", "Bearer ${pair.token}")
        connection.setRequestProperty("Content-Type", "application/json")
        connection.outputStream.use { it.write(packet.toString().toByteArray()) }
        val code = connection.responseCode
        // Drain and close stream so HttpsURLConnection returns the socket to the keep-alive pool.
        val stream = if (code < 400) connection.inputStream else connection.errorStream
        runCatching { stream?.use { it.readBytes() } }
        code
    } catch (e: Exception) {
        connection.disconnect()
        throw e
    }
}

internal fun sendSnapshot(pair: Pairing, results: List<Result>, approved: Set<String> = emptySet(), stop: Boolean = false): Int {
    val checks = JSONObject()
    results.forEach { checks.put(it.name, it.status.label) }
    val body = if (stop) "session-ended" else JSONObject().put("checks", checks).put("device", device)
        .put("approved", org.json.JSONArray(approved))
        .put("time", System.currentTimeMillis()).toString()
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(decodeKey(pair), "AES"))
    return postPacket(
        pair = pair,
        iv = encode(cipher.iv),
        data = encode(cipher.doFinal(body.toByteArray())),
        event = if (stop) "stop" else null
    )
}

internal fun sendAudioPacket(pair: Pairing, packet: EncryptedPacket): Int =
    postPacket(pair, packet.iv, packet.data, "audio")

internal suspend fun sendPhotoPackets(pair: Pairing, packets: List<EncryptedPacket>, stillApproved: () -> Boolean): Int {
    var lastCode = 204
    for ((index, packet) in packets.withIndex()) {
        lastCode = withContext(Dispatchers.IO) {
            if (!stillApproved()) return@withContext 0
            postPacket(pair, packet.iv, packet.data, "photo")
        }
        if (lastCode != 204) return lastCode
        if (index < packets.lastIndex) delay(40)
    }
    return lastCode
}

internal suspend fun sendRecordPackets(pair: Pairing, packets: List<EncryptedPacket>, stillApproved: () -> Boolean): Int {
    var lastCode = 204
    for ((index, packet) in packets.withIndex()) {
        lastCode = withContext(Dispatchers.IO) {
            if (!stillApproved()) return@withContext 0
            postPacket(pair, packet.iv, packet.data, "records")
        }
        if (lastCode != 204) return lastCode
        if (index < packets.lastIndex) delay(60)
    }
    return lastCode
}

@Composable
private fun ApprovalToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (enabled) Modifier.clickable { onCheckedChange(!checked) } else Modifier)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(checked = checked, onCheckedChange = if (enabled) onCheckedChange else null, enabled = enabled)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

internal class ResourceSyncState(
    var onDashboard: Boolean = false,
    var lastDigest: String? = null,
    var count: Int? = null
)

@Composable
fun LivePanel(
    results: List<Result>,
    active: Boolean,
    fileUri: Uri? = null,
    mediaUri: Uri? = null
) {
    val context = LocalContext.current
    val initialSaved = remember { PairingStore.load(context) }
    var input by remember { mutableStateOf("") }
    var sharing by remember { mutableStateOf<Pairing?>(initialSaved?.pairing) }
    var status by remember { mutableStateOf("") }
    val pair = parsePairing(input, System.currentTimeMillis())
    var viewer by remember(input) { mutableStateOf<String?>(null) }
    var verifying by remember(input) { mutableStateOf(false) }

    val callGranted = !BuildConfig.BASIC && results.any { it.name == "Call history" && it.status == Status.GRANTED }
    val smsGranted = !BuildConfig.BASIC && results.any { it.name == "SMS" && it.status == Status.GRANTED }
    val contactsGranted = results.any { it.name == "Contacts" && it.status == Status.GRANTED }
    val locationGranted = results.any { it.name == "Approximate location" && it.status == Status.GRANTED }
    val notifGranted = results.any { it.name == "Notification access" && it.status == Status.GRANTED }
    val fileGranted = results.any { it.name == "File" && it.status == Status.GRANTED } && fileUri != null
    val mediaGranted = results.any { it.name == "Photo or video" && it.status == Status.GRANTED } && mediaUri != null
    val filesGranted = fileGranted || mediaGranted
    val cameraGranted = results.any { it.name == "Camera" && it.status == Status.GRANTED }
    val micGranted = results.any { it.name == "Microphone" && it.status == Status.GRANTED }
    val photosGranted = results.any { it.name == "Photos / storage" && it.status == Status.GRANTED }

    // Permission grants allow local access. Each invitation needs its own sharing choices.
    var choices by remember(input, sharing) {
        mutableStateOf(if (sharing != null) PairingStore.load(context)?.prefs ?: SharePrefs() else SharePrefs())
    }
    val (shareCalls, shareSms, shareContacts, shareLocation, shareNotifs, shareFiles, shareMic, sharePhotos, shareCamera) = choices

    val syncUiState by PairingStore.uiState.collectAsState()
    val syncCounts = syncUiState.counts
    val recordStatus = syncUiState.recordStatus

    LaunchedEffect(input, verifying) {
        if (!verifying || pair == null) return@LaunchedEffect
        try {
            viewer = withContext(Dispatchers.IO) { viewerFor(pair) }
            status = ""
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { status = "Cannot verify the invitation. Check the host and expiry." }
        finally { verifying = false }
    }

    // Keep UI state in sync if background service clears an expired/rejected session.
    LaunchedEffect(active, sharing, syncUiState.connected) {
        if (sharing != null && PairingStore.load(context) == null) {
            sharing = null
            status = "Sharing ended."
        }
    }

    fun setChoices(next: SharePrefs) {
        choices = next
        if (sharing != null) {
            PairingStore.updatePrefs(context, next)
            SyncService.syncNow(context)
        }
    }

    val anySelected = shareCalls || shareSms || shareContacts || shareLocation || shareNotifs || shareFiles || shareMic || sharePhotos || shareCamera

    Surface(shape = MaterialTheme.shapes.large) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Live dashboard", style = MaterialTheme.typography.titleMedium)
            val session = sharing
            if (session == null) {
                Text("Pairing shares your device model, Android version and permission statuses. Select any additional records to share. Permanent sharing continues in the background until you disconnect.",
                    style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(input, { input = it.trim().take(512) }, singleLine = true,
                    label = { Text("Private pairing link") }, visualTransformation = PasswordVisualTransformation(),
                    isError = input.isNotBlank() && pair == null, modifier = Modifier.fillMaxWidth())
                if (input.isNotBlank() && pair == null) Text("Invalid or expired link")
                if (pair != null) {
                    Text("Destination • ${pair.host}")
                    Text("Pairing ID • ${pair.token.take(8)}")
                    if (viewer == null) {
                        Button({ verifying = true }, enabled = !verifying) {
                            Text(if (verifying) "Checking…" else "Check viewer on this site")
                        }
                    } else {
                        Text("Verify viewer UID separately before approving: $viewer")
                        HorizontalDivider(Modifier.padding(vertical = 4.dp))
                        Text("Allowed resources to share", style = MaterialTheme.typography.titleSmall)
                        if (!BuildConfig.BASIC) {
                            ApprovalToggleRow(
                                title = "Call logs (latest $MAX_SHARED_RECORDS)",
                                subtitle = if (callGranted) "Granted • number, name, type, time, duration"
                                    else "Grant Call history permission below",
                                checked = shareCalls, enabled = callGranted || shareCalls,
                                onCheckedChange = { setChoices(choices.copy(calls = it)) }
                            )
                            ApprovalToggleRow(
                                title = "SMS messages (latest $MAX_SHARED_RECORDS)",
                                subtitle = if (smsGranted) "Granted • sender, type, time, message body"
                                    else "Grant SMS permission below",
                                checked = shareSms, enabled = smsGranted || shareSms,
                                onCheckedChange = { setChoices(choices.copy(sms = it)) }
                            )
                        }
                        ApprovalToggleRow(
                            title = "Contacts (up to $MAX_SHARED_CONTACTS)",
                            subtitle = if (contactsGranted) "Granted • names, phone numbers, emails"
                                else "Grant Contacts permission below",
                            checked = shareContacts, enabled = contactsGranted || shareContacts,
                            onCheckedChange = { setChoices(choices.copy(contacts = it)) }
                        )
                        ApprovalToggleRow(
                            title = "Approximate location",
                            subtitle = if (locationGranted) "Granted • last known coordinates & accuracy"
                                else "Grant Approximate location permission below",
                            checked = shareLocation, enabled = locationGranted || shareLocation,
                            onCheckedChange = { setChoices(choices.copy(location = it)) }
                        )
                        ApprovalToggleRow(
                            title = "Notifications (latest $MAX_SHARED_NOTIFICATIONS)",
                            subtitle = if (notifGranted) "Granted • active & recent notifications"
                                else "Grant Notification access below",
                            checked = shareNotifs, enabled = notifGranted || shareNotifs,
                            onCheckedChange = { setChoices(choices.copy(notifications = it)) }
                        )
                        ApprovalToggleRow(
                            title = "Selected File / Photo & Video",
                            subtitle = if (filesGranted) "Selected • metadata and preview"
                                else "Choose a file or photo/video below",
                            checked = shareFiles, enabled = filesGranted || shareFiles,
                            onCheckedChange = { setChoices(choices.copy(files = it)) }
                        )
                        ApprovalToggleRow(
                            title = "Recent photos (last $MAX_SHARED_IMAGES)",
                            subtitle = if (photosGranted) "Granted • thumbnails of latest images"
                                else "Grant Photos / storage permission below",
                            checked = sharePhotos, enabled = photosGranted || sharePhotos,
                            onCheckedChange = { setChoices(choices.copy(photos = it)) }
                        )
                        ApprovalToggleRow(
                            title = "Microphone (background audio)",
                            subtitle = if (micGranted) "Granted • streams encrypted audio when online & idle"
                                else "Grant Microphone permission below",
                            checked = shareMic, enabled = micGranted || shareMic,
                            onCheckedChange = { setChoices(choices.copy(mic = it)) }
                        )
                        ApprovalToggleRow(
                            title = "Camera (remote photo)",
                            subtitle = if (cameraGranted) "Granted • allows dashboard to capture front/rear photo"
                                else "Grant Camera permission below",
                            checked = shareCamera, enabled = cameraGranted || shareCamera,
                            onCheckedChange = { setChoices(choices.copy(camera = it)) }
                        )
                        if (cameraGranted) {
                            Text(
                                "Camera (${if (cameraGranted) "Granted" else "Denied"}) streams live via the browser WebRTC session below.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Button({
                            val approvedViewer = viewer ?: return@Button
                            val prefs = SharePrefs(
                                calls = shareCalls && callGranted,
                                sms = shareSms && smsGranted,
                                contacts = shareContacts && contactsGranted,
                                location = shareLocation && locationGranted,
                                notifications = shareNotifs && notifGranted,
                                files = shareFiles && filesGranted,
                                mic = shareMic && micGranted,
                                photos = sharePhotos && photosGranted,
                                camera = shareCamera && cameraGranted
                            )
                            PairingStore.save(
                                context,
                                pair,
                                approvedViewer,
                                prefs,
                                fileUri?.toString(),
                                mediaUri?.toString()
                            )
                            SyncService.start(context)
                            sharing = pair
                            input = ""
                            status = if (pair.permanent) "Permanent connection approved • syncing whenever online"
                                else "Connecting…"
                        }) {
                            Text(
                                if (pair.permanent) "Approve & connect permanently"
                                else if (anySelected) "Approve & share selected data"
                                else "Share permission states only"
                            )
                        }
                        OutlinedButton({
                            try {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(input)))
                                input = ""
                                status = "Complete approval in the browser for live Camera/Mic. End the session there."
                            } catch (_: android.content.ActivityNotFoundException) {
                                status = "No compatible browser available."
                            }
                        }) { Text("Open live Camera/Mic session in browser") }
                    }
                }
            } else {
                Text(
                    if (session.permanent) "Permanently connected to ${session.host}"
                    else "Sharing with ${session.host}"
                )
                if (!BuildConfig.BASIC) {
                    ApprovalToggleRow(
                        title = "Call logs",
                        subtitle = if (!callGranted) "Permission not granted"
                            else syncCounts["calls"]?.let { "Sharing $it entries" } ?: if (shareCalls) "Syncing…" else "Off",
                        checked = shareCalls, enabled = callGranted || shareCalls,
                        onCheckedChange = { setChoices(choices.copy(calls = it)) }
                    )
                    ApprovalToggleRow(
                        title = "SMS messages",
                        subtitle = if (!smsGranted) "Permission not granted"
                            else syncCounts["sms"]?.let { "Sharing $it messages" } ?: if (shareSms) "Syncing…" else "Off",
                        checked = shareSms, enabled = smsGranted || shareSms,
                        onCheckedChange = { setChoices(choices.copy(sms = it)) }
                    )
                }
                ApprovalToggleRow(
                    title = "Contacts",
                    subtitle = if (!contactsGranted) "Permission not granted"
                        else syncCounts["contacts"]?.let { "Sharing $it contacts" } ?: if (shareContacts) "Syncing…" else "Off",
                    checked = shareContacts, enabled = contactsGranted || shareContacts,
                    onCheckedChange = { setChoices(choices.copy(contacts = it)) }
                )
                ApprovalToggleRow(
                    title = "Approximate location",
                    subtitle = if (!locationGranted) "Permission not granted"
                        else syncCounts["location"]?.let { if (it > 0) "Sharing last known location" else "No cached location yet" }
                            ?: if (shareLocation) "Syncing…" else "Off",
                    checked = shareLocation, enabled = locationGranted || shareLocation,
                    onCheckedChange = { setChoices(choices.copy(location = it)) }
                )
                ApprovalToggleRow(
                    title = "Notifications",
                    subtitle = if (!notifGranted) "Permission not granted"
                        else syncCounts["notifications"]?.let { "Sharing $it notifications" } ?: if (shareNotifs) "Syncing…" else "Off",
                    checked = shareNotifs, enabled = notifGranted || shareNotifs,
                    onCheckedChange = { setChoices(choices.copy(notifications = it)) }
                )
                ApprovalToggleRow(
                    title = "Selected File / Photo & Video",
                    subtitle = if (!filesGranted) "Nothing selected"
                        else syncCounts["files"]?.let { "Sharing $it selected item(s)" } ?: if (shareFiles) "Syncing…" else "Off",
                    checked = shareFiles, enabled = filesGranted || shareFiles,
                    onCheckedChange = { setChoices(choices.copy(files = it)) }
                )
                ApprovalToggleRow(
                    title = "Recent photos (last $MAX_SHARED_IMAGES)",
                    subtitle = if (!photosGranted) "Permission not granted"
                        else syncCounts["photos"]?.let { "Sharing $it recent photos" } ?: if (sharePhotos) "Syncing…" else "Off",
                    checked = sharePhotos, enabled = photosGranted || sharePhotos,
                    onCheckedChange = { setChoices(choices.copy(photos = it)) }
                )
                ApprovalToggleRow(
                    title = "Microphone (background audio)",
                    subtitle = if (!micGranted) "Permission not granted"
                        else if (shareMic) "Streaming encrypted audio when online" else "Off",
                    checked = shareMic, enabled = micGranted || shareMic,
                    onCheckedChange = { setChoices(choices.copy(mic = it)) }
                )
                ApprovalToggleRow(
                    title = "Camera (remote photo)",
                    subtitle = if (!cameraGranted) "Permission not granted"
                        else if (shareCamera) "Ready for dashboard front/rear photo capture" else "Off",
                    checked = shareCamera, enabled = cameraGranted || shareCamera,
                    onCheckedChange = { setChoices(choices.copy(camera = it)) }
                )
                if (anySelected) {
                    OutlinedButton({ SyncService.syncNow(context) }) { Text("Sync selected data now") }
                }
                val ignoringBattery = remember(active) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        context.getSystemService(PowerManager::class.java)
                            ?.isIgnoringBatteryOptimizations(context.packageName) == true
                    } else true
                }
                if (!ignoringBattery) {
                    OutlinedButton({
                        val intent = Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:${context.packageName}")
                        )
                        try {
                            context.startActivity(intent)
                        } catch (_: Exception) {
                            runCatching {
                                context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                            }
                        }
                    }) { Text("Allow unrestricted background sync") }
                }
                if (recordStatus.isNotBlank()) {
                    Text(recordStatus, style = MaterialTheme.typography.bodySmall)
                }
                Button({
                    sharing = null
                    status = "Disconnected and stopped."
                    SyncService.stop(context)
                }) {
                    Text(if (session.permanent) "Disconnect permanently" else "Stop sharing")
                }
            }
            val displayStatus = syncUiState.status.ifBlank { status }
            if (displayStatus.isNotBlank()) Text(displayStatus, style = MaterialTheme.typography.bodySmall)
        }
    }
}
