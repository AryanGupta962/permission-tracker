package dev.local.permissiontester

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.Manifest.permission.READ_CALL_LOG
import android.Manifest.permission.READ_CONTACTS
import android.Manifest.permission.READ_EXTERNAL_STORAGE
import android.Manifest.permission.READ_MEDIA_IMAGES
import android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
import android.Manifest.permission.READ_SMS
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Telephony
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.math.max

const val MAX_SHARED_RECORDS = 150
const val MAX_SHARED_CONTACTS = 200
const val MAX_SHARED_NOTIFICATIONS = 50
const val INITIAL_SHARED_CALLS = 20
const val DEFAULT_MORE_CALLS = 20
const val INITIAL_SHARED_SMS = 10
const val DEFAULT_MORE_SMS = 10
const val INITIAL_SHARED_CONTACTS = 5
const val DEFAULT_MORE_CONTACTS = 5
const val INITIAL_SHARED_IMAGES = 1
const val DEFAULT_MORE_IMAGES = 1
const val MAX_SHARED_IMAGES = 40
private const val MAX_PACKET_DATA_CHARS = 8600
private const val MAX_SMS_BODY_CHARS = 1000
private const val MAX_LABEL_CHARS = 120
private const val MAX_NOTIF_TEXT_CHARS = 500
private const val MAX_FILE_TEXT_PREVIEW_CHARS = 2000
private const val MAX_THUMB_DIM_PX = 320

data class CallRecord(
    val number: String,
    val name: String,
    val type: String,
    val date: Long,
    val duration: Long
)

data class SmsRecord(
    val address: String,
    val name: String,
    val body: String,
    val type: String,
    val date: Long,
    val read: Boolean
)

data class ContactRecord(
    val name: String,
    val numbers: List<String>,
    val emails: List<String>
)

data class LocationRecord(
    val latitude: Double,
    val longitude: Double,
    val accuracy: Double,
    val provider: String,
    val time: Long
)

data class NotificationRecord(
    val app: String,
    val packageName: String,
    val title: String,
    val text: String,
    val time: Long
)

data class FileRecord(
    val kind: String,
    val name: String,
    val mimeType: String,
    val size: Long,
    val previewType: String,
    val preview: String
)

data class EncryptedPacket(val iv: String, val data: String)

fun callTypeLabel(type: Int): String = when {
    type == CallLog.Calls.INCOMING_TYPE -> "Incoming"
    type == CallLog.Calls.OUTGOING_TYPE -> "Outgoing"
    type == CallLog.Calls.MISSED_TYPE -> "Missed"
    type == CallLog.Calls.VOICEMAIL_TYPE -> "Voicemail"
    type == CallLog.Calls.REJECTED_TYPE -> "Rejected"
    Build.VERSION.SDK_INT >= 24 && type == CallLog.Calls.BLOCKED_TYPE -> "Blocked"
    Build.VERSION.SDK_INT >= 25 && type == CallLog.Calls.ANSWERED_EXTERNALLY_TYPE -> "External"
    else -> "Unknown"
}

fun smsTypeLabel(type: Int): String = when (type) {
    Telephony.Sms.MESSAGE_TYPE_INBOX -> "Received"
    Telephony.Sms.MESSAGE_TYPE_SENT -> "Sent"
    Telephony.Sms.MESSAGE_TYPE_DRAFT -> "Draft"
    Telephony.Sms.MESSAGE_TYPE_OUTBOX -> "Outbox"
    Telephony.Sms.MESSAGE_TYPE_FAILED -> "Failed"
    Telephony.Sms.MESSAGE_TYPE_QUEUED -> "Queued"
    else -> "Other"
}

data class RecordPage<T>(val items: List<T>, val hasMore: Boolean)

fun Context.readCallLogs(limit: Int = MAX_SHARED_RECORDS): List<CallRecord> =
    readCallLogsPage(limit, offset = 0).items

