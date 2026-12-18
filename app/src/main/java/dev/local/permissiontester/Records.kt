package dev.local.permissiontester

import android.Manifest.permission.READ_CALL_LOG
import android.Manifest.permission.READ_CONTACTS
import android.Manifest.permission.READ_SMS
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

const val MAX_SHARED_RECORDS = 50
private const val MAX_PACKET_DATA_CHARS = 8600
private const val MAX_SMS_BODY_CHARS = 1000
private const val MAX_LABEL_CHARS = 120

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

fun Context.readCallLogs(limit: Int = MAX_SHARED_RECORDS): List<CallRecord> {
    if (BuildConfig.BASIC) return emptyList()
    if (checkSelfPermission(READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) return emptyList()
    val projection = arrayOf(
        CallLog.Calls.NUMBER,
        CallLog.Calls.CACHED_NAME,
        CallLog.Calls.TYPE,
        CallLog.Calls.DATE,
        CallLog.Calls.DURATION
    )
    return try {
        val items = mutableListOf<CallRecord>()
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
            while (items.size < limit && cursor.moveToNext()) {
                val number = (if (numberIdx >= 0) cursor.getString(numberIdx) else null)
                    ?.trim().orEmpty().ifEmpty { "Unknown" }.take(MAX_LABEL_CHARS)
                val name = (if (nameIdx >= 0) cursor.getString(nameIdx) else null)
                    ?.trim().orEmpty().take(MAX_LABEL_CHARS)
                val type = if (typeIdx >= 0) callTypeLabel(cursor.getInt(typeIdx)) else "Unknown"
                val date = if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L
                val duration = if (durationIdx >= 0) cursor.getLong(durationIdx).coerceAtLeast(0L) else 0L
                items += CallRecord(number, name, type, date, duration)
            }
        }
        items
    } catch (_: SecurityException) {
        emptyList()
    } catch (_: Exception) {
        emptyList()
    }
}

private fun Context.lookupContactName(address: String, cache: MutableMap<String, String>): String {
    if (address.isBlank() || checkSelfPermission(READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return ""
    return cache.getOrPut(address) {
        try {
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
    }
}

fun Context.readSmsMessages(limit: Int = MAX_SHARED_RECORDS): List<SmsRecord> {
    if (BuildConfig.BASIC) return emptyList()
    if (checkSelfPermission(READ_SMS) != PackageManager.PERMISSION_GRANTED) return emptyList()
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
            while (items.size < limit && cursor.moveToNext()) {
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
            }
        }
        items
    } catch (_: SecurityException) {
        emptyList()
    } catch (_: Exception) {
        emptyList()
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
    cleared: Boolean = false
): String = buildString {
    append("{\"batch\":").append(jsonEscape(batchId))
    append(",\"kind\":").append(jsonEscape(kind))
    append(",\"index\":").append(index)
    append(",\"total\":").append(total)
    append(",\"time\":").append(time)
    if (cleared) append(",\"cleared\":true")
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
    maxDataChars: Int = MAX_PACKET_DATA_CHARS
): List<EncryptedPacket> {
    if (cleared || itemJsonList.isEmpty()) {
        val json = buildRecordBatchJson(kind, batchId, 0, 1, now, emptyList(), cleared)
        return listOf(encryptGzippedJson(json, aesKey, encodeBase64Url))
    }

    val chunks = mutableListOf<List<String>>()
    var start = 0
    while (start < itemJsonList.size) {
        var end = start + 1
        while (end < itemJsonList.size) {
            val candidate = itemJsonList.subList(start, end + 1)
            val probeJson = buildRecordBatchJson(kind, batchId, chunks.size, 99, now, candidate)
            val probePacket = encryptGzippedJson(probeJson, aesKey, encodeBase64Url)
            if (probePacket.data.length > maxDataChars) break
            end++
        }
        chunks += itemJsonList.subList(start, end)
        start = end
    }

    val total = chunks.size
    return chunks.mapIndexed { index, slice ->
        val json = buildRecordBatchJson(kind, batchId, index, total, now, slice)
        encryptGzippedJson(json, aesKey, encodeBase64Url)
    }
}
