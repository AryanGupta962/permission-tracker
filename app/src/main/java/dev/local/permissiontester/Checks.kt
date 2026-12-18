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
    add(Permission("Approximate location", ACCESS_COARSE_LOCATION, PackageManager.FEATURE_LOCATION))
    add(Permission("Camera", CAMERA, PackageManager.FEATURE_CAMERA_ANY))
    add(Permission("Microphone", RECORD_AUDIO, PackageManager.FEATURE_MICROPHONE))
}

fun Context.check(item: Permission): Result {
    val supported = item.feature == null || packageManager.hasSystemFeature(item.feature)
    val granted = checkSelfPermission(item.id) == PackageManager.PERMISSION_GRANTED
    val blocked = if (granted || !supported) null else try {
        packageManager.isPermissionRevokedByPolicy(item.id, packageName)
    } catch (_: SecurityException) { null }
    val status = permissionStatus(supported, granted, blocked)
    val detail = when (status) {
        Status.RESTRICTED -> "Android reports a device policy restriction."
        Status.UNSUPPORTED -> "Device reports no matching hardware."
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

// No notification callbacks, queries, or content processing.
class AccessProbe : android.service.notification.NotificationListenerService()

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
        "Special access can expose private notifications. Only approval is checked.")
}