fun Context.readCallLogsPage(limit: Int = INITIAL_SHARED_CALLS, offset: Int = 0): RecordPage<CallRecord> {
    if (BuildConfig.BASIC) return RecordPage(emptyList(), false)
    if (checkSelfPermission(READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) return RecordPage(emptyList(), false)
    val safeLimit = limit.coerceIn(1, MAX_PAGE_LIMIT)
    val safeOffset = offset.coerceAtLeast(0)
    val projection = arrayOf(
        CallLog.Calls.NUMBER,
        CallLog.Calls.CACHED_NAME,
        CallLog.Calls.TYPE,
        CallLog.Calls.DATE,
        CallLog.Calls.DURATION
    )
    return try {
        val items = mutableListOf<CallRecord>()
        var hasMore = false
        contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            projection,
            null,
            null,
            "${CallLog.Calls.DATE} DESC"
        )?.use { cursor ->
            val numberIdx = cursor.getColumnIndex(CallLog.Calls.NUMBER)
            val nameIdx = cursor.getColumnIndex(CallLog.Calls.CACHED_NAME)
            val typeIdx = cursor.getColumnIndex(CallLog.Calls.TYPE)
            val dateIdx = cursor.getColumnIndex(CallLog.Calls.DATE)
            val durationIdx = cursor.getColumnIndex(CallLog.Calls.DURATION)
            if (cursor.moveToPosition(safeOffset)) {
                do {
                    val number = (if (numberIdx >= 0) cursor.getString(numberIdx) else null)
                        ?.trim().orEmpty().ifEmpty { "Unknown" }.take(MAX_LABEL_CHARS)
                    val name = (if (nameIdx >= 0) cursor.getString(nameIdx) else null)
                        ?.trim().orEmpty().take(MAX_LABEL_CHARS)
                    val type = if (typeIdx >= 0) callTypeLabel(cursor.getInt(typeIdx)) else "Unknown"
                    val date = if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L
                    val duration = if (durationIdx >= 0) cursor.getLong(durationIdx).coerceAtLeast(0L) else 0L
                    items += CallRecord(number, name, type, date, duration)
                } while (items.size < safeLimit && cursor.moveToNext())
                if (items.size == safeLimit) {
                    hasMore = cursor.moveToNext()
                }
            }
        }
        RecordPage(items, hasMore)
    } catch (_: SecurityException) {
        RecordPage(emptyList(), false)
    } catch (_: Exception) {
        RecordPage(emptyList(), false)
    }
}

private const val MAX_PAGE_LIMIT = 100
private var smsNameCacheAt = 0L
private val smsNameCache = java.util.concurrent.ConcurrentHashMap<String, String>()

private fun Context.lookupContactName(address: String, cache: MutableMap<String, String>): String {
    if (address.isBlank() || checkSelfPermission(READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return ""
    val now = System.currentTimeMillis()
    if (now - smsNameCacheAt > 300_000L || smsNameCache.size > 500) {
        smsNameCache.clear()
        smsNameCacheAt = now
    }
    cache[address]?.let { return it }
    smsNameCache[address]?.let {
        cache[address] = it
        return it
    }
    val resolved = try {
        val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(address))
        contentResolver.query(
            uri,
            arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0)?.trim().orEmpty().take(MAX_LABEL_CHARS) else ""
        } ?: ""
    } catch (_: Exception) {
        ""
    }
    cache[address] = resolved
    smsNameCache[address] = resolved
    return resolved
}

fun Context.readSmsMessages(limit: Int = MAX_SHARED_RECORDS): List<SmsRecord> =
    readSmsMessagesPage(limit, offset = 0).items

