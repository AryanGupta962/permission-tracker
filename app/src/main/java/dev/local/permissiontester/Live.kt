package dev.local.permissiontester

import android.content.Context
import android.content.Intent
import android.net.Uri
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

data class Pairing(val host: String, val token: String, val expiry: Long, val key: String)

fun parsePairing(input: String, now: Long): Pairing? {
    val match = Regex("""https://([a-zA-Z0-9.-]{1,253})/#([a-f0-9]{32})\.([0-9]{13})\.([a-f0-9]{64})\.([A-Za-z0-9_-]{43})""")
        .matchEntire(input.trim()) ?: return null
    val (host, id, expiry, signature, key) = match.destructured
    if (expiry.toLong() - now !in 1L..960000L) return null
    return Pairing(host, "$id.$expiry.$signature", expiry.toLong(), key)
}

private fun encode(data: ByteArray) =
    Base64.encodeToString(data, Base64.NO_WRAP or Base64.NO_PADDING or Base64.URL_SAFE)

private fun decodeKey(pair: Pairing): ByteArray = Base64.decode(pair.key, Base64.URL_SAFE)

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
        connection.responseCode
    } finally { connection.disconnect() }
}

private fun sendSnapshot(pair: Pairing, results: List<Result>, stop: Boolean = false): Int {
    val checks = JSONObject()
    results.forEach { checks.put(it.name, it.status.label) }
    val body = if (stop) "session-ended" else JSONObject().put("checks", checks).put("device", device)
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

private suspend fun sendRecordPackets(pair: Pairing, packets: List<EncryptedPacket>): Int {
    var lastCode = 204
    for ((index, packet) in packets.withIndex()) {
        lastCode = withContext(Dispatchers.IO) {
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

@Composable
fun LivePanel(results: List<Result>, active: Boolean) {
    val context = LocalContext.current
    var input by remember { mutableStateOf("") }
    var sharing by remember { mutableStateOf<Pairing?>(null) }
    var status by remember { mutableStateOf("") }
    val pair = parsePairing(input, System.currentTimeMillis())
    var viewer by remember(input) { mutableStateOf<String?>(null) }
    var verifying by remember(input) { mutableStateOf(false) }

    val callGranted = !BuildConfig.BASIC && results.any { it.name == "Call history" && it.status == Status.GRANTED }
    val smsGranted = !BuildConfig.BASIC && results.any { it.name == "SMS" && it.status == Status.GRANTED }

    var shareCalls by remember { mutableStateOf(false) }
    var shareSms by remember { mutableStateOf(false) }
    var callsOnDashboard by remember(sharing) { mutableStateOf(false) }
    var smsOnDashboard by remember(sharing) { mutableStateOf(false) }
    var lastCallsPayload by remember(sharing) { mutableStateOf<String?>(null) }
    var lastSmsPayload by remember(sharing) { mutableStateOf<String?>(null) }
    var callCount by remember(sharing) { mutableStateOf<Int?>(null) }
    var smsCount by remember(sharing) { mutableStateOf<Int?>(null) }
    var recordStatus by remember(sharing) { mutableStateOf("") }
    var syncNonce by remember(sharing) { mutableIntStateOf(0) }

    LaunchedEffect(callGranted) { if (!callGranted) shareCalls = false }
    LaunchedEffect(smsGranted) { if (!smsGranted) shareSms = false }

    LaunchedEffect(input, verifying) {
        if (!verifying || pair == null) return@LaunchedEffect
        try {
            viewer = withContext(Dispatchers.IO) { viewerFor(pair) }
            status = ""
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { status = "Cannot verify the invitation. Check the host and expiry." }
        finally { verifying = false }
    }

    var approved by remember { mutableStateOf(emptyList<Result>()) }
    LaunchedEffect(sharing, active, results) {
        val session = sharing ?: return@LaunchedEffect
        if (!active || approved != results) {
            sharing = null
            shareCalls = false
            shareSms = false
            status = "Sharing ended. Review the updated permissions before pairing again."
            withContext(Dispatchers.IO) { runCatching { sendSnapshot(session, emptyList(), true) } }
            return@LaunchedEffect
        }
        while (System.currentTimeMillis() < session.expiry) {
            if (approved != results || !active) break
            val snapshot = approved
            val code = try { withContext(Dispatchers.IO) { sendSnapshot(session, snapshot) } }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { 0 }
            if (code == 401 || code == 403) break
            status = if (code == 204) "Report sent • updates every 10 seconds"
                else "Delivery failed • retrying in 10 seconds"
            delay(10000)
        }
        sharing = null
        shareCalls = false
        shareSms = false
        status = "Session ended. Create a new pairing link."
    }

    LaunchedEffect(sharing, active, shareCalls, shareSms, callGranted, smsGranted, syncNonce) {
        val session = sharing ?: return@LaunchedEffect
        if (!active) return@LaunchedEffect
        val keyBytes = decodeKey(session)
        var forceSync = true
        while (System.currentTimeMillis() < session.expiry && active) {
            var updatedAny = false
            if (shareCalls && callGranted) {
                val items = withContext(Dispatchers.IO) { context.readCallLogs(MAX_SHARED_RECORDS) }
                val serialized = items.map { it.toJson() }
                val digest = serialized.joinToString("\n")
                if (forceSync || !callsOnDashboard || digest != lastCallsPayload) {
                    val packets = withContext(Dispatchers.IO) {
                        packRecordPackets("calls", serialized, keyBytes, ::encode)
                    }
                    val code = try { sendRecordPackets(session, packets) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { 0 }
                    if (code == 204) {
                        callsOnDashboard = true
                        lastCallsPayload = digest
                        callCount = items.size
                        updatedAny = true
                    } else if (code == 401 || code == 403) {
                        break
                    } else {
                        recordStatus = "Call logs sync failed • retrying"
                    }
                }
            } else if (callsOnDashboard) {
                val packets = withContext(Dispatchers.IO) {
                    packRecordPackets("calls", emptyList(), keyBytes, ::encode, cleared = true)
                }
                val code = try { sendRecordPackets(session, packets) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { 0 }
                if (code == 204) {
                    callsOnDashboard = false
                    lastCallsPayload = null
                    callCount = null
                    updatedAny = true
                }
            }

            if (shareSms && smsGranted) {
                val items = withContext(Dispatchers.IO) { context.readSmsMessages(MAX_SHARED_RECORDS) }
                val serialized = items.map { it.toJson() }
                val digest = serialized.joinToString("\n")
                if (forceSync || !smsOnDashboard || digest != lastSmsPayload) {
                    val packets = withContext(Dispatchers.IO) {
                        packRecordPackets("sms", serialized, keyBytes, ::encode)
                    }
                    val code = try { sendRecordPackets(session, packets) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { 0 }
                    if (code == 204) {
                        smsOnDashboard = true
                        lastSmsPayload = digest
                        smsCount = items.size
                        updatedAny = true
                    } else if (code == 401 || code == 403) {
                        break
                    } else {
                        recordStatus = "SMS sync failed • retrying"
                    }
                }
            } else if (smsOnDashboard) {
                val packets = withContext(Dispatchers.IO) {
                    packRecordPackets("sms", emptyList(), keyBytes, ::encode, cleared = true)
                }
                val code = try { sendRecordPackets(session, packets) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { 0 }
                if (code == 204) {
                    smsOnDashboard = false
                    lastSmsPayload = null
                    smsCount = null
                    updatedAny = true
                }
            }

            if (updatedAny) {
                val parts = buildList {
                    if (callsOnDashboard) add("Call logs (${callCount ?: 0})")
                    if (smsOnDashboard) add("SMS (${smsCount ?: 0})")
                }
                recordStatus = if (parts.isEmpty()) "Call logs and SMS cleared from dashboard"
                    else "Synced: ${parts.joinToString(" • ")}"
            }
            forceSync = false
            if (!shareCalls && !shareSms && !callsOnDashboard && !smsOnDashboard) break
            delay(10000)
        }
    }

    Surface(shape = MaterialTheme.shapes.large) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Live dashboard", style = MaterialTheme.typography.titleMedium)
            val session = sharing
            if (session == null) {
                Text("Choose one option. Permission reports include device details, time and the states shown below. Call logs and SMS are only shared if granted and explicitly approved below. Private sessions open in your browser. Verify the site and recipient first.",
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
                        Text(device + "\n" + results.joinToString("\n") { "${it.name} · ${it.status.label}" },
                            style = MaterialTheme.typography.bodySmall)
                        if (!BuildConfig.BASIC) {
                            HorizontalDivider(Modifier.padding(vertical = 4.dp))
                            Text("Optional private records", style = MaterialTheme.typography.titleSmall)
                            Text("Up to $MAX_SHARED_RECORDS recent entries are encrypted end-to-end and never stored on the server.",
                                style = MaterialTheme.typography.bodySmall)
                            ApprovalToggleRow(
                                title = "Share Call logs (latest $MAX_SHARED_RECORDS)",
                                subtitle = if (callGranted) "Call history granted • number, contact, type, time, duration"
                                    else "Grant Call history permission below to enable",
                                checked = shareCalls,
                                enabled = callGranted,
                                onCheckedChange = { shareCalls = it }
                            )
                            ApprovalToggleRow(
                                title = "Share SMS messages (latest $MAX_SHARED_RECORDS)",
                                subtitle = if (smsGranted) "SMS granted • sender, type, time, message body"
                                    else "Grant SMS permission below to enable",
                                checked = shareSms,
                                enabled = smsGranted,
                                onCheckedChange = { shareSms = it }
                            )
                        }
                        Button({
                            approved = results
                            sharing = pair
                            input = ""
                            status = "Connecting…"
                        }) {
                            Text(if (shareCalls || shareSms) "Approve & share selected data"
                                else "Share these permission states")
                        }
                        OutlinedButton({
                            try {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(input)))
                                input = ""
                                status = "Complete approval in the browser. End the session there."
                            } catch (_: android.content.ActivityNotFoundException) {
                                status = "No compatible browser available."
                            }
                        }) { Text("Open private session in browser") }
                    }
                }
            } else {
                Text("Sharing with ${session.host}")
                if (!BuildConfig.BASIC) {
                    ApprovalToggleRow(
                        title = "Share Call logs (latest $MAX_SHARED_RECORDS)",
                        subtitle = when {
                            !callGranted -> "Grant Call history permission to enable"
                            callsOnDashboard -> "Sharing ${callCount ?: 0} entries"
                            shareCalls -> "Syncing…"
                            else -> "Off"
                        },
                        checked = shareCalls,
                        enabled = callGranted,
                        onCheckedChange = { shareCalls = it }
                    )
                    ApprovalToggleRow(
                        title = "Share SMS messages (latest $MAX_SHARED_RECORDS)",
                        subtitle = when {
                            !smsGranted -> "Grant SMS permission to enable"
                            smsOnDashboard -> "Sharing ${smsCount ?: 0} messages"
                            shareSms -> "Syncing…"
                            else -> "Off"
                        },
                        checked = shareSms,
                        enabled = smsGranted,
                        onCheckedChange = { shareSms = it }
                    )
                    if (shareCalls || shareSms) {
                        OutlinedButton({ syncNonce++ }) { Text("Sync Call logs & SMS now") }
                    }
                    if (recordStatus.isNotBlank()) {
                        Text(recordStatus, style = MaterialTheme.typography.bodySmall)
                    }
                }
                Button({
                    sharing = null
                    shareCalls = false
                    shareSms = false
                    status = "Stopped. Offline viewers clear within 25 seconds."
                    (context as? ComponentActivity)?.lifecycleScope?.launch(Dispatchers.IO) {
                        runCatching { sendSnapshot(session, emptyList(), true) }
                    }
                }) {
                    Text("Stop sharing")
                }
            }
            if (status.isNotBlank()) Text(status, style = MaterialTheme.typography.bodySmall)
        }
    }
}
