package dev.local.permissiontester

import android.Manifest.permission.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Process
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.*

val device = "${Build.MANUFACTURER} ${Build.MODEL}\nAndroid ${Build.VERSION.RELEASE}  •  API ${Build.VERSION.SDK_INT}"

data class Permission(val name: String, val id: String, val feature: String? = null)
val permissions = buildList {
    if (!BuildConfig.BASIC) {
        add(Permission("Call history", READ_CALL_LOG))
        add(Permission("SMS", READ_SMS))
    }
    add(Permission("Contacts", READ_CONTACTS))
    add(Permission("Precise location", ACCESS_FINE_LOCATION, PackageManager.FEATURE_LOCATION))
    add(Permission("Camera", CAMERA, PackageManager.FEATURE_CAMERA_ANY))
    add(Permission("Microphone", RECORD_AUDIO, PackageManager.FEATURE_MICROPHONE))
    add(
        Permission(
            "Photos / storage",
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) READ_MEDIA_IMAGES
            else READ_EXTERNAL_STORAGE
        )
    )
}

fun Context.check(item: Permission): Result {
    val supported = item.feature == null || packageManager.hasSystemFeature(item.feature)
    val granted = checkSelfPermission(item.id) == PackageManager.PERMISSION_GRANTED ||
        (Build.VERSION.SDK_INT >= 34 && item.id == READ_MEDIA_IMAGES &&
            checkSelfPermission(READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED)
    val approxOnly = item.id == ACCESS_FINE_LOCATION && !granted &&
        checkSelfPermission(ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    val approxOnly = item.id == ACCESS_FINE_LOCATION && !granted &&
        checkSelfPermission(ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    val blocked = if (granted || !supported) null else try {
        packageManager.isPermissionRevokedByPolicy(item.id, packageName)
    } catch (_: SecurityException) { null }
    val status = permissionStatus(supported, granted, blocked)
    val detail = when {
        status == Status.RESTRICTED -> "Android reports a device policy restriction."
        status == Status.UNSUPPORTED -> "Device reports no matching hardware."
        approxOnly -> "Approximate only — tap Request and choose Precise"
        else -> item.id.substringAfterLast('.')
    }
    return Result(item.name, status, detail)
}

val fileTypes = arrayOf("*/*")
val mediaRequest = PickVisualMediaRequest(PickVisualMedia.ImageAndVideo)

fun Context.selection(media: Boolean, uri: Uri?): Result {
    val intent = if (media) PickVisualMedia().createIntent(this, mediaRequest)
        else OpenDocument().createIntent(this, fileTypes)
    val available = intent.resolveActivity(packageManager) != null
    val readable = uri?.let {
        checkUriPermission(it, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
            PackageManager.PERMISSION_GRANTED
    }
    val status = selectionStatus(available, readable)
    return Result(if (media) "Photo or video" else "File", status, when (status) {
        Status.GRANTED -> "Read grant for one item"
        Status.DENIED -> "Read grant expired or revoked"
        Status.UNSUPPORTED -> "No compatible picker detected"
        else -> "Only the item you choose"
    })
}

// In-memory notification listener; never written to disk and cleared on disconnect.
object NotificationStore {
    @Volatile var service: AccessProbe? = null
    private val recent = ArrayDeque<NotificationRecord>()
    private const val MAX_RECENT = 60

    @Synchronized
    fun record(item: NotificationRecord) {
        recent.removeAll { it.packageName == item.packageName && it.title == item.title && it.text == item.text }
        recent.addFirst(item)
        while (recent.size > MAX_RECENT) recent.removeLast()
    }

    @Synchronized
    fun snapshot(limit: Int): List<NotificationRecord> {
        val current = try {
            service?.readActiveNotifications(limit).orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        val merged = LinkedHashMap<String, NotificationRecord>()
        for (item in current) {
            merged["${item.packageName}|${item.title}|${item.text}"] = item
        }
        for (item in recent) {
            if (merged.size >= limit) break
            merged.putIfAbsent("${item.packageName}|${item.title}|${item.text}", item)
        }
        return merged.values.sortedByDescending { it.time }.take(limit)
    }

    @Synchronized
    fun clear() {
        recent.clear()
    }
}

class AccessProbe : android.service.notification.NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        NotificationStore.service = this
    }

    override fun onListenerDisconnected() {
        if (NotificationStore.service === this) NotificationStore.service = null
        NotificationStore.clear()
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: android.service.notification.StatusBarNotification?) {
        if (PairingStore.load(this)?.prefs?.notifications != true) return
        val record = sbn?.toNotificationRecord(this) ?: return
        NotificationStore.record(record)
    }

    fun readActiveNotifications(limit: Int): List<NotificationRecord> {
        val list = activeNotifications ?: return emptyList()
        return list.mapNotNull { it.toNotificationRecord(this) }
            .sortedByDescending { it.time }
            .take(limit)
    }
}

private fun android.service.notification.StatusBarNotification.toNotificationRecord(
    context: Context
): NotificationRecord? {
    val extras = notification?.extras ?: return null
    val title = extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
    val bigText = extras.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
    val text = (bigText.ifEmpty {
        extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
    })
    if (title.isEmpty() && text.isEmpty()) return null
    val pkg = packageName.orEmpty().take(120)
    val appLabel = try {
        val info = context.packageManager.getApplicationInfo(pkg, 0)
        context.packageManager.getApplicationLabel(info).toString().trim().take(80)
    } catch (_: Exception) {
        pkg
    }
    return NotificationRecord(
        app = appLabel.ifEmpty { pkg },
        packageName = pkg,
        title = title.take(160),
        text = text.take(500),
        time = postTime
    )
}

fun collectPermissionResults(context: Context, fileUri: Uri?, mediaUri: Uri?): List<Result> =
    permissions.map { context.check(it) } + context.selection(false, fileUri) + context.selection(true, mediaUri) + context.notificationCheck()

fun Context.notificationCheck(): Result {
    val enabled = if (Build.VERSION.SDK_INT >= 27) {
        getSystemService(android.app.NotificationManager::class.java)
            .isNotificationListenerAccessGranted(android.content.ComponentName(this, AccessProbe::class.java))
    } else {
        packageName in androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(this)
    }
    val available = Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        .resolveActivity(packageManager) != null
    return Result("Notification access", permissionStatus(enabled || available, enabled, null),
        "Special access can expose private notifications. Enable notification sharing separately in Live dashboard.")
}