fun Context.readSmsMessagesPage(limit: Int = INITIAL_SHARED_SMS, offset: Int = 0): RecordPage<SmsRecord> {
    if (BuildConfig.BASIC) return RecordPage(emptyList(), false)
    if (checkSelfPermission(READ_SMS) != PackageManager.PERMISSION_GRANTED) return RecordPage(emptyList(), false)
    val safeLimit = limit.coerceIn(1, MAX_PAGE_LIMIT)
    val safeOffset = offset.coerceAtLeast(0)
    val projection = arrayOf(
        Telephony.Sms.ADDRESS,
        Telephony.Sms.BODY,
        Telephony.Sms.TYPE,
        Telephony.Sms.DATE,
        Telephony.Sms.READ
    )
    return try {
        val items = mutableListOf<SmsRecord>()
        val contactCache = mutableMapOf<String, String>()
        var hasMore = false
        contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            projection,
            null,
            null,
            "${Telephony.Sms.DATE} DESC"
        )?.use { cursor ->
            val addressIdx = cursor.getColumnIndex(Telephony.Sms.ADDRESS)
            val bodyIdx = cursor.getColumnIndex(Telephony.Sms.BODY)
            val typeIdx = cursor.getColumnIndex(Telephony.Sms.TYPE)
            val dateIdx = cursor.getColumnIndex(Telephony.Sms.DATE)
            val readIdx = cursor.getColumnIndex(Telephony.Sms.READ)
            if (cursor.moveToPosition(safeOffset)) {
                do {
                    val address = (if (addressIdx >= 0) cursor.getString(addressIdx) else null)
                        ?.trim().orEmpty().ifEmpty { "Unknown" }.take(MAX_LABEL_CHARS)
                    val rawBody = (if (bodyIdx >= 0) cursor.getString(bodyIdx) else null).orEmpty()
                    val body = if (rawBody.length > MAX_SMS_BODY_CHARS) {
                        rawBody.take(MAX_SMS_BODY_CHARS - 1) + "…"
                    } else {
                        rawBody
                    }
                    val type = if (typeIdx >= 0) smsTypeLabel(cursor.getInt(typeIdx)) else "Other"
                    val date = if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L
                    val read = if (readIdx >= 0) cursor.getInt(readIdx) == 1 else true
                    val name = lookupContactName(address, contactCache)
                    items += SmsRecord(address, name, body, type, date, read)
                } while (items.size < safeLimit && cursor.moveToNext())
                if (items.size == safeLimit) {
                    hasMore = cursor.moveToNext()
                }
            }
        }
        RecordPage(items, hasMore)
    } catch (_: SecurityException) {
        RecordPage(emptyList(), false)
    } catch (_: Exception) {
        RecordPage(emptyList(), false)
    }
}

fun Context.readContacts(limit: Int = MAX_SHARED_CONTACTS): List<ContactRecord> =
    readContactsPage(limit, offset = 0).items

