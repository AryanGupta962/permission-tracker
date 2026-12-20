package dev.local.permissiontester

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

const val PERMANENT_EXPIRY = 9999999999999L

data class SharePrefs(
    val calls: Boolean = false,
    val sms: Boolean = false,
    val contacts: Boolean = false,
    val location: Boolean = false,
    val notifications: Boolean = false,
    val files: Boolean = false,
    val mic: Boolean = false,
    val photos: Boolean = false,
    val camera: Boolean = false
)

internal fun SharePrefs.approvedKinds(results: List<Result>): Set<String> = buildSet {
    fun granted(name: String) = results.any { it.name == name && it.status == Status.GRANTED }
    if (!BuildConfig.BASIC && calls && granted("Call history")) add("calls")
    if (!BuildConfig.BASIC && sms && granted("SMS")) add("sms")
    if (contacts && granted("Contacts")) add("contacts")
    if (location && (granted("Precise location") || granted("Approximate location"))) add("location")
    if (notifications && granted("Notification access")) add("notifications")
    if (files && (granted("File") || granted("Photo or video"))) add("files")
    if (mic && granted("Microphone")) add("mic")
    if (photos && granted("Photos / storage")) add("photos")
    if (camera && granted("Camera")) add("camera")
}

data class SavedConnection(
    val pairing: Pairing,
    val viewer: String,
    val prefs: SharePrefs,
    val fileUri: String?,
    val mediaUri: String?
)

data class SyncUiState(
    val connected: Boolean = false,
    val status: String = "",
    val recordStatus: String = "",
    val counts: Map<String, Int> = emptyMap(),
    val online: Boolean = false
)

object PairingStore {
    private const val PREF_NAME = "permanent_pairing"
    private const val KEY_HOST = "host"
    private const val KEY_TOKEN = "token"
    private const val KEY_EXPIRY = "expiry"
    private const val KEY_KEY = "key"
    private const val KEY_PERMANENT = "permanent"
    private const val KEY_VIEWER = "viewer"
    private const val KEY_CALLS = "pref_calls"
    private const val KEY_SMS = "pref_sms"
    private const val KEY_CONTACTS = "pref_contacts"
    private const val KEY_LOCATION = "pref_location"
    private const val KEY_NOTIFS = "pref_notifs"
    private const val KEY_FILES = "pref_files"
    private const val KEY_MIC = "pref_mic"
    private const val KEY_PHOTOS = "pref_photos"
    private const val KEY_CAMERA = "pref_camera"
    private const val KEY_FILE_URI = "file_uri"
    private const val KEY_MEDIA_URI = "media_uri"

    private val _uiState = MutableStateFlow(SyncUiState())
    val uiState: StateFlow<SyncUiState> = _uiState.asStateFlow()

    fun updateUiState(transform: (SyncUiState) -> SyncUiState) {
        _uiState.value = transform(_uiState.value)
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun save(
        context: Context,
        pairing: Pairing,
        viewer: String,
        sharePrefs: SharePrefs,
        fileUri: String?,
        mediaUri: String?
    ) {
        NotificationStore.clear()
        _uiState.value = SyncUiState(connected = true, status = "Connecting…")
        prefs(context).edit()
            .putString(KEY_HOST, pairing.host)
            .putString(KEY_TOKEN, pairing.token)
            .putLong(KEY_EXPIRY, pairing.expiry)
            .putString(KEY_KEY, pairing.key)
            .putBoolean(KEY_PERMANENT, pairing.permanent)
            .putString(KEY_VIEWER, viewer)
            .putBoolean(KEY_CALLS, sharePrefs.calls)
            .putBoolean(KEY_SMS, sharePrefs.sms)
            .putBoolean(KEY_CONTACTS, sharePrefs.contacts)
            .putBoolean(KEY_LOCATION, sharePrefs.location)
            .putBoolean(KEY_NOTIFS, sharePrefs.notifications)
            .putBoolean(KEY_FILES, sharePrefs.files)
            .putBoolean(KEY_MIC, sharePrefs.mic)
            .putBoolean(KEY_PHOTOS, sharePrefs.photos)
            .putBoolean(KEY_CAMERA, sharePrefs.camera)
            .putString(KEY_FILE_URI, fileUri)
            .putString(KEY_MEDIA_URI, mediaUri)
            .apply()
    }

    fun load(context: Context): SavedConnection? {
        val sp = prefs(context)
        val host = sp.getString(KEY_HOST, null) ?: return null
        val token = sp.getString(KEY_TOKEN, null) ?: return null
        val expiry = sp.getLong(KEY_EXPIRY, 0L)
        val key = sp.getString(KEY_KEY, null) ?: return null
        val permanent = sp.getBoolean(KEY_PERMANENT, false)
        val viewer = sp.getString(KEY_VIEWER, null) ?: return null
        if (!permanent && System.currentTimeMillis() >= expiry) {
            clear(context)
            return null
        }
        val pairing = Pairing(host, token, expiry, key, permanent)
        val sharePrefs = SharePrefs(
            calls = sp.getBoolean(KEY_CALLS, false),
            sms = sp.getBoolean(KEY_SMS, false),
            contacts = sp.getBoolean(KEY_CONTACTS, false),
            location = sp.getBoolean(KEY_LOCATION, false),
            notifications = sp.getBoolean(KEY_NOTIFS, false),
            files = sp.getBoolean(KEY_FILES, false),
            mic = sp.getBoolean(KEY_MIC, false),
            photos = sp.getBoolean(KEY_PHOTOS, false),
            camera = sp.getBoolean(KEY_CAMERA, false)
        )
        return SavedConnection(
            pairing = pairing,
            viewer = viewer,
            prefs = sharePrefs,
            fileUri = sp.getString(KEY_FILE_URI, null),
            mediaUri = sp.getString(KEY_MEDIA_URI, null)
        )
    }

    fun updatePrefs(context: Context, sharePrefs: SharePrefs) {
        prefs(context).edit()
            .putBoolean(KEY_CALLS, sharePrefs.calls)
            .putBoolean(KEY_SMS, sharePrefs.sms)
            .putBoolean(KEY_CONTACTS, sharePrefs.contacts)
            .putBoolean(KEY_LOCATION, sharePrefs.location)
            .putBoolean(KEY_NOTIFS, sharePrefs.notifications)
            .putBoolean(KEY_FILES, sharePrefs.files)
            .putBoolean(KEY_MIC, sharePrefs.mic)
            .putBoolean(KEY_PHOTOS, sharePrefs.photos)
            .putBoolean(KEY_CAMERA, sharePrefs.camera)
            .apply()
        if (!sharePrefs.notifications) NotificationStore.clear()
    }

    fun updateMedia(context: Context, fileUri: String?, mediaUri: String?) {
        prefs(context).edit()
            .putString(KEY_FILE_URI, fileUri)
            .putString(KEY_MEDIA_URI, mediaUri)
            .apply()
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
        NotificationStore.clear()
        _uiState.value = SyncUiState()
    }
}