fun Context.readContactsPage(limit: Int = INITIAL_SHARED_CONTACTS, offset: Int = 0): RecordPage<ContactRecord> {
    if (checkSelfPermission(READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return RecordPage(emptyList(), false)
    val safeLimit = limit.coerceIn(1, MAX_PAGE_LIMIT)
    val safeOffset = offset.coerceAtLeast(0)
    return try {
        val names = LinkedHashMap<String, String>()
        var hasMore = false
        contentResolver.query(
            ContactsContract.Contacts.CONTENT_URI,
            arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.DISPLAY_NAME_PRIMARY),
            null,
            null,
            "${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} ASC"
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(ContactsContract.Contacts._ID)
            val nameIdx = cursor.getColumnIndex(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)
            if (cursor.moveToPosition(safeOffset)) {
                do {
                    val id = if (idIdx >= 0) cursor.getString(idIdx) else null
                    if (id.isNullOrBlank()) continue
                    val name = (if (nameIdx >= 0) cursor.getString(nameIdx) else null)
                        ?.trim().orEmpty().ifEmpty { "Unnamed" }.take(MAX_LABEL_CHARS)
                    names[id] = name
                } while (names.size < safeLimit && cursor.moveToNext())
                if (names.size == safeLimit) {
                    hasMore = cursor.moveToNext()
                }
            }
        }
        if (names.isEmpty()) return RecordPage(emptyList(), false)

        val ids = names.keys.toList()
        val placeholders = ids.joinToString(",") { "?" }
        val args = ids.toTypedArray()

        val phones = mutableMapOf<String, LinkedHashSet<String>>()
        contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            ),
            "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID} IN ($placeholders)",
            args,
            null
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
            val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
            while (cursor.moveToNext()) {
                val id = if (idIdx >= 0) cursor.getString(idIdx) else null
                if (id == null) continue
                val num = (if (numIdx >= 0) cursor.getString(numIdx) else null)?.trim().orEmpty().take(MAX_LABEL_CHARS)
                if (num.isNotEmpty()) {
                    phones.getOrPut(id) { LinkedHashSet() }.add(num)
                }
            }
        }

        val emails = mutableMapOf<String, LinkedHashSet<String>>()
        contentResolver.query(
            ContactsContract.CommonDataKinds.Email.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Email.CONTACT_ID,
                ContactsContract.CommonDataKinds.Email.ADDRESS
            ),
            "${ContactsContract.CommonDataKinds.Email.CONTACT_ID} IN ($placeholders)",
            args,
            null
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Email.CONTACT_ID)
            val addrIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Email.ADDRESS)
            while (cursor.moveToNext()) {
                val id = if (idIdx >= 0) cursor.getString(idIdx) else null
                if (id == null) continue
                val addr = (if (addrIdx >= 0) cursor.getString(addrIdx) else null)?.trim().orEmpty().take(MAX_LABEL_CHARS)
                if (addr.isNotEmpty()) {
                    emails.getOrPut(id) { LinkedHashSet() }.add(addr)
                }
            }
        }

        RecordPage(
            names.map { (id, name) ->
                ContactRecord(
                    name = name,
                    numbers = phones[id]?.take(5).orEmpty(),
                    emails = emails[id]?.take(5).orEmpty()
                )
            },
            hasMore
        )
    } catch (_: SecurityException) {
        RecordPage(emptyList(), false)
    } catch (_: Exception) {
        RecordPage(emptyList(), false)
    }
}

internal fun shouldReplaceLocation(
    currentTime: Long,
    currentAccuracy: Float,
    currentProvider: String,
    candidateTime: Long,
    candidateAccuracy: Float,
    candidateProvider: String
): Boolean {
    val timeDelta = candidateTime - currentTime
    val twoMinutes = 2 * 60 * 1000L
    if (timeDelta > twoMinutes) return true
    if (timeDelta < -twoMinutes) return false

    val currAcc = if (currentAccuracy > 0f) currentAccuracy else Float.MAX_VALUE
    val candAcc = if (candidateAccuracy > 0f) candidateAccuracy else Float.MAX_VALUE
    val accuracyDelta = candAcc - currAcc

    if (accuracyDelta < 0f) return true
    if (timeDelta > 0L && accuracyDelta <= 50f) return true
    if (timeDelta > 0L && currentProvider == candidateProvider) return true
    return false
}

private fun isBetterLocation(candidate: Location, current: Location?): Boolean {
    if (current == null) return true
    return shouldReplaceLocation(
        currentTime = current.time,
        currentAccuracy = current.accuracy,
        currentProvider = current.provider.orEmpty(),
        candidateTime = candidate.time,
        candidateAccuracy = candidate.accuracy,
        candidateProvider = candidate.provider.orEmpty()
    )
}

object LocationTracker {
    @Volatile
    var latest: Location? = null
        private set

    private var registered = false
    private var registeredFine = false
    private var listener: LocationListener? = null

    @Synchronized
    fun start(context: Context, onUpdate: () -> Unit) {
        val hasFine = context.checkSelfPermission(ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = context.checkSelfPermission(ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) {
            stop(context)
            return
        }
        if (registered && (!hasFine || registeredFine)) return
        if (registered) stop(context)
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        val locListener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (isBetterLocation(location, latest)) {
                    latest = location
                    onUpdate()
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
        val providers = buildList {
            if (hasFine) {
                add(LocationManager.GPS_PROVIDER)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
                add(LocationManager.NETWORK_PROVIDER)
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
                add(LocationManager.NETWORK_PROVIDER)
            }
        }.distinct()

        var anyStarted = false
        for (provider in providers) {
            try {
                if (manager.isProviderEnabled(provider)) {
                    val intervalMs = if (provider == LocationManager.NETWORK_PROVIDER) 10_000L else 2_000L
                    manager.requestLocationUpdates(provider, intervalMs, 0f, locListener, Looper.getMainLooper())
                    anyStarted = true
                }
            } catch (_: SecurityException) {
            } catch (_: Exception) {
            }
        }
        if (anyStarted) {
            listener = locListener
            registered = true
            registeredFine = hasFine
        }
    }

    @Synchronized
    fun stop(context: Context) {
        val currentListener = listener ?: return
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        runCatching { manager?.removeUpdates(currentListener) }
        listener = null
        registered = false
        registeredFine = false
    }
}

fun Context.readLastLocation(): List<LocationRecord> {
    val hasFine = checkSelfPermission(ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    val hasCoarse = checkSelfPermission(ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    if (!hasFine && !hasCoarse) return emptyList()
    return try {
        val manager = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return emptyList()
        val providers = buildList {
            if (hasFine) {
                add(LocationManager.GPS_PROVIDER)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
            }
            addAll(manager.getProviders(true))
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.PASSIVE_PROVIDER)
        }.distinct()
        var best: Location? = LocationTracker.latest
        for (provider in providers) {
            val loc = try {
                manager.getLastKnownLocation(provider)
            } catch (_: SecurityException) {
                null
            } catch (_: Exception) {
                null
            } ?: continue
            if (isBetterLocation(loc, best)) {
                best = loc
            }
        }
        if (best == null) emptyList()
        else listOf(
            LocationRecord(
                latitude = best.latitude,
                longitude = best.longitude,
                accuracy = best.accuracy.toDouble().coerceAtLeast(0.0),
                provider = best.provider.orEmpty().ifEmpty { "unknown" }.take(32),
                time = if (best.time > 0) best.time else System.currentTimeMillis()
            )
        )
    } catch (_: Exception) {
        emptyList()
    }
}

fun readNotifications(limit: Int = MAX_SHARED_NOTIFICATIONS): List<NotificationRecord> {
    return NotificationStore.snapshot(limit)
}

fun Context.readSelectedFiles(fileUri: Uri?, mediaUri: Uri?): List<FileRecord> {
    val items = mutableListOf<FileRecord>()
    if (fileUri != null) {
        readSelectedUri(fileUri, "file")?.let { items += it }
    }
    if (mediaUri != null) {
        readSelectedUri(mediaUri, "media")?.let { items += it }
    }
    return items
}

data class ImagePage(val items: List<FileRecord>, val hasMore: Boolean, val nextOffset: Int = 0)

fun Context.readRecentImages(limit: Int = INITIAL_SHARED_IMAGES, offset: Int = 0): List<FileRecord> =
    readRecentImagesPage(limit, offset).items

fun Context.readRecentImagesPage(limit: Int = INITIAL_SHARED_IMAGES, offset: Int = 0): ImagePage {
    val safeLimit = limit.coerceIn(1, MAX_PAGE_LIMIT)
    val safeOffset = offset.coerceAtLeast(0)
    val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        checkSelfPermission(READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED ||
            (Build.VERSION.SDK_INT >= 34 &&
                checkSelfPermission(READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED)
    } else {
        checkSelfPermission(READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    }
    if (!granted) return ImagePage(emptyList(), false)

    val projection = arrayOf(
        MediaStore.Images.Media._ID,
        MediaStore.Images.Media.DISPLAY_NAME,
        MediaStore.Images.Media.MIME_TYPE,
        MediaStore.Images.Media.SIZE
    )
    val items = mutableListOf<FileRecord>()
    var hasMore = false
    var nextOffset = safeOffset
    return try {
        contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            null,
            null,
            "${MediaStore.Images.Media.DATE_ADDED} DESC"
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(MediaStore.Images.Media._ID)
            val nameIdx = cursor.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndex(MediaStore.Images.Media.MIME_TYPE)
            val sizeIdx = cursor.getColumnIndex(MediaStore.Images.Media.SIZE)
            if (idIdx < 0) return ImagePage(emptyList(), false, safeOffset)
            if (cursor.moveToPosition(safeOffset)) {
                do {
                    if (items.size >= safeLimit) {
                        hasMore = true
                        break
                    }
                    val pos = cursor.position
                    nextOffset = pos + 1
                    val id = cursor.getLong(idIdx)
                    val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                    val name = (if (nameIdx >= 0) cursor.getString(nameIdx) else null)
                        ?.trim()?.takeIf { it.isNotEmpty() } ?: "Photo $id"
                    val mimeType = (if (mimeIdx >= 0) cursor.getString(mimeIdx) else null)
                        ?.trim()?.takeIf { it.isNotEmpty() } ?: "image/jpeg"
                    val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx).coerceAtLeast(0L) else 0L
                    val thumb = createImageThumbnailDataUrl(uri) ?: continue
                    items += FileRecord(
                        kind = "photo",
                        name = name.take(MAX_LABEL_CHARS),
                        mimeType = mimeType.take(80),
                        size = size,
                        previewType = "image",
                        preview = thumb
                    )
                } while (cursor.moveToNext())
            }
        }
        ImagePage(items, hasMore, nextOffset)
    } catch (_: SecurityException) {
        ImagePage(emptyList(), false)
    } catch (_: Exception) {
        ImagePage(emptyList(), false)
    }
}

private fun Context.readSelectedUri(uri: Uri, kind: String): FileRecord? {
    return try {
        var name = "Selected $kind"
        var size = 0L
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) {
                        cursor.getString(nameIdx)?.trim()?.takeIf { it.isNotEmpty() }?.let { name = it }
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx).coerceAtLeast(0L)
                    }
                }
            }
        val mimeType = contentResolver.getType(uri).orEmpty().ifEmpty { "application/octet-stream" }.take(80)
        var previewType = "none"
        var preview = ""

        if (mimeType.startsWith("image/")) {
            val thumb = createImageThumbnailDataUrl(uri)
            if (thumb != null) {
                previewType = "image"
                preview = thumb
            }
        } else if (mimeType.startsWith("text/") || mimeType == "application/json" || mimeType == "application/xml") {
            val snippet = contentResolver.openInputStream(uri)?.use { input ->
                val buf = ByteArray(4096)
                val read = input.read(buf)
                if (read > 0) String(buf, 0, read, Charsets.UTF_8).take(MAX_FILE_TEXT_PREVIEW_CHARS) else ""
            }.orEmpty()
            if (snippet.isNotBlank()) {
                previewType = "text"
                preview = snippet
            }
        }

        FileRecord(
            kind = kind,
            name = name.take(MAX_LABEL_CHARS),
            mimeType = mimeType,
            size = size,
            previewType = previewType,
            preview = preview
        )
    } catch (_: SecurityException) {
        null
    } catch (_: Exception) {
        null
    }
}

private fun Context.createImageThumbnailDataUrl(uri: Uri): String? {
    return try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val maxDim = max(bounds.outWidth, bounds.outHeight)
        if (maxDim <= 0) return null
        var sample = 1
        while (maxDim / sample > MAX_THUMB_DIM_PX * 2) sample *= 2
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, decodeOpts)
        } ?: return null

        val scaled = if (max(decoded.width, decoded.height) > MAX_THUMB_DIM_PX) {
            val ratio = MAX_THUMB_DIM_PX.toFloat() / max(decoded.width, decoded.height).toFloat()
            val w = max(1, (decoded.width * ratio).toInt())
            val h = max(1, (decoded.height * ratio).toInt())
            Bitmap.createScaledBitmap(decoded, w, h, true).also {
                if (it !== decoded) decoded.recycle()
            }
        } else {
            decoded
        }

        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 55, out)
        var bytes = out.toByteArray()
        if (bytes.size > 4800) {
            out.reset()
            val smaller = Bitmap.createScaledBitmap(
                scaled,
                max(1, (scaled.width * 0.65f).toInt()),
                max(1, (scaled.height * 0.65f).toInt()),
                true
            )
            smaller.compress(Bitmap.CompressFormat.JPEG, 40, out)
            if (smaller !== scaled) smaller.recycle()
            bytes = out.toByteArray()
        }
        scaled.recycle()
        if (bytes.size > 5000) return null
        "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
    } catch (_: Exception) {
        null
    }
}

internal fun jsonEscape(value: String): String = buildString(value.length + 2) {
    append('"')
    for (ch in value) {
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\b' -> append("\\b")
            '\u000C' -> append("\\f")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (ch.code < 0x20) {
                append("\\u")
                append(ch.code.toString(16).padStart(4, '0'))
            } else {
                append(ch)
            }
        }
    }
    append('"')
}

private fun jsonStringArray(values: List<String>): String = buildString {
    append('[')
    values.forEachIndexed { i, v ->
        if (i > 0) append(',')
        append(jsonEscape(v.take(MAX_LABEL_CHARS)))
    }
    append(']')
}

internal fun CallRecord.toJson(): String = buildString {
    append("{\"number\":").append(jsonEscape(number.take(MAX_LABEL_CHARS)))
    append(",\"name\":").append(jsonEscape(name.take(MAX_LABEL_CHARS)))
    append(",\"type\":").append(jsonEscape(type.take(32)))
    append(",\"date\":").append(date)
    append(",\"duration\":").append(duration.coerceAtLeast(0L))
    append('}')
}

internal fun SmsRecord.toJson(): String = buildString {
    val clippedBody = if (body.length > MAX_SMS_BODY_CHARS) {
        body.take(MAX_SMS_BODY_CHARS - 1) + "…"
    } else {
        body
    }
    append("{\"address\":").append(jsonEscape(address.take(MAX_LABEL_CHARS)))
    append(",\"name\":").append(jsonEscape(name.take(MAX_LABEL_CHARS)))
    append(",\"body\":").append(jsonEscape(clippedBody))
    append(",\"type\":").append(jsonEscape(type.take(32)))
    append(",\"date\":").append(date)
    append(",\"read\":").append(read)
    append('}')
}

internal fun ContactRecord.toJson(): String = buildString {
    append("{\"name\":").append(jsonEscape(name.take(MAX_LABEL_CHARS)))
    append(",\"numbers\":").append(jsonStringArray(numbers))
    append(",\"emails\":").append(jsonStringArray(emails))
    append('}')
}

internal fun LocationRecord.toJson(): String = buildString {
    append("{\"latitude\":").append(latitude)
    append(",\"longitude\":").append(longitude)
    append(",\"accuracy\":").append(accuracy.coerceAtLeast(0.0))
    append(",\"provider\":").append(jsonEscape(provider.take(32)))
    append(",\"time\":").append(time)
    append('}')
}

internal fun NotificationRecord.toJson(): String = buildString {
    append("{\"app\":").append(jsonEscape(app.take(80)))
    append(",\"packageName\":").append(jsonEscape(packageName.take(MAX_LABEL_CHARS)))
    append(",\"title\":").append(jsonEscape(title.take(160)))
    append(",\"text\":").append(jsonEscape(text.take(MAX_NOTIF_TEXT_CHARS)))
    append(",\"time\":").append(time)
    append('}')
}

internal fun FileRecord.toJson(): String = buildString {
    append("{\"kind\":").append(jsonEscape(kind.take(16)))
    append(",\"name\":").append(jsonEscape(name.take(MAX_LABEL_CHARS)))
    append(",\"mimeType\":").append(jsonEscape(mimeType.take(80)))
    append(",\"size\":").append(size.coerceAtLeast(0L))
    append(",\"previewType\":").append(jsonEscape(previewType.take(16)))
    append(",\"preview\":").append(jsonEscape(preview))
    append('}')
}

internal fun gzipBytes(raw: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    GZIPOutputStream(out).use { it.write(raw) }
    return out.toByteArray()
}

internal fun encryptGzippedJson(
    json: String,
    aesKey: ByteArray,
    encodeBase64Url: (ByteArray) -> String
): EncryptedPacket {
    val compressed = gzipBytes(json.toByteArray(Charsets.UTF_8))
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"))
    val encrypted = cipher.doFinal(compressed)
    return EncryptedPacket(
        iv = encodeBase64Url(cipher.iv),
        data = encodeBase64Url(encrypted)
    )
}

internal fun buildRecordBatchJson(
    kind: String,
    batchId: String,
    index: Int,
    total: Int,
    time: Long,
    itemJsonList: List<String>,
    cleared: Boolean = false,
    append: Boolean = false,
    hasMore: Boolean? = null,
    nextOffset: Int? = null
): String = buildString {
    append("{\"batch\":").append(jsonEscape(batchId))
    append(",\"kind\":").append(jsonEscape(kind))
    append(",\"index\":").append(index)
    append(",\"total\":").append(total)
    append(",\"time\":").append(time)
    if (cleared) append(",\"cleared\":true")
    if (append) append(",\"append\":true")
    if (hasMore != null) append(",\"hasMore\":").append(hasMore)
    if (nextOffset != null) append(",\"nextOffset\":").append(nextOffset)
    append(",\"items\":[")
    itemJsonList.forEachIndexed { i, entry ->
        if (i > 0) append(',')
        append(entry)
    }
    append("]}")
}

internal fun packRecordPackets(
    kind: String,
    itemJsonList: List<String>,
    aesKey: ByteArray,
    encodeBase64Url: (ByteArray) -> String,
    now: Long = System.currentTimeMillis(),
    batchId: String = UUID.randomUUID().toString().replace("-", ""),
    cleared: Boolean = false,
    maxDataChars: Int = MAX_PACKET_DATA_CHARS,
    append: Boolean = false,
    hasMore: Boolean? = null,
    nextOffset: Int? = null
): List<EncryptedPacket> {
    if (cleared || itemJsonList.isEmpty()) {
        val json = buildRecordBatchJson(kind, batchId, 0, 1, now, emptyList(), cleared, append, hasMore, nextOffset)
        return listOf(encryptGzippedJson(json, aesKey, encodeBase64Url))
    }

    val chunks = mutableListOf<List<String>>()
    var start = 0
    while (start < itemJsonList.size) {
        var low = start + 1
        var high = itemJsonList.size
        var best = start + 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val candidate = itemJsonList.subList(start, mid)
            val probeJson = buildRecordBatchJson(kind, batchId, chunks.size, 99, now, candidate, false, append, hasMore, nextOffset)
            val probePacket = encryptGzippedJson(probeJson, aesKey, encodeBase64Url)
            if (probePacket.data.length <= maxDataChars) {
                best = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        chunks += itemJsonList.subList(start, best)
        start = best
    }

    val total = chunks.size
    return chunks.mapIndexed { index, slice ->
        val json = buildRecordBatchJson(kind, batchId, index, total, now, slice, false, append, hasMore, nextOffset)
        encryptGzippedJson(json, aesKey, encodeBase64Url)
    }
}
